//! The connection supervisor: finds the phone, runs the handshake, publishes the session to
//! the front-ends, applies routes/DNS in TUN mode, and reconnects with backoff.

use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime};

use anyhow::Context as _;
use tokio::net::TcpListener;
use tokio::sync::watch;

use crate::dns::Blocklist;
use crate::front::{self, SessionSlot};
use crate::identity::Identity;
use crate::link::usb::{AccessoryStrings, UsbConnector};
use crate::link::{tcp, Link};
use crate::mux::{HandshakeError, HandshakeEvent, Session, SessionConfig, Stats};
use crate::netcfg::NetConfig;
use crate::proto::{caps, notice_code};

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LinkSpec {
    /// AOA over USB; extra vendor ids to probe.
    Usb { extra_vids: Vec<u16> },
    /// TCP to the relay (Wi-Fi, or tests through `adb forward`).
    Tcp(String),
}

impl LinkSpec {
    fn describe(&self) -> String {
        match self {
            LinkSpec::Usb { .. } => "USB".to_string(),
            LinkSpec::Tcp(addr) => addr.clone(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Mode {
    /// System-wide capture through a TUN interface (plus the SOCKS5 proxy).
    Tun,
    /// Only the SOCKS5 proxy; needs no administrator rights.
    Socks,
}

pub struct AppConfig {
    pub link: LinkSpec,
    pub mode: Mode,
    pub socks_listen: SocketAddr,
    pub blocklist: Option<Arc<Blocklist>>,
    pub identity: Identity,
    pub wintun: Option<PathBuf>,
    pub session: SessionConfig,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum State {
    Disabled,
    Searching(String),
    Handshaking,
    /// Waiting for approval on the phone; the 6-digit code shown on both sides.
    Pairing(String),
    Connected {
        phone: String,
    },
    Error(String),
}

impl std::fmt::Display for State {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            State::Disabled => write!(f, "disconnected"),
            State::Searching(how) => write!(f, "looking for the phone ({how})"),
            State::Handshaking => write!(f, "connecting"),
            State::Pairing(code) => write!(f, "pairing: confirm code {code} on the phone"),
            State::Connected { phone } => write!(f, "connected to {phone}"),
            State::Error(e) => write!(f, "error: {e}"),
        }
    }
}

/// State shared between the supervisor and the UI.
pub struct Shared {
    pub state: watch::Sender<State>,
    pub notice: watch::Sender<Option<String>>,
    pub enabled: watch::Sender<bool>,
    pub quit: watch::Sender<bool>,
    pub stats: Arc<Stats>,
}

impl Default for Shared {
    fn default() -> Self {
        Shared {
            state: watch::channel(State::Disabled).0,
            notice: watch::channel(None).0,
            enabled: watch::channel(true).0,
            quit: watch::channel(false).0,
            stats: Arc::new(Stats::default()),
        }
    }
}

impl Shared {
    pub fn request_quit(&self) {
        self.quit.send_replace(true);
    }

    pub fn set_enabled(&self, on: bool) {
        self.enabled.send_replace(on);
    }

    fn set_state(&self, s: State) {
        self.state.send_if_modified(|cur| {
            if *cur == s {
                return false;
            }
            match &s {
                State::Error(_) => tracing::warn!("{s}"),
                _ => tracing::info!("{s}"),
            }
            *cur = s;
            true
        });
    }
}

/// How often a connected session writes a line about its use to the log.
const LOG_INTERVAL: Duration = Duration::from_secs(60);

/// What was relayed between two such lines.
struct UseLog {
    up: u64,
    down: u64,
    at: SystemTime,
}

impl UseLog {
    fn new(stats: &Stats) -> UseLog {
        stats.take_flows();
        UseLog {
            up: stats.up.load(Ordering::Relaxed),
            down: stats.down.load(Ordering::Relaxed),
            at: SystemTime::now(),
        }
    }

    fn write(&mut self, stats: &Stats) {
        let up = stats.up.load(Ordering::Relaxed);
        let down = stats.down.load(Ordering::Relaxed);
        let now = SystemTime::now();
        let elapsed = now.duration_since(self.at).unwrap_or_default();
        if elapsed > LOG_INTERVAL * 2 {
            tracing::info!("no line for {} s: the computer slept", elapsed.as_secs());
        }
        tracing::info!(
            "use: up {} KB, down {} KB in {} s, {} TCP and {} UDP flows open, {}",
            up.saturating_sub(self.up) / 1024,
            down.saturating_sub(self.down) / 1024,
            elapsed.as_secs(),
            stats.tcp_streams.load(Ordering::Relaxed),
            stats.udp_streams.load(Ordering::Relaxed),
            stats.take_flows(),
        );
        (self.up, self.down, self.at) = (up, down, now);
    }
}

/// Why the supervisor stopped waiting.
enum Wake {
    Quit,
    Toggled,
    Done,
}

/// Run until quit is requested. Front-ends start first and outlive sessions.
pub async fn run(cfg: AppConfig, shared: Arc<Shared>) -> anyhow::Result<()> {
    let (slot_tx, slot): (watch::Sender<Option<Session>>, SessionSlot) = watch::channel(None);

    match TcpListener::bind(cfg.socks_listen).await {
        Ok(listener) => {
            tracing::info!("SOCKS5 proxy on {}", cfg.socks_listen);
            tokio::spawn(front::socks::serve(
                listener,
                slot.clone(),
                cfg.blocklist.clone(),
            ));
        }
        Err(e) if cfg.mode == Mode::Tun => {
            tracing::warn!("SOCKS5 proxy disabled: {} ({e})", cfg.socks_listen)
        }
        Err(e) => return Err(e).with_context(|| format!("listening on {}", cfg.socks_listen)),
    }

    let mut netcfg = None;
    let mut _tun_device = None;
    if cfg.mode == Mode::Tun {
        let tun = front::tun::create(&front::tun::TunOptions {
            wintun: cfg.wintun.clone(),
        })
        .context("creating the TUN interface")?;
        tracing::info!("TUN interface {} ready", tun.name);
        netcfg = Some(NetConfig::new(tun.name.clone(), tun.if_index));
        tokio::spawn(front::tun::serve(
            tun.device.clone(),
            slot.clone(),
            cfg.blocklist.clone(),
        ));
        _tun_device = Some(tun.device);
    }

    let usb = match &cfg.link {
        LinkSpec::Usb { extra_vids } => Some(Arc::new(Mutex::new(UsbConnector::new(
            extra_vids,
            AccessoryStrings {
                serial: cfg.identity.short_id(),
            },
        )?))),
        LinkSpec::Tcp(_) => None,
    };

    let mut quit = shared.quit.subscribe();
    let mut enabled = shared.enabled.subscribe();
    let mut backoff = Duration::from_secs(1);
    loop {
        if *quit.borrow() {
            break;
        }
        if !*enabled.borrow_and_update() {
            shared.set_state(State::Disabled);
            tokio::select! {
                _ = quit.changed() => {}
                _ = enabled.changed() => {}
            }
            continue;
        }
        shared.set_state(State::Searching(cfg.link.describe()));
        let link = tokio::select! {
            l = find_link(&cfg.link, usb.clone()) => l,
            w = wake(&mut quit, &mut enabled) => { if matches!(w, Wake::Quit) { break } continue }
        };
        let link = match link {
            Ok(l) => l,
            Err(e) => {
                shared.set_state(State::Error(format!("{e:#}")));
                if matches!(pause(&mut quit, &mut enabled, backoff).await, Wake::Quit) {
                    break;
                }
                backoff = (backoff * 2).min(Duration::from_secs(5));
                continue;
            }
        };
        shared.set_state(State::Handshaking);
        let on_event = |ev: HandshakeEvent| match ev {
            HandshakeEvent::PairingCode(code) | HandshakeEvent::WaitingForApproval(code) => {
                shared.set_state(State::Pairing(code))
            }
        };
        let established = tokio::select! {
            r = Session::establish(link, &cfg.identity, cfg.session.clone(), shared.stats.clone(), on_event) => r,
            w = wake(&mut quit, &mut enabled) => { if matches!(w, Wake::Quit) { break } continue }
        };
        let session = match established {
            Ok(s) => s,
            Err(e) => {
                shared.set_state(State::Error(e.to_string()));
                // Don't keep prompting the user on the phone after a refusal.
                let wait = match e {
                    HandshakeError::Denied
                    | HandshakeError::ApprovalTimedOut
                    | HandshakeError::Rejected => Duration::from_secs(30),
                    _ => backoff,
                };
                if matches!(pause(&mut quit, &mut enabled, wait).await, Wake::Quit) {
                    break;
                }
                backoff = (backoff * 2).min(Duration::from_secs(5));
                continue;
            }
        };
        backoff = Duration::from_secs(1);
        shared.stats.reset();
        shared.notice.send_replace(None);
        if let Some(n) = netcfg.as_mut() {
            if let Err(e) = n.up(session.peer().caps & caps::IPV6 != 0) {
                tracing::error!("could not route traffic through the TUN interface: {e:#}");
                n.down();
            }
        }
        slot_tx.send_replace(Some(session.clone()));
        shared.set_state(State::Connected {
            phone: session.peer().name.clone(),
        });

        let mut notices = session.notices();
        let mut use_log = UseLog::new(&shared.stats);
        let mut minute = tokio::time::interval(LOG_INTERVAL);
        minute.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        minute.tick().await;
        let ended = loop {
            tokio::select! {
                _ = minute.tick() => use_log.write(&shared.stats),
                reason = session.closed() => break Some(reason),
                _ = wake(&mut quit, &mut enabled) => break None,
                Ok(()) = notices.changed() => {
                    // Once mobile data is back, the earlier "lost" notice no longer applies.
                    let text = notices
                        .borrow_and_update()
                        .as_ref()
                        .filter(|n| n.code != notice_code::UPSTREAM_AVAILABLE)
                        .map(|n| n.message.clone());
                    shared.notice.send_replace(text);
                }
            }
        };
        use_log.write(&shared.stats);
        slot_tx.send_replace(None);
        if let Some(n) = netcfg.as_mut() {
            n.down();
        }
        match ended {
            Some(reason) => {
                shared.set_state(State::Error(format!("connection lost: {reason}")));
                if matches!(
                    pause(&mut quit, &mut enabled, Duration::from_secs(1)).await,
                    Wake::Quit
                ) {
                    break;
                }
            }
            None => session.shutdown().await,
        }
    }
    slot_tx.send_replace(None);
    if let Some(n) = netcfg.as_mut() {
        n.down();
    }
    Ok(())
}

async fn find_link(spec: &LinkSpec, usb: Option<Arc<Mutex<UsbConnector>>>) -> anyhow::Result<Link> {
    match spec {
        LinkSpec::Tcp(addr) => tcp::connect(addr).await,
        LinkSpec::Usb { .. } => {
            let usb = usb.expect("USB connector exists for USB links");
            loop {
                let usb = usb.clone();
                let found = tokio::task::spawn_blocking(move || {
                    usb.lock().unwrap_or_else(|e| e.into_inner()).try_connect()
                })
                .await??;
                if let Some(link) = found {
                    return Ok(link);
                }
                tokio::time::sleep(Duration::from_secs(1)).await;
            }
        }
    }
}

/// Wait for quit or an enable/disable toggle.
async fn wake(quit: &mut watch::Receiver<bool>, enabled: &mut watch::Receiver<bool>) -> Wake {
    // A closed channel never wakes us.
    let quit = async { quit.wait_for(|q| *q).await.is_ok() };
    let toggled = async { enabled.changed().await.is_ok() };
    tokio::select! {
        true = quit => Wake::Quit,
        true = toggled => Wake::Toggled,
        else => std::future::pending().await,
    }
}

async fn pause(
    quit: &mut watch::Receiver<bool>,
    enabled: &mut watch::Receiver<bool>,
    d: Duration,
) -> Wake {
    tokio::select! {
        w = wake(quit, enabled) => w,
        _ = tokio::time::sleep(d) => Wake::Done,
    }
}

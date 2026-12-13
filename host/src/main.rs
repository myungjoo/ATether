//! `atether`: the ATether host client.

use std::net::SocketAddr;
use std::path::PathBuf;
use std::process::ExitCode;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use anyhow::Context as _;
use clap::{Parser, ValueEnum};

use atether_host::app::{self, AppConfig, LinkSpec, Mode, Shared};
use atether_host::dns::Blocklist;
use atether_host::identity::{self, Identity};
use atether_host::link::tcp::DEFAULT_WIFI_ADDR;
use atether_host::logfile::{self, LogFile};
use atether_host::mux::SessionConfig;

/// Share the phone's cellular connection with this computer through the ATether phone app.
#[derive(Parser, Debug)]
#[command(name = "atether", version)]
struct Args {
    /// How to reach the phone: `usb` (Android Open Accessory), `wifi` (the phone's Wi-Fi
    /// Direct group, see --wifi-addr) or `tcp:HOST:PORT`.
    #[arg(long, default_value = "usb", value_parser = parse_link)]
    link: LinkArg,

    /// Relay address used by `--link wifi`.
    #[arg(long, default_value = DEFAULT_WIFI_ADDR)]
    wifi_addr: String,

    /// `tun`: capture all traffic system-wide (needs administrator rights);
    /// `socks`: only the local SOCKS5 proxy.
    #[arg(long, value_enum, default_value_t = ModeArg::Tun)]
    mode: ModeArg,

    /// Address of the local SOCKS5 proxy (in both modes).
    #[arg(long, default_value = "127.0.0.1:1080")]
    socks_listen: SocketAddr,

    /// Extra USB vendor id (hex, e.g. 2e04) to probe for accessory mode. Repeatable.
    #[arg(long = "usb-vid", value_parser = parse_hex_u16)]
    usb_vids: Vec<u16>,

    /// Answer lookups of OS probe/update/telemetry domains with NXDOMAIN. Optional file
    /// (default: blocklist.txt in the configuration directory, created with the defaults).
    #[arg(long, num_args = 0..=1, default_missing_value = "", value_name = "FILE")]
    blocklist: Option<String>,

    /// No tray icon; log to the console only.
    #[arg(long)]
    headless: bool,

    /// Identity file (default: identity.json in the configuration directory).
    #[arg(long, value_name = "FILE")]
    identity: Option<PathBuf>,

    /// Path to wintun.dll (Windows; default: next to atether.exe).
    #[arg(long, value_name = "FILE")]
    wintun: Option<PathBuf>,

    /// Windows: fail instead of asking for administrator rights.
    #[arg(long)]
    no_elevate: bool,

    /// More logging on the console (-v debug, -vv trace). RUST_LOG overrides.
    #[arg(short, long, action = clap::ArgAction::Count)]
    verbose: u8,
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum LinkArg {
    Usb,
    Wifi,
    Tcp(String),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, ValueEnum)]
enum ModeArg {
    Tun,
    Socks,
}

fn parse_link(s: &str) -> Result<LinkArg, String> {
    match s {
        "usb" => Ok(LinkArg::Usb),
        "wifi" => Ok(LinkArg::Wifi),
        _ => match s.strip_prefix("tcp:") {
            Some(addr)
                if addr
                    .rsplit_once(':')
                    .is_some_and(|(_, p)| p.parse::<u16>().is_ok()) =>
            {
                Ok(LinkArg::Tcp(addr.to_string()))
            }
            _ => Err("expected usb, wifi or tcp:HOST:PORT".to_string()),
        },
    }
}

fn parse_hex_u16(s: &str) -> Result<u16, String> {
    u16::from_str_radix(s.trim_start_matches("0x"), 16).map_err(|e| e.to_string())
}

fn main() -> ExitCode {
    let args = Args::parse();
    init_logging(args.verbose);
    std::panic::set_hook(Box::new(|info| tracing::error!("{info}")));
    tracing::info!(
        "atether {} started: link {:?}, mode {:?}",
        env!("CARGO_PKG_VERSION"),
        args.link,
        args.mode
    );
    match run(args) {
        Ok(code) => code,
        Err(e) => {
            tracing::error!("{e:#}");
            ExitCode::FAILURE
        }
    }
}

/// Logs to the console, and to at most 2 MB of files in `logs` in the configuration directory. The
/// files always get the info level, which holds no destination addresses.
fn init_logging(verbose: u8) {
    use tracing_subscriber::filter::Targets;
    use tracing_subscriber::fmt::{layer, time::ChronoLocal};
    use tracing_subscriber::prelude::*;

    let level = match verbose {
        0 => "info",
        1 => "debug",
        _ => "trace",
    };
    let filter = tracing_subscriber::EnvFilter::try_from_default_env().unwrap_or_else(|_| {
        tracing_subscriber::EnvFilter::new(format!("atether_host={level},atether={level},warn"))
    });
    let ansi = std::io::IsTerminal::is_terminal(&std::io::stdout());
    let console = layer()
        .with_target(false)
        .with_ansi(ansi)
        .with_filter(filter);
    let file = identity::config_dir().ok().map(|dir| {
        let log = LogFile::new(
            &dir.join("logs"),
            "atether",
            logfile::MAX_BYTES,
            logfile::SEGMENT_BYTES,
        );
        layer()
            .with_target(false)
            .with_ansi(false)
            .with_timer(ChronoLocal::new("%Y-%m-%d %H:%M:%S%.3f%z".to_string()))
            .with_writer(Mutex::new(log))
            .with_filter(
                Targets::new()
                    .with_target("atether_host", tracing::Level::INFO)
                    .with_target("atether", tracing::Level::INFO)
                    .with_default(tracing::Level::ERROR),
            )
    });
    tracing_subscriber::registry()
        .with(console)
        .with(file)
        .init();
}

fn run(args: Args) -> anyhow::Result<ExitCode> {
    let mode = match args.mode {
        ModeArg::Tun => Mode::Tun,
        ModeArg::Socks => Mode::Socks,
    };
    #[cfg(windows)]
    if mode == Mode::Tun && !atether_host::elevate::is_elevated() {
        if args.no_elevate {
            anyhow::bail!(
                "TUN mode needs administrator rights: run as administrator, or use --mode socks"
            );
        }
        tracing::info!("TUN mode needs administrator rights; restarting elevated");
        atether_host::elevate::relaunch_elevated()?;
        return Ok(ExitCode::SUCCESS);
    }

    let config_dir = identity::config_dir()?;
    let identity_path = args
        .identity
        .clone()
        .unwrap_or_else(|| config_dir.join("identity.json"));
    let identity = Identity::load_or_create(&identity_path)?;
    tracing::info!("host \"{}\" (id {})", identity.name, identity.short_id());
    let blocklist = match &args.blocklist {
        None => None,
        Some(p) => {
            let path = if p.is_empty() {
                config_dir.join("blocklist.txt")
            } else {
                PathBuf::from(p)
            };
            let list = Blocklist::load_or_create(&path)?;
            tracing::info!("blocklist: {} domains from {}", list.len(), path.display());
            Some(Arc::new(list))
        }
    };
    let link = match args.link {
        LinkArg::Usb => LinkSpec::Usb {
            extra_vids: args.usb_vids.clone(),
        },
        LinkArg::Wifi => LinkSpec::Tcp(args.wifi_addr.clone()),
        LinkArg::Tcp(addr) => LinkSpec::Tcp(addr),
    };
    let cfg = AppConfig {
        link,
        mode,
        socks_listen: args.socks_listen,
        blocklist,
        identity,
        wintun: args.wintun.clone(),
        session: SessionConfig::default(),
    };

    let rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .context("starting the runtime")?;
    let shared = Arc::new(Shared::default());
    let outcome: Arc<Mutex<Option<anyhow::Result<()>>>> = Arc::new(Mutex::new(None));
    {
        let (shared, outcome) = (shared.clone(), outcome.clone());
        rt.spawn(async move {
            let r = app::run(cfg, shared).await;
            *outcome.lock().unwrap_or_else(|e| e.into_inner()) = Some(r);
        });
    }
    rt.spawn(quit_on_signal(shared.clone()));

    let exit_code = move |r: anyhow::Result<()>| match r {
        Ok(()) => 0,
        Err(e) => {
            tracing::error!("{e:#}");
            1
        }
    };

    #[cfg(any(windows, target_os = "macos"))]
    if !args.headless {
        let mut rt = Some(rt);
        atether_host::ui::run(shared, move || {
            let r = outcome.lock().unwrap_or_else(|e| e.into_inner()).take()?;
            // Drop every task (and with them the TUN device) before the process exits.
            if let Some(rt) = rt.take() {
                rt.shutdown_timeout(Duration::from_secs(1));
            }
            Some(exit_code(r))
        });
    }

    let code = rt.block_on(async {
        loop {
            if let Some(r) = outcome.lock().unwrap_or_else(|e| e.into_inner()).take() {
                break exit_code(r);
            }
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
    });
    rt.shutdown_timeout(Duration::from_secs(1));
    Ok(ExitCode::from(code as u8))
}

/// First Ctrl+C (or Ctrl+Break, console close, SIGTERM) quits cleanly; a second Ctrl+C exits at once.
async fn quit_on_signal(shared: Arc<Shared>) {
    #[cfg(windows)]
    {
        let mut close = tokio::signal::windows::ctrl_close().ok();
        let mut brk = tokio::signal::windows::ctrl_break().ok();
        tokio::select! {
            _ = tokio::signal::ctrl_c() => {}
            Some(()) = async { match close.as_mut() { Some(c) => c.recv().await, None => None } } => {}
            Some(()) = async { match brk.as_mut() { Some(b) => b.recv().await, None => None } } => {}
        }
    }
    #[cfg(unix)]
    {
        use tokio::signal::unix::{signal, SignalKind};
        let mut term = signal(SignalKind::terminate()).ok();
        tokio::select! {
            _ = tokio::signal::ctrl_c() => {}
            Some(()) = async { match term.as_mut() { Some(t) => t.recv().await, None => None } } => {}
        }
    }
    tracing::info!("quitting");
    shared.request_quit();
    let _ = tokio::signal::ctrl_c().await;
    std::process::exit(130);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_link_specs() {
        assert_eq!(parse_link("usb"), Ok(LinkArg::Usb));
        assert_eq!(parse_link("wifi"), Ok(LinkArg::Wifi));
        assert_eq!(
            parse_link("tcp:127.0.0.1:28900"),
            Ok(LinkArg::Tcp("127.0.0.1:28900".into()))
        );
        assert!(parse_link("tcp:host").is_err());
        assert!(parse_link("serial").is_err());
        assert_eq!(parse_hex_u16("0x2e04"), Ok(0x2e04));
    }
}

//! An in-process fake relay for tests: speaks ALP on one end of an in-memory pipe and
//! relays streams to local test servers. Test code only.

#![allow(dead_code)]

use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};

use atether_host::link::{Link, LinkKind};
use atether_host::proto::{self, ftype, ClientHello, Decoder, Frame, Host, Open, ServerHello};
use bytes::{Bytes, BytesMut};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream, UdpSocket};
use tokio::sync::{mpsc, Notify};

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Pairing {
    Approve,
    PendingThenApprove,
    PendingThenDeny,
}

pub struct RelayConfig {
    pub pairing: Pairing,
    /// Claim the client is known even if no secret is stored (forces AUTH → 3 → PAIR).
    pub claim_known: bool,
    pub caps: u8,
    pub window: u32,
    /// Domain names the relay "resolves" to local addresses.
    pub hosts: HashMap<String, SocketAddr>,
    /// DNS answer for every query (empty = failure).
    pub dns_answer: Vec<u8>,
}

impl Default for RelayConfig {
    fn default() -> Self {
        RelayConfig {
            pairing: Pairing::Approve,
            claim_known: false,
            caps: proto::caps::IPV4 | proto::caps::UDP | proto::caps::DNS,
            window: proto::DEFAULT_WINDOW,
            hosts: HashMap::new(),
            dns_answer: Vec::new(),
        }
    }
}

/// What the relay observed, for assertions.
#[derive(Default)]
pub struct Observed {
    pub pings: AtomicUsize,
    pub pongs: AtomicUsize,
    pub credit_violations: AtomicUsize,
    pub pairing_code: Mutex<Option<String>>,
    pub resets_from_host: AtomicUsize,
    /// Stop answering anything (simulates a dead phone).
    pub mute: AtomicBool,
}

/// Paired hosts, shared across relay instances like the phone's storage.
pub type SecretStore = Arc<Mutex<HashMap<[u8; 16], [u8; 32]>>>;

pub struct FakeRelay {
    pub observed: Arc<Observed>,
    out: mpsc::UnboundedSender<Frame>,
}

impl FakeRelay {
    /// Start a relay and return the host's end of the link.
    pub fn start(cfg: RelayConfig, store: SecretStore) -> (FakeRelay, Link) {
        let (host_io, relay_io) = tokio::io::duplex(1 << 20);
        let link = Link::from_io(host_io, LinkKind::Tcp, "fake relay");
        let observed = Arc::new(Observed::default());
        let (out_tx, out_rx) = mpsc::unbounded_channel::<Frame>();
        let (rd, wr) = tokio::io::split(relay_io);
        tokio::spawn(writer(wr, out_rx, observed.clone()));
        let state = Arc::new(RelayState {
            cfg,
            store,
            observed: observed.clone(),
            out: out_tx.clone(),
            streams: Mutex::new(HashMap::new()),
        });
        tokio::spawn(reader(rd, state));
        (
            FakeRelay {
                observed,
                out: out_tx,
            },
            link,
        )
    }

    pub fn send(&self, f: Frame) {
        let _ = self.out.send(f);
    }
}

struct RelayState {
    cfg: RelayConfig,
    store: SecretStore,
    observed: Arc<Observed>,
    out: mpsc::UnboundedSender<Frame>,
    streams: Mutex<HashMap<u32, StreamCtl>>,
}

enum StreamCtl {
    Tcp {
        data: mpsc::UnboundedSender<Option<Bytes>>,
        credit: Arc<(Mutex<u64>, Notify)>,
        granted: Arc<Mutex<u64>>,
    },
    Udp {
        sock: Arc<UdpSocket>,
    },
}

async fn writer(
    mut wr: tokio::io::WriteHalf<tokio::io::DuplexStream>,
    mut rx: mpsc::UnboundedReceiver<Frame>,
    obs: Arc<Observed>,
) {
    while let Some(f) = rx.recv().await {
        if obs.mute.load(Ordering::Relaxed) {
            continue;
        }
        let mut buf = BytesMut::new();
        if f.ftype == ftype::SERVER_HELLO {
            buf.extend_from_slice(&proto::SYNC);
        }
        f.encode_into(&mut buf);
        if wr.write_all(&buf).await.is_err() {
            return;
        }
    }
}

async fn reader(mut rd: tokio::io::ReadHalf<tokio::io::DuplexStream>, st: Arc<RelayState>) {
    let mut dec = Decoder::new();
    let mut buf = vec![0u8; 65536];
    let mut hello: Option<([u8; 16], [u8; 32], [u8; 32])> = None; // client id, client nonce, server nonce
    loop {
        let n = match rd.read(&mut buf).await {
            Ok(0) | Err(_) => return,
            Ok(n) => n,
        };
        dec.push(&buf[..n]);
        while let Some(f) = dec.next_frame() {
            if st.observed.mute.load(Ordering::Relaxed) {
                continue;
            }
            match f.ftype {
                ftype::CLIENT_HELLO => {
                    let (_, ch) = ClientHello::parse(&f.payload).unwrap();
                    let server_nonce = [0x5A; 32];
                    let known =
                        st.cfg.claim_known || st.store.lock().unwrap().contains_key(&ch.client_id);
                    hello = Some((ch.client_id, ch.nonce, server_nonce));
                    let sh = ServerHello {
                        version: 1,
                        status: 0,
                        nonce: server_nonce,
                        known,
                        caps: st.cfg.caps,
                        name: "Fake Phone".into(),
                    };
                    st.send(sh.to_frame());
                }
                ftype::AUTH => {
                    let (cid, cn, sn) = hello.unwrap();
                    let ok = st.store.lock().unwrap().get(&cid).is_some_and(|secret| {
                        proto::auth_proof(secret, &cid, &cn, &sn)[..] == f.payload[..]
                    });
                    st.send(Frame::new(
                        ftype::AUTH_RESULT,
                        0,
                        vec![if ok { 0 } else { 3 }],
                    ));
                }
                ftype::PAIR => {
                    let (cid, cn, sn) = hello.unwrap();
                    let secret: [u8; 32] = f.payload[..].try_into().unwrap();
                    *st.observed.pairing_code.lock().unwrap() = Some(proto::format_pairing_code(
                        proto::pairing_code(&secret, &cn, &sn),
                    ));
                    let result = match st.cfg.pairing {
                        Pairing::Approve => 0,
                        Pairing::PendingThenApprove => {
                            st.send(Frame::new(ftype::AUTH_RESULT, 0, vec![1]));
                            0
                        }
                        Pairing::PendingThenDeny => {
                            st.send(Frame::new(ftype::AUTH_RESULT, 0, vec![1]));
                            2
                        }
                    };
                    if result == 0 {
                        st.store.lock().unwrap().insert(cid, secret);
                    }
                    st.send(Frame::new(ftype::AUTH_RESULT, 0, vec![result]));
                }
                ftype::OPEN => st.clone().open(f.id, Open::parse(&f.payload).unwrap()),
                ftype::DATA => st.data(f.id, f.payload),
                ftype::WINDOW => {
                    if let Some(StreamCtl::Tcp { credit, .. }) =
                        st.streams.lock().unwrap().get(&f.id)
                    {
                        *credit.0.lock().unwrap() +=
                            proto::parse_u32(&f.payload, "WINDOW").unwrap() as u64;
                        credit.1.notify_one();
                    }
                }
                ftype::FIN => {
                    if let Some(StreamCtl::Tcp { data, .. }) = st.streams.lock().unwrap().get(&f.id)
                    {
                        let _ = data.send(None);
                    }
                }
                ftype::RESET => {
                    st.observed.resets_from_host.fetch_add(1, Ordering::Relaxed);
                    st.streams.lock().unwrap().remove(&f.id);
                }
                ftype::DNS_QUERY => st.send(Frame::new(
                    ftype::DNS_RESPONSE,
                    f.id,
                    st.cfg.dns_answer.clone(),
                )),
                ftype::PING => {
                    st.observed.pings.fetch_add(1, Ordering::Relaxed);
                    st.send(Frame::new(ftype::PONG, 0, f.payload));
                }
                ftype::PONG => {
                    st.observed.pongs.fetch_add(1, Ordering::Relaxed);
                }
                _ => {}
            }
        }
    }
}

impl RelayState {
    fn send(&self, f: Frame) {
        let _ = self.out.send(f);
    }

    fn resolve(&self, open: &Open) -> Option<SocketAddr> {
        match &open.target.host {
            Host::Ip(ip) => Some(SocketAddr::new(*ip, open.target.port)),
            Host::Domain(d) => self.cfg.hosts.get(d).copied(),
        }
    }

    fn open(self: Arc<Self>, id: u32, open: Open) {
        tokio::spawn(async move {
            if open.target.host == Host::Domain("reset.test".into()) {
                self.send(proto::open_result_frame(id, 0, self.cfg.window));
                self.send(proto::reset_frame(id, proto::reset_reason::ERROR));
                return;
            }
            let Some(addr) = self.resolve(&open) else {
                self.send(proto::open_result_frame(id, 6, 0));
                return;
            };
            if open.proto == proto::PROTO_UDP {
                let sock = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
                sock.connect(addr).await.unwrap();
                self.streams
                    .lock()
                    .unwrap()
                    .insert(id, StreamCtl::Udp { sock: sock.clone() });
                self.send(proto::open_result_frame(id, 0, 0));
                let mut buf = vec![0u8; 65535];
                while let Ok(n) = sock.recv(&mut buf).await {
                    if !self.streams.lock().unwrap().contains_key(&id) {
                        return;
                    }
                    self.send(Frame::new(ftype::DATA, id, buf[..n].to_vec()));
                }
                return;
            }
            let tcp = match TcpStream::connect(addr).await {
                Ok(s) => s,
                Err(_) => {
                    self.send(proto::open_result_frame(id, 4, 0));
                    return;
                }
            };
            let (mut up_rd, mut up_wr) = tcp.into_split();
            let (data_tx, mut data_rx) = mpsc::unbounded_channel::<Option<Bytes>>();
            let credit = Arc::new((Mutex::new(open.window as u64), Notify::new()));
            let granted = Arc::new(Mutex::new(self.cfg.window as u64));
            self.streams.lock().unwrap().insert(
                id,
                StreamCtl::Tcp {
                    data: data_tx,
                    credit: credit.clone(),
                    granted: granted.clone(),
                },
            );
            self.send(proto::open_result_frame(id, 0, self.cfg.window));
            // Host → upstream, crediting the host as bytes are written.
            let me = self.clone();
            tokio::spawn(async move {
                while let Some(item) = data_rx.recv().await {
                    match item {
                        Some(b) => {
                            if up_wr.write_all(&b).await.is_err() {
                                return;
                            }
                            *granted.lock().unwrap() += b.len() as u64;
                            me.send(proto::window_frame(id, b.len() as u32));
                        }
                        None => {
                            let _ = up_wr.shutdown().await;
                            return;
                        }
                    }
                }
            });
            // Upstream → host, within the host's credit.
            let mut buf = vec![0u8; proto::MAX_DATA];
            loop {
                let allowed = loop {
                    let c = *credit.0.lock().unwrap();
                    if c > 0 {
                        break c as usize;
                    }
                    credit.1.notified().await;
                };
                let n = match up_rd.read(&mut buf[..allowed.min(proto::MAX_DATA)]).await {
                    Ok(0) | Err(_) => {
                        self.send(Frame::empty(ftype::FIN, id));
                        return;
                    }
                    Ok(n) => n,
                };
                *credit.0.lock().unwrap() -= n as u64;
                self.send(Frame::new(ftype::DATA, id, buf[..n].to_vec()));
            }
        });
    }

    fn data(&self, id: u32, payload: Bytes) {
        match self.streams.lock().unwrap().get(&id) {
            Some(StreamCtl::Tcp { data, granted, .. }) => {
                let mut g = granted.lock().unwrap();
                if payload.len() as u64 > *g {
                    self.observed
                        .credit_violations
                        .fetch_add(1, Ordering::Relaxed);
                }
                *g = g.saturating_sub(payload.len() as u64);
                let _ = data.send(Some(payload));
            }
            Some(StreamCtl::Udp { sock }) => {
                let sock = sock.clone();
                tokio::spawn(async move {
                    let _ = sock.send(&payload).await;
                });
            }
            None => {}
        }
    }
}

/// A TCP echo server.
pub async fn echo_server() -> SocketAddr {
    let l = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = l.local_addr().unwrap();
    tokio::spawn(async move {
        while let Ok((mut s, _)) = l.accept().await {
            tokio::spawn(async move {
                let (mut r, mut w) = s.split();
                let _ = tokio::io::copy(&mut r, &mut w).await;
            });
        }
    });
    addr
}

/// Reads until EOF, then answers with the byte count and closes.
pub async fn count_server() -> SocketAddr {
    let l = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = l.local_addr().unwrap();
    tokio::spawn(async move {
        while let Ok((mut s, _)) = l.accept().await {
            tokio::spawn(async move {
                let mut all = Vec::new();
                let _ = s.read_to_end(&mut all).await;
                let _ = s.write_all(format!("got {}", all.len()).as_bytes()).await;
            });
        }
    });
    addr
}

pub async fn udp_echo_server() -> SocketAddr {
    let s = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let addr = s.local_addr().unwrap();
    tokio::spawn(async move {
        let mut buf = vec![0u8; 65535];
        while let Ok((n, peer)) = s.recv_from(&mut buf).await {
            let _ = s.send_to(&buf[..n], peer).await;
        }
    });
    addr
}

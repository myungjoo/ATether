//! ALP client session: handshake, stream multiplexing with credit-based flow control,
//! UDP datagram streams, DNS queries and keepalive. See docs/protocol.md.

use std::collections::{BTreeMap, HashMap, VecDeque};
use std::io;
use std::pin::Pin;
use std::sync::atomic::{AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::task::{Context, Poll, Waker};
use std::time::{Duration, Instant};

use bytes::{Buf, Bytes, BytesMut};
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio::sync::{mpsc, oneshot, watch, Notify};

use crate::identity::Identity;
use crate::link::{Link, LinkKind};
use crate::proto::{self, ftype, Decoder, Frame, FramingError, Open, ServerHello, Target};

/// Most bytes the writer puts into one link write.
const MAX_BATCH: usize = 65536;
/// UDP datagrams are dropped while more than this is queued for the link.
const MAX_QUEUED_UDP_BYTES: usize = 4 << 20;
/// Received datagrams kept per UDP stream before dropping.
const MAX_INBOUND_DATAGRAMS: usize = 512;

#[derive(Debug, Clone)]
pub struct SessionConfig {
    pub ping_interval: Duration,
    pub silence_timeout: Duration,
    pub open_timeout: Duration,
    pub dns_timeout: Duration,
    /// How long to wait for the user to approve pairing on the phone.
    pub approval_timeout: Duration,
    /// Initial receive window granted for each TCP stream.
    pub window: u32,
}

impl Default for SessionConfig {
    fn default() -> Self {
        SessionConfig {
            ping_interval: Duration::from_secs(5),
            silence_timeout: Duration::from_secs(20),
            open_timeout: Duration::from_secs(20),
            dns_timeout: Duration::from_secs(10),
            approval_timeout: Duration::from_secs(130),
            window: proto::DEFAULT_WINDOW,
        }
    }
}

/// Byte counters (payload bytes, host view: up = to the phone).
#[derive(Debug, Default)]
pub struct Stats {
    pub up: AtomicU64,
    pub down: AtomicU64,
    pub tcp_streams: AtomicUsize,
    pub udp_streams: AtomicUsize,
    /// Flows opened and flows that failed to open, since the last [`Stats::take_flows`].
    opened: AtomicU64,
    failed: Mutex<BTreeMap<String, u64>>,
}

impl Stats {
    fn count_failure(&self, reason: String) {
        *lock(&self.failed).entry(reason).or_default() += 1;
    }

    /// Flows since the last call, for the log: for example "40 new flows, failed: 2 connection refused".
    pub fn take_flows(&self) -> String {
        let mut text = format!("{} new flows", self.opened.swap(0, Ordering::Relaxed));
        for (i, (reason, n)) in std::mem::take(&mut *lock(&self.failed)).iter().enumerate() {
            text += if i == 0 { ", failed: " } else { ", " };
            text += &format!("{n} {reason}");
        }
        text
    }

    pub fn reset(&self) {
        self.up.store(0, Ordering::Relaxed);
        self.down.store(0, Ordering::Relaxed);
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum HandshakeEvent {
    /// A PAIR request was sent; the phone shows the same code.
    PairingCode(String),
    /// The phone is waiting for the user to approve this host.
    WaitingForApproval(String),
}

#[derive(Debug, thiserror::Error)]
pub enum HandshakeError {
    #[error("link closed during handshake")]
    LinkClosed,
    #[error("no answer from the phone")]
    Silence,
    #[error("the phone does not support protocol version {}", proto::VERSION)]
    UnsupportedVersion,
    #[error("pairing was denied on the phone")]
    Denied,
    #[error("pairing was not approved in time")]
    ApprovalTimedOut,
    #[error("the phone rejected this host")]
    Rejected,
    #[error(transparent)]
    Framing(#[from] FramingError),
}

#[derive(Debug, thiserror::Error, Clone, PartialEq, Eq)]
pub enum OpenError {
    #[error("session closed")]
    SessionClosed,
    #[error("phone did not answer in time")]
    Timeout,
    #[error("phone could not connect: {}", proto::open_status_text(*.0))]
    Status(u8),
}

/// What the relay told us about itself.
#[derive(Debug, Clone)]
pub struct PeerInfo {
    pub name: String,
    pub caps: u8,
}

/// A NOTICE frame from the relay.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Notice {
    pub code: u8,
    pub message: String,
}

/// An established ALP session. Cheap to clone.
#[derive(Clone)]
pub struct Session {
    inner: Arc<Inner>,
}

struct Inner {
    cfg: SessionConfig,
    peer: PeerInfo,
    stats: Arc<Stats>,
    out: Mutex<OutQueue>,
    out_notify: Notify,
    streams: Mutex<HashMap<u32, Arc<StreamShared>>>,
    pending_opens: Mutex<HashMap<u32, oneshot::Sender<u8>>>,
    pending_dns: Mutex<HashMap<u32, oneshot::Sender<Bytes>>>,
    next_stream: AtomicU32,
    next_dns: AtomicU32,
    closed: watch::Sender<bool>,
    close_reason: Mutex<Option<String>>,
    notices: watch::Sender<Option<Notice>>,
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

#[derive(Default)]
struct OutQueue {
    control: VecDeque<Frame>,
    data: HashMap<u32, VecDeque<Frame>>,
    ring: VecDeque<u32>,
    queued_bytes: usize,
}

impl OutQueue {
    fn push_control(&mut self, f: Frame) {
        self.queued_bytes += f.encoded_len();
        self.control.push_back(f);
    }

    fn push_data(&mut self, id: u32, f: Frame) {
        self.queued_bytes += f.encoded_len();
        let q = self.data.entry(id).or_default();
        if q.is_empty() {
            self.ring.push_back(id);
        }
        q.push_back(f);
    }

    /// Control frames first, then one data frame per stream in turn.
    fn pop(&mut self) -> Option<Frame> {
        let f = match self.control.pop_front() {
            Some(f) => f,
            None => {
                let id = self.ring.pop_front()?;
                let q = self.data.get_mut(&id).expect("ring entries have queues");
                let f = q.pop_front().expect("ring entries are non-empty");
                if q.is_empty() {
                    self.data.remove(&id);
                } else {
                    self.ring.push_back(id);
                }
                f
            }
        };
        self.queued_bytes -= f.encoded_len();
        Some(f)
    }

    fn peek_len(&self) -> Option<usize> {
        if let Some(f) = self.control.front() {
            return Some(f.encoded_len());
        }
        let id = self.ring.front()?;
        self.data[id].front().map(Frame::encoded_len)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum StreamKind {
    Tcp,
    Udp,
}

struct StreamShared {
    id: u32,
    kind: StreamKind,
    state: Mutex<StreamState>,
}

#[derive(Default)]
struct StreamState {
    inbound: VecDeque<Bytes>,
    fin_received: bool,
    fin_sent: bool,
    /// Set when the stream was reset by the relay or the session ended.
    reset: bool,
    read_waker: Option<Waker>,
    write_waker: Option<Waker>,
    /// Bytes the relay may still send us.
    recv_credit: u64,
    /// Bytes we may still send to the relay.
    send_credit: u64,
}

impl StreamState {
    fn wake_all(&mut self) {
        if let Some(w) = self.read_waker.take() {
            w.wake();
        }
        if let Some(w) = self.write_waker.take() {
            w.wake();
        }
    }
}

impl Session {
    /// Run the handshake on `link` and start the session tasks.
    pub async fn establish(
        mut link: Link,
        identity: &Identity,
        cfg: SessionConfig,
        stats: Arc<Stats>,
        mut on_event: impl FnMut(HandshakeEvent),
    ) -> Result<Session, HandshakeError> {
        let mut hs = Handshake {
            link: &mut link,
            dec: Decoder::new(),
            last_rx: Instant::now(),
            cfg: &cfg,
        };
        let mut client_nonce = [0u8; 32];
        getrandom::fill(&mut client_nonce).expect("OS random source");
        let hello = proto::ClientHello {
            client_id: identity.client_id,
            nonce: client_nonce,
            name: identity.name.clone(),
        };
        let mut first = BytesMut::from(&proto::SYNC[..]);
        hello.to_frame().encode_into(&mut first);
        hs.send(first).await?;

        let server = loop {
            let f = hs.next_frame(cfg.silence_timeout).await?;
            if f.ftype == ftype::SERVER_HELLO {
                break ServerHello::parse(&f.payload)?;
            }
        };
        if server.status != 0 || server.version != proto::VERSION {
            return Err(HandshakeError::UnsupportedVersion);
        }
        let code = proto::format_pairing_code(proto::pairing_code(
            &identity.secret,
            &client_nonce,
            &server.nonce,
        ));
        let mut paired = !server.known;
        if server.known {
            let proof = proto::auth_proof(
                &identity.secret,
                &identity.client_id,
                &client_nonce,
                &server.nonce,
            );
            hs.send_frame(Frame::new(ftype::AUTH, 0, proof.to_vec()))
                .await?;
        } else {
            hs.send_frame(Frame::new(ftype::PAIR, 0, identity.secret.to_vec()))
                .await?;
            on_event(HandshakeEvent::PairingCode(code.clone()));
        }
        loop {
            let wait = if paired {
                cfg.approval_timeout
            } else {
                cfg.silence_timeout
            };
            let f = hs.next_frame(wait).await?;
            if f.ftype != ftype::AUTH_RESULT {
                continue;
            }
            match proto::parse_u8(&f.payload, "AUTH_RESULT")? {
                proto::auth_status::ACCEPTED => break,
                proto::auth_status::PENDING => {
                    on_event(HandshakeEvent::WaitingForApproval(code.clone()))
                }
                proto::auth_status::DENIED => return Err(HandshakeError::Denied),
                proto::auth_status::TIMED_OUT => return Err(HandshakeError::ApprovalTimedOut),
                proto::auth_status::UNKNOWN_CLIENT if !paired => {
                    paired = true;
                    hs.send_frame(Frame::new(ftype::PAIR, 0, identity.secret.to_vec()))
                        .await?;
                    on_event(HandshakeEvent::PairingCode(code.clone()));
                }
                proto::auth_status::UNKNOWN_CLIENT => return Err(HandshakeError::Rejected),
                _ => {
                    return Err(FramingError {
                        what: "AUTH_RESULT",
                    }
                    .into())
                }
            }
        }
        let dec = hs.dec;

        let (closed, _) = watch::channel(false);
        let (notices, _) = watch::channel(None);
        let inner = Arc::new(Inner {
            cfg,
            peer: PeerInfo {
                name: server.name,
                caps: server.caps,
            },
            stats,
            out: Mutex::new(OutQueue::default()),
            out_notify: Notify::new(),
            streams: Mutex::new(HashMap::new()),
            pending_opens: Mutex::new(HashMap::new()),
            pending_dns: Mutex::new(HashMap::new()),
            next_stream: AtomicU32::new(1),
            next_dns: AtomicU32::new(1),
            closed,
            close_reason: Mutex::new(None),
            notices,
        });
        let last_rx = Arc::new(Mutex::new(Instant::now()));
        tokio::spawn(reader_task(inner.clone(), link.rx, dec, last_rx.clone()));
        tokio::spawn(writer_task(inner.clone(), link.tx, link.kind));
        tokio::spawn(keepalive_task(inner.clone(), last_rx));
        Ok(Session { inner })
    }

    pub fn peer(&self) -> &PeerInfo {
        &self.inner.peer
    }

    pub fn stats(&self) -> &Arc<Stats> {
        &self.inner.stats
    }

    pub fn is_closed(&self) -> bool {
        *self.inner.closed.borrow()
    }

    /// Resolves when the session has ended; returns the reason.
    pub async fn closed(&self) -> String {
        let mut rx = self.inner.closed.subscribe();
        let _ = rx.wait_for(|c| *c).await;
        lock(&self.inner.close_reason).clone().unwrap_or_default()
    }

    /// Latest NOTICE from the relay.
    pub fn notices(&self) -> watch::Receiver<Option<Notice>> {
        self.inner.notices.subscribe()
    }

    /// Send GOAWAY, give the writer a moment to flush it, and end the session.
    pub async fn shutdown(&self) {
        if self.is_closed() {
            return;
        }
        self.inner
            .push_control(Frame::new(ftype::GOAWAY, 0, vec![0]));
        let deadline = Instant::now() + Duration::from_millis(500);
        while lock(&self.inner.out).peek_len().is_some() && Instant::now() < deadline {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        self.inner.close("closed by host");
    }

    pub async fn open_tcp(&self, target: Target) -> Result<MuxTcpStream, OpenError> {
        let window = self.inner.cfg.window;
        let shared = self.inner.open(proto::PROTO_TCP, target, window).await?;
        self.inner.stats.tcp_streams.fetch_add(1, Ordering::Relaxed);
        let threshold = (window / 4).max(16384).min(window.max(1));
        Ok(MuxTcpStream {
            shared,
            inner: self.inner.clone(),
            cur: Bytes::new(),
            unacked: 0,
            threshold,
        })
    }

    pub async fn open_udp(&self, target: Target) -> Result<MuxUdpStream, OpenError> {
        let shared = self.inner.open(proto::PROTO_UDP, target, 0).await?;
        self.inner.stats.udp_streams.fetch_add(1, Ordering::Relaxed);
        Ok(MuxUdpStream {
            shared,
            inner: self.inner.clone(),
        })
    }

    /// Resolve a raw DNS query on the phone. `None` means the query failed.
    pub async fn dns_query(&self, query: Bytes) -> Option<Bytes> {
        if self.is_closed() || query.len() > u16::MAX as usize {
            return None;
        }
        let tag = self.inner.next_dns.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = oneshot::channel();
        lock(&self.inner.pending_dns).insert(tag, tx);
        self.inner
            .push_control(Frame::new(ftype::DNS_QUERY, tag, query));
        match tokio::time::timeout(self.inner.cfg.dns_timeout, rx).await {
            Ok(Ok(resp)) if !resp.is_empty() => Some(resp),
            Ok(_) => {
                self.inner.stats.count_failure("DNS lookup".to_string());
                None
            }
            Err(_) => {
                lock(&self.inner.pending_dns).remove(&tag);
                self.inner.stats.count_failure("DNS timeout".to_string());
                None
            }
        }
    }
}

impl Inner {
    fn is_closed(&self) -> bool {
        *self.closed.borrow()
    }

    fn push_control(&self, f: Frame) {
        if self.is_closed() {
            return;
        }
        lock(&self.out).push_control(f);
        self.out_notify.notify_one();
    }

    fn push_data(&self, id: u32, f: Frame) {
        if self.is_closed() {
            return;
        }
        lock(&self.out).push_data(id, f);
        self.out_notify.notify_one();
    }

    /// Queue a UDP datagram unless too much is already queued.
    fn push_datagram(&self, id: u32, f: Frame) -> bool {
        if self.is_closed() {
            return false;
        }
        {
            let mut q = lock(&self.out);
            if q.queued_bytes > MAX_QUEUED_UDP_BYTES {
                return false;
            }
            q.push_data(id, f);
        }
        self.out_notify.notify_one();
        true
    }

    async fn open(
        self: &Arc<Self>,
        proto_num: u8,
        target: Target,
        window: u32,
    ) -> Result<Arc<StreamShared>, OpenError> {
        if self.is_closed() {
            return Err(OpenError::SessionClosed);
        }
        self.stats.opened.fetch_add(1, Ordering::Relaxed);
        let id = self.next_stream.fetch_add(1, Ordering::Relaxed);
        let kind = if proto_num == proto::PROTO_TCP {
            StreamKind::Tcp
        } else {
            StreamKind::Udp
        };
        let shared = Arc::new(StreamShared {
            id,
            kind,
            state: Mutex::new(StreamState {
                recv_credit: window as u64,
                ..Default::default()
            }),
        });
        let (tx, rx) = oneshot::channel();
        lock(&self.streams).insert(id, shared.clone());
        lock(&self.pending_opens).insert(id, tx);
        self.push_control(
            Open {
                proto: proto_num,
                target,
                window,
            }
            .to_frame(id),
        );
        match tokio::time::timeout(self.cfg.open_timeout, rx).await {
            Ok(Ok(0)) => Ok(shared),
            Ok(Ok(status)) => {
                self.remove_stream(id);
                let e = OpenError::Status(status);
                self.stats.count_failure(e.to_string());
                Err(e)
            }
            Ok(Err(_)) => Err(OpenError::SessionClosed),
            Err(_) => {
                lock(&self.pending_opens).remove(&id);
                self.remove_stream(id);
                self.push_control(proto::reset_frame(id, proto::reset_reason::NORMAL));
                self.stats.count_failure(OpenError::Timeout.to_string());
                Err(OpenError::Timeout)
            }
        }
    }

    fn remove_stream(&self, id: u32) -> Option<Arc<StreamShared>> {
        lock(&self.streams).remove(&id)
    }

    fn stream(&self, id: u32) -> Option<Arc<StreamShared>> {
        lock(&self.streams).get(&id).cloned()
    }

    fn close(&self, reason: &str) {
        // Store the reason before waking `closed()` waiters, under the same lock they read it
        // with, so they never see the flag without the reason.
        let first = {
            let mut stored = lock(&self.close_reason);
            let first = self
                .closed
                .send_if_modified(|c| !std::mem::replace(c, true));
            if first {
                *stored = Some(reason.to_string());
            }
            first
        };
        if !first {
            return;
        }
        tracing::debug!("session closed: {reason}");
        lock(&self.pending_opens).clear();
        lock(&self.pending_dns).clear();
        let streams: Vec<_> = lock(&self.streams).drain().map(|(_, s)| s).collect();
        for s in streams {
            let mut st = lock(&s.state);
            st.reset = true;
            st.wake_all();
        }
        *lock(&self.out) = OutQueue::default();
        self.out_notify.notify_one();
    }

    fn dispatch(&self, f: Frame) -> Result<(), FramingError> {
        match f.ftype {
            ftype::OPEN_RESULT => {
                let (status, window) = proto::parse_open_result(&f.payload)?;
                let pending = lock(&self.pending_opens).remove(&f.id);
                if status == 0 {
                    match (&pending, self.stream(f.id)) {
                        (Some(_), Some(s)) => lock(&s.state).send_credit = window as u64,
                        // We gave up on this stream; tell the relay to drop it.
                        _ => {
                            self.push_control(proto::reset_frame(f.id, proto::reset_reason::NORMAL))
                        }
                    }
                }
                if let Some(tx) = pending {
                    let _ = tx.send(status);
                }
            }
            ftype::DATA => self.on_data(f),
            ftype::WINDOW => {
                let inc = proto::parse_u32(&f.payload, "WINDOW")?;
                match self.stream(f.id) {
                    Some(s) => {
                        let mut st = lock(&s.state);
                        st.send_credit += inc as u64;
                        if let Some(w) = st.write_waker.take() {
                            w.wake();
                        }
                    }
                    None => {
                        self.push_control(proto::reset_frame(f.id, proto::reset_reason::PROTOCOL))
                    }
                }
            }
            ftype::FIN => match self.stream(f.id) {
                Some(s) => {
                    let mut st = lock(&s.state);
                    st.fin_received = true;
                    if let Some(w) = st.read_waker.take() {
                        w.wake();
                    }
                }
                None => self.push_control(proto::reset_frame(f.id, proto::reset_reason::PROTOCOL)),
            },
            ftype::RESET => {
                if let Some(s) = self.remove_stream(f.id) {
                    let mut st = lock(&s.state);
                    st.reset = true;
                    st.wake_all();
                }
            }
            ftype::DNS_RESPONSE => {
                if let Some(tx) = lock(&self.pending_dns).remove(&f.id) {
                    let _ = tx.send(f.payload);
                }
            }
            ftype::PING => self.push_control(Frame::new(ftype::PONG, 0, f.payload)),
            ftype::NOTICE => {
                let (code, message) = proto::parse_notice(&f.payload)?;
                tracing::info!("phone notice {code}: {message}");
                self.notices.send_replace(Some(Notice { code, message }));
            }
            ftype::GOAWAY => self.close("phone ended the session"),
            _ => {}
        }
        Ok(())
    }

    fn on_data(&self, f: Frame) {
        let Some(s) = self.stream(f.id) else {
            self.push_control(proto::reset_frame(f.id, proto::reset_reason::PROTOCOL));
            return;
        };
        let len = f.payload.len();
        let mut st = lock(&s.state);
        match s.kind {
            StreamKind::Tcp => {
                if len as u64 > st.recv_credit || st.fin_received {
                    st.reset = true;
                    st.wake_all();
                    drop(st);
                    self.remove_stream(f.id);
                    self.push_control(proto::reset_frame(f.id, proto::reset_reason::PROTOCOL));
                    return;
                }
                st.recv_credit -= len as u64;
                if len > 0 {
                    st.inbound.push_back(f.payload);
                }
            }
            StreamKind::Udp => {
                if st.inbound.len() >= MAX_INBOUND_DATAGRAMS {
                    return;
                }
                st.inbound.push_back(f.payload);
            }
        }
        self.stats.down.fetch_add(len as u64, Ordering::Relaxed);
        if let Some(w) = st.read_waker.take() {
            w.wake();
        }
    }
}

struct Handshake<'a> {
    link: &'a mut Link,
    dec: Decoder,
    last_rx: Instant,
    cfg: &'a SessionConfig,
}

impl Handshake<'_> {
    async fn send(&mut self, mut buf: BytesMut) -> Result<(), HandshakeError> {
        if self.link.kind == LinkKind::Usb {
            proto::apply_usb_pad_rule(&mut buf);
        }
        self.link
            .tx
            .send(buf.freeze())
            .await
            .map_err(|_| HandshakeError::LinkClosed)
    }

    async fn send_frame(&mut self, f: Frame) -> Result<(), HandshakeError> {
        let mut buf = BytesMut::new();
        f.encode_into(&mut buf);
        self.send(buf).await
    }

    /// Next frame, answering PINGs and pinging the relay meanwhile. Fails after `wait`
    /// without the expected progress, or after the silence timeout without any bytes.
    async fn next_frame(&mut self, wait: Duration) -> Result<Frame, HandshakeError> {
        let deadline = tokio::time::Instant::now() + wait;
        let mut ping = tokio::time::interval(self.cfg.ping_interval);
        ping.tick().await;
        loop {
            if let Some(f) = self.dec.next_frame() {
                match f.ftype {
                    ftype::PING => {
                        self.send_frame(Frame::new(ftype::PONG, 0, f.payload))
                            .await?
                    }
                    ftype::PONG | ftype::PAD => {}
                    _ => return Ok(f),
                }
                continue;
            }
            tokio::select! {
                chunk = self.link.rx.recv() => match chunk {
                    Some(c) => {
                        self.last_rx = Instant::now();
                        self.dec.push(&c);
                    }
                    None => return Err(HandshakeError::LinkClosed),
                },
                _ = ping.tick() => {
                    if self.last_rx.elapsed() > self.cfg.silence_timeout {
                        return Err(HandshakeError::Silence);
                    }
                    if self.dec.is_synced() {
                        self.send_frame(Frame::empty(ftype::PING, 0)).await?;
                    }
                }
                _ = tokio::time::sleep_until(deadline) => {
                    return Err(if wait >= self.cfg.approval_timeout {
                        HandshakeError::ApprovalTimedOut
                    } else {
                        HandshakeError::Silence
                    });
                }
            }
        }
    }
}

async fn reader_task(
    inner: Arc<Inner>,
    mut rx: mpsc::Receiver<Bytes>,
    mut dec: Decoder,
    last_rx: Arc<Mutex<Instant>>,
) {
    let mut closed = inner.closed.subscribe();
    loop {
        while let Some(f) = dec.next_frame() {
            if let Err(e) = inner.dispatch(f) {
                inner.close(&format!("protocol error: {e}"));
                return;
            }
        }
        tokio::select! {
            chunk = rx.recv() => match chunk {
                Some(c) => {
                    *lock(&last_rx) = Instant::now();
                    dec.push(&c);
                }
                None => {
                    inner.close("link closed");
                    return;
                }
            },
            _ = closed.wait_for(|c| *c) => return,
        }
    }
}

async fn writer_task(inner: Arc<Inner>, tx: mpsc::Sender<Bytes>, kind: LinkKind) {
    loop {
        if inner.is_closed() {
            return;
        }
        let batch = {
            let mut q = lock(&inner.out);
            let mut buf = BytesMut::new();
            while let Some(len) = q.peek_len() {
                if !buf.is_empty() && buf.len() + len > MAX_BATCH {
                    break;
                }
                q.pop().expect("peeked").encode_into(&mut buf);
            }
            buf
        };
        if batch.is_empty() {
            inner.out_notify.notified().await;
            continue;
        }
        let mut batch = batch;
        if kind == LinkKind::Usb {
            proto::apply_usb_pad_rule(&mut batch);
        }
        if tx.send(batch.freeze()).await.is_err() {
            inner.close("link closed");
            return;
        }
    }
}

async fn keepalive_task(inner: Arc<Inner>, last_rx: Arc<Mutex<Instant>>) {
    let mut closed = inner.closed.subscribe();
    let mut tick = tokio::time::interval(inner.cfg.ping_interval);
    tick.tick().await;
    loop {
        tokio::select! {
            _ = tick.tick() => {
                if lock(&last_rx).elapsed() > inner.cfg.silence_timeout {
                    inner.close("no answer from the phone");
                    return;
                }
                inner.push_control(Frame::empty(ftype::PING, 0));
            }
            _ = closed.wait_for(|c| *c) => return,
        }
    }
}

/// A TCP stream relayed by the phone.
pub struct MuxTcpStream {
    shared: Arc<StreamShared>,
    inner: Arc<Inner>,
    cur: Bytes,
    unacked: u32,
    threshold: u32,
}

impl MuxTcpStream {
    fn consumed(&mut self, n: usize) {
        self.unacked += n as u32;
        if self.unacked >= self.threshold {
            let inc = std::mem::take(&mut self.unacked);
            lock(&self.shared.state).recv_credit += inc as u64;
            self.inner
                .push_control(proto::window_frame(self.shared.id, inc));
        }
    }
}

impl AsyncRead for MuxTcpStream {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        loop {
            if !self.cur.is_empty() {
                let n = self.cur.len().min(buf.remaining());
                buf.put_slice(&self.cur[..n]);
                self.cur.advance(n);
                self.consumed(n);
                return Poll::Ready(Ok(()));
            }
            let mut st = lock(&self.shared.state);
            if let Some(b) = st.inbound.pop_front() {
                drop(st);
                self.cur = b;
                continue;
            }
            if st.reset {
                return Poll::Ready(Err(io::ErrorKind::ConnectionReset.into()));
            }
            if st.fin_received {
                return Poll::Ready(Ok(()));
            }
            st.read_waker = Some(cx.waker().clone());
            return Poll::Pending;
        }
    }
}

impl AsyncWrite for MuxTcpStream {
    fn poll_write(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        if buf.is_empty() {
            return Poll::Ready(Ok(0));
        }
        let mut st = lock(&self.shared.state);
        if st.reset || st.fin_sent {
            return Poll::Ready(Err(io::ErrorKind::BrokenPipe.into()));
        }
        if st.send_credit == 0 {
            st.write_waker = Some(cx.waker().clone());
            return Poll::Pending;
        }
        let n = buf.len().min(st.send_credit as usize).min(proto::MAX_DATA);
        st.send_credit -= n as u64;
        drop(st);
        self.inner.push_data(
            self.shared.id,
            Frame::new(
                ftype::DATA,
                self.shared.id,
                Bytes::copy_from_slice(&buf[..n]),
            ),
        );
        self.inner.stats.up.fetch_add(n as u64, Ordering::Relaxed);
        Poll::Ready(Ok(n))
    }

    fn poll_flush(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }

    fn poll_shutdown(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        let mut st = lock(&self.shared.state);
        if !st.fin_sent && !st.reset {
            st.fin_sent = true;
            drop(st);
            self.inner
                .push_data(self.shared.id, Frame::empty(ftype::FIN, self.shared.id));
        }
        Poll::Ready(Ok(()))
    }
}

impl Drop for MuxTcpStream {
    fn drop(&mut self) {
        self.inner.stats.tcp_streams.fetch_sub(1, Ordering::Relaxed);
        let st = lock(&self.shared.state);
        let clean = st.fin_sent && st.fin_received;
        let reset = st.reset;
        drop(st);
        self.inner.remove_stream(self.shared.id);
        if !clean && !reset {
            // Ordered after any data still queued for this stream.
            self.inner.push_data(
                self.shared.id,
                proto::reset_frame(self.shared.id, proto::reset_reason::NORMAL),
            );
        }
    }
}

/// A UDP flow relayed by the phone: one datagram per DATA frame.
pub struct MuxUdpStream {
    shared: Arc<StreamShared>,
    inner: Arc<Inner>,
}

impl MuxUdpStream {
    /// Queue a datagram; returns false if it was dropped.
    pub fn send(&self, datagram: Bytes) -> bool {
        if datagram.len() > u16::MAX as usize || lock(&self.shared.state).reset {
            return false;
        }
        let len = datagram.len() as u64;
        let queued = self.inner.push_datagram(
            self.shared.id,
            Frame::new(ftype::DATA, self.shared.id, datagram),
        );
        if queued {
            self.inner.stats.up.fetch_add(len, Ordering::Relaxed);
        }
        queued
    }

    /// Next datagram from the relay; `None` once the stream is closed.
    pub async fn recv(&self) -> Option<Bytes> {
        std::future::poll_fn(|cx| {
            let mut st = lock(&self.shared.state);
            if let Some(b) = st.inbound.pop_front() {
                return Poll::Ready(Some(b));
            }
            if st.reset {
                return Poll::Ready(None);
            }
            st.read_waker = Some(cx.waker().clone());
            Poll::Pending
        })
        .await
    }
}

impl Drop for MuxUdpStream {
    fn drop(&mut self) {
        self.inner.stats.udp_streams.fetch_sub(1, Ordering::Relaxed);
        let reset = lock(&self.shared.state).reset;
        self.inner.remove_stream(self.shared.id);
        if !reset {
            self.inner.push_data(
                self.shared.id,
                proto::reset_frame(self.shared.id, proto::reset_reason::NORMAL),
            );
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn out_queue_prioritises_control_and_round_robins_data() {
        let mut q = OutQueue::default();
        for i in 0..3 {
            q.push_data(1, Frame::new(ftype::DATA, 1, vec![i]));
        }
        q.push_data(2, Frame::new(ftype::DATA, 2, vec![9]));
        q.push_control(Frame::empty(ftype::PING, 0));
        let order: Vec<(u8, u32)> = std::iter::from_fn(|| q.pop())
            .map(|f| (f.ftype, f.id))
            .collect();
        assert_eq!(
            order,
            vec![
                (ftype::PING, 0),
                (ftype::DATA, 1),
                (ftype::DATA, 2),
                (ftype::DATA, 1),
                (ftype::DATA, 1)
            ]
        );
        assert_eq!(q.queued_bytes, 0);
    }
}

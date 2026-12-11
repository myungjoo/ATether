//! Session tests against the in-process fake relay.

mod common;

use std::collections::HashMap;
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use atether_host::dns;
use atether_host::identity::Identity;
use atether_host::mux::{HandshakeError, HandshakeEvent, OpenError, Session, SessionConfig, Stats};
use atether_host::proto::{self, ftype, Frame, Target};
use bytes::Bytes;
use common::{FakeRelay, Pairing, RelayConfig, SecretStore};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

fn identity() -> Identity {
    Identity::generate()
}

fn store() -> SecretStore {
    Arc::new(Mutex::new(HashMap::new()))
}

async fn connect(
    cfg: RelayConfig,
    store: SecretStore,
    id: &Identity,
) -> (
    FakeRelay,
    Result<Session, HandshakeError>,
    Vec<HandshakeEvent>,
) {
    connect_with(cfg, store, id, SessionConfig::default()).await
}

async fn connect_with(
    cfg: RelayConfig,
    store: SecretStore,
    id: &Identity,
    scfg: SessionConfig,
) -> (
    FakeRelay,
    Result<Session, HandshakeError>,
    Vec<HandshakeEvent>,
) {
    let (relay, link) = FakeRelay::start(cfg, store);
    let mut events = Vec::new();
    let r = Session::establish(link, id, scfg, Arc::new(Stats::default()), |e| {
        events.push(e)
    })
    .await;
    (relay, r, events)
}

#[tokio::test]
async fn pairs_new_host_then_authenticates_with_stored_secret() {
    let id = identity();
    let store = store();
    let (relay, session, events) = connect(RelayConfig::default(), store.clone(), &id).await;
    let session = session.expect("paired");
    let code = relay
        .observed
        .pairing_code
        .lock()
        .unwrap()
        .clone()
        .expect("relay saw PAIR");
    assert_eq!(events, vec![HandshakeEvent::PairingCode(code)]);
    assert_eq!(session.peer().name, "Fake Phone");

    // Second connection: known host, AUTH with the stored secret, no pairing.
    let (relay, session, events) = connect(RelayConfig::default(), store, &id).await;
    session.expect("authenticated");
    assert!(events.is_empty());
    assert!(relay.observed.pairing_code.lock().unwrap().is_none());
}

#[tokio::test]
async fn pending_approval_then_denied() {
    let cfg = RelayConfig {
        pairing: Pairing::PendingThenDeny,
        ..Default::default()
    };
    let (_relay, session, events) = connect(cfg, store(), &identity()).await;
    assert!(matches!(session, Err(HandshakeError::Denied)));
    assert!(matches!(
        events[..],
        [
            HandshakeEvent::PairingCode(_),
            HandshakeEvent::WaitingForApproval(_)
        ]
    ));
}

#[tokio::test]
async fn pending_approval_then_accepted() {
    let cfg = RelayConfig {
        pairing: Pairing::PendingThenApprove,
        ..Default::default()
    };
    let (_relay, session, _) = connect(cfg, store(), &identity()).await;
    session.expect("approved");
}

#[tokio::test]
async fn rejected_proof_falls_back_to_pairing() {
    let cfg = RelayConfig {
        claim_known: true,
        ..Default::default()
    };
    let (relay, session, events) = connect(cfg, store(), &identity()).await;
    session.expect("paired after AUTH was rejected");
    assert_eq!(events.len(), 1);
    assert!(relay.observed.pairing_code.lock().unwrap().is_some());
}

#[tokio::test]
async fn tcp_stream_carries_large_data_both_ways_within_credit() {
    let echo = common::echo_server().await;
    let (relay, session, _) = connect(RelayConfig::default(), store(), &identity()).await;
    let session = session.unwrap();
    let stream = session
        .open_tcp(Target::ip(echo.ip(), echo.port()))
        .await
        .unwrap();
    let (mut rd, mut wr) = tokio::io::split(stream);
    let data: Vec<u8> = (0..3_000_000u32).map(|i| (i % 251) as u8).collect();
    let expected = data.clone();
    let writer = tokio::spawn(async move {
        wr.write_all(&data).await.unwrap();
        wr.shutdown().await.unwrap();
    });
    let mut got = Vec::new();
    rd.read_to_end(&mut got).await.unwrap();
    writer.await.unwrap();
    assert_eq!(got.len(), expected.len());
    assert!(got == expected);
    assert_eq!(relay.observed.credit_violations.load(Ordering::Relaxed), 0);
    assert_eq!(session.stats().up.load(Ordering::Relaxed), 3_000_000);
    assert_eq!(session.stats().down.load(Ordering::Relaxed), 3_000_000);
}

#[tokio::test]
async fn fin_half_close_lets_the_reply_through() {
    let server = common::count_server().await;
    let (_relay, session, _) = connect(RelayConfig::default(), store(), &identity()).await;
    let mut s = session
        .unwrap()
        .open_tcp(Target::ip(server.ip(), server.port()))
        .await
        .unwrap();
    s.write_all(&[7u8; 100_000]).await.unwrap();
    s.shutdown().await.unwrap();
    let mut reply = String::new();
    s.read_to_string(&mut reply).await.unwrap();
    assert_eq!(reply, "got 100000");
}

#[tokio::test]
async fn domain_targets_and_reset_from_relay() {
    let echo = common::echo_server().await;
    let cfg = RelayConfig {
        hosts: HashMap::from([("echo.test".to_string(), echo)]),
        ..Default::default()
    };
    let (_relay, session, _) = connect(cfg, store(), &identity()).await;
    let session = session.unwrap();
    let mut s = session
        .open_tcp(Target::domain("echo.test", 7))
        .await
        .unwrap();
    s.write_all(b"hello").await.unwrap();
    let mut buf = [0u8; 5];
    s.read_exact(&mut buf).await.unwrap();
    assert_eq!(&buf, b"hello");

    let mut r = session
        .open_tcp(Target::domain("reset.test", 1))
        .await
        .unwrap();
    let err = r.read(&mut buf).await.unwrap_err();
    assert_eq!(err.kind(), std::io::ErrorKind::ConnectionReset);

    let e = session
        .open_tcp(Target::domain("unknown.test", 1))
        .await
        .err()
        .unwrap();
    assert_eq!(e, OpenError::Status(6));
}

#[tokio::test]
async fn refused_connection_reports_status() {
    let port = {
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        l.local_addr().unwrap().port()
    };
    let (_relay, session, _) = connect(RelayConfig::default(), store(), &identity()).await;
    let e = session
        .unwrap()
        .open_tcp(Target::ip("127.0.0.1".parse().unwrap(), port))
        .await
        .err()
        .unwrap();
    assert_eq!(e, OpenError::Status(4));
}

#[tokio::test]
async fn dropping_a_stream_early_resets_it() {
    let echo = common::echo_server().await;
    let (relay, session, _) = connect(RelayConfig::default(), store(), &identity()).await;
    let s = session
        .unwrap()
        .open_tcp(Target::ip(echo.ip(), echo.port()))
        .await
        .unwrap();
    drop(s);
    tokio::time::timeout(Duration::from_secs(2), async {
        while relay.observed.resets_from_host.load(Ordering::Relaxed) == 0 {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .expect("RESET sent");
}

#[tokio::test]
async fn udp_datagrams_round_trip() {
    let echo = common::udp_echo_server().await;
    let (_relay, session, _) = connect(RelayConfig::default(), store(), &identity()).await;
    let u = session
        .unwrap()
        .open_udp(Target::ip(echo.ip(), echo.port()))
        .await
        .unwrap();
    for msg in [&b"one"[..], b"two", b""] {
        assert!(u.send(Bytes::copy_from_slice(msg)));
        let back = tokio::time::timeout(Duration::from_secs(2), u.recv())
            .await
            .unwrap()
            .unwrap();
        assert_eq!(&back[..], msg);
    }
}

fn dns_query() -> Bytes {
    let mut q = vec![0xAB, 0xCD, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0];
    q.extend_from_slice(b"\x07example\x03com\x00\x00\x01\x00\x01");
    Bytes::from(q)
}

#[tokio::test]
async fn dns_query_returns_phone_answer_or_servfail() {
    let answer = vec![0xAB, 0xCD, 0x81, 0x80, 0, 1, 0, 1, 0, 0, 0, 0];
    let cfg = RelayConfig {
        dns_answer: answer.clone(),
        ..Default::default()
    };
    let (_relay, session, _) = connect(cfg, store(), &identity()).await;
    let session = session.unwrap();
    assert_eq!(
        session.dns_query(dns_query()).await.unwrap(),
        Bytes::from(answer)
    );

    let (_relay, failing, _) = connect(RelayConfig::default(), store(), &identity()).await;
    let failing = failing.unwrap();
    assert!(failing.dns_query(dns_query()).await.is_none());
    let resp = dns::answer(Some(&failing), None, dns_query())
        .await
        .unwrap();
    assert_eq!(&resp[..2], &[0xAB, 0xCD]);
    assert_eq!(resp[3] & 0x0F, 2, "SERVFAIL");
}

#[tokio::test]
async fn keepalive_pings_and_answers_pings() {
    let scfg = SessionConfig {
        ping_interval: Duration::from_millis(50),
        ..Default::default()
    };
    let (relay, session, _) =
        connect_with(RelayConfig::default(), store(), &identity(), scfg).await;
    let _session = session.unwrap();
    relay.send(Frame::new(ftype::PING, 0, vec![1, 2, 3]));
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert!(relay.observed.pings.load(Ordering::Relaxed) >= 3);
    assert_eq!(relay.observed.pongs.load(Ordering::Relaxed), 1);
}

#[tokio::test]
async fn silent_phone_ends_the_session() {
    let scfg = SessionConfig {
        ping_interval: Duration::from_millis(50),
        silence_timeout: Duration::from_millis(300),
        ..Default::default()
    };
    let (relay, session, _) =
        connect_with(RelayConfig::default(), store(), &identity(), scfg).await;
    let session = session.unwrap();
    relay.observed.mute.store(true, Ordering::Relaxed);
    let reason = tokio::time::timeout(Duration::from_secs(2), session.closed())
        .await
        .expect("closed");
    assert!(reason.contains("no answer"), "{reason}");
    assert_eq!(
        session.open_tcp(Target::domain("x", 1)).await.err(),
        Some(OpenError::SessionClosed)
    );
}

#[tokio::test]
async fn goaway_and_notice_from_phone() {
    let (relay, session, _) = connect(RelayConfig::default(), store(), &identity()).await;
    let session = session.unwrap();
    let mut notices = session.notices();
    relay.send(Frame::new(ftype::NOTICE, 0, b"\x01cellular lost".to_vec()));
    notices.changed().await.unwrap();
    assert_eq!(notices.borrow().as_ref().unwrap().message, "cellular lost");
    relay.send(Frame::new(ftype::GOAWAY, 0, vec![0]));
    let reason = tokio::time::timeout(Duration::from_secs(2), session.closed())
        .await
        .unwrap();
    assert!(reason.contains("phone ended"));
}

#[tokio::test]
async fn socks5_connect_through_the_session() {
    let echo = common::echo_server().await;
    let cfg = RelayConfig {
        hosts: HashMap::from([("echo.test".to_string(), echo)]),
        ..Default::default()
    };
    let (_relay, session, _) = connect(cfg, store(), &identity()).await;
    let (_slot_tx, slot) = tokio::sync::watch::channel(Some(session.unwrap()));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let blocklist = Some(Arc::new(dns::Blocklist::parse("blocked.test")));
    tokio::spawn(atether_host::front::socks::serve(listener, slot, blocklist));

    // Domain CONNECT, passed to the phone unresolved.
    let mut c = tokio::net::TcpStream::connect(addr).await.unwrap();
    assert_eq!(socks_connect(&mut c, "echo.test", 7).await, 0);
    c.write_all(b"ping").await.unwrap();
    let mut buf = [0u8; 4];
    c.read_exact(&mut buf).await.unwrap();
    assert_eq!(&buf, b"ping");

    // Blocked domain: "not allowed by ruleset".
    let mut c = tokio::net::TcpStream::connect(addr).await.unwrap();
    assert_eq!(socks_connect(&mut c, "www.blocked.test", 80).await, 2);
}

async fn socks_connect(c: &mut tokio::net::TcpStream, host: &str, port: u16) -> u8 {
    c.write_all(&[5, 1, 0]).await.unwrap();
    let mut m = [0u8; 2];
    c.read_exact(&mut m).await.unwrap();
    assert_eq!(m, [5, 0]);
    let mut req = vec![5, 1, 0, 3, host.len() as u8];
    req.extend_from_slice(host.as_bytes());
    req.extend_from_slice(&port.to_be_bytes());
    c.write_all(&req).await.unwrap();
    let mut rep = [0u8; 10];
    c.read_exact(&mut rep).await.unwrap();
    rep[1]
}

#[test]
fn open_frame_matches_spec_layout() {
    // Guard against drift between the session's OPEN and the protocol module.
    let f = proto::Open {
        proto: proto::PROTO_TCP,
        target: Target::domain("a.b", 80),
        window: 1,
    }
    .to_frame(3);
    assert_eq!(f.ftype, ftype::OPEN);
    assert_eq!(
        &f.payload[..],
        &[1, 3, 3, b'a', b'.', b'b', 0, 80, 0, 0, 0, 1]
    );
}

//! A session's close reason must reach tasks already waiting in `Session::closed()`.
//!
//! Its own test binary: it installs a deliberately slow global log writer (like `atether -v`
//! logging to a slow console), which would slow down every other test sharing the process.

mod common;

use std::collections::HashMap;
use std::io;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use atether_host::identity::Identity;
use atether_host::mux::{Session, SessionConfig, Stats};
use atether_host::proto::{ftype, Frame};
use common::{FakeRelay, RelayConfig};

struct SlowWriter;

impl io::Write for SlowWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        std::thread::sleep(Duration::from_millis(20));
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

/// When sharing stops, the phone sends NOTICE then GOAWAY. The NOTICE wakes the app's loop,
/// which polls a fresh `closed()` while the session is being closed; it used to see the closed
/// flag before the reason was stored and report an empty reason.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn waiter_sees_the_close_reason() {
    tracing_subscriber::fmt()
        .with_max_level(tracing::Level::DEBUG)
        .with_writer(|| SlowWriter)
        .init();
    let store = Arc::new(Mutex::new(HashMap::new()));
    let (relay, link) = FakeRelay::start(RelayConfig::default(), store);
    let session = Session::establish(
        link,
        &Identity::generate(),
        SessionConfig::default(),
        Arc::new(Stats::default()),
        |_| {},
    )
    .await
    .unwrap();
    let waiter = {
        let session = session.clone();
        let mut notices = session.notices();
        tokio::spawn(async move {
            loop {
                tokio::select! {
                    reason = session.closed() => break reason,
                    Ok(()) = notices.changed() => {}
                }
            }
        })
    };
    tokio::task::yield_now().await;
    relay.send(Frame::new(
        ftype::NOTICE,
        0,
        b"\x05sharing stopped".to_vec(),
    ));
    relay.send(Frame::new(ftype::GOAWAY, 0, vec![0]));
    let reason = tokio::time::timeout(Duration::from_secs(5), waiter)
        .await
        .expect("closed")
        .unwrap();
    assert!(reason.contains("phone ended"), "reason: {reason:?}");
}

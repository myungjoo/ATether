//! TCP link (Wi-Fi mode, and tests against the desktop relay).

use std::time::Duration;

use anyhow::Context as _;
use tokio::net::TcpStream;

use super::{Link, LinkKind};

/// Default relay address on a Wi-Fi Direct group: the group owner's address.
pub const DEFAULT_WIFI_ADDR: &str = "192.168.49.1:28900";

const CONNECT_TIMEOUT: Duration = Duration::from_secs(5);

pub async fn connect(addr: &str) -> anyhow::Result<Link> {
    let stream = tokio::time::timeout(CONNECT_TIMEOUT, TcpStream::connect(addr))
        .await
        .with_context(|| format!("connecting to {addr}: timed out"))?
        .with_context(|| format!("connecting to {addr}"))?;
    stream.set_nodelay(true)?;
    Ok(Link::from_io(stream, LinkKind::Tcp, format!("tcp {addr}")))
}

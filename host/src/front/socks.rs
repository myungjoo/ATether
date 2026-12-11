//! SOCKS5 front-end (RFC 1928): CONNECT only, no authentication. Domain names are passed to
//! the phone unresolved.

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
use std::sync::Arc;

use anyhow::bail;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

use super::{current, SessionSlot};
use crate::dns::Blocklist;
use crate::mux::OpenError;
use crate::proto::Target;

const VER: u8 = 5;
const CMD_CONNECT: u8 = 1;

mod rep {
    pub const SUCCEEDED: u8 = 0;
    pub const GENERAL_FAILURE: u8 = 1;
    pub const NOT_ALLOWED: u8 = 2;
    pub const NETWORK_UNREACHABLE: u8 = 3;
    pub const HOST_UNREACHABLE: u8 = 4;
    pub const REFUSED: u8 = 5;
    pub const TTL_EXPIRED: u8 = 6;
    pub const COMMAND_NOT_SUPPORTED: u8 = 7;
    pub const ADDRESS_TYPE_NOT_SUPPORTED: u8 = 8;
}

/// Accept SOCKS5 clients until the listener fails.
pub async fn serve(
    listener: TcpListener,
    slot: SessionSlot,
    blocklist: Option<Arc<Blocklist>>,
) -> std::io::Result<()> {
    loop {
        let (sock, peer) = listener.accept().await?;
        let slot = slot.clone();
        let blocklist = blocklist.clone();
        tokio::spawn(async move {
            if let Err(e) = handle(sock, slot, blocklist).await {
                tracing::debug!("socks client {peer}: {e:#}");
            }
        });
    }
}

async fn handle(
    mut sock: TcpStream,
    slot: SessionSlot,
    blocklist: Option<Arc<Blocklist>>,
) -> anyhow::Result<()> {
    sock.set_nodelay(true)?;
    let mut head = [0u8; 2];
    sock.read_exact(&mut head).await?;
    if head[0] != VER {
        bail!("not SOCKS5");
    }
    let mut methods = vec![0u8; head[1] as usize];
    sock.read_exact(&mut methods).await?;
    if !methods.contains(&0) {
        sock.write_all(&[VER, 0xFF]).await?;
        bail!("client offers no acceptable authentication method");
    }
    sock.write_all(&[VER, 0]).await?;

    let mut req = [0u8; 4];
    sock.read_exact(&mut req).await?;
    if req[0] != VER {
        bail!("bad request version");
    }
    let host = match req[3] {
        1 => {
            let mut a = [0u8; 4];
            sock.read_exact(&mut a).await?;
            Some(IpAddr::V4(Ipv4Addr::from(a)).to_string())
        }
        4 => {
            let mut a = [0u8; 16];
            sock.read_exact(&mut a).await?;
            Some(IpAddr::V6(Ipv6Addr::from(a)).to_string())
        }
        3 => {
            let len = sock.read_u8().await? as usize;
            let mut name = vec![0u8; len];
            sock.read_exact(&mut name).await?;
            Some(String::from_utf8_lossy(&name).into_owned())
        }
        _ => None,
    };
    let Some(host) = host else {
        reply(&mut sock, rep::ADDRESS_TYPE_NOT_SUPPORTED).await?;
        bail!("unsupported address type {}", req[3]);
    };
    let port = sock.read_u16().await?;
    if req[1] != CMD_CONNECT {
        reply(&mut sock, rep::COMMAND_NOT_SUPPORTED).await?;
        bail!("unsupported command {}", req[1]);
    }
    let target = match host.parse::<IpAddr>() {
        Ok(ip) => Target::ip(ip, port),
        Err(_) => {
            if blocklist.as_ref().is_some_and(|b| b.is_blocked(&host)) {
                reply(&mut sock, rep::NOT_ALLOWED).await?;
                bail!("{host} is on the blocklist");
            }
            Target::domain(host, port)
        }
    };
    let Some(session) = current(&slot) else {
        reply(&mut sock, rep::NETWORK_UNREACHABLE).await?;
        bail!("phone not connected");
    };
    match session.open_tcp(target.clone()).await {
        Ok(mut stream) => {
            reply(&mut sock, rep::SUCCEEDED).await?;
            let _ = tokio::io::copy_bidirectional(&mut sock, &mut stream).await;
            Ok(())
        }
        Err(e) => {
            reply(&mut sock, reply_code(&e)).await?;
            bail!("{target}: {e}");
        }
    }
}

fn reply_code(e: &OpenError) -> u8 {
    match e {
        OpenError::SessionClosed => rep::NETWORK_UNREACHABLE,
        OpenError::Timeout => rep::TTL_EXPIRED,
        OpenError::Status(s) => match s {
            2 => rep::NETWORK_UNREACHABLE,
            3 | 6 => rep::HOST_UNREACHABLE,
            4 => rep::REFUSED,
            5 => rep::TTL_EXPIRED,
            7 => rep::NOT_ALLOWED,
            _ => rep::GENERAL_FAILURE,
        },
    }
}

async fn reply(sock: &mut TcpStream, code: u8) -> std::io::Result<()> {
    sock.write_all(&[VER, code, 0, 1, 0, 0, 0, 0, 0, 0]).await
}

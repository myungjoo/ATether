//! TUN front-end: captures host traffic system-wide. ipstack turns IP packets into TCP
//! streams and UDP flows; each is relayed through the current session. UDP to port 53 is
//! answered with DNS_QUERY whatever server it was sent to. ICMP is not relayed.

use std::io;
use std::net::{Ipv4Addr, Ipv6Addr};
use std::path::PathBuf;
use std::pin::Pin;
use std::sync::Arc;
use std::task::{Context, Poll};
use std::time::Duration;

use bytes::Bytes;
use ipstack::{IpStack, IpStackConfig, IpStackStream, IpStackTcpStream, IpStackUdpStream};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, ReadBuf};
use tokio::sync::mpsc;

use super::{current, SessionSlot};
use crate::dns::{self, Blocklist};
use crate::proto::Target;

pub const TUN_ADDR: Ipv4Addr = Ipv4Addr::new(198, 18, 99, 1);
pub const TUN_PREFIX: u8 = 24;
/// Virtual DNS server address given to the host OS.
pub const DNS_ADDR: Ipv4Addr = Ipv4Addr::new(198, 18, 99, 53);
pub const TUN_ADDR6: Ipv6Addr = Ipv6Addr::new(0xfdaa, 0x7e7e, 0x99, 0, 0, 0, 0, 1);
pub const TUN_PREFIX6: u8 = 64;
pub const MTU: u16 = 1500;
const UDP_IDLE: Duration = Duration::from_secs(60);

pub struct TunOptions {
    /// Path to wintun.dll (Windows only).
    pub wintun: Option<PathBuf>,
}

/// The created interface.
pub struct Tun {
    pub device: Arc<tun_rs::AsyncDevice>,
    pub name: String,
    pub if_index: u32,
}

/// Create the TUN interface (needs administrator rights).
pub fn create(opts: &TunOptions) -> anyhow::Result<Tun> {
    #[cfg(windows)]
    let wintun = {
        let path = match &opts.wintun {
            Some(p) => p.clone(),
            None => std::env::current_exe()?.with_file_name("wintun.dll"),
        };
        if !path.exists() {
            anyhow::bail!(
                "wintun.dll not found at {}. Download Wintun from https://www.wintun.net/, copy \
                 wintun/bin/<arch>/wintun.dll next to atether.exe (or pass --wintun PATH), or use --mode socks.",
                path.display()
            );
        }
        path.to_string_lossy().into_owned()
    };
    #[cfg(not(windows))]
    let _ = opts;

    let builder = tun_rs::DeviceBuilder::new()
        .ipv4(TUN_ADDR, TUN_PREFIX, None)
        .mtu(MTU);
    // macOS picks the next free utunN name itself.
    #[cfg(windows)]
    let builder = builder.name("ATether").with(|o| {
        o.wintun_file(wintun.clone())
            .metric(1)
            .description("ATether");
    });
    let device = builder.build_async()?;
    if let Err(e) = device.add_address_v6(TUN_ADDR6, TUN_PREFIX6) {
        tracing::warn!("could not add an IPv6 address to the TUN interface ({e}); IPv6 stays off");
    }
    let name = device.name()?;
    #[cfg(windows)]
    let if_index = device.if_index()?;
    #[cfg(not(windows))]
    let if_index = 0;
    Ok(Tun {
        device: Arc::new(device),
        name,
        if_index,
    })
}

/// Relay traffic from the TUN interface until the device fails.
pub async fn serve(
    tun: Arc<tun_rs::AsyncDevice>,
    slot: SessionSlot,
    blocklist: Option<Arc<Blocklist>>,
) {
    let mut cfg = IpStackConfig::default();
    cfg.mtu_unchecked(MTU).udp_timeout(UDP_IDLE);
    let mut stack = IpStack::new(cfg, TunIo::new(tun));
    loop {
        let stream = match stack.accept().await {
            Ok(s) => s,
            Err(e) => {
                tracing::error!("TUN stack stopped: {e}");
                return;
            }
        };
        match stream {
            IpStackStream::Tcp(tcp) => {
                tokio::spawn(relay_tcp(tcp, slot.clone()));
            }
            IpStackStream::Udp(udp) if udp.peer_addr().port() == 53 => {
                tokio::spawn(serve_dns(udp, slot.clone(), blocklist.clone()));
            }
            IpStackStream::Udp(udp) => {
                tokio::spawn(relay_udp(udp, slot.clone()));
            }
            IpStackStream::UnknownTransport(_) | IpStackStream::UnknownNetwork(_) => {}
        }
    }
}

async fn relay_tcp(mut tcp: IpStackTcpStream, slot: SessionSlot) {
    let dst = tcp.peer_addr();
    let Some(session) = current(&slot) else {
        return;
    };
    match session.open_tcp(Target::ip(dst.ip(), dst.port())).await {
        Ok(mut stream) => {
            let _ = tokio::io::copy_bidirectional(&mut tcp, &mut stream).await;
        }
        Err(e) => tracing::debug!("tcp {dst}: {e}"),
    }
}

async fn relay_udp(udp: IpStackUdpStream, slot: SessionSlot) {
    let dst = udp.peer_addr();
    let Some(session) = current(&slot) else {
        return;
    };
    let stream = match session.open_udp(Target::ip(dst.ip(), dst.port())).await {
        Ok(s) => s,
        Err(e) => {
            tracing::debug!("udp {dst}: {e}");
            return;
        }
    };
    let (mut rd, mut wr) = tokio::io::split(udp);
    let up = async {
        let mut buf = vec![0u8; 65535];
        loop {
            match rd.read(&mut buf).await {
                Ok(0) | Err(_) => return,
                Ok(n) => {
                    stream.send(Bytes::copy_from_slice(&buf[..n]));
                }
            }
        }
    };
    let down = async {
        while let Some(d) = stream.recv().await {
            if wr.write_all(&d).await.is_err() {
                return;
            }
        }
    };
    tokio::select! {
        _ = up => {}
        _ = down => {}
    }
}

async fn serve_dns(udp: IpStackUdpStream, slot: SessionSlot, blocklist: Option<Arc<Blocklist>>) {
    let (mut rd, mut wr) = tokio::io::split(udp);
    let (resp_tx, mut resp_rx) = mpsc::channel::<Bytes>(64);
    let writer = tokio::spawn(async move {
        while let Some(r) = resp_rx.recv().await {
            if wr.write_all(&r).await.is_err() {
                return;
            }
        }
    });
    let mut buf = vec![0u8; 65535];
    loop {
        let n = match rd.read(&mut buf).await {
            Ok(0) | Err(_) => break,
            Ok(n) => n,
        };
        let query = Bytes::copy_from_slice(&buf[..n]);
        let session = current(&slot);
        let blocklist = blocklist.clone();
        let resp_tx = resp_tx.clone();
        tokio::spawn(async move {
            if let Some(resp) = dns::answer(session.as_ref(), blocklist.as_deref(), query).await {
                let _ = resp_tx.send(resp).await;
            }
        });
    }
    drop(resp_tx);
    let _ = writer.await;
}

/// Adapts the tun-rs device (packet send/recv) to the AsyncRead/AsyncWrite device ipstack expects.
struct TunIo {
    rx: mpsc::Receiver<Vec<u8>>,
    tx: mpsc::UnboundedSender<Vec<u8>>,
}

impl TunIo {
    fn new(dev: Arc<tun_rs::AsyncDevice>) -> TunIo {
        let (in_tx, in_rx) = mpsc::channel::<Vec<u8>>(1024);
        let (out_tx, mut out_rx) = mpsc::unbounded_channel::<Vec<u8>>();
        let reader = dev.clone();
        tokio::spawn(async move {
            let mut buf = vec![0u8; 65536];
            loop {
                match reader.recv(&mut buf).await {
                    Ok(n) => {
                        if in_tx.send(buf[..n].to_vec()).await.is_err() {
                            return;
                        }
                    }
                    Err(e) => {
                        tracing::error!("TUN read failed: {e}");
                        return;
                    }
                }
            }
        });
        tokio::spawn(async move {
            while let Some(pkt) = out_rx.recv().await {
                if let Err(e) = dev.send(&pkt).await {
                    tracing::debug!("TUN write failed: {e}");
                }
            }
        });
        TunIo {
            rx: in_rx,
            tx: out_tx,
        }
    }
}

impl AsyncRead for TunIo {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        loop {
            match self.rx.poll_recv(cx) {
                // Larger than the stack's MTU: drop it rather than truncate.
                Poll::Ready(Some(pkt)) if pkt.len() > buf.remaining() => continue,
                Poll::Ready(Some(pkt)) => {
                    buf.put_slice(&pkt);
                    return Poll::Ready(Ok(()));
                }
                Poll::Ready(None) => return Poll::Ready(Err(io::ErrorKind::BrokenPipe.into())),
                Poll::Pending => return Poll::Pending,
            }
        }
    }
}

impl AsyncWrite for TunIo {
    fn poll_write(
        self: Pin<&mut Self>,
        _cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        match self.tx.send(buf.to_vec()) {
            Ok(()) => Poll::Ready(Ok(buf.len())),
            Err(_) => Poll::Ready(Err(io::ErrorKind::BrokenPipe.into())),
        }
    }

    fn poll_flush(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }

    fn poll_shutdown(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }
}

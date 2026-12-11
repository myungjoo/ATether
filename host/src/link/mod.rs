//! Links: reliable byte streams to the relay, as a pair of chunk channels.

pub mod tcp;
pub mod usb;

use bytes::{Bytes, BytesMut};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::sync::mpsc;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LinkKind {
    /// AOA bulk endpoints; writers apply the USB transfer rule (protocol §7).
    Usb,
    Tcp,
}

/// A link to the relay. `rx` yields received bytes and ends when the link closes;
/// every buffer sent on `tx` is written as one transfer.
pub struct Link {
    pub kind: LinkKind,
    pub description: String,
    pub rx: mpsc::Receiver<Bytes>,
    pub tx: mpsc::Sender<Bytes>,
}

impl Link {
    /// Wrap an async byte stream (a TCP connection, or an in-memory pipe in tests).
    pub fn from_io<T>(io: T, kind: LinkKind, description: impl Into<String>) -> Link
    where
        T: AsyncRead + AsyncWrite + Send + 'static,
    {
        let (mut reader, mut writer) = tokio::io::split(io);
        let (in_tx, in_rx) = mpsc::channel::<Bytes>(64);
        let (out_tx, mut out_rx) = mpsc::channel::<Bytes>(16);
        tokio::spawn(async move {
            let mut buf = BytesMut::with_capacity(65536);
            loop {
                buf.reserve(65536);
                match reader.read_buf(&mut buf).await {
                    Ok(0) | Err(_) => break,
                    Ok(_) => {
                        if in_tx.send(buf.split().freeze()).await.is_err() {
                            break;
                        }
                    }
                }
            }
        });
        tokio::spawn(async move {
            while let Some(chunk) = out_rx.recv().await {
                if writer.write_all(&chunk).await.is_err() {
                    return;
                }
            }
            let _ = writer.shutdown().await;
        });
        Link {
            kind,
            description: description.into(),
            rx: in_rx,
            tx: out_tx,
        }
    }
}

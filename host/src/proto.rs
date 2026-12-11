//! ATether Link Protocol (ALP) v1: constants, frame codec and message layouts.
//! See docs/protocol.md.

use std::fmt;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

use bytes::{Buf, BufMut, Bytes, BytesMut};
use hmac::{Hmac, Mac};
use sha2::Sha256;

/// Synchronisation marker written before each side's first handshake frame.
pub const SYNC: [u8; 8] = [0xA7, 0xE7, 0x54, 0x48, 0x52, 0x53, 0x59, 0x4E];
pub const HEADER_LEN: usize = 8;
pub const MAGIC: &[u8; 4] = b"ATHR";
pub const VERSION: u8 = 1;
/// Largest DATA payload a sender puts in one frame.
pub const MAX_DATA: usize = 16384;
pub const DEFAULT_WINDOW: u32 = 262_144;
pub const MAX_NAME_LEN: usize = 64;
/// Bulk writes whose length is a multiple of this get a PAD frame (protocol §7).
pub const USB_PACKET_ALIGN: usize = 512;

pub mod ftype {
    pub const CLIENT_HELLO: u8 = 0x01;
    pub const SERVER_HELLO: u8 = 0x02;
    pub const AUTH: u8 = 0x03;
    pub const PAIR: u8 = 0x04;
    pub const AUTH_RESULT: u8 = 0x05;
    pub const OPEN: u8 = 0x10;
    pub const OPEN_RESULT: u8 = 0x11;
    pub const DATA: u8 = 0x12;
    pub const WINDOW: u8 = 0x13;
    pub const FIN: u8 = 0x14;
    pub const RESET: u8 = 0x15;
    pub const DNS_QUERY: u8 = 0x20;
    pub const DNS_RESPONSE: u8 = 0x21;
    pub const PING: u8 = 0x30;
    pub const PONG: u8 = 0x31;
    pub const NOTICE: u8 = 0x40;
    pub const GOAWAY: u8 = 0x41;
    pub const PAD: u8 = 0x7F;
}

/// SERVER_HELLO capability bits.
pub mod caps {
    pub const IPV4: u8 = 1 << 0;
    pub const IPV6: u8 = 1 << 1;
    pub const UDP: u8 = 1 << 2;
    pub const DNS: u8 = 1 << 3;
}

/// AUTH_RESULT status codes.
pub mod auth_status {
    pub const ACCEPTED: u8 = 0;
    pub const PENDING: u8 = 1;
    pub const DENIED: u8 = 2;
    pub const UNKNOWN_CLIENT: u8 = 3;
    pub const TIMED_OUT: u8 = 4;
}

/// RESET reasons.
pub mod reset_reason {
    pub const NORMAL: u8 = 0;
    pub const ERROR: u8 = 1;
    pub const PROTOCOL: u8 = 2;
    pub const UPSTREAM_LOST: u8 = 3;
}

/// NOTICE codes.
pub mod notice_code {
    pub const UPSTREAM_LOST: u8 = 1;
    pub const UPSTREAM_AVAILABLE: u8 = 2;
    pub const USAGE_WARNING: u8 = 3;
    pub const USAGE_LIMIT: u8 = 4;
    pub const STOPPED: u8 = 5;
}

pub const PROTO_TCP: u8 = 1;
pub const PROTO_UDP: u8 = 2;

/// A payload that does not match its frame type's layout.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
#[error("malformed {what} frame")]
pub struct FramingError {
    pub what: &'static str,
}

fn malformed(what: &'static str) -> FramingError {
    FramingError { what }
}

/// One ALP frame.
#[derive(Clone, PartialEq, Eq)]
pub struct Frame {
    pub ftype: u8,
    pub flags: u8,
    pub id: u32,
    pub payload: Bytes,
}

impl fmt::Debug for Frame {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "Frame(type={:#04x}, id={}, len={})",
            self.ftype,
            self.id,
            self.payload.len()
        )
    }
}

impl Frame {
    pub fn new(ftype: u8, id: u32, payload: impl Into<Bytes>) -> Self {
        let payload = payload.into();
        assert!(payload.len() <= u16::MAX as usize, "frame payload too long");
        Frame {
            ftype,
            flags: 0,
            id,
            payload,
        }
    }

    pub fn empty(ftype: u8, id: u32) -> Self {
        Frame::new(ftype, id, Bytes::new())
    }

    pub fn encoded_len(&self) -> usize {
        HEADER_LEN + self.payload.len()
    }

    pub fn encode_into(&self, out: &mut BytesMut) {
        out.reserve(self.encoded_len());
        out.put_u8(self.ftype);
        out.put_u8(self.flags);
        out.put_u16(self.payload.len() as u16);
        out.put_u32(self.id);
        out.put_slice(&self.payload);
    }

    pub fn encode(&self) -> Bytes {
        let mut out = BytesMut::with_capacity(self.encoded_len());
        self.encode_into(&mut out);
        out.freeze()
    }
}

/// Incremental frame decoder. Starts unsynced and discards bytes until it has seen [`SYNC`].
pub struct Decoder {
    buf: BytesMut,
    synced: bool,
}

impl Default for Decoder {
    fn default() -> Self {
        Self::new()
    }
}

impl Decoder {
    pub fn new() -> Self {
        Decoder {
            buf: BytesMut::new(),
            synced: false,
        }
    }

    pub fn is_synced(&self) -> bool {
        self.synced
    }

    pub fn push(&mut self, data: &[u8]) {
        self.buf.extend_from_slice(data);
    }

    /// Return to the unsynced state (after a framing error).
    pub fn resync(&mut self) {
        self.synced = false;
    }

    /// The next complete frame, if any.
    pub fn next_frame(&mut self) -> Option<Frame> {
        if !self.synced && !self.scan_for_sync() {
            return None;
        }
        if self.buf.len() < HEADER_LEN {
            return None;
        }
        let len = u16::from_be_bytes([self.buf[2], self.buf[3]]) as usize;
        if self.buf.len() < HEADER_LEN + len {
            return None;
        }
        let ftype = self.buf.get_u8();
        let flags = self.buf.get_u8();
        let _ = self.buf.get_u16();
        let id = self.buf.get_u32();
        let payload = self.buf.split_to(len).freeze();
        Some(Frame {
            ftype,
            flags,
            id,
            payload,
        })
    }

    fn scan_for_sync(&mut self) -> bool {
        if let Some(pos) = self.buf.windows(SYNC.len()).position(|w| w == SYNC) {
            self.buf.advance(pos + SYNC.len());
            self.synced = true;
            return true;
        }
        // Keep a tail that may be the start of a marker split across reads.
        let keep = self.buf.len().min(SYNC.len() - 1);
        let drop = self.buf.len() - keep;
        self.buf.advance(drop);
        false
    }
}

/// Apply the USB transfer rule: a bulk write must not be a multiple of 512 bytes long.
pub fn apply_usb_pad_rule(buf: &mut BytesMut) {
    if !buf.is_empty() && buf.len().is_multiple_of(USB_PACKET_ALIGN) {
        Frame::empty(ftype::PAD, 0).encode_into(buf);
    }
}

/// The destination of an OPEN.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Host {
    Ip(IpAddr),
    Domain(String),
}

impl fmt::Display for Host {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Host::Ip(ip) => write!(f, "{ip}"),
            Host::Domain(d) => write!(f, "{d}"),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Target {
    pub host: Host,
    pub port: u16,
}

impl Target {
    pub fn ip(ip: IpAddr, port: u16) -> Self {
        Target {
            host: Host::Ip(ip),
            port,
        }
    }

    pub fn domain(name: impl Into<String>, port: u16) -> Self {
        Target {
            host: Host::Domain(name.into()),
            port,
        }
    }
}

impl fmt::Display for Target {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match &self.host {
            Host::Ip(IpAddr::V6(v6)) => write!(f, "[{v6}]:{}", self.port),
            host => write!(f, "{host}:{}", self.port),
        }
    }
}

fn put_name(out: &mut BytesMut, name: &str) {
    let name = truncate_utf8(name, MAX_NAME_LEN);
    out.put_u8(name.len() as u8);
    out.put_slice(name.as_bytes());
}

/// Truncate to at most `max` bytes without splitting a character.
pub fn truncate_utf8(s: &str, max: usize) -> &str {
    if s.len() <= max {
        return s;
    }
    let mut end = max;
    while !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

fn get_array<const N: usize>(buf: &mut &[u8], what: &'static str) -> Result<[u8; N], FramingError> {
    if buf.len() < N {
        return Err(malformed(what));
    }
    let mut out = [0u8; N];
    buf.copy_to_slice(&mut out);
    Ok(out)
}

fn get_u8(buf: &mut &[u8], what: &'static str) -> Result<u8, FramingError> {
    if buf.is_empty() {
        return Err(malformed(what));
    }
    Ok(buf.get_u8())
}

fn get_name(buf: &mut &[u8], what: &'static str) -> Result<String, FramingError> {
    let len = get_u8(buf, what)? as usize;
    if buf.len() < len {
        return Err(malformed(what));
    }
    let name = String::from_utf8_lossy(&buf[..len]).into_owned();
    buf.advance(len);
    Ok(name)
}

fn expect_magic(buf: &mut &[u8], what: &'static str) -> Result<u8, FramingError> {
    let magic: [u8; 4] = get_array(buf, what)?;
    if &magic != MAGIC {
        return Err(malformed(what));
    }
    get_u8(buf, what)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ClientHello {
    pub client_id: [u8; 16],
    pub nonce: [u8; 32],
    pub name: String,
}

impl ClientHello {
    pub fn to_frame(&self) -> Frame {
        let mut p = BytesMut::new();
        p.put_slice(MAGIC);
        p.put_u8(VERSION);
        p.put_slice(&self.client_id);
        p.put_slice(&self.nonce);
        put_name(&mut p, &self.name);
        Frame::new(ftype::CLIENT_HELLO, 0, p.freeze())
    }

    pub fn parse(payload: &[u8]) -> Result<(u8, Self), FramingError> {
        const W: &str = "CLIENT_HELLO";
        let mut b = payload;
        let version = expect_magic(&mut b, W)?;
        let client_id = get_array(&mut b, W)?;
        let nonce = get_array(&mut b, W)?;
        let name = get_name(&mut b, W)?;
        Ok((
            version,
            ClientHello {
                client_id,
                nonce,
                name,
            },
        ))
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ServerHello {
    pub version: u8,
    pub status: u8,
    pub nonce: [u8; 32],
    pub known: bool,
    pub caps: u8,
    pub name: String,
}

impl ServerHello {
    pub fn to_frame(&self) -> Frame {
        let mut p = BytesMut::new();
        p.put_slice(MAGIC);
        p.put_u8(self.version);
        p.put_u8(self.status);
        p.put_slice(&self.nonce);
        p.put_u8(self.known as u8);
        p.put_u8(self.caps);
        put_name(&mut p, &self.name);
        Frame::new(ftype::SERVER_HELLO, 0, p.freeze())
    }

    pub fn parse(payload: &[u8]) -> Result<Self, FramingError> {
        const W: &str = "SERVER_HELLO";
        let mut b = payload;
        let version = expect_magic(&mut b, W)?;
        let status = get_u8(&mut b, W)?;
        let nonce = get_array(&mut b, W)?;
        let known = get_u8(&mut b, W)? != 0;
        let caps = get_u8(&mut b, W)?;
        let name = get_name(&mut b, W)?;
        Ok(ServerHello {
            version,
            status,
            nonce,
            known,
            caps,
            name,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Open {
    pub proto: u8,
    pub target: Target,
    pub window: u32,
}

impl Open {
    pub fn to_frame(&self, id: u32) -> Frame {
        let mut p = BytesMut::new();
        p.put_u8(self.proto);
        match &self.target.host {
            Host::Ip(IpAddr::V4(v4)) => {
                p.put_u8(1);
                p.put_slice(&v4.octets());
            }
            Host::Ip(IpAddr::V6(v6)) => {
                p.put_u8(4);
                p.put_slice(&v6.octets());
            }
            Host::Domain(d) => {
                let d = truncate_utf8(d, 255);
                p.put_u8(3);
                p.put_u8(d.len() as u8);
                p.put_slice(d.as_bytes());
            }
        }
        p.put_u16(self.target.port);
        p.put_u32(self.window);
        Frame::new(ftype::OPEN, id, p.freeze())
    }

    pub fn parse(payload: &[u8]) -> Result<Self, FramingError> {
        const W: &str = "OPEN";
        let mut b = payload;
        let proto = get_u8(&mut b, W)?;
        let host = match get_u8(&mut b, W)? {
            1 => Host::Ip(IpAddr::V4(Ipv4Addr::from(get_array::<4>(&mut b, W)?))),
            4 => Host::Ip(IpAddr::V6(Ipv6Addr::from(get_array::<16>(&mut b, W)?))),
            3 => Host::Domain(get_name(&mut b, W)?),
            _ => return Err(malformed(W)),
        };
        let port = u16::from_be_bytes(get_array(&mut b, W)?);
        let window = u32::from_be_bytes(get_array(&mut b, W)?);
        if !b.is_empty() {
            return Err(malformed(W));
        }
        Ok(Open {
            proto,
            target: Target { host, port },
            window,
        })
    }
}

/// Parse an OPEN_RESULT payload: (status, window).
pub fn parse_open_result(payload: &[u8]) -> Result<(u8, u32), FramingError> {
    const W: &str = "OPEN_RESULT";
    if payload.len() != 5 {
        return Err(malformed(W));
    }
    Ok((
        payload[0],
        u32::from_be_bytes([payload[1], payload[2], payload[3], payload[4]]),
    ))
}

pub fn open_result_frame(id: u32, status: u8, window: u32) -> Frame {
    let mut p = BytesMut::with_capacity(5);
    p.put_u8(status);
    p.put_u32(window);
    Frame::new(ftype::OPEN_RESULT, id, p.freeze())
}

pub fn window_frame(id: u32, increment: u32) -> Frame {
    Frame::new(
        ftype::WINDOW,
        id,
        Bytes::copy_from_slice(&increment.to_be_bytes()),
    )
}

pub fn parse_u32(payload: &[u8], what: &'static str) -> Result<u32, FramingError> {
    let arr: [u8; 4] = payload.try_into().map_err(|_| malformed(what))?;
    Ok(u32::from_be_bytes(arr))
}

pub fn parse_u8(payload: &[u8], what: &'static str) -> Result<u8, FramingError> {
    match payload {
        [b] => Ok(*b),
        _ => Err(malformed(what)),
    }
}

pub fn reset_frame(id: u32, reason: u8) -> Frame {
    Frame::new(ftype::RESET, id, Bytes::copy_from_slice(&[reason]))
}

/// Human-readable text for an OPEN_RESULT status.
pub fn open_status_text(status: u8) -> &'static str {
    match status {
        0 => "ok",
        1 => "general failure",
        2 => "network unreachable",
        3 => "host unreachable",
        4 => "connection refused",
        5 => "timed out",
        6 => "name resolution failed",
        7 => "not allowed",
        _ => "unknown status",
    }
}

/// Parse a NOTICE payload: (code, message). An empty message is replaced by the code's
/// description, so the user always gets readable text.
pub fn parse_notice(payload: &[u8]) -> Result<(u8, String), FramingError> {
    let (code, msg) = payload.split_first().ok_or(malformed("NOTICE"))?;
    let message = String::from_utf8_lossy(msg).trim().to_string();
    if message.is_empty() {
        return Ok((*code, notice_text(*code).to_string()));
    }
    Ok((*code, message))
}

/// Default text for a NOTICE code.
pub fn notice_text(code: u8) -> &'static str {
    match code {
        notice_code::UPSTREAM_LOST => "the phone lost its mobile data connection",
        notice_code::UPSTREAM_AVAILABLE => "the phone's mobile data connection is back",
        notice_code::USAGE_WARNING => "the phone's sharing usage limit is nearly reached",
        notice_code::USAGE_LIMIT => "the phone's sharing usage limit was reached",
        notice_code::STOPPED => "sharing stopped on the phone",
        _ => "notice from the phone",
    }
}

type HmacSha256 = Hmac<Sha256>;

fn hmac(key: &[u8], parts: &[&[u8]]) -> [u8; 32] {
    let mut mac = HmacSha256::new_from_slice(key).expect("HMAC accepts any key length");
    for part in parts {
        mac.update(part);
    }
    mac.finalize().into_bytes().into()
}

/// AUTH proof (protocol §3).
pub fn auth_proof(
    secret: &[u8; 32],
    client_id: &[u8; 16],
    client_nonce: &[u8; 32],
    server_nonce: &[u8; 32],
) -> [u8; 32] {
    hmac(
        secret,
        &[b"ATether-auth-v1", client_id, client_nonce, server_nonce],
    )
}

/// 6-digit pairing code (protocol §3).
pub fn pairing_code(secret: &[u8; 32], client_nonce: &[u8; 32], server_nonce: &[u8; 32]) -> u32 {
    let mac = hmac(secret, &[b"ATether-pair-v1", client_nonce, server_nonce]);
    u32::from_be_bytes([mac[0], mac[1], mac[2], mac[3]]) % 1_000_000
}

pub fn format_pairing_code(code: u32) -> String {
    format!("{code:06}")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex(b: &[u8]) -> String {
        hex::encode(b)
    }

    #[test]
    fn frame_vectors() {
        assert_eq!(
            hex(&Frame::new(ftype::PING, 0, vec![1, 2, 3, 4]).encode()),
            "300000040000000001020304"
        );
        let open = Open {
            proto: PROTO_TCP,
            target: Target::ip("93.184.216.34".parse().unwrap(), 443),
            window: 262_144,
        };
        assert_eq!(
            hex(&open.to_frame(7).encode()),
            "1000000c0000000701015db8d82201bb00040000"
        );
        let open = Open {
            proto: PROTO_UDP,
            target: Target::domain("example.com", 53),
            window: 0,
        };
        assert_eq!(
            hex(&open.to_frame(8).encode()),
            "100000140000000802030b6578616d706c652e636f6d003500000000"
        );
        assert_eq!(
            hex(&window_frame(7, 65536).encode()),
            "130000040000000700010000"
        );
        assert_eq!(
            hex(&Frame::empty(ftype::PAD, 0).encode()),
            "7f00000000000000"
        );
    }

    #[test]
    fn open_roundtrip() {
        for target in [
            Target::ip("10.1.2.3".parse().unwrap(), 80),
            Target::ip("2001:db8::1".parse().unwrap(), 443),
            Target::domain("example.org", 8080),
        ] {
            let open = Open {
                proto: PROTO_TCP,
                target,
                window: 1234,
            };
            let frame = open.to_frame(9);
            assert_eq!(Open::parse(&frame.payload).unwrap(), open);
        }
        assert!(Open::parse(&[1, 9, 0]).is_err());
    }

    #[test]
    fn hello_roundtrip() {
        let hello = ClientHello {
            client_id: [7; 16],
            nonce: [9; 32],
            name: "pc".into(),
        };
        let (version, parsed) = ClientHello::parse(&hello.to_frame().payload).unwrap();
        assert_eq!(version, VERSION);
        assert_eq!(parsed, hello);
        let sh = ServerHello {
            version: 1,
            status: 0,
            nonce: [3; 32],
            known: true,
            caps: caps::IPV4 | caps::DNS,
            name: "Fold".into(),
        };
        assert_eq!(ServerHello::parse(&sh.to_frame().payload).unwrap(), sh);
        assert!(ServerHello::parse(b"XXXX").is_err());
    }

    #[test]
    fn auth_vectors() {
        let secret: [u8; 32] = std::array::from_fn(|i| i as u8 + 1);
        let client_id: [u8; 16] = std::array::from_fn(|i| 0xA0 + i as u8);
        let cn = [0x11; 32];
        let sn = [0x22; 32];
        assert_eq!(
            hex(&auth_proof(&secret, &client_id, &cn, &sn)),
            "e2a4ba036e5e2cccdb88dead3933e23484e39b5412c7af36061c997808a89b28"
        );
        let code = pairing_code(&secret, &cn, &sn);
        assert_eq!(format_pairing_code(code), "684906");
    }

    fn decode_all(dec: &mut Decoder) -> Vec<Frame> {
        std::iter::from_fn(|| dec.next_frame()).collect()
    }

    #[test]
    fn decoder_needs_sync_and_skips_garbage() {
        let f1 = Frame::new(ftype::PING, 0, vec![1, 2]);
        let f2 = Frame::new(ftype::DATA, 5, vec![9; 100]);
        let mut dec = Decoder::new();
        // Frames before the marker are discarded.
        dec.push(&f1.encode());
        assert!(decode_all(&mut dec).is_empty());
        let mut stream = vec![0xA7, 0x00, 0xE7, 0x13];
        stream.extend_from_slice(&SYNC);
        stream.extend_from_slice(&f1.encode());
        stream.extend_from_slice(&f2.encode());
        dec.push(&stream);
        assert_eq!(decode_all(&mut dec), vec![f1, f2]);
        assert!(dec.is_synced());
    }

    #[test]
    fn decoder_handles_byte_by_byte_input_and_split_marker() {
        let frames: Vec<Frame> = (0..5)
            .map(|i| Frame::new(ftype::DATA, i, vec![i as u8; i as usize * 37]))
            .collect();
        let mut stream = b"stale bytes\xA7\xE7".to_vec();
        stream.extend_from_slice(&SYNC);
        for f in &frames {
            stream.extend_from_slice(&f.encode());
        }
        let mut dec = Decoder::new();
        let mut out = Vec::new();
        for b in stream {
            dec.push(&[b]);
            out.extend(decode_all(&mut dec));
        }
        assert_eq!(out, frames);
    }

    #[test]
    fn decoder_resync_waits_for_new_marker() {
        let mut dec = Decoder::new();
        dec.push(&SYNC);
        dec.push(&Frame::empty(ftype::PONG, 0).encode());
        assert_eq!(decode_all(&mut dec).len(), 1);
        dec.resync();
        dec.push(&Frame::empty(ftype::PONG, 0).encode());
        assert!(decode_all(&mut dec).is_empty());
        dec.push(&SYNC);
        dec.push(&Frame::empty(ftype::PING, 0).encode());
        assert_eq!(decode_all(&mut dec)[0].ftype, ftype::PING);
    }

    #[test]
    fn usb_pad_rule() {
        let mut buf = BytesMut::from(&[0u8; 1024][..]);
        apply_usb_pad_rule(&mut buf);
        assert_eq!(buf.len(), 1032);
        let mut buf = BytesMut::from(&[0u8; 1000][..]);
        apply_usb_pad_rule(&mut buf);
        assert_eq!(buf.len(), 1000);
        let mut buf = BytesMut::new();
        apply_usb_pad_rule(&mut buf);
        assert!(buf.is_empty());
    }

    #[test]
    fn truncate_keeps_char_boundaries() {
        let s = "가".repeat(30); // 90 bytes
        let t = truncate_utf8(&s, 64);
        assert!(t.len() <= 64 && t.len().is_multiple_of(3));
    }

    #[test]
    fn empty_notice_message_gets_the_code_text() {
        assert_eq!(
            parse_notice(&[notice_code::UPSTREAM_LOST]).unwrap(),
            (1, "the phone lost its mobile data connection".to_string())
        );
        assert_eq!(
            parse_notice(b"\x05sharing stopped on the phone").unwrap(),
            (5, "sharing stopped on the phone".to_string())
        );
        assert!(parse_notice(&[]).is_err());
    }
}

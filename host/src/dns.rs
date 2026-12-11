//! DNS message helpers: question parsing, locally synthesised answers (SERVFAIL, NXDOMAIN),
//! and the optional hygiene blocklist (NFR-2).

use std::collections::HashSet;
use std::path::Path;

use anyhow::Context as _;
use bytes::Bytes;

use crate::mux::Session;

const HEADER_LEN: usize = 12;
const RCODE_SERVFAIL: u8 = 2;
const RCODE_NXDOMAIN: u8 = 3;

/// Default blocklist: connectivity probes and update/telemetry endpoints that reveal a desktop OS.
pub const DEFAULT_BLOCKLIST: &str = "\
# ATether hygiene blocklist: one domain per line; subdomains are blocked too.
# Lookups for these names get NXDOMAIN on the host and never reach the phone.
# Enable it with --blocklist. Lines starting with # are comments.

# Windows network connectivity status indicator (NCSI)
msftconnecttest.com
msftncsi.com

# Windows Update and Delivery Optimization
windowsupdate.com
update.microsoft.com
delivery.mp.microsoft.com
dsp.mp.microsoft.com
wustat.windows.com
ntservicepack.microsoft.com
do.dsp.mp.microsoft.com

# Windows telemetry
events.data.microsoft.com
vortex.data.microsoft.com
settings-win.data.microsoft.com

# macOS captive-network probe and software update
captive.apple.com
swscan.apple.com
swdist.apple.com
swcdn.apple.com
mesu.apple.com
";

/// Domains answered with NXDOMAIN locally.
#[derive(Debug, Clone, Default)]
pub struct Blocklist {
    domains: HashSet<String>,
}

impl Blocklist {
    pub fn parse(text: &str) -> Blocklist {
        let domains = text
            .lines()
            .map(|l| {
                l.split('#')
                    .next()
                    .unwrap_or("")
                    .trim()
                    .trim_end_matches('.')
                    .to_ascii_lowercase()
            })
            .filter(|l| !l.is_empty())
            .collect();
        Blocklist { domains }
    }

    /// Load the list from `path`, writing the default list there first if it does not exist.
    pub fn load_or_create(path: &Path) -> anyhow::Result<Blocklist> {
        if !path.exists() {
            if let Some(dir) = path.parent() {
                std::fs::create_dir_all(dir)?;
            }
            std::fs::write(path, DEFAULT_BLOCKLIST)
                .with_context(|| format!("writing {}", path.display()))?;
        }
        let text =
            std::fs::read_to_string(path).with_context(|| format!("reading {}", path.display()))?;
        Ok(Blocklist::parse(&text))
    }

    pub fn len(&self) -> usize {
        self.domains.len()
    }

    pub fn is_empty(&self) -> bool {
        self.domains.is_empty()
    }

    /// True if `name` or one of its parent domains is listed.
    pub fn is_blocked(&self, name: &str) -> bool {
        let name = name.trim_end_matches('.').to_ascii_lowercase();
        let mut rest = name.as_str();
        loop {
            if self.domains.contains(rest) {
                return true;
            }
            match rest.split_once('.') {
                Some((_, parent)) => rest = parent,
                None => return false,
            }
        }
    }
}

/// The first question name of a DNS message, lower-cased, without the trailing dot.
pub fn question_name(msg: &[u8]) -> Option<String> {
    if msg.len() < HEADER_LEN || u16::from_be_bytes([msg[4], msg[5]]) == 0 {
        return None;
    }
    let mut pos = HEADER_LEN;
    let mut labels = Vec::new();
    loop {
        let len = *msg.get(pos)? as usize;
        pos += 1;
        if len == 0 {
            break;
        }
        if len > 63 {
            return None; // compression is not used in questions we answer
        }
        let label = msg.get(pos..pos + len)?;
        labels.push(String::from_utf8_lossy(label).to_ascii_lowercase());
        pos += len;
    }
    Some(labels.join("."))
}

/// End offset of the question section, or `None` if the message is malformed.
fn question_end(msg: &[u8]) -> Option<usize> {
    if msg.len() < HEADER_LEN {
        return None;
    }
    let qdcount = u16::from_be_bytes([msg[4], msg[5]]);
    let mut pos = HEADER_LEN;
    for _ in 0..qdcount {
        loop {
            let len = *msg.get(pos)? as usize;
            if len & 0xC0 == 0xC0 {
                pos += 2;
                break;
            }
            pos += 1 + len;
            if len == 0 {
                break;
            }
        }
        pos += 4; // QTYPE, QCLASS
    }
    (pos <= msg.len()).then_some(pos)
}

/// A response to `query` with the given RCODE and no answers.
pub fn error_response(query: &[u8], rcode: u8) -> Option<Bytes> {
    let end = question_end(query)?;
    let mut resp = query[..end].to_vec();
    // QR = 1, keep OPCODE and RD; clear AA, TC.
    resp[2] = 0x80 | (query[2] & 0x79);
    // RA = 1, Z = 0, RCODE.
    resp[3] = 0x80 | (rcode & 0x0F);
    // ANCOUNT, NSCOUNT, ARCOUNT = 0.
    resp[6..12].fill(0);
    Some(Bytes::from(resp))
}

pub fn servfail(query: &[u8]) -> Option<Bytes> {
    error_response(query, RCODE_SERVFAIL)
}

pub fn nxdomain(query: &[u8]) -> Option<Bytes> {
    error_response(query, RCODE_NXDOMAIN)
}

/// Answer a DNS query from a host application: NXDOMAIN for blocked names, otherwise the
/// phone's answer, or SERVFAIL when the phone could not resolve it or no session is up.
pub async fn answer(
    session: Option<&Session>,
    blocklist: Option<&Blocklist>,
    query: Bytes,
) -> Option<Bytes> {
    if let (Some(list), Some(name)) = (blocklist, question_name(&query)) {
        if list.is_blocked(&name) {
            tracing::debug!("blocked lookup for {name}");
            return nxdomain(&query);
        }
    }
    match session {
        Some(s) => match s.dns_query(query.clone()).await {
            Some(resp) => Some(resp),
            None => servfail(&query),
        },
        None => servfail(&query),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A query for `name` (type A), id 0x1234, RD set.
    pub fn query(name: &str) -> Vec<u8> {
        let mut q = vec![0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0];
        for label in name.split('.') {
            q.push(label.len() as u8);
            q.extend_from_slice(label.as_bytes());
        }
        q.extend_from_slice(&[0, 0, 1, 0, 1]);
        q
    }

    #[test]
    fn parses_question_name() {
        assert_eq!(
            question_name(&query("WWW.Example.com")).as_deref(),
            Some("www.example.com")
        );
        assert_eq!(question_name(&[0; 5]), None);
    }

    #[test]
    fn synthesises_servfail_and_nxdomain() {
        let q = query("example.com");
        let r = servfail(&q).unwrap();
        assert_eq!(&r[..2], &[0x12, 0x34]);
        assert_eq!(r[2], 0x81); // QR + RD
        assert_eq!(r[3], 0x82); // RA + SERVFAIL
        assert_eq!(&r[4..6], &[0, 1]);
        assert_eq!(&r[6..12], &[0; 6]);
        assert_eq!(&r[12..], &q[12..]);
        assert_eq!(nxdomain(&q).unwrap()[3], 0x83);
        assert!(servfail(&q[..14]).is_none());
    }

    #[test]
    fn blocklist_matches_domain_and_subdomains() {
        let list = Blocklist::parse("# c\nmsftconnecttest.com\n  Example.ORG.  # trailing\n");
        assert_eq!(list.len(), 2);
        assert!(list.is_blocked("www.msftconnecttest.com"));
        assert!(list.is_blocked("msftconnecttest.com."));
        assert!(list.is_blocked("a.b.example.org"));
        assert!(!list.is_blocked("notmsftconnecttest.com"));
        assert!(!list.is_blocked("com"));
        assert!(Blocklist::parse(DEFAULT_BLOCKLIST).is_blocked("www.msftncsi.com"));
    }

    #[tokio::test]
    async fn answer_without_session_is_servfail_and_blocked_is_nxdomain() {
        let q = Bytes::from(query("example.com"));
        assert_eq!(
            answer(None, None, q.clone()).await.unwrap()[3] & 0x0F,
            RCODE_SERVFAIL
        );
        let list = Blocklist::parse("example.com");
        assert_eq!(
            answer(None, Some(&list), q).await.unwrap()[3] & 0x0F,
            RCODE_NXDOMAIN
        );
    }
}

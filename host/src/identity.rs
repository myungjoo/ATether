//! Host identity: a random client id and secret, created once and stored on disk.

use std::path::{Path, PathBuf};

use anyhow::{bail, Context as _};
use serde::{Deserialize, Serialize};

use crate::proto::{truncate_utf8, MAX_NAME_LEN};

#[derive(Clone)]
pub struct Identity {
    pub client_id: [u8; 16],
    pub secret: [u8; 32],
    /// Shown on the phone when pairing.
    pub name: String,
}

impl std::fmt::Debug for Identity {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Identity")
            .field("client_id", &hex::encode(self.client_id))
            .field("name", &self.name)
            .finish_non_exhaustive()
    }
}

#[derive(Serialize, Deserialize)]
struct IdentityFile {
    client_id: String,
    secret: String,
}

impl Identity {
    pub fn generate() -> Identity {
        let mut client_id = [0u8; 16];
        let mut secret = [0u8; 32];
        getrandom::fill(&mut client_id).expect("OS random source");
        getrandom::fill(&mut secret).expect("OS random source");
        Identity {
            client_id,
            secret,
            name: host_name(),
        }
    }

    /// Load the identity from `path`, creating it on first use.
    pub fn load_or_create(path: &Path) -> anyhow::Result<Identity> {
        if path.exists() {
            let text = std::fs::read_to_string(path)
                .with_context(|| format!("reading {}", path.display()))?;
            let file: IdentityFile = serde_json::from_str(&text)
                .with_context(|| format!("parsing {}", path.display()))?;
            let client_id = decode_fixed(&file.client_id).context("client_id")?;
            let secret = decode_fixed(&file.secret).context("secret")?;
            return Ok(Identity {
                client_id,
                secret,
                name: host_name(),
            });
        }
        let id = Identity::generate();
        if let Some(dir) = path.parent() {
            std::fs::create_dir_all(dir).with_context(|| format!("creating {}", dir.display()))?;
        }
        let file = IdentityFile {
            client_id: hex::encode(id.client_id),
            secret: hex::encode(id.secret),
        };
        write_private(path, serde_json::to_string_pretty(&file)?.as_bytes())?;
        Ok(id)
    }

    /// Short id used as the USB accessory serial string.
    pub fn short_id(&self) -> String {
        hex::encode(&self.client_id[..8])
    }
}

fn decode_fixed<const N: usize>(text: &str) -> anyhow::Result<[u8; N]> {
    let bytes = hex::decode(text.trim())?;
    match bytes.try_into() {
        Ok(arr) => Ok(arr),
        Err(v) => bail!("expected {N} bytes, found {}", Vec::<u8>::len(&v)),
    }
}

#[cfg(unix)]
fn write_private(path: &Path, data: &[u8]) -> anyhow::Result<()> {
    use std::io::Write;
    use std::os::unix::fs::OpenOptionsExt;
    let mut f = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(path)?;
    f.write_all(data)?;
    Ok(())
}

#[cfg(not(unix))]
fn write_private(path: &Path, data: &[u8]) -> anyhow::Result<()> {
    std::fs::write(path, data).with_context(|| format!("writing {}", path.display()))
}

/// The directory for ATether host files (identity, blocklist).
pub fn config_dir() -> anyhow::Result<PathBuf> {
    #[cfg(target_os = "macos")]
    {
        // Under sudo, keep the invoking user's files rather than root's.
        if let Ok(user) = std::env::var("SUDO_USER") {
            if !user.is_empty() && user != "root" {
                return Ok(PathBuf::from(format!(
                    "/Users/{user}/Library/Application Support/ATether"
                )));
            }
        }
    }
    let base = dirs::config_dir().context("no configuration directory on this system")?;
    Ok(base.join("ATether"))
}

fn host_name() -> String {
    let name = std::env::var("COMPUTERNAME")
        .ok()
        .or_else(|| {
            std::process::Command::new("hostname")
                .output()
                .ok()
                .and_then(|o| String::from_utf8(o.stdout).ok())
        })
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "ATether host".to_string());
    truncate_utf8(&name, MAX_NAME_LEN).to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn create_then_load_returns_same_identity() {
        let dir = std::env::temp_dir().join(format!("atether-id-test-{}", std::process::id()));
        let path = dir.join("identity.json");
        let _ = std::fs::remove_file(&path);
        let a = Identity::load_or_create(&path).unwrap();
        let b = Identity::load_or_create(&path).unwrap();
        assert_eq!(a.client_id, b.client_id);
        assert_eq!(a.secret, b.secret);
        assert_ne!(a.secret, [0; 32]);
        std::fs::remove_dir_all(dir).unwrap();
    }
}

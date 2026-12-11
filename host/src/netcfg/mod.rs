//! Route and DNS configuration for TUN mode. Routes `0.0.0.0/1` and `128.0.0.0/1` (plus
//! `::/1` and `8000::/1` when the phone has IPv6) win over the existing default route
//! without deleting it; DNS points at the virtual resolver on the TUN interface.
//! Applied while a session is up and removed when it ends.

#[cfg(target_os = "macos")]
mod macos;
#[cfg(windows)]
mod windows;

use std::process::Command;

#[cfg(target_os = "macos")]
use macos as platform;
#[cfg(windows)]
use windows as platform;

pub const ROUTES_V4: [&str; 2] = ["0.0.0.0/1", "128.0.0.0/1"];
pub const ROUTES_V6: [&str; 2] = ["::/1", "8000::/1"];

pub struct NetConfig {
    if_name: String,
    #[cfg_attr(not(windows), allow(dead_code))]
    if_index: u32,
    applied: Option<bool>,
}

impl NetConfig {
    pub fn new(if_name: String, if_index: u32) -> NetConfig {
        NetConfig {
            if_name,
            if_index,
            applied: None,
        }
    }

    /// Route all traffic and DNS through the TUN interface.
    pub fn up(&mut self, ipv6: bool) -> anyhow::Result<()> {
        self.down();
        self.applied = Some(ipv6);
        #[cfg(any(windows, target_os = "macos"))]
        {
            platform::up(self, ipv6)
        }
        #[cfg(not(any(windows, target_os = "macos")))]
        {
            anyhow::bail!("TUN mode is supported on Windows and macOS only")
        }
    }

    /// Undo `up`. Errors are logged, not returned: this also runs during shutdown.
    pub fn down(&mut self) {
        if let Some(_ipv6) = self.applied.take() {
            #[cfg(any(windows, target_os = "macos"))]
            platform::down(self, _ipv6);
        }
    }
}

impl Drop for NetConfig {
    fn drop(&mut self) {
        self.down();
    }
}

/// Run a configuration command; a non-zero exit becomes an error with its output.
fn run(program: &str, args: &[&str], stdin: Option<&str>) -> anyhow::Result<()> {
    use std::io::Write;
    use std::process::Stdio;

    let mut cmd = Command::new(program);
    cmd.args(args).stdout(Stdio::piped()).stderr(Stdio::piped());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    if stdin.is_some() {
        cmd.stdin(Stdio::piped());
    }
    let mut child = cmd.spawn()?;
    if let (Some(input), Some(mut pipe)) = (stdin, child.stdin.take()) {
        pipe.write_all(input.as_bytes())?;
    }
    let out = child.wait_with_output()?;
    tracing::debug!("{program} {}: {}", args.join(" "), out.status);
    if !out.status.success() {
        let text = String::from_utf8_lossy(if out.stderr.is_empty() {
            &out.stdout
        } else {
            &out.stderr
        });
        anyhow::bail!("{program} {} failed: {}", args.join(" "), text.trim());
    }
    Ok(())
}

/// Like `run`, but only logs failures.
#[cfg_attr(not(any(windows, target_os = "macos")), allow(dead_code))]
fn run_logged(program: &str, args: &[&str], stdin: Option<&str>) {
    if let Err(e) = run(program, args, stdin) {
        tracing::warn!("{e:#}");
    }
}

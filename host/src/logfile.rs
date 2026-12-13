//! The log on disk: plain text in `<name>.log`, gzip-compressed segments once that is full, and a
//! limit on the total size. The Android app keeps its log the same way (`LogFiles`).

use std::collections::{HashMap, VecDeque};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use flate2::write::GzEncoder;
use flate2::Compression;

/// Limits used by `atether`.
pub const MAX_BYTES: u64 = 2 * 1024 * 1024;
pub const SEGMENT_BYTES: u64 = 256 * 1024;

/// Of messages that differ only in their digits, this many pass per [`REPEAT_WINDOW`].
const REPEAT_BURST: u32 = 5;
const REPEAT_WINDOW: Duration = Duration::from_secs(60);

pub struct LogFile {
    dir: PathBuf,
    name: String,
    max_bytes: u64,
    segment_bytes: u64,
    out: Option<File>,
    size: u64,
    repeats: RepeatFilter,
}

impl LogFile {
    pub fn new(dir: &Path, name: &str, max_bytes: u64, segment_bytes: u64) -> LogFile {
        LogFile {
            dir: dir.to_path_buf(),
            name: name.to_string(),
            max_bytes,
            segment_bytes,
            out: None,
            size: 0,
            repeats: RepeatFilter::default(),
        }
    }

    fn current(&self) -> PathBuf {
        self.dir.join(format!("{}.log", self.name))
    }

    fn append(&mut self, data: &[u8]) -> io::Result<()> {
        if self.out.is_none() {
            fs::create_dir_all(&self.dir)?;
            let f = OpenOptions::new()
                .create(true)
                .append(true)
                .open(self.current())?;
            self.size = f.metadata()?.len();
            self.out = Some(f);
        }
        if let Some(f) = self.out.as_mut() {
            f.write_all(data)?;
        }
        self.size += data.len() as u64;
        if self.size >= self.segment_bytes {
            self.out = None;
            self.rotate()?;
        }
        Ok(())
    }

    fn rotate(&self) -> io::Result<()> {
        let number = self.segments()?.last().map_or(0, |(n, _)| *n) + 1;
        let tmp = self.dir.join(format!("{}.tmp", self.name));
        let mut text = Vec::new();
        File::open(self.current())?.read_to_end(&mut text)?;
        let mut gz = GzEncoder::new(File::create(&tmp)?, Compression::default());
        gz.write_all(&text)?;
        gz.finish()?;
        fs::rename(
            &tmp,
            self.dir.join(format!("{}-{number:08}.log.gz", self.name)),
        )?;
        fs::remove_file(self.current())?;
        let segments = self.segments()?;
        let sizes: Vec<u64> = segments
            .iter()
            .map(|(_, p)| fs::metadata(p).map_or(0, |m| m.len()))
            .collect();
        let mut total: u64 = sizes.iter().sum();
        for ((_, path), size) in segments.iter().zip(sizes) {
            if total <= self.max_bytes.saturating_sub(self.segment_bytes) {
                break;
            }
            fs::remove_file(path)?;
            total -= size;
        }
        Ok(())
    }

    /// Compressed segments, oldest first.
    fn segments(&self) -> io::Result<Vec<(u32, PathBuf)>> {
        let prefix = format!("{}-", self.name);
        let mut found = Vec::new();
        for entry in fs::read_dir(&self.dir)? {
            let path = entry?.path();
            let number = path.file_name().and_then(|n| n.to_str()).and_then(|n| {
                n.strip_prefix(&prefix)?
                    .strip_suffix(".log.gz")?
                    .parse()
                    .ok()
            });
            if let Some(n) = number {
                found.push((n, path));
            }
        }
        found.sort();
        Ok(found)
    }
}

/// Takes one whole log line per call, as `tracing_subscriber::fmt` writes them. Disk errors lose
/// lines but are not reported: there is nowhere better to report them to.
impl Write for LogFile {
    fn write(&mut self, line: &[u8]) -> io::Result<usize> {
        let text = String::from_utf8_lossy(line);
        let keep = self.repeats.filter(text.trim_end(), Instant::now());
        for l in keep {
            if self.append(format!("{l}\n").as_bytes()).is_err() {
                self.out = None;
            }
        }
        Ok(line.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

/// Keeps a message that repeats from flooding the log: the surplus is counted and reported in one
/// line afterwards.
#[derive(Default)]
struct RepeatFilter {
    seen: HashMap<String, Seen>,
    /// Keys of `seen` in order of the start of their window.
    order: VecDeque<String>,
}

struct Seen {
    since: Instant,
    count: u32,
    last: String,
}

impl RepeatFilter {
    /// The lines to write for `line`, the reports of ended windows first.
    fn filter(&mut self, line: &str, now: Instant) -> Vec<String> {
        let mut lines = Vec::new();
        while let Some(s) = self.order.front().and_then(|k| self.seen.get(k)) {
            if now.duration_since(s.since) < REPEAT_WINDOW {
                break;
            }
            if s.count > REPEAT_BURST {
                let surplus = s.count - REPEAT_BURST;
                lines.push(format!("{} ({surplus} more like this)", s.last));
            }
            if let Some(k) = self.order.pop_front() {
                self.seen.remove(&k);
            }
        }
        // Timestamps differ only in digits, too.
        let mut key = String::with_capacity(line.len());
        for c in line.chars() {
            if !c.is_ascii_digit() {
                key.push(c);
            } else if !key.ends_with('#') {
                key.push('#');
            }
        }
        let s = self.seen.entry(key.clone()).or_insert_with(|| {
            self.order.push_back(key);
            Seen {
                since: now,
                count: 0,
                last: String::new(),
            }
        });
        s.count += 1;
        s.last = line.to_string();
        if s.count <= REPEAT_BURST {
            lines.push(line.to_string());
        }
        lines
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::read::GzDecoder;

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("atether-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        dir
    }

    fn lines(log: &LogFile) -> Vec<String> {
        let mut text = String::new();
        for (_, p) in log.segments().unwrap() {
            GzDecoder::new(File::open(p).unwrap())
                .read_to_string(&mut text)
                .unwrap();
        }
        text += &fs::read_to_string(log.current()).unwrap_or_default();
        text.lines().map(str::to_string).collect()
    }

    #[test]
    fn stays_within_its_limit_and_keeps_the_newest_lines() {
        let dir = temp_dir("log-limit");
        let mut x = 1u64; // digits that compress badly, so old segments must go
        let all: Vec<String> = (0..5000)
            .map(|i| {
                x = x
                    .wrapping_mul(6364136223846793005)
                    .wrapping_add(1442695040888963407);
                format!("{i} {x}")
            })
            .collect();
        let mut log = LogFile::new(&dir, "t", 20_000, 4_000);
        for (i, l) in all.iter().enumerate() {
            if i == 2500 {
                log = LogFile::new(&dir, "t", 20_000, 4_000); // a restart
            }
            log.append(format!("{l}\n").as_bytes()).unwrap();
        }
        let used: u64 = fs::read_dir(&dir)
            .unwrap()
            .map(|e| e.unwrap().metadata().unwrap().len())
            .sum();
        assert!((10_000..=20_000).contains(&used), "{used} bytes");
        let kept = lines(&log);
        assert!(kept.len() > 300);
        assert_eq!(kept, all[all.len() - kept.len()..]);
        drop(log);
        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn counts_repeated_messages() {
        let mut f = RepeatFilter::default();
        let t = Instant::now();
        let out: Vec<String> = (1..=100)
            .flat_map(|i| f.filter(&format!("12:00:{i} read failed"), t))
            .collect();
        assert_eq!(out.len(), 5);
        assert_eq!(f.filter("other", t), ["other"]);
        assert_eq!(
            f.filter("12:01:07 read failed", t + REPEAT_WINDOW),
            [
                "12:00:100 read failed (95 more like this)",
                "12:01:07 read failed"
            ]
        );
    }
}

use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::LazyLock;
use std::time::Duration;

use regex::Regex;
use reqwest::blocking::Client;
use reqwest::redirect::Policy;
use sha2::{Digest, Sha256};
use url::Url;

const BUFFER_SIZE: usize = 64 * 1024;

static CONTENT_RANGE_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)^\s*bytes\s+(\d+)-(\d+)/(\d+|\*)\s*$").expect("valid regex"));

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DownloadError {
    Http { message: String, retryable: bool },
    Io(String),
    Cancelled,
}

impl DownloadError {
    pub fn message(&self) -> &str {
        match self {
            Self::Http { message, .. } => message,
            Self::Io(message) => message,
            Self::Cancelled => "Cancelled",
        }
    }

    pub fn retryable(&self) -> bool {
        match self {
            Self::Http { retryable, .. } => *retryable,
            Self::Io(_) => true,
            Self::Cancelled => false,
        }
    }
}

impl From<std::io::Error> for DownloadError {
    fn from(e: std::io::Error) -> Self {
        Self::Io(e.to_string())
    }
}

pub fn validator_file(part: &Path) -> PathBuf {
    let mut os = part.as_os_str().to_os_string();
    os.push(".etag");
    PathBuf::from(os)
}

pub fn delete_part(part: &Path) {
    let _ = fs::remove_file(part);
    let _ = fs::remove_file(validator_file(part));
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct ContentRange {
    start: u64,
    end: u64,
    total: Option<u64>,
}

fn parse_content_range(header: Option<&str>) -> Option<ContentRange> {
    let caps = CONTENT_RANGE_RE.captures(header?)?;
    let start = caps.get(1)?.as_str().parse::<u64>().ok()?;
    let end = caps.get(2)?.as_str().parse::<u64>().ok()?;
    let total_str = caps.get(3)?.as_str();
    let total = if total_str == "*" {
        None
    } else {
        Some(total_str.parse::<u64>().ok()?)
    };
    if start > end {
        return None;
    }
    if let Some(t) = total {
        if end >= t {
            return None;
        }
    }
    Some(ContentRange { start, end, total })
}

pub struct ResumableFetch {
    client: Client,
    no_redirect_client: Client,
}

impl Default for ResumableFetch {
    fn default() -> Self {
        Self::new()
    }
}

impl ResumableFetch {
    pub fn new() -> Self {
        let client = Client::builder()
            .connect_timeout(Duration::from_secs(30))
            .build()
            .unwrap_or_else(|_| Client::new());
        let no_redirect_client = Client::builder()
            .connect_timeout(Duration::from_secs(30))
            .redirect(Policy::none())
            .build()
            .unwrap_or_else(|_| Client::new());
        Self {
            client,
            no_redirect_client,
        }
    }

    pub fn fetch(
        &self,
        url: &str,
        part: &Path,
        headers: &HashMap<String, String>,
        cancel: &AtomicBool,
        on_progress: &dyn Fn(u64, Option<u64>),
    ) -> Result<Option<u64>, DownloadError> {
        if let Some(parent) = part.parent() {
            fs::create_dir_all(parent)?;
        }
        let mut resume_from = if part.is_file() {
            part.metadata().map(|m| m.len()).unwrap_or(0)
        } else {
            0
        };
        let validator = validator_file(part);

        for attempt in 0..=1 {
            if cancel.load(Ordering::Acquire) {
                return Err(DownloadError::Cancelled);
            }
            let mut req = self.client.get(url);
            for (k, v) in headers {
                req = req.header(k.as_str(), v.as_str());
            }
            if resume_from > 0 {
                req = req.header("Range", format!("bytes={resume_from}-"));
                if let Ok(etag) = fs::read_to_string(&validator) {
                    req = req.header("If-Range", etag);
                }
            }

            let mut resp = req.send().map_err(|e| {
                if cancel.load(Ordering::Acquire) {
                    DownloadError::Cancelled
                } else {
                    DownloadError::Io(e.to_string())
                }
            })?;

            let code = resp.status().as_u16();
            if code == 416 && resume_from > 0 && attempt == 0 {
                delete_part(part);
                resume_from = 0;
                continue;
            }
            if !resp.status().is_success() {
                return Err(DownloadError::Http {
                    message: format!("HTTP {code}"),
                    retryable: code >= 500 || code == 429,
                });
            }

            let is_partial = code == 206;
            let cr_header = resp
                .headers()
                .get(reqwest::header::CONTENT_RANGE)
                .and_then(|v| v.to_str().ok())
                .map(str::to_string);
            let range = if is_partial {
                parse_content_range(cr_header.as_deref())
            } else {
                None
            };
            if is_partial && range.is_none_or(|r| r.start != resume_from) {
                delete_part(part);
                if attempt == 0 && resume_from > 0 {
                    resume_from = 0;
                    continue;
                }
                return Err(DownloadError::Http {
                    message: format!(
                        "Invalid Content-Range: {}",
                        cr_header.as_deref().unwrap_or("null")
                    ),
                    retryable: true,
                });
            }

            let append = is_partial && resume_from > 0;
            let content_length = resp.content_length().filter(|&c| c > 0);
            let total = if is_partial {
                range.and_then(|r| r.total.or_else(|| content_length.map(|c| resume_from + c)))
            } else {
                content_length
            };

            if !append {
                let etag = resp
                    .headers()
                    .get(reqwest::header::ETAG)
                    .and_then(|v| v.to_str().ok())
                    .filter(|s| !s.starts_with("W/"));
                let last_mod = resp
                    .headers()
                    .get(reqwest::header::LAST_MODIFIED)
                    .and_then(|v| v.to_str().ok());
                if let Some(v) = etag.or(last_mod) {
                    let _ = fs::write(&validator, v);
                } else {
                    let _ = fs::remove_file(&validator);
                }
            }

            let mut written = if append { resume_from } else { 0 };
            on_progress(written, total);

            let mut output = OpenOptions::new()
                .create(true)
                .write(true)
                .append(append)
                .truncate(!append)
                .open(part)?;

            let mut buf = vec![0u8; BUFFER_SIZE];
            loop {
                if cancel.load(Ordering::Acquire) {
                    return Err(DownloadError::Cancelled);
                }
                let n = match resp.read(&mut buf) {
                    Ok(0) => break,
                    Ok(n) => n,
                    Err(e) => {
                        if cancel.load(Ordering::Acquire) {
                            return Err(DownloadError::Cancelled);
                        }
                        return Err(DownloadError::Io(e.to_string()));
                    }
                };
                output.write_all(&buf[..n])?;
                written += n as u64;
                on_progress(written, total);
            }
            output.flush()?;

            if let Some(t) = total {
                if written != t {
                    return Err(DownloadError::Http {
                        message: "Download incomplete".into(),
                        retryable: true,
                    });
                }
            }
            return Ok(total);
        }

        Err(DownloadError::Http {
            message: "HTTP 416".into(),
            retryable: true,
        })
    }

    /// The file's size from a HEAD request (redirects followed), or None if the server doesn't say or fails.
    pub fn probe_size(&self, url: &str, headers: &HashMap<String, String>) -> Option<u64> {
        let mut current = Url::parse(url).ok()?;
        let initial_host = current.host_str().map(str::to_string);
        let mut linked_sizes: Vec<u64> = Vec::new();

        for _ in 0..10 {
            let mut req = self.no_redirect_client.head(current.clone());
            let same_host = current.host_str() == initial_host.as_deref();
            for (k, v) in headers {
                if !same_host && k.eq_ignore_ascii_case("authorization") {
                    continue;
                }
                req = req.header(k.as_str(), v.as_str());
            }
            let resp = req.send().ok()?;
            if let Some(linked) = resp
                .headers()
                .get("X-Linked-Size")
                .and_then(|v| v.to_str().ok())
                .and_then(|s| s.parse::<u64>().ok())
                .filter(|&n| n > 0)
            {
                linked_sizes.push(linked);
            }

            if resp.status().is_redirection() {
                let loc = resp
                    .headers()
                    .get(reqwest::header::LOCATION)
                    .and_then(|v| v.to_str().ok())?;
                current = current.join(loc).ok()?;
                continue;
            }

            if !resp.status().is_success() {
                return None;
            }

            let content_len = resp
                .headers()
                .get(reqwest::header::CONTENT_LENGTH)
                .and_then(|v| v.to_str().ok())
                .and_then(|s| s.parse::<u64>().ok())
                .filter(|&n| n > 0);

            return content_len.or_else(|| linked_sizes.into_iter().next_back());
        }
        None
    }
}

pub fn sha256_file(path: &Path, cancel: &AtomicBool) -> Result<String, DownloadError> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; BUFFER_SIZE];
    loop {
        if cancel.load(Ordering::Acquire) {
            return Err(DownloadError::Cancelled);
        }
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    let digest = hasher.finalize();
    Ok(digest.iter().map(|b| format!("{b:02x}")).collect())
}

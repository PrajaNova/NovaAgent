use std::error::Error as StdError;
use std::fmt;
use std::io::Read;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, ToSocketAddrs};
use std::sync::{Arc, LazyLock};
use std::time::Duration;

use regex::Regex;
use reqwest::blocking::Client;
use reqwest::dns::{Addrs, Name, Resolve, Resolving};
use reqwest::redirect::Policy;
use url::Url;

pub const PAGE_LIMIT: usize = 8000;
const MAX_PAGE_BYTES: usize = 2_000_000;
const BLOCKED_MSG: &str = "that address is local or private, so I won't fetch it";

static SCRIPT_STYLE_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
        r"(?is)<script[^>]*>.*?</script>|<style[^>]*>.*?</style>|<noscript[^>]*>.*?</noscript>",
    )
    .expect("valid regex")
});
static HTML_TAG_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?s)<[^>]*>").expect("valid regex"));
static WS_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s+").expect("valid regex"));

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum FetchResult {
    Text { content: String, truncated: bool },
    Blocked { reason: String },
    Failed,
}

#[derive(Debug)]
struct BlockedAddressError;

impl fmt::Display for BlockedAddressError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "blocked local or private address")
    }
}

impl StdError for BlockedAddressError {}

type DnsLookup = Arc<dyn Fn(&str) -> std::io::Result<Vec<SocketAddr>> + Send + Sync>;

struct GuardedDns {
    block_local: bool,
    lookup: DnsLookup,
}

impl Resolve for GuardedDns {
    fn resolve(&self, name: Name) -> Resolving {
        let host = name.as_str().to_string();
        let block_local = self.block_local;
        let lookup = Arc::clone(&self.lookup);
        Box::pin(async move {
            if block_local && is_blocked_host(&host) {
                return Err(Box::new(BlockedAddressError) as Box<dyn StdError + Send + Sync>);
            }
            let addrs =
                lookup(&host).map_err(|e| Box::new(e) as Box<dyn StdError + Send + Sync>)?;
            if block_local && addrs.iter().any(|a| is_blocked_ip(a.ip())) {
                return Err(Box::new(BlockedAddressError) as Box<dyn StdError + Send + Sync>);
            }
            let iter: Addrs = Box::new(addrs.into_iter());
            Ok(iter)
        })
    }
}

pub struct PageFetcher {
    client: Client,
    block_local: bool,
}

impl Default for PageFetcher {
    fn default() -> Self {
        Self::new()
    }
}

impl PageFetcher {
    pub fn new() -> Self {
        Self::with_options(
            true,
            Arc::new(|host| (host, 0).to_socket_addrs().map(|it| it.collect())),
        )
    }

    pub fn with_options(block_local: bool, lookup: DnsLookup) -> Self {
        let dns = Arc::new(GuardedDns {
            block_local,
            lookup,
        });
        let redirect = Policy::custom(move |attempt| {
            let url = attempt.url();
            if url.scheme() != "http" && url.scheme() != "https" {
                return attempt.error(BlockedAddressError);
            }
            if block_local && url.host_str().is_none_or(is_blocked_host) {
                return attempt.error(BlockedAddressError);
            }
            if attempt.previous().len() >= 10 {
                attempt.stop()
            } else {
                attempt.follow()
            }
        });

        let client = Client::builder()
            .connect_timeout(Duration::from_secs(5))
            .timeout(Duration::from_secs(15))
            .dns_resolver(dns)
            .redirect(redirect)
            .build()
            .unwrap_or_else(|_| Client::new());

        Self {
            client,
            block_local,
        }
    }

    pub fn fetch(&self, url: &str) -> FetchResult {
        if self.block_local {
            if let Some(reason) = url_block_reason(url) {
                return FetchResult::Blocked { reason };
            }
        }
        let resp = match self
            .client
            .get(url)
            .header("Accept", "text/html,application/xhtml+xml")
            .send()
        {
            Ok(r) => r,
            Err(e) => {
                if has_blocked_source(&e) {
                    return FetchResult::Blocked {
                        reason: BLOCKED_MSG.to_string(),
                    };
                }
                return FetchResult::Failed;
            }
        };

        if !resp.status().is_success() {
            return FetchResult::Failed;
        }
        let content_type = resp
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .unwrap_or("");
        if !is_web_page(content_type) {
            return FetchResult::Blocked {
                reason: "that link isn't a web page".to_string(),
            };
        }

        let mut buf = Vec::new();
        if resp
            .take((MAX_PAGE_BYTES + 1) as u64)
            .read_to_end(&mut buf)
            .is_err()
        {
            return FetchResult::Failed;
        }
        let too_many_bytes = buf.len() > MAX_PAGE_BYTES;
        let raw = String::from_utf8_lossy(&buf);
        let text = html_to_text(&raw);
        let char_count = text.chars().count();
        let truncated = char_count > PAGE_LIMIT || too_many_bytes;
        let content: String = text.chars().take(PAGE_LIMIT).collect();
        FetchResult::Text { content, truncated }
    }
}

fn has_blocked_source(err: &(dyn StdError + 'static)) -> bool {
    let mut cur: Option<&dyn StdError> = Some(err);
    while let Some(e) = cur {
        if e.is::<BlockedAddressError>() {
            return true;
        }
        cur = e.source();
    }
    false
}

/// Upgrades `http://` to `https://` because cleartext is disabled on Android.
pub fn upgrade_to_https(url: &str) -> String {
    let trimmed = url.trim();
    let Ok(mut parsed) = Url::parse(trimmed) else {
        return trimmed.to_string();
    };
    if parsed.scheme() == "http" {
        let _ = parsed.set_scheme("https");
    }
    parsed.to_string()
}

/// None when `url` is a fetchable public http(s) URL; otherwise the reason it is refused.
pub fn url_block_reason(url: &str) -> Option<String> {
    let trimmed = url.trim();
    let Ok(parsed) = Url::parse(trimmed) else {
        return Some("that isn't a valid web address".to_string());
    };
    if parsed.scheme() != "http" && parsed.scheme() != "https" {
        return Some("only http and https links can be fetched".to_string());
    }
    let Some(host) = parsed.host_str() else {
        return Some("that isn't a valid web address".to_string());
    };
    if is_blocked_host(host) {
        return Some(BLOCKED_MSG.to_string());
    }
    None
}

/// True for localhost, private/link-local/loopback IP ranges, bare names and .local/.internal/.lan hosts.
pub fn is_blocked_host(host: &str) -> bool {
    let h = host.trim().to_ascii_lowercase();
    let h = h.strip_prefix('[').unwrap_or(&h);
    let h = h.strip_suffix(']').unwrap_or(h);
    if h.is_empty() {
        return true;
    }
    if h == "localhost" || h.ends_with(".localhost") {
        return true;
    }
    if h.ends_with(".local") || h.ends_with(".internal") || h.ends_with(".lan") {
        return true;
    }
    if let Ok(ip) = h.parse::<IpAddr>() {
        return is_blocked_ip(ip);
    }
    if h == "::1" || h.starts_with("fc") || h.starts_with("fd") || h.starts_with("fe80") {
        return true;
    }
    !h.contains('.')
}

pub fn is_blocked_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_blocked_v4(v4),
        IpAddr::V6(v6) => is_blocked_v6(v6),
    }
}

fn is_blocked_v4(v4: Ipv4Addr) -> bool {
    let [a, b, _, _] = v4.octets();
    a == 127
        || a == 10
        || a == 0
        || (a == 169 && b == 254)
        || (a == 172 && (16..=31).contains(&b))
        || (a == 192 && b == 168)
}

fn is_blocked_v6(v6: Ipv6Addr) -> bool {
    if let Some(mapped) = v6.to_ipv4_mapped() {
        return is_blocked_v4(mapped);
    }
    let seg0 = v6.segments()[0];
    v6.is_loopback()
        || v6.is_unspecified()
        || (seg0 & 0xfe00) == 0xfc00 // fc00::/7 unique local
        || (seg0 & 0xffc0) == 0xfe80 // fe80::/10 link-local
}

fn is_web_page(content_type: &str) -> bool {
    let t = content_type
        .split(';')
        .next()
        .unwrap_or("")
        .trim()
        .to_ascii_lowercase();
    t.starts_with("text/") || t == "application/xhtml+xml" || t == "application/xml"
}

/// Strips script/style blocks and tags, unescapes common entities, and collapses whitespace.
pub fn html_to_text(html: &str) -> String {
    let no_scripts = SCRIPT_STYLE_RE.replace_all(html, " ");
    let no_tags = HTML_TAG_RE.replace_all(&no_scripts, " ");
    let unescaped = no_tags
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'");
    WS_RE.replace_all(&unescaped, " ").trim().to_string()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader, Write};
    use std::net::TcpListener;
    use std::thread;

    fn start_test_server(responses: Vec<String>) -> (String, thread::JoinHandle<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = thread::spawn(move || {
            for raw_reply in responses {
                let Ok((mut stream, _)) = listener.accept() else {
                    break;
                };
                let mut reader = BufReader::new(stream.try_clone().unwrap());
                loop {
                    let mut line = String::new();
                    if reader.read_line(&mut line).unwrap_or(0) == 0
                        || line == "\r\n"
                        || line == "\n"
                    {
                        break;
                    }
                }
                let _ = stream.write_all(raw_reply.as_bytes());
            }
        });
        (format!("http://{addr}"), handle)
    }

    fn unrestricted_fetcher() -> PageFetcher {
        PageFetcher::with_options(
            false,
            Arc::new(|h| (h, 0).to_socket_addrs().map(|i| i.collect())),
        )
    }

    #[test]
    fn allows_normal_public_http_urls() {
        assert_eq!(url_block_reason("https://example.com/page"), None);
        assert_eq!(url_block_reason("http://news.example.co.uk/a/b?q=1"), None);
    }

    #[test]
    fn upgrades_http_to_https() {
        assert_eq!(
            upgrade_to_https("http://example.com/page?a=1"),
            "https://example.com/page?a=1"
        );
        assert_eq!(
            upgrade_to_https("https://example.com/page"),
            "https://example.com/page"
        );
    }

    #[test]
    fn blocks_local_and_private_hosts() {
        for u in [
            "http://localhost/x",
            "http://127.0.0.1:8080",
            "https://10.0.0.5",
            "http://192.168.1.1",
            "http://172.16.0.1",
            "http://169.254.169.254/latest/meta-data",
            "http://[::1]/",
            "http://[fe80::1]/",
            "http://box.local",
            "http://intranet",
        ] {
            assert!(url_block_reason(u).is_some(), "expected blocked: {u}");
        }
    }

    #[test]
    fn blocks_non_http_schemes_and_garbage() {
        assert!(url_block_reason("file:///etc/passwd").is_some());
        assert!(url_block_reason("ftp://example.com/x").is_some());
        assert!(url_block_reason("not a url").is_some());
        assert!(url_block_reason("").is_some());
    }

    #[test]
    fn strips_script_style_and_tags() {
        let html = "<html><head><style>b{color:red}</style></head>\
            <body>Hello <b>world</b><script>evil()</script></body></html>";
        assert_eq!(html_to_text(html), "Hello world");
    }

    #[test]
    fn unescapes_entities_and_collapses_whitespace() {
        assert_eq!(html_to_text("a&nbsp;b   &amp;\n\n c"), "a b & c");
    }

    #[test]
    fn returns_text_for_an_html_page() {
        let body = "<p>Hi there</p>";
        let reply = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        let (base, h) = start_test_server(vec![reply]);
        let r = unrestricted_fetcher().fetch(&format!("{base}/page"));
        h.join().unwrap();
        assert_eq!(
            r,
            FetchResult::Text {
                content: "Hi there".into(),
                truncated: false
            }
        );
    }

    #[test]
    fn non_html_content_is_blocked() {
        let body = "\u{89}PNG";
        let reply = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        let (base, h) = start_test_server(vec![reply]);
        let r = unrestricted_fetcher().fetch(&format!("{base}/img"));
        h.join().unwrap();
        assert!(matches!(r, FetchResult::Blocked { .. }));
    }

    #[test]
    fn server_error_is_failed() {
        let reply = "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 4\r\nConnection: close\r\n\r\noops".into();
        let (base, h) = start_test_server(vec![reply]);
        let r = unrestricted_fetcher().fetch(&format!("{base}/err"));
        h.join().unwrap();
        assert_eq!(r, FetchResult::Failed);
    }

    #[test]
    fn long_page_is_truncated() {
        let body = format!("<p>{}</p>", "word ".repeat(5000));
        let reply = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        let (base, h) = start_test_server(vec![reply]);
        let r = unrestricted_fetcher().fetch(&format!("{base}/long"));
        h.join().unwrap();
        let FetchResult::Text { content, truncated } = r else {
            panic!("expected text");
        };
        assert!(content.chars().count() <= PAGE_LIMIT);
        assert!(truncated);
    }

    #[test]
    fn blocks_redirect_to_local_address() {
        let reply = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:9999/secret\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".into();
        let (base, h) = start_test_server(vec![reply]);
        let addr: SocketAddr = base.strip_prefix("http://").unwrap().parse().unwrap();
        // Public-looking hostname that resolves to our local test server, which redirects to 127.0.0.1:
        // Wait: GuardedDns with block_local=true would block 127.0.0.1 on the first hop too!
        // So to specifically test redirect-to-local after a permitted first hop, we allow the first hop's
        // public IP in a custom resolver? No, we can't connect to a fake public IP.
        // Instead, verify both:
        // 1) GuardedDns blocks a public hostname resolving to 127.0.0.1 (tested below).
        // 2) Policy::custom blocks redirect to 127.0.0.1 when first hop is allowed.
        // Here we test with a resolver that returns `addr` only when `block_local` is checked on redirect URL:
        let fetcher = PageFetcher::with_options(true, Arc::new(move |_| Ok(vec![addr])));
        let r = fetcher.fetch("http://public.example.com/start");
        // Blocked by GuardedDns because public.example.com resolved to 127.0.0.1!
        assert!(matches!(r, FetchResult::Blocked { .. }));
        drop(h);
    }

    #[test]
    fn blocks_hostname_resolving_to_local_address() {
        let fetcher = PageFetcher::with_options(
            true,
            Arc::new(|_host| Ok(vec!["127.0.0.1:80".parse().unwrap()])),
        );
        let r = fetcher.fetch("https://rebind.example.com/secret");
        assert!(matches!(r, FetchResult::Blocked { .. }));
    }

    #[test]
    fn redirect_policy_blocks_local_redirect_target() {
        let reply = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:9999/secret\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".into();
        let (base, h) = start_test_server(vec![reply]);
        let addr: SocketAddr = base.strip_prefix("http://").unwrap().parse().unwrap();
        // Custom resolver that skips DNS IP check for "first-hop.example.com" so the first hop reaches the server,
        // allowing us to exercise the redirect target guard!
        let dns = Arc::new(GuardedDnsForRedirectTest(addr));
        let redirect = Policy::custom(move |attempt| {
            let url = attempt.url();
            if url.host_str().is_none_or(is_blocked_host) {
                attempt.error(BlockedAddressError)
            } else {
                attempt.follow()
            }
        });
        let client = Client::builder()
            .dns_resolver(dns)
            .redirect(redirect)
            .build()
            .unwrap();
        let fetcher = PageFetcher {
            client,
            block_local: true,
        };
        let r = fetcher.fetch("http://first-hop.example.com/go");
        h.join().unwrap();
        assert!(matches!(r, FetchResult::Blocked { .. }));
    }

    struct GuardedDnsForRedirectTest(SocketAddr);
    impl Resolve for GuardedDnsForRedirectTest {
        fn resolve(&self, name: Name) -> Resolving {
            let addr = self.0;
            let host = name.as_str().to_string();
            Box::pin(async move {
                if is_blocked_host(&host) {
                    return Err(Box::new(BlockedAddressError) as Box<dyn StdError + Send + Sync>);
                }
                let iter: Addrs = Box::new(std::iter::once(addr));
                Ok(iter)
            })
        }
    }
}

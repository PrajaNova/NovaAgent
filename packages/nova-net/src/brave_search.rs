use std::sync::LazyLock;
use std::time::Duration;

use regex::Regex;
use reqwest::blocking::Client;
use serde::Deserialize;
use url::Url;

pub const MAX_RESULTS: usize = 4;
pub const MAX_SNIPPET: usize = 300;
pub const DEFAULT_ENDPOINT: &str = "https://api.search.brave.com/res/v1/web/search";

static TAG_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"<[^>]*>").expect("valid regex"));
static WHITESPACE_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s+").expect("valid regex"));

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WebHit {
    pub title: String,
    pub url: String,
    pub snippet: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SearchResult {
    Hits(Vec<WebHit>),
    None,
    NotConfigured,
}

#[derive(Debug, Deserialize)]
struct BraveResponse {
    web: Option<BraveWeb>,
}

#[derive(Debug, Deserialize)]
struct BraveWeb {
    #[serde(default)]
    results: Vec<BraveHit>,
}

#[derive(Debug, Deserialize)]
struct BraveHit {
    #[serde(default)]
    title: String,
    #[serde(default)]
    url: String,
    #[serde(default)]
    description: String,
}

pub struct BraveSearch {
    client: Client,
    endpoint: String,
}

impl Default for BraveSearch {
    fn default() -> Self {
        Self::new(DEFAULT_ENDPOINT)
    }
}

impl BraveSearch {
    pub fn new(endpoint: impl Into<String>) -> Self {
        let client = Client::builder()
            .connect_timeout(Duration::from_secs(5))
            .timeout(Duration::from_secs(12))
            .build()
            .unwrap_or_else(|_| Client::new());
        Self {
            client,
            endpoint: endpoint.into(),
        }
    }

    pub fn search(&self, token: &str, query: &str) -> SearchResult {
        if token.trim().is_empty() {
            return SearchResult::NotConfigured;
        }
        let Ok(mut url) = Url::parse(&self.endpoint) else {
            return SearchResult::None;
        };
        url.query_pairs_mut()
            .append_pair("q", query)
            .append_pair("count", &MAX_RESULTS.to_string());

        let resp = match self
            .client
            .get(url)
            .header("Accept", "application/json")
            .header("X-Subscription-Token", token)
            .send()
        {
            Ok(r) => r,
            Err(_) => return SearchResult::None,
        };

        if !resp.status().is_success() {
            return SearchResult::None;
        }

        let Ok(body) = resp.text() else {
            return SearchResult::None;
        };
        let Ok(parsed) = serde_json::from_str::<BraveResponse>(&body) else {
            return SearchResult::None;
        };

        let hits: Vec<WebHit> = parsed
            .web
            .map(|w| w.results)
            .unwrap_or_default()
            .into_iter()
            .map(|h| WebHit {
                title: clean(&h.title),
                url: h.url.trim().to_string(),
                snippet: clean(&h.description).chars().take(MAX_SNIPPET).collect(),
            })
            .filter(|h| !h.url.is_empty())
            .take(MAX_RESULTS)
            .collect();

        if hits.is_empty() {
            SearchResult::None
        } else {
            SearchResult::Hits(hits)
        }
    }
}

/// Removes HTML tags and unescapes the few entities Brave emits, then collapses whitespace to single spaces.
pub fn clean(input: &str) -> String {
    let no_tags = TAG_RE.replace_all(input, "");
    let unescaped = no_tags
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'");
    WHITESPACE_RE
        .replace_all(&unescaped, " ")
        .trim()
        .to_string()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader, Write};
    use std::net::TcpListener;
    use std::sync::mpsc;
    use std::thread;

    fn start_test_server(
        responses: Vec<(u16, &'static str, String)>,
    ) -> (String, mpsc::Receiver<String>, thread::JoinHandle<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let (tx, rx) = mpsc::channel();
        let handle = thread::spawn(move || {
            for (code, content_type, body) in responses {
                let Ok((mut stream, _)) = listener.accept() else {
                    break;
                };
                let mut reader = BufReader::new(stream.try_clone().unwrap());
                let mut req_text = String::new();
                loop {
                    let mut line = String::new();
                    if reader.read_line(&mut line).unwrap_or(0) == 0
                        || line == "\r\n"
                        || line == "\n"
                    {
                        break;
                    }
                    req_text.push_str(&line);
                }
                let _ = tx.send(req_text);
                let reply = format!(
                    "HTTP/1.1 {code} OK\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = stream.write_all(reply.as_bytes());
            }
        });
        (format!("http://{addr}/res/v1/web/search"), rx, handle)
    }

    #[test]
    fn parses_results_into_hits() {
        let body = r#"{"web":{"results":[
            {"title":"Weather today","url":"https://w.example/1","description":"Sunny, 21C in the afternoon."},
            {"title":"Forecast","url":"https://w.example/2","description":"Rain tomorrow."}
        ]}}"#;
        let (url, _rx, h) = start_test_server(vec![(200, "application/json", body.into())]);
        let r = BraveSearch::new(url).search("test-token", "weather");
        h.join().unwrap();
        assert_eq!(
            r,
            SearchResult::Hits(vec![
                WebHit {
                    title: "Weather today".into(),
                    url: "https://w.example/1".into(),
                    snippet: "Sunny, 21C in the afternoon.".into(),
                },
                WebHit {
                    title: "Forecast".into(),
                    url: "https://w.example/2".into(),
                    snippet: "Rain tomorrow.".into(),
                },
            ])
        );
    }

    #[test]
    fn strips_html_and_entities_from_title_and_snippet() {
        let body = r#"{"web":{"results":[
            {"title":"Tom &amp; Jerry","url":"https://x.example","description":"A <strong>great</strong> show &lt;classic&gt;"}
        ]}}"#;
        let (url, _rx, h) = start_test_server(vec![(200, "application/json", body.into())]);
        let SearchResult::Hits(hits) = BraveSearch::new(url).search("test-token", "q") else {
            panic!("expected hits");
        };
        h.join().unwrap();
        assert_eq!(hits[0].title, "Tom & Jerry");
        assert_eq!(hits[0].snippet, "A great show <classic>");
    }

    #[test]
    fn caps_at_four_results() {
        let items: Vec<String> = (1..=10)
            .map(|i| {
                format!(r#"{{"title":"T{i}","url":"https://x.example/{i}","description":"d{i}"}}"#)
            })
            .collect();
        let body = format!(r#"{{"web":{{"results":[{}]}}}}"#, items.join(","));
        let (url, _rx, h) = start_test_server(vec![(200, "application/json", body)]);
        let SearchResult::Hits(hits) = BraveSearch::new(url).search("test-token", "q") else {
            panic!("expected hits");
        };
        h.join().unwrap();
        assert_eq!(hits.len(), 4);
    }

    #[test]
    fn empty_results_and_missing_web_are_none() {
        let (url, _rx, h) = start_test_server(vec![
            (200, "application/json", r#"{"web":{"results":[]}}"#.into()),
            (
                200,
                "application/json",
                r#"{"query":{"original":"q"}}"#.into(),
            ),
            (
                429,
                "application/json",
                r#"{"error":"rate limited"}"#.into(),
            ),
            (200, "application/json", "not json".into()),
        ]);
        let s = BraveSearch::new(url);
        assert_eq!(s.search("tok", "q"), SearchResult::None);
        assert_eq!(s.search("tok", "q"), SearchResult::None);
        assert_eq!(s.search("tok", "q"), SearchResult::None);
        assert_eq!(s.search("tok", "q"), SearchResult::None);
        h.join().unwrap();
    }

    #[test]
    fn results_missing_url_are_dropped() {
        let body = r#"{"web":{"results":[
            {"title":"no url","url":"","description":"d"},
            {"title":"ok","url":"https://x.example","description":"d"}
        ]}}"#;
        let (url, _rx, h) = start_test_server(vec![(200, "application/json", body.into())]);
        let SearchResult::Hits(hits) = BraveSearch::new(url).search("tok", "q") else {
            panic!("expected hits");
        };
        h.join().unwrap();
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].url, "https://x.example");
    }

    #[test]
    fn blank_token_is_not_configured_and_makes_no_request() {
        assert_eq!(
            BraveSearch::new("http://127.0.0.1:1/unused").search("", "q"),
            SearchResult::NotConfigured
        );
    }

    #[test]
    fn sends_query_and_token_header() {
        let body =
            r#"{"web":{"results":[{"title":"t","url":"https://x.example","description":"d"}]}}"#;
        let (url, rx, h) = start_test_server(vec![(200, "application/json", body.into())]);
        let _ = BraveSearch::new(url).search("secret-key", "cafes near me");
        h.join().unwrap();
        let req = rx.recv().unwrap();
        assert!(
            req.contains("x-subscription-token: secret-key")
                || req.contains("X-Subscription-Token: secret-key")
        );
        assert!(req.contains("q=cafes+near+me") || req.contains("q=cafes%20near%20me"));
        assert!(req.contains("count=4"));
    }

    #[test]
    fn long_snippet_is_capped() {
        let long = "x".repeat(1000);
        let body = format!(
            r#"{{"web":{{"results":[{{"title":"t","url":"https://x.example","description":"{long}"}}]}}}}"#
        );
        let (url, _rx, h) = start_test_server(vec![(200, "application/json", body)]);
        let SearchResult::Hits(hits) = BraveSearch::new(url).search("tok", "q") else {
            panic!("expected hits");
        };
        h.join().unwrap();
        assert!(hits[0].snippet.chars().count() <= MAX_SNIPPET);
        assert!(!hits[0].snippet.contains('\n'));
    }
}

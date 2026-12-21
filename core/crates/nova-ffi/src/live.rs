use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::sync::mpsc::{sync_channel, SyncSender};
use std::sync::OnceLock;
use std::time::Duration;

const CHANNEL_CAP: usize = 512;
const IO_TIMEOUT: Duration = Duration::from_millis(500);

type QueueItem = (u16, String);

fn sender() -> &'static SyncSender<QueueItem> {
    static TX: OnceLock<SyncSender<QueueItem>> = OnceLock::new();
    TX.get_or_init(|| {
        let (tx, rx) = sync_channel::<QueueItem>(CHANNEL_CAP);
        let _ = std::thread::Builder::new()
            .name("nova-live-trace".to_string())
            .spawn(move || {
                while let Ok((port, line)) = rx.recv() {
                    let mut batches: Vec<(u16, String)> = vec![(port, line)];
                    while let Ok((p, l)) = rx.try_recv() {
                        if let Some((_, buf)) = batches.iter_mut().find(|(bp, _)| *bp == p) {
                            buf.push('\n');
                            buf.push_str(&l);
                        } else {
                            batches.push((p, l));
                        }
                    }
                    for (p, body) in batches {
                        let _ = post_batch(p, &body);
                    }
                }
            });
        tx
    })
}

fn post_batch(port: u16, body: &str) -> std::io::Result<()> {
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    let mut stream = TcpStream::connect_timeout(&addr, IO_TIMEOUT)?;
    let _ = stream.set_write_timeout(Some(IO_TIMEOUT));
    let _ = stream.set_read_timeout(Some(IO_TIMEOUT));
    let body_bytes = body.as_bytes();
    let header = format!(
        "POST /ingest HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/x-ndjson\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        body_bytes.len()
    );
    stream.write_all(header.as_bytes())?;
    stream.write_all(body_bytes)?;
    let _ = stream.flush();
    let mut discard = [0u8; 512];
    while let Ok(n) = stream.read(&mut discard) {
        if n == 0 {
            break;
        }
    }
    Ok(())
}

#[derive(Clone)]
pub(crate) struct Live {
    port: u16,
    #[cfg(test)]
    capture: Option<std::sync::Arc<std::sync::Mutex<Vec<serde_json::Value>>>>,
}

impl Live {
    pub(crate) fn new(port: u16) -> Self {
        Self {
            port,
            #[cfg(test)]
            capture: None,
        }
    }

    #[cfg(test)]
    pub(crate) fn capturing(buf: std::sync::Arc<std::sync::Mutex<Vec<serde_json::Value>>>) -> Self {
        Self {
            port: 0,
            capture: Some(buf),
        }
    }

    pub(crate) fn send(&self, event: serde_json::Value) {
        #[cfg(test)]
        if let Some(buf) = &self.capture {
            if let Ok(mut g) = buf.lock() {
                g.push(event);
            }
            return;
        }
        let line = match serde_json::to_string(&event) {
            Ok(s) => s,
            Err(_) => return,
        };
        let _ = sender().try_send((self.port, line));
    }
}

#[cfg(test)]
mod tests {
    use std::io::{BufRead, BufReader, Read};
    use std::net::TcpListener;
    use std::thread;

    use serde_json::json;

    use super::*;

    #[test]
    fn posts_batched_ndjson() {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let port = listener.local_addr().expect("addr").port();

        let server = thread::spawn(move || {
            let (mut stream, _) = listener.accept().expect("accept");
            let mut reader = BufReader::new(stream.try_clone().expect("clone"));
            let mut req_line = String::new();
            reader.read_line(&mut req_line).expect("req line");
            let mut headers = Vec::new();
            let mut content_len = 0usize;
            loop {
                let mut line = String::new();
                reader.read_line(&mut line).expect("header line");
                if line == "\r\n" || line == "\n" || line.is_empty() {
                    break;
                }
                if let Some(rest) = line.to_ascii_lowercase().strip_prefix("content-length:") {
                    content_len = rest.trim().parse().expect("content-length");
                }
                headers.push(line.trim_end().to_string());
            }
            let mut body = vec![0u8; content_len];
            reader.read_exact(&mut body).expect("body");
            let _ = stream.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
            (req_line, headers, String::from_utf8(body).expect("utf8"))
        });

        let body = [
            serde_json::to_string(&json!({"type": "turn_start", "key": "1-100", "t": 0})).unwrap(),
            serde_json::to_string(
                &json!({"type": "tokens", "key": "1-100", "t": 5, "seq": 0, "text": "hi"}),
            )
            .unwrap(),
            serde_json::to_string(&json!({"type": "turn_end", "key": "1-100", "t": 10})).unwrap(),
        ]
        .join("\n");
        post_batch(port, &body).expect("post_batch");

        let (req_line, headers, got_body) = server.join().expect("server");
        assert_eq!(req_line.trim_end(), "POST /ingest HTTP/1.1");
        assert!(headers
            .iter()
            .any(|h| h.eq_ignore_ascii_case("host: 127.0.0.1")));
        assert!(headers
            .iter()
            .any(|h| h.eq_ignore_ascii_case("content-type: application/x-ndjson")));
        assert!(headers
            .iter()
            .any(|h| h.eq_ignore_ascii_case("connection: close")));
        let lines: Vec<&str> = got_body.lines().collect();
        assert_eq!(lines.len(), 3);
        let first: serde_json::Value = serde_json::from_str(lines[0]).unwrap();
        let second: serde_json::Value = serde_json::from_str(lines[1]).unwrap();
        let third: serde_json::Value = serde_json::from_str(lines[2]).unwrap();
        assert_eq!(first["type"], "turn_start");
        assert_eq!(second["type"], "tokens");
        assert_eq!(third["type"], "turn_end");
    }
}

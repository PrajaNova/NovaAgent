use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Instant, UNIX_EPOCH};

use crate::backend::TokenId;
use crate::log;
use crate::prompt_cache::Snapshot;

#[cfg_attr(not(feature = "native"), allow(dead_code))]
pub(crate) const MAGIC: &[u8; 8] = b"NOVAPC01";

#[cfg_attr(not(feature = "native"), allow(dead_code))]
pub(crate) enum ReadOutcome {
    Miss,
    Ok(Snapshot),
    Bad(String),
}

#[cfg_attr(not(feature = "native"), allow(dead_code))]
pub(crate) fn cache_path(model_path: &Path) -> PathBuf {
    let mut os = model_path.as_os_str().to_os_string();
    os.push(".nova-prompt");
    PathBuf::from(os)
}

#[cfg_attr(not(feature = "native"), allow(dead_code))]
pub(crate) fn fnv1a_64(bytes: &[u8]) -> u64 {
    const OFFSET: u64 = 0xcbf2_9ce4_8422_2325;
    const PRIME: u64 = 0x0000_0100_0000_01b3;
    let mut hash = OFFSET;
    for &b in bytes {
        hash ^= b as u64;
        hash = hash.wrapping_mul(PRIME);
    }
    hash
}

#[cfg_attr(not(feature = "native"), allow(dead_code))]
pub(crate) fn make_key(
    model_path: &Path,
    n_ctx: u32,
    n_batch: u32,
    backend: &str,
    llama_commit: &str,
) -> Option<String> {
    let meta = fs::metadata(model_path).ok()?;
    let size = meta.len();
    let mtime = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| format!("{}.{:09}", d.as_secs(), d.subsec_nanos()))
        .unwrap_or_default();
    Some(format!(
        "size={size};mtime={mtime};ctx={n_ctx};batch={n_batch};backend={backend};llama={llama_commit}"
    ))
}

#[cfg_attr(not(feature = "native"), allow(dead_code))]
pub(crate) fn encode(key: &str, snap: &Snapshot) -> Result<Vec<u8>, String> {
    let key_bytes = key.as_bytes();
    let key_len = u32::try_from(key_bytes.len()).map_err(|_| "cache key too long".to_string())?;
    let tok_len = u32::try_from(snap.tokens.len()).map_err(|_| "too many tokens".to_string())?;
    let state_len = snap.state.len() as u64;

    let total =
        MAGIC.len() + 4 + key_bytes.len() + 4 + snap.tokens.len() * 4 + 8 + snap.state.len() + 8;
    let mut out = Vec::with_capacity(total);
    out.extend_from_slice(MAGIC);
    out.extend_from_slice(&key_len.to_le_bytes());
    out.extend_from_slice(key_bytes);
    out.extend_from_slice(&tok_len.to_le_bytes());
    for &t in &snap.tokens {
        out.extend_from_slice(&t.to_le_bytes());
    }
    out.extend_from_slice(&state_len.to_le_bytes());
    out.extend_from_slice(&snap.state);
    let checksum = fnv1a_64(&out);
    out.extend_from_slice(&checksum.to_le_bytes());
    Ok(out)
}

fn read_bytes<'a>(cursor: &mut &'a [u8], len: usize, what: &str) -> Result<&'a [u8], String> {
    if cursor.len() < len {
        return Err(format!("truncated {what}"));
    }
    let (head, tail) = cursor.split_at(len);
    *cursor = tail;
    Ok(head)
}

fn read_u32(cursor: &mut &[u8], what: &str) -> Result<u32, String> {
    let b = read_bytes(cursor, 4, what)?;
    Ok(u32::from_le_bytes([b[0], b[1], b[2], b[3]]))
}

fn read_u64(cursor: &mut &[u8], what: &str) -> Result<u64, String> {
    let b = read_bytes(cursor, 8, what)?;
    Ok(u64::from_le_bytes([
        b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7],
    ]))
}

#[cfg_attr(not(feature = "native"), allow(dead_code))]
pub(crate) fn decode(bytes: &[u8], expected_key: &str) -> Result<Snapshot, String> {
    if bytes.len() < MAGIC.len() + 8 {
        return Err("file too short".into());
    }
    let (body, crc_bytes) = bytes.split_at(bytes.len() - 8);
    let expected_crc = u64::from_le_bytes([
        crc_bytes[0],
        crc_bytes[1],
        crc_bytes[2],
        crc_bytes[3],
        crc_bytes[4],
        crc_bytes[5],
        crc_bytes[6],
        crc_bytes[7],
    ]);
    if fnv1a_64(body) != expected_crc {
        return Err("checksum mismatch".into());
    }

    let mut cur = body;
    let magic = read_bytes(&mut cur, MAGIC.len(), "magic")?;
    if magic != MAGIC {
        return Err("bad magic".into());
    }

    let key_len = read_u32(&mut cur, "key length")? as usize;
    let key_bytes = read_bytes(&mut cur, key_len, "key")?;
    let key = std::str::from_utf8(key_bytes).map_err(|_| "invalid utf-8 key".to_string())?;
    if key != expected_key {
        return Err("key mismatch".into());
    }

    let tok_count = read_u32(&mut cur, "token count")? as usize;
    let tok_bytes_len = tok_count
        .checked_mul(4)
        .ok_or_else(|| "token count overflow".to_string())?;
    let tok_bytes = read_bytes(&mut cur, tok_bytes_len, "tokens")?;
    let mut tokens: Vec<TokenId> = Vec::with_capacity(tok_count);
    for &chunk in tok_bytes.as_chunks::<4>().0 {
        tokens.push(i32::from_le_bytes(chunk));
    }

    let state_len = usize::try_from(read_u64(&mut cur, "state length")?)
        .map_err(|_| "state length overflow".to_string())?;
    let state = read_bytes(&mut cur, state_len, "state")?.to_vec();
    if !cur.is_empty() {
        return Err("trailing bytes".into());
    }
    if tokens.is_empty() || state.is_empty() {
        return Err("empty snapshot".into());
    }
    Ok(Snapshot { tokens, state })
}

#[cfg_attr(not(feature = "native"), allow(dead_code))]
pub(crate) fn read_snapshot(path: &Path, expected_key: &str) -> ReadOutcome {
    let bytes = match fs::read(path) {
        Ok(b) => b,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => return ReadOutcome::Miss,
        Err(err) => {
            let _ = fs::remove_file(path);
            return ReadOutcome::Bad(format!("read error: {err}"));
        }
    };
    match decode(&bytes, expected_key) {
        Ok(snap) => ReadOutcome::Ok(snap),
        Err(err) => {
            let _ = fs::remove_file(path);
            ReadOutcome::Bad(err)
        }
    }
}

#[cfg_attr(not(feature = "native"), allow(dead_code))]
pub(crate) fn write_snapshot(path: &Path, key: &str, snap: &Snapshot) -> Result<usize, String> {
    let bytes = encode(key, snap)?;
    let mut tmp_os = path.as_os_str().to_os_string();
    tmp_os.push(".tmp");
    let tmp = PathBuf::from(tmp_os);
    if let Err(err) = fs::write(&tmp, &bytes) {
        let _ = fs::remove_file(&tmp);
        return Err(format!("write tmp failed: {err}"));
    }
    if let Err(err) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(format!("rename tmp failed: {err}"));
    }
    Ok(bytes.len())
}

#[cfg_attr(not(feature = "native"), allow(dead_code))]
pub(crate) struct WriteJob {
    pub path: PathBuf,
    pub key: String,
    pub snap: Snapshot,
}

#[cfg_attr(not(feature = "native"), allow(dead_code))]
#[derive(Default)]
struct WriterState {
    pending: Option<WriteJob>,
    busy: bool,
    stop: bool,
}

#[cfg_attr(not(feature = "native"), allow(dead_code))]
pub(crate) struct DiskWriter {
    shared: Arc<(Mutex<WriterState>, Condvar)>,
    thread: Option<JoinHandle<()>>,
}

#[cfg_attr(not(feature = "native"), allow(dead_code))]
impl DiskWriter {
    pub(crate) fn new() -> Self {
        Self {
            shared: Arc::new((Mutex::new(WriterState::default()), Condvar::new())),
            thread: None,
        }
    }

    pub(crate) fn enqueue(&mut self, job: WriteJob) {
        if self.thread.is_none() {
            let shared = Arc::clone(&self.shared);
            self.thread = Some(thread::spawn(move || loop {
                let job = {
                    let (lock, cvar) = &*shared;
                    let mut state = lock.lock().unwrap_or_else(|e| e.into_inner());
                    loop {
                        if let Some(next) = state.pending.take() {
                            state.busy = true;
                            break next;
                        }
                        if state.stop {
                            return;
                        }
                        state = cvar.wait(state).unwrap_or_else(|e| e.into_inner());
                    }
                };

                let start = Instant::now();
                let tokens = job.snap.tokens.len();
                match write_snapshot(&job.path, &job.key, &job.snap) {
                    Ok(bytes) => log::info(&format!(
                        "disk cache wrote tokens={tokens} bytes={bytes} ms={}",
                        start.elapsed().as_millis()
                    )),
                    Err(err) => log::info(&format!("disk cache write failed: {err}")),
                }

                let (lock, cvar) = &*shared;
                let mut state = lock.lock().unwrap_or_else(|e| e.into_inner());
                state.busy = false;
                cvar.notify_all();
            }));
        }

        let (lock, cvar) = &*self.shared;
        let mut state = lock.lock().unwrap_or_else(|e| e.into_inner());
        state.pending = Some(job);
        cvar.notify_one();
    }

    pub(crate) fn wait_idle(&self) {
        let (lock, cvar) = &*self.shared;
        let mut state = lock.lock().unwrap_or_else(|e| e.into_inner());
        while state.pending.is_some() || state.busy {
            state = cvar.wait(state).unwrap_or_else(|e| e.into_inner());
        }
    }
}

impl Drop for DiskWriter {
    fn drop(&mut self) {
        {
            let (lock, cvar) = &*self.shared;
            let mut state = lock.lock().unwrap_or_else(|e| e.into_inner());
            state.stop = true;
            cvar.notify_all();
        }
        if let Some(handle) = self.thread.take() {
            let _ = handle.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    struct TestDir(PathBuf);
    impl TestDir {
        fn new(name: &str) -> Self {
            static NEXT: AtomicU64 = AtomicU64::new(0);
            let id = NEXT.fetch_add(1, Ordering::Relaxed);
            let dir = std::env::temp_dir().join(format!(
                "nova-disk-cache-{name}-{}-{id}",
                std::process::id()
            ));
            let _ = std::fs::remove_dir_all(&dir);
            std::fs::create_dir_all(&dir).expect("create test dir");
            Self(dir)
        }
        fn path(&self) -> &Path {
            &self.0
        }
    }
    impl Drop for TestDir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    fn sample_snap() -> Snapshot {
        Snapshot {
            tokens: vec![1, 42, -3, 1000],
            state: vec![0xDE, 0xAD, 0xBE, 0xEF, 0x01, 0x02],
        }
    }

    #[test]
    fn round_trip() {
        let dir = TestDir::new("round_trip");
        let model = dir.path().join("model.gguf");
        std::fs::write(&model, b"fake gguf").expect("write model");
        let cache = cache_path(&model);
        assert_eq!(cache, dir.path().join("model.gguf.nova-prompt"));

        let key = make_key(&model, 4096, 2048, "CPU", "8fc9d4a").expect("key");
        let snap = sample_snap();
        let written = write_snapshot(&cache, &key, &snap).expect("write snapshot");
        assert!(written > MAGIC.len() + 8);

        match read_snapshot(&cache, &key) {
            ReadOutcome::Ok(got) => {
                assert_eq!(got.tokens, snap.tokens);
                assert_eq!(got.state, snap.state);
            }
            ReadOutcome::Miss => panic!("expected Ok, got Miss"),
            ReadOutcome::Bad(err) => panic!("expected Ok, got Bad({err})"),
        }
    }

    #[test]
    fn disk_snapshot_key_mismatch_is_ignored() {
        let dir = TestDir::new("key_mismatch");
        let model = dir.path().join("model.gguf");
        std::fs::write(&model, b"fake gguf").expect("write model");
        let cache = cache_path(&model);

        let key_a = make_key(&model, 4096, 2048, "CPU", "8fc9d4a").expect("key_a");
        let key_b = make_key(&model, 2048, 2048, "CPU", "8fc9d4a").expect("key_b");
        assert_ne!(key_a, key_b);

        write_snapshot(&cache, &key_a, &sample_snap()).expect("write");
        assert!(matches!(read_snapshot(&cache, &key_b), ReadOutcome::Bad(_)));
        assert!(!cache.exists(), "mismatched file must be deleted");
    }

    #[test]
    fn truncated_file_is_rejected() {
        let dir = TestDir::new("truncated");
        let cache = dir.path().join("model.gguf.nova-prompt");
        let raw = encode("k", &sample_snap()).expect("encode");
        let truncated = &raw[..raw.len() - 10];
        std::fs::write(&cache, truncated).expect("write truncated");

        assert!(matches!(read_snapshot(&cache, "k"), ReadOutcome::Bad(_)));
        assert!(!cache.exists(), "truncated file must be deleted");
    }

    #[test]
    fn bad_checksum_is_rejected() {
        let dir = TestDir::new("bad_checksum");
        let cache = dir.path().join("model.gguf.nova-prompt");
        let mut raw = encode("k", &sample_snap()).expect("encode");
        let flip_idx = raw.len() - 9;
        raw[flip_idx] ^= 0x55;
        std::fs::write(&cache, &raw).expect("write bad checksum");

        assert!(matches!(read_snapshot(&cache, "k"), ReadOutcome::Bad(_)));
        assert!(!cache.exists(), "bad-checksum file must be deleted");
    }
}

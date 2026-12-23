use std::collections::HashMap;
use std::fs::{self, File};
use std::io::{BufReader, Read, Write};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};

use bzip2::read::BzDecoder;
use regex::Regex;
use tar::Archive;
use url::Url;

use crate::resumable_fetch::{delete_part, sha256_file, DownloadError, ResumableFetch};

const MAX_EXTRACT_MULTIPLIER: u64 = 3;
const MAX_TAR_ENTRIES: usize = 10_000;
const VERIFIED_MARKER: &str = ".verified";
const HF_HOST: &str = "huggingface.co";
const BUFFER_SIZE: usize = 64 * 1024;

pub struct VoiceInstallRequest<'a> {
    pub url: &'a str,
    pub sha256: &'a str,
    pub archive: bool,
    pub keep_patterns: &'a [String],
    pub file_name: &'a str,
    pub approx_bytes: u64,
    pub part_path: &'a Path,
    pub tmp_dir: &'a Path,
    pub dest_dir: &'a Path,
}

pub use nova_types::LlmInstallRequest;

pub fn install_voice_model(
    fetcher: &ResumableFetch,
    req: &VoiceInstallRequest<'_>,
    cancel: &AtomicBool,
    on_progress: &dyn Fn(u64, Option<u64>),
    on_extracting: &dyn Fn(),
) -> Result<(), DownloadError> {
    let empty_headers = HashMap::new();
    fetcher.fetch(req.url, req.part_path, &empty_headers, cancel, on_progress)?;
    if cancel.load(Ordering::Acquire) {
        return Err(DownloadError::Cancelled);
    }

    let actual_hash = sha256_file(req.part_path, cancel)?;
    if !actual_hash.eq_ignore_ascii_case(req.sha256) {
        delete_part(req.part_path);
        let _ = fs::remove_dir_all(req.tmp_dir);
        let _ = fs::remove_dir_all(req.dest_dir);
        return Err(DownloadError::Http {
            message: "SHA-256 mismatch".into(),
            retryable: true,
        });
    }

    on_extracting();
    extract_and_install(req, cancel)
}

fn extract_and_install(
    req: &VoiceInstallRequest<'_>,
    cancel: &AtomicBool,
) -> Result<(), DownloadError> {
    let _ = fs::remove_dir_all(req.tmp_dir);
    fs::create_dir_all(req.tmp_dir)?;

    let res = (|| -> Result<(), DownloadError> {
        let source_dir = if req.archive {
            extract_tar_bz2(
                req.part_path,
                req.tmp_dir,
                req.keep_patterns,
                req.approx_bytes.saturating_mul(MAX_EXTRACT_MULTIPLIER),
                cancel,
            )?;
            delete_part(req.part_path);
            let children: Vec<_> = fs::read_dir(req.tmp_dir)?
                .filter_map(Result::ok)
                .map(|e| e.path())
                .collect();
            let chosen = if children.len() == 1
                && children[0].is_dir()
                && children[0].file_name().and_then(|n| n.to_str()) != Some("espeak-ng-data")
            {
                children[0].clone()
            } else {
                req.tmp_dir.to_path_buf()
            };
            if !has_model_files(&chosen) {
                return Err(DownloadError::Io(
                    "Archive contained no matching model files".into(),
                ));
            }
            chosen
        } else {
            let target = req.tmp_dir.join(req.file_name);
            fs::rename(req.part_path, &target)?;
            delete_part(req.part_path);
            req.tmp_dir.to_path_buf()
        };

        fs::write(
            source_dir.join(VERIFIED_MARKER),
            req.sha256.to_ascii_lowercase(),
        )?;
        move_dir_atomically(&source_dir, req.dest_dir)?;
        Ok(())
    })();

    if let Err(ref e) = res {
        if !matches!(e, DownloadError::Cancelled) {
            delete_part(req.part_path);
        }
        let _ = fs::remove_dir_all(req.dest_dir);
    }
    let _ = fs::remove_dir_all(req.tmp_dir);
    res
}

pub fn extract_tar_bz2(
    archive: &Path,
    tmp: &Path,
    keep_patterns: &[String],
    max_bytes: u64,
    cancel: &AtomicBool,
) -> Result<(), DownloadError> {
    let keep: Vec<Regex> = keep_patterns
        .iter()
        .map(|p| Regex::new(p).map_err(|e| DownloadError::Io(e.to_string())))
        .collect::<Result<_, _>>()?;

    let tmp_canon = fs::canonicalize(tmp)?;
    let file = File::open(archive)?;
    let bz = BzDecoder::new(BufReader::new(file));
    let mut tar = Archive::new(bz);

    let mut matched = vec![false; keep.len()];
    let mut entry_count = 0usize;
    let mut total_extracted = 0u64;
    let mut buf = vec![0u8; BUFFER_SIZE];

    let entries = tar
        .entries()
        .map_err(|e| DownloadError::Io(e.to_string()))?;
    for entry_res in entries {
        if cancel.load(Ordering::Acquire) {
            return Err(DownloadError::Cancelled);
        }
        let mut entry = entry_res.map_err(|e| DownloadError::Io(e.to_string()))?;
        entry_count += 1;
        if entry_count > MAX_TAR_ENTRIES {
            return Err(DownloadError::Io(format!(
                "Archive exceeds max entry count ({MAX_TAR_ENTRIES})"
            )));
        }

        let raw_bytes = entry.path_bytes();
        let raw_name = String::from_utf8_lossy(&raw_bytes).into_owned();
        if raw_name.starts_with('/') || raw_name.starts_with('\\') {
            return Err(DownloadError::Io(format!(
                "Absolute archive path rejected: {raw_name}"
            )));
        }
        let mut rel = raw_name.replace('\\', "/");
        while let Some(stripped) = rel.strip_prefix("./") {
            rel = stripped.to_string();
        }
        if rel.split('/').any(|seg| seg == "..") {
            return Err(DownloadError::Io(format!(
                "Unsafe archive path: {raw_name}"
            )));
        }

        let entry_type = entry.header().entry_type();
        if !entry_type.is_file() {
            continue;
        }
        if rel.is_empty() {
            continue;
        }
        let mut any_match = false;
        for (i, re) in keep.iter().enumerate() {
            if re.is_match(&rel) {
                matched[i] = true;
                any_match = true;
            }
        }
        if !any_match {
            continue;
        }

        let declared_size = entry.header().size().unwrap_or(0);
        if total_extracted.saturating_add(declared_size) > max_bytes {
            return Err(DownloadError::Io(format!(
                "Archive exceeds max extracted size ({max_bytes} bytes)"
            )));
        }

        let out_file = tmp_canon.join(&rel);
        if let Some(parent) = out_file.parent() {
            fs::create_dir_all(parent)?;
            let parent_canon = fs::canonicalize(parent)?;
            if !parent_canon.starts_with(&tmp_canon) {
                return Err(DownloadError::Io(format!("Unsafe archive path: {rel}")));
            }
        }

        let mut out = File::create(&out_file)?;
        loop {
            if cancel.load(Ordering::Acquire) {
                return Err(DownloadError::Cancelled);
            }
            let n = entry.read(&mut buf)?;
            if n == 0 {
                break;
            }
            total_extracted += n as u64;
            if total_extracted > max_bytes {
                return Err(DownloadError::Io(format!(
                    "Archive exceeds max extracted size ({max_bytes} bytes)"
                )));
            }
            out.write_all(&buf[..n])?;
        }
    }

    let missing: Vec<&str> = matched
        .iter()
        .zip(keep_patterns)
        .filter(|(hit, _)| !**hit)
        .map(|(_, p)| p.as_str())
        .collect();
    if !missing.is_empty() {
        return Err(DownloadError::Io(format!(
            "Archive is missing file(s) matching: {}",
            missing.join(", ")
        )));
    }

    Ok(())
}

fn move_dir_atomically(src: &Path, dst: &Path) -> std::io::Result<()> {
    let _ = fs::remove_dir_all(dst);
    if let Err(e) = fs::rename(src, dst) {
        let _ = fs::remove_dir_all(dst);
        return Err(e);
    }
    Ok(())
}

fn has_model_files(dir: &Path) -> bool {
    let Ok(entries) = fs::read_dir(dir) else {
        return false;
    };
    entries
        .filter_map(Result::ok)
        .any(|e| e.file_name().to_str() != Some(VERIFIED_MARKER))
}

pub fn hf_auth_headers(url: &str, token: Option<&str>) -> HashMap<String, String> {
    let mut headers = HashMap::new();
    let is_hf = Url::parse(url)
        .ok()
        .is_some_and(|u| u.host_str() == Some(HF_HOST));
    if is_hf {
        if let Some(tok) = token {
            headers.insert("Authorization".into(), format!("Bearer {tok}"));
        }
    }
    headers
}

pub fn install_llm_model(
    fetcher: &ResumableFetch,
    req: &LlmInstallRequest<'_>,
    cancel: &AtomicBool,
    on_progress: &dyn Fn(u64, Option<u64>),
) -> Result<Option<u64>, DownloadError> {
    let headers = hf_auth_headers(req.url, req.hf_token);
    let total = fetcher.fetch(req.url, req.part_path, &headers, cancel, on_progress)?;

    let marker = if let Some(expected_sha) = req.sha256 {
        let hash = sha256_file(req.part_path, cancel)?;
        if !hash.eq_ignore_ascii_case(expected_sha) {
            delete_part(req.part_path);
            return Err(DownloadError::Http {
                message: "SHA-256 mismatch".into(),
                retryable: true,
            });
        }
        hash
    } else {
        let Some(t) = total else {
            delete_part(req.part_path);
            return Err(DownloadError::Http {
                message: "The server didn't say how big the file is".into(),
                retryable: true,
            });
        };
        format!("size:{t}")
    };

    let _ = fs::remove_dir_all(req.dest_dir);
    fs::create_dir_all(req.dest_dir)?;
    let target = req.dest_dir.join(req.file_name);
    fs::rename(req.part_path, &target)?;
    delete_part(req.part_path);
    fs::write(req.dest_dir.join(VERIFIED_MARKER), marker)?;

    Ok(total)
}

#[cfg(test)]
mod tests {
    use super::*;
    use bzip2::write::BzEncoder;
    use bzip2::Compression;
    use sha2::{Digest, Sha256};
    use std::io::{BufRead, BufReader, Write};
    use std::net::TcpListener;
    use std::sync::atomic::AtomicUsize;
    use std::sync::Arc;
    use std::thread;
    use tar::{Builder, EntryType, Header};
    use tempfile::TempDir;

    fn sha256_hex(bytes: &[u8]) -> String {
        Sha256::digest(bytes)
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect()
    }

    fn build_tar_bz2(entries: Vec<(&str, &[u8], EntryType, Option<&str>)>) -> Vec<u8> {
        let enc = BzEncoder::new(Vec::new(), Compression::default());
        let mut tar = Builder::new(enc);
        for (path, data, etype, link_name) in entries {
            let mut header = Header::new_gnu();
            header.set_entry_type(etype);
            header.set_size(data.len() as u64);
            header.set_mode(0o644);
            let name_bytes = path.as_bytes();
            let name_field = &mut header.as_old_mut().name;
            let len = name_bytes.len().min(name_field.len());
            name_field[..len].copy_from_slice(&name_bytes[..len]);
            if let Some(link) = link_name {
                let link_bytes = link.as_bytes();
                let link_field = &mut header.as_old_mut().linkname;
                let llen = link_bytes.len().min(link_field.len());
                link_field[..llen].copy_from_slice(&link_bytes[..llen]);
            }
            header.set_cksum();
            tar.append(&header, data).unwrap();
        }
        let enc = tar.into_inner().unwrap();
        enc.finish().unwrap()
    }

    fn spawn_server<F>(handler: F) -> (String, thread::JoinHandle<()>)
    where
        F: Fn(String) -> Vec<u8> + Send + 'static,
    {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                let mut reader = BufReader::new(stream.try_clone().unwrap());
                let mut req = String::new();
                loop {
                    let mut line = String::new();
                    if reader.read_line(&mut line).unwrap_or(0) == 0
                        || line == "\r\n"
                        || line == "\n"
                    {
                        break;
                    }
                    req.push_str(&line);
                }
                if req.is_empty() {
                    continue;
                }
                let resp = handler(req);
                let mut s = stream;
                let _ = s.write_all(&resp);
            }
        });
        (format!("http://{addr}"), handle)
    }

    #[test]
    fn resume_from_partial_part_file() {
        let payload = b"0123456789abcdefghijklmnopqrstuvwxyz";
        let expected_sha = sha256_hex(payload);
        let dir = TempDir::new().unwrap();
        let part = dir.path().join("model.part");
        fs::write(&part, &payload[..10]).unwrap();
        fs::write(crate::resumable_fetch::validator_file(&part), "\"v1\"").unwrap();

        let saw_range = Arc::new(AtomicBool::new(false));
        let saw_range_srv = Arc::clone(&saw_range);
        let (base, _h) = spawn_server(move |req| {
            if req.contains("range: bytes=10-") || req.contains("Range: bytes=10-") {
                saw_range_srv.store(true, Ordering::SeqCst);
                let rest = &payload[10..];
                let mut out = format!(
                    "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 10-{}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    payload.len() - 1,
                    payload.len(),
                    rest.len()
                )
                .into_bytes();
                out.extend_from_slice(rest);
                out
            } else {
                b"HTTP/1.1 500 Err\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_vec()
            }
        });

        let fetcher = ResumableFetch::new();
        let cancel = AtomicBool::new(false);
        let dest = dir.path().join("vad");
        let tmp = dir.path().join("vad.tmp");
        let req = VoiceInstallRequest {
            url: &format!("{base}/vad.onnx"),
            sha256: &expected_sha,
            archive: false,
            keep_patterns: &[],
            file_name: "vad.onnx",
            approx_bytes: payload.len() as u64,
            part_path: &part,
            tmp_dir: &tmp,
            dest_dir: &dest,
        };
        install_voice_model(&fetcher, &req, &cancel, &|_, _| {}, &|| {}).unwrap();
        assert!(saw_range.load(Ordering::SeqCst));
        assert_eq!(fs::read(dest.join("vad.onnx")).unwrap(), payload);
        assert!(!part.exists());
    }

    #[test]
    fn wrong_sha256_deletes_part_and_errors() {
        let payload = b"corrupt-payload";
        let dir = TempDir::new().unwrap();
        let part = dir.path().join("vad.part");
        let dest = dir.path().join("vad");
        let tmp = dir.path().join("vad.tmp");

        let (base, _h) = spawn_server(move |_| {
            let mut out = format!(
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                payload.len()
            )
            .into_bytes();
            out.extend_from_slice(payload);
            out
        });

        let fetcher = ResumableFetch::new();
        let cancel = AtomicBool::new(false);
        let req = VoiceInstallRequest {
            url: &format!("{base}/vad.onnx"),
            sha256: "0000000000000000000000000000000000000000000000000000000000000000",
            archive: false,
            keep_patterns: &[],
            file_name: "vad.onnx",
            approx_bytes: payload.len() as u64,
            part_path: &part,
            tmp_dir: &tmp,
            dest_dir: &dest,
        };
        let err = install_voice_model(&fetcher, &req, &cancel, &|_, _| {}, &|| {}).unwrap_err();
        assert_eq!(err.message(), "SHA-256 mismatch");
        assert!(!part.exists());
        assert!(!dest.exists());
    }

    #[test]
    fn tar_slip_parent_and_absolute_and_symlink_out_refused() {
        let dir = TempDir::new().unwrap();
        let cancel = AtomicBool::new(false);
        let keep = vec![r"\.onnx$".to_string()];

        // 1) ../escaped.onnx
        let evil_parent =
            build_tar_bz2(vec![("../escaped.onnx", b"evil", EntryType::Regular, None)]);
        let p1 = dir.path().join("p1.tar.bz2");
        fs::write(&p1, evil_parent).unwrap();
        let t1 = dir.path().join("t1");
        fs::create_dir_all(&t1).unwrap();
        assert!(extract_tar_bz2(&p1, &t1, &keep, 1024 * 1024, &cancel).is_err());
        assert!(!dir.path().join("escaped.onnx").exists());

        // 2) /abs/evil.onnx
        let evil_abs = build_tar_bz2(vec![("/abs/evil.onnx", b"evil", EntryType::Regular, None)]);
        let p2 = dir.path().join("p2.tar.bz2");
        fs::write(&p2, evil_abs).unwrap();
        let t2 = dir.path().join("t2");
        fs::create_dir_all(&t2).unwrap();
        assert!(extract_tar_bz2(&p2, &t2, &keep, 1024 * 1024, &cancel).is_err());

        // 3) symlink out (no regular files -> install refuses; symlink itself never created)
        let evil_sym = build_tar_bz2(vec![(
            "base/evil.onnx",
            b"",
            EntryType::Symlink,
            Some("/etc/passwd"),
        )]);
        let p3 = dir.path().join("p3.tar.bz2");
        fs::write(&p3, evil_sym).unwrap();
        let t3 = dir.path().join("t3");
        fs::create_dir_all(&t3).unwrap();
        assert!(extract_tar_bz2(&p3, &t3, &keep, 1024 * 1024, &cancel).is_err());
        assert!(!has_model_files(&t3));
    }

    #[test]
    fn probe_size_reads_redirect_x_linked_size() {
        let hits = Arc::new(AtomicUsize::new(0));
        let hits_srv = Arc::clone(&hits);
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let base = format!("http://{addr}");
        let base_srv = base.clone();
        thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                let mut reader = BufReader::new(stream.try_clone().unwrap());
                let mut req = String::new();
                loop {
                    let mut line = String::new();
                    if reader.read_line(&mut line).unwrap_or(0) == 0
                        || line == "\r\n"
                        || line == "\n"
                    {
                        break;
                    }
                    req.push_str(&line);
                }
                if req.is_empty() {
                    continue;
                }
                let n = hits_srv.fetch_add(1, Ordering::SeqCst);
                let resp = if n == 0 {
                    format!(
                        "HTTP/1.1 302 Found\r\nLocation: {base_srv}/cdn\r\nX-Linked-Size: 987654321\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    )
                } else {
                    "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".into()
                };
                let mut s = stream;
                let _ = s.write_all(resp.as_bytes());
            }
        });

        let fetcher = ResumableFetch::new();
        let size = fetcher.probe_size(&format!("{base}/resolve/model.gguf"), &HashMap::new());
        assert_eq!(size, Some(987_654_321));
    }

    #[test]
    fn http_416_restarts_from_zero_once() {
        let payload = b"fresh-full-file";
        let dir = TempDir::new().unwrap();
        let part = dir.path().join("m.part");
        fs::write(&part, b"stale-longer-bytes-than-server").unwrap();

        let count = Arc::new(AtomicUsize::new(0));
        let count_srv = Arc::clone(&count);
        let (base, _h) = spawn_server(move |_| {
            if count_srv.fetch_add(1, Ordering::SeqCst) == 0 {
                b"HTTP/1.1 416 Range Not Satisfiable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_vec()
            } else {
                let mut out = format!(
                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    payload.len()
                )
                .into_bytes();
                out.extend_from_slice(payload);
                out
            }
        });

        let fetcher = ResumableFetch::new();
        let cancel = AtomicBool::new(false);
        let total = fetcher
            .fetch(
                &format!("{base}/m"),
                &part,
                &HashMap::new(),
                &cancel,
                &|_, _| {},
            )
            .unwrap();
        assert_eq!(total, Some(payload.len() as u64));
        assert_eq!(fs::read(&part).unwrap(), payload);
    }

    #[test]
    fn tar_size_bomb_fails() {
        let dir = TempDir::new().unwrap();
        let huge = vec![0u8; 64 * 1024];
        let archive = build_tar_bz2(vec![("base/model.onnx", &huge, EntryType::Regular, None)]);
        let p = dir.path().join("bomb.tar.bz2");
        fs::write(&p, archive).unwrap();
        let t = dir.path().join("tmp");
        fs::create_dir_all(&t).unwrap();
        let err = extract_tar_bz2(&p, &t, &[r"\.onnx$".into()], 1024, &AtomicBool::new(false))
            .unwrap_err();
        assert!(err.message().contains("max extracted size"));
    }

    #[test]
    fn tar_entry_count_bomb_fails() {
        let dir = TempDir::new().unwrap();
        let mut entries = Vec::new();
        let names: Vec<String> = (0..10_005).map(|i| format!("dir/f{i}.txt")).collect();
        for name in &names {
            entries.push((name.as_str(), b"".as_slice(), EntryType::Regular, None));
        }
        let archive = build_tar_bz2(entries);
        let p = dir.path().join("count.tar.bz2");
        fs::write(&p, archive).unwrap();
        let t = dir.path().join("tmp");
        fs::create_dir_all(&t).unwrap();
        let err = extract_tar_bz2(
            &p,
            &t,
            &[r"\.onnx$".into()],
            1024 * 1024,
            &AtomicBool::new(false),
        )
        .unwrap_err();
        assert!(err.message().contains("max entry count"));
    }

    #[test]
    fn hf_auth_header_only_for_huggingface() {
        let hf = hf_auth_headers("https://huggingface.co/org/model.gguf", Some("hf_abc"));
        assert_eq!(
            hf.get("Authorization").map(String::as_str),
            Some("Bearer hf_abc")
        );
        let other = hf_auth_headers("https://example.com/model.gguf", Some("hf_abc"));
        assert!(other.is_empty());
    }

    #[test]
    fn cancellation_leaves_part_file() {
        let dir = TempDir::new().unwrap();
        let part = dir.path().join("m.part");
        let cancel = AtomicBool::new(true);
        let fetcher = ResumableFetch::new();
        let err = fetcher
            .fetch(
                "http://127.0.0.1:1/unused",
                &part,
                &HashMap::new(),
                &cancel,
                &|_, _| {},
            )
            .unwrap_err();
        assert_eq!(err, DownloadError::Cancelled);
    }

    fn build_pax_tar_bz2(entries: &[(&str, &[u8])]) -> Vec<u8> {
        let enc = BzEncoder::new(Vec::new(), Compression::default());
        let mut tar = Builder::new(enc);
        for (path, data) in entries {
            if path.len() > 100 {
                tar.append_pax_extensions([("path", path.as_bytes())])
                    .unwrap();
            }
            let mut header = Header::new_ustar();
            header.set_entry_type(EntryType::Regular);
            header.set_size(data.len() as u64);
            header.set_mode(0o644);
            let name_field = &mut header.as_old_mut().name;
            let len = path.len().min(name_field.len());
            name_field[..len].copy_from_slice(&path.as_bytes()[..len]);
            header.set_cksum();
            tar.append(&header, *data).unwrap();
        }
        tar.into_inner().unwrap().finish().unwrap()
    }

    #[test]
    fn extracts_pax_long_names() {
        let dir = TempDir::new().unwrap();
        let long_path = "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx";
        let tokens_path = "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01/tokens.txt";
        assert!(long_path.len() > 100);

        let archive = build_pax_tar_bz2(&[(long_path, b"encoder"), (tokens_path, b"tokens")]);
        let archive_path = dir.path().join("kws.tar.bz2");
        fs::write(&archive_path, archive).unwrap();
        let tmp = dir.path().join("tmp");
        fs::create_dir_all(&tmp).unwrap();

        let keep = vec![
            r"(?:^|/)encoder-epoch-12-avg-2-chunk-16-left-64\.int8\.onnx$".to_string(),
            r"(?:^|/)tokens\.txt$".to_string(),
        ];
        extract_tar_bz2(
            &archive_path,
            &tmp,
            &keep,
            1024 * 1024,
            &AtomicBool::new(false),
        )
        .unwrap();
        assert_eq!(fs::read(tmp.join(long_path)).unwrap(), b"encoder");
        assert_eq!(fs::read(tmp.join(tokens_path)).unwrap(), b"tokens");
    }

    #[test]
    fn keep_pattern_without_match_fails() {
        let dir = TempDir::new().unwrap();
        let archive = build_pax_tar_bz2(&[(
            "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01/tokens.txt",
            b"tokens",
        )]);
        let archive_path = dir.path().join("partial.tar.bz2");
        fs::write(&archive_path, archive).unwrap();
        let tmp = dir.path().join("tmp");
        fs::create_dir_all(&tmp).unwrap();

        let missing_pat = r"(?:^|/)encoder-epoch-12-avg-2-chunk-16-left-64\.int8\.onnx$";
        let keep = vec![missing_pat.to_string(), r"(?:^|/)tokens\.txt$".to_string()];
        let err = extract_tar_bz2(
            &archive_path,
            &tmp,
            &keep,
            1024 * 1024,
            &AtomicBool::new(false),
        )
        .unwrap_err();
        assert!(
            err.message().contains(missing_pat),
            "expected error naming missing pattern, got: {}",
            err.message()
        );
    }
}

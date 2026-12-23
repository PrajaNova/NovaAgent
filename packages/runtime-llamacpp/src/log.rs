const MAX_CHUNK_BYTES: usize = 900;

#[cfg(target_os = "android")]
fn write_log(prio: std::ffi::c_int, tag: &[u8], msg: &str) {
    use std::ffi::{c_char, c_int, CString};

    extern "C" {
        fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
    }

    let c_msg = CString::new(msg).unwrap_or_else(|_| {
        // Interior NUL bytes are removed above, so CString::new cannot fail.
        CString::new(msg.replace('\0', " ")).unwrap()
    });
    unsafe {
        __android_log_write(prio, tag.as_ptr().cast(), c_msg.as_ptr());
    }
}

#[cfg(target_os = "android")]
const ANDROID_LOG_INFO: std::ffi::c_int = 4;
#[cfg(target_os = "android")]
const ANDROID_LOG_WARN: std::ffi::c_int = 5;

#[cfg(target_os = "android")]
pub(crate) fn info(msg: &str) {
    write_log(ANDROID_LOG_INFO, b"NovaLlama\0", msg);
}

#[cfg(target_os = "android")]
#[cfg_attr(not(feature = "native"), allow(dead_code))]
pub(crate) fn warn(msg: &str) {
    write_log(ANDROID_LOG_WARN, b"NovaLlama\0", msg);
}

#[cfg(target_os = "android")]
pub(crate) fn dbg(msg: &str) {
    write_log(ANDROID_LOG_INFO, b"NovaLlamaDbg\0", msg);
}

#[cfg(not(target_os = "android"))]
pub(crate) fn info(msg: &str) {
    eprintln!("[NovaLlama] {msg}");
}

#[cfg(not(target_os = "android"))]
#[cfg_attr(not(feature = "native"), allow(dead_code))]
pub(crate) fn warn(msg: &str) {
    eprintln!("[NovaLlama] WARN {msg}");
}

#[cfg(not(target_os = "android"))]
pub(crate) fn dbg(msg: &str) {
    eprintln!("[NovaLlamaDbg] {msg}");
}

#[cfg(target_os = "android")]
pub(crate) fn verbose() -> bool {
    use std::ffi::{c_char, c_int};

    const PROP_NAME: &[u8] = b"debug.nova.llama.verbose\0";
    const PROP_VALUE_MAX: usize = 92;

    extern "C" {
        fn __system_property_get(name: *const c_char, value: *mut c_char) -> c_int;
    }

    let mut buf = [0u8; PROP_VALUE_MAX];
    let len = unsafe { __system_property_get(PROP_NAME.as_ptr().cast(), buf.as_mut_ptr().cast()) };
    usize::try_from(len)
        .ok()
        .is_some_and(|n| n <= buf.len() && &buf[..n] == b"1")
}

#[cfg(not(target_os = "android"))]
pub(crate) fn verbose() -> bool {
    std::env::var("NOVA_LLAMA_VERBOSE").is_ok_and(|v| v == "1")
}

pub(crate) fn chunk_for_log(label: &str, text: &str) -> Vec<String> {
    let escaped = text.replace('\n', "\\n");
    let mut chunks = Vec::new();
    let mut rest = escaped.as_str();
    while rest.len() > MAX_CHUNK_BYTES {
        let mut end = MAX_CHUNK_BYTES;
        while !rest.is_char_boundary(end) {
            end -= 1;
        }
        chunks.push(&rest[..end]);
        rest = &rest[end..];
    }
    chunks.push(rest);
    let total = chunks.len();
    chunks
        .into_iter()
        .enumerate()
        .map(|(i, chunk)| format!("{label}[{}/{total}] {chunk}", i + 1))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn chunk_for_log_splits_escapes_and_prefixes() {
        // Short text with newlines stays in one chunk with escaped newlines.
        let short = chunk_for_log("prompt", "line1\nline2\nline3");
        assert_eq!(short, vec!["prompt[1/1] line1\\nline2\\nline3"]);

        // Empty text produces a single prefixed empty chunk.
        let empty = chunk_for_log("reply", "");
        assert_eq!(empty, vec!["reply[1/1] "]);

        // Long ASCII text splits into chunks of at most 900 bytes with [i/n] prefix.
        let ascii = "a".repeat(2000);
        let chunks = chunk_for_log("prompt", &ascii);
        assert_eq!(chunks.len(), 3);
        let mut rebuilt = String::new();
        for (idx, line) in chunks.iter().enumerate() {
            let prefix = format!("prompt[{}/3] ", idx + 1);
            let body = line
                .strip_prefix(&prefix)
                .unwrap_or_else(|| panic!("missing prefix {prefix:?} in {line:?}"));
            assert!(body.len() <= 900, "chunk too long: {} bytes", body.len());
            assert!(
                body.chars().count() <= 900,
                "chunk too long: {} chars",
                body.chars().count()
            );
            assert!(!body.contains('\n'), "chunk contains raw newline");
            rebuilt.push_str(body);
        }
        assert_eq!(rebuilt, ascii);

        // Multi-byte UTF-8 text is never split mid-character and keeps newlines escaped.
        let utf8 = "😀é中\n".repeat(400);
        let utf8_chunks = chunk_for_log("reply", &utf8);
        assert!(utf8_chunks.len() > 1);
        let n = utf8_chunks.len();
        let mut rebuilt_utf8 = String::new();
        for (idx, line) in utf8_chunks.iter().enumerate() {
            let prefix = format!("reply[{}/{}] ", idx + 1, n);
            let body = line
                .strip_prefix(&prefix)
                .unwrap_or_else(|| panic!("missing prefix {prefix:?} in {line:?}"));
            assert!(body.len() <= 900, "chunk too long: {} bytes", body.len());
            assert!(
                body.chars().count() <= 900,
                "chunk too long: {} chars",
                body.chars().count()
            );
            assert!(!body.contains('\n'), "chunk contains raw newline");
            rebuilt_utf8.push_str(body);
        }
        assert_eq!(rebuilt_utf8, utf8.replace('\n', "\\n"));

        // Escaping happens before chunking so newlines near a boundary don't exceed 900.
        let boundary = format!("{}{}", "x".repeat(899), "\n\n\n");
        let b_chunks = chunk_for_log("prompt", &boundary);
        assert_eq!(b_chunks.len(), 2);
        let b1 = b_chunks[0].strip_prefix("prompt[1/2] ").unwrap();
        let b2 = b_chunks[1].strip_prefix("prompt[2/2] ").unwrap();
        assert!(b1.len() <= 900);
        assert!(b2.len() <= 900);
        assert_eq!(format!("{b1}{b2}"), boundary.replace('\n', "\\n"));
    }
}

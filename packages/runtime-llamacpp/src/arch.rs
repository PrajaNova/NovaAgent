//! Reads a GGUF file's `general.architecture` before loading, so the runtime can keep models
//! whose graph uses GATED_DELTA_NET (Qwen3.5 and other linear-attention hybrids) off the GPU.
//!
//! On the S22 (Adreno 730) llama.cpp's OpenCL GATED_DELTA_NET kernel (commit 8fc9d4a) gives
//! wrong results, and sending only that op to the CPU (`GGML_OPENCL_OPFILTER`) makes every
//! layer cross GPU and CPU: Qwen3.5-2B decodes at 0.9-1.5 tok/s that way against 19.5 tok/s
//! (Q4_0) on the CPU alone. So these models run wholly on the CPU.

use std::fs::File;
use std::io::{self, BufReader, Read};
use std::path::Path;

/// llama.cpp architectures (at 8fc9d4a) whose graph builds GATED_DELTA_NET.
const DELTA_NET_ARCHS: &[&str] = &[
    "qwen35",
    "qwen35moe",
    "qwen3next",
    "qwen4exp",
    "clef",
    "clover_moe",
    "bailingmoe3",
    "nemochonk",
    "kimi-linear",
    "kimi-k3",
    "kimi-k31",
    "raon1",
    "glm5-next",
    "zonos3",
];

/// True when the model must not run on the GPU here.
pub(crate) fn gpu_unsafe(path: &str) -> bool {
    cfg!(target_os = "android")
        && read_architecture(Path::new(path)).is_some_and(|a| uses_delta_net(&a))
}

pub(crate) fn uses_delta_net(arch: &str) -> bool {
    DELTA_NET_ARCHS.contains(&arch)
}

/// `general.architecture` of a GGUF file, or `None` if the file is not GGUF or has no such key.
pub(crate) fn read_architecture(path: &Path) -> Option<String> {
    let file = File::open(path).ok()?;
    read_architecture_from(&mut BufReader::new(file))
        .ok()
        .flatten()
}

const GGUF_STRING: u32 = 8;
const GGUF_ARRAY: u32 = 9;
const MAX_KEY_LEN: u64 = 1 << 16;

fn read_architecture_from(r: &mut impl Read) -> io::Result<Option<String>> {
    let mut magic = [0u8; 4];
    r.read_exact(&mut magic)?;
    if &magic != b"GGUF" {
        return Ok(None);
    }
    let version = read_u32(r)?;
    if version < 2 {
        return Ok(None);
    }
    let _tensor_count = read_u64(r)?;
    let kv_count = read_u64(r)?;
    for _ in 0..kv_count {
        let key = read_string(r)?;
        let ty = read_u32(r)?;
        if key == "general.architecture" && ty == GGUF_STRING {
            return Ok(Some(read_string(r)?));
        }
        skip_value(r, ty)?;
    }
    Ok(None)
}

fn scalar_size(ty: u32) -> Option<u64> {
    match ty {
        0 | 1 | 7 => Some(1), // u8, i8, bool
        2 | 3 => Some(2),     // u16, i16
        4..=6 => Some(4),     // u32, i32, f32
        10..=12 => Some(8),   // u64, i64, f64
        _ => None,
    }
}

fn skip_value(r: &mut impl Read, ty: u32) -> io::Result<()> {
    if let Some(n) = scalar_size(ty) {
        return skip(r, n);
    }
    match ty {
        GGUF_STRING => {
            let len = read_u64(r)?;
            skip(r, len)
        }
        GGUF_ARRAY => {
            let elem = read_u32(r)?;
            let count = read_u64(r)?;
            if let Some(n) = scalar_size(elem) {
                return skip(r, n.saturating_mul(count));
            }
            for _ in 0..count {
                skip_value(r, elem)?;
            }
            Ok(())
        }
        _ => Err(io::Error::new(io::ErrorKind::InvalidData, "bad gguf type")),
    }
}

fn skip(r: &mut impl Read, n: u64) -> io::Result<()> {
    let copied = io::copy(&mut r.take(n), &mut io::sink())?;
    if copied == n {
        Ok(())
    } else {
        Err(io::ErrorKind::UnexpectedEof.into())
    }
}

fn read_u32(r: &mut impl Read) -> io::Result<u32> {
    let mut b = [0u8; 4];
    r.read_exact(&mut b)?;
    Ok(u32::from_le_bytes(b))
}

fn read_u64(r: &mut impl Read) -> io::Result<u64> {
    let mut b = [0u8; 8];
    r.read_exact(&mut b)?;
    Ok(u64::from_le_bytes(b))
}

fn read_string(r: &mut impl Read) -> io::Result<String> {
    let len = read_u64(r)?;
    if len > MAX_KEY_LEN {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "gguf string too long",
        ));
    }
    let mut buf = vec![0u8; len as usize];
    r.read_exact(&mut buf)?;
    String::from_utf8(buf).map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "not utf-8"))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn s(out: &mut Vec<u8>, v: &str) {
        out.extend((v.len() as u64).to_le_bytes());
        out.extend(v.as_bytes());
    }

    fn header(kvs: impl FnOnce(&mut Vec<u8>), kv_count: u64) -> Vec<u8> {
        let mut out = b"GGUF".to_vec();
        out.extend(3u32.to_le_bytes());
        out.extend(0u64.to_le_bytes());
        out.extend(kv_count.to_le_bytes());
        kvs(&mut out);
        out
    }

    #[test]
    fn finds_architecture_after_other_keys() {
        let bytes = header(
            |o| {
                s(o, "general.alignment");
                o.extend(4u32.to_le_bytes());
                o.extend(32u32.to_le_bytes());
                s(o, "tokenizer.ggml.tokens");
                o.extend(GGUF_ARRAY.to_le_bytes());
                o.extend(GGUF_STRING.to_le_bytes());
                o.extend(2u64.to_le_bytes());
                s(o, "a");
                s(o, "bc");
                s(o, "general.scores");
                o.extend(GGUF_ARRAY.to_le_bytes());
                o.extend(6u32.to_le_bytes());
                o.extend(3u64.to_le_bytes());
                o.extend([0u8; 12]);
                s(o, "general.architecture");
                o.extend(GGUF_STRING.to_le_bytes());
                s(o, "qwen35");
            },
            4,
        );
        let arch = read_architecture_from(&mut bytes.as_slice()).unwrap();
        assert_eq!(arch.as_deref(), Some("qwen35"));
    }

    #[test]
    fn not_gguf_or_missing_key_is_none() {
        assert_eq!(read_architecture_from(&mut &b"GGML0000"[..]).unwrap(), None);
        let bytes = header(|_| {}, 0);
        assert_eq!(read_architecture_from(&mut bytes.as_slice()).unwrap(), None);
    }

    #[test]
    fn truncated_file_is_an_error_not_a_panic() {
        let bytes = header(|o| s(o, "general.architecture"), 1);
        assert!(read_architecture_from(&mut bytes.as_slice()).is_err());
    }

    #[test]
    fn delta_net_archs() {
        assert!(uses_delta_net("qwen35"));
        assert!(uses_delta_net("qwen35moe"));
        assert!(!uses_delta_net("llama"));
        assert!(!uses_delta_net("gemma3"));
        assert!(!uses_delta_net("qwen3"));
    }
}

#[cfg(test)]
mod real_file {
    #[test]
    #[ignore = "needs NOVA_GGUF pointing at a real model file"]
    fn reads_real_gguf() {
        let path = std::env::var("NOVA_GGUF").expect("NOVA_GGUF");
        let arch = super::read_architecture(std::path::Path::new(&path));
        eprintln!("arch={arch:?}");
        assert!(arch.is_some());
    }
}

#[allow(
    dead_code,
    non_camel_case_types,
    non_snake_case,
    non_upper_case_globals,
    unnecessary_transmutes
)]
mod ffi {
    include!(concat!(env!("OUT_DIR"), "/bindings.rs"));
}

use std::ffi::CString;
use std::io::{self, Write};
use std::time::Instant;

struct Args {
    model: String,
    prompt: String,
    ctx: u32,
    gpu: bool,
    tokens: u32,
}

fn parse_args() -> Result<Args, String> {
    let mut model = None;
    let mut prompt = None;
    let mut ctx: u32 = 4096;
    let mut gpu = true;
    let mut tokens: u32 = 64;

    let mut it = std::env::args().skip(1);
    while let Some(flag) = it.next() {
        let val = it
            .next()
            .ok_or_else(|| format!("missing value for {flag}"))?;
        match flag.as_str() {
            "--model" => model = Some(val),
            "--prompt" => prompt = Some(val),
            "--ctx" => ctx = val.parse().map_err(|_| format!("invalid --ctx: {val}"))?,
            "--gpu" => {
                gpu = match val.as_str() {
                    "on" => true,
                    "off" => false,
                    _ => return Err(format!("invalid --gpu (expected on|off): {val}")),
                };
            }
            "--tokens" => tokens = val.parse().map_err(|_| format!("invalid --tokens: {val}"))?,
            other => return Err(format!("unknown argument: {other}")),
        }
    }

    Ok(Args {
        model: model.ok_or("missing --model")?,
        prompt: prompt.ok_or("missing --prompt")?,
        ctx,
        gpu,
        tokens,
    })
}

fn peak_rss_mb() -> u64 {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        let Ok(status) = std::fs::read_to_string("/proc/self/status") else {
            return 0;
        };
        for line in status.lines() {
            if let Some(rest) = line.strip_prefix("VmHWM:") {
                if let Some(kb_str) = rest.split_whitespace().next() {
                    if let Ok(kb) = kb_str.parse::<u64>() {
                        return kb / 1024;
                    }
                }
            }
        }
        0
    }
    #[cfg(target_os = "macos")]
    {
        #[repr(C)]
        struct Timeval {
            tv_sec: i64,
            tv_usec: i64,
        }
        #[repr(C)]
        struct RUsage {
            ru_utime: Timeval,
            ru_stime: Timeval,
            ru_maxrss: i64,
            _rest: [i64; 13],
        }
        extern "C" {
            fn getrusage(who: i32, usage: *mut RUsage) -> i32;
        }
        const RUSAGE_SELF: i32 = 0;
        let mut usage = std::mem::MaybeUninit::<RUsage>::zeroed();
        let rc = unsafe { getrusage(RUSAGE_SELF, usage.as_mut_ptr()) };
        if rc != 0 {
            return 0;
        }
        let maxrss = unsafe { usage.assume_init().ru_maxrss };
        if maxrss > 0 {
            (maxrss as u64) / (1024 * 1024)
        } else {
            0
        }
    }
    #[cfg(not(any(target_os = "linux", target_os = "android", target_os = "macos")))]
    {
        0
    }
}

fn flush_utf8(pending: &mut Vec<u8>, out: &mut impl Write, finish: bool) -> io::Result<()> {
    loop {
        match std::str::from_utf8(pending) {
            Ok(s) => {
                if !s.is_empty() {
                    out.write_all(s.as_bytes())?;
                    out.flush()?;
                }
                pending.clear();
                break;
            }
            Err(e) => {
                let valid = e.valid_up_to();
                if valid > 0 {
                    out.write_all(&pending[..valid])?;
                    out.flush()?;
                    pending.drain(..valid);
                }
                match e.error_len() {
                    Some(bad_len) => {
                        out.write_all("\u{FFFD}".as_bytes())?;
                        out.flush()?;
                        pending.drain(..bad_len);
                    }
                    None => {
                        if finish && !pending.is_empty() {
                            out.write_all("\u{FFFD}".as_bytes())?;
                            out.flush()?;
                            pending.clear();
                        }
                        break;
                    }
                }
            }
        }
    }
    Ok(())
}

unsafe fn tokenize(
    vocab: *const ffi::llama_vocab,
    text: &str,
    add_special: bool,
    parse_special: bool,
) -> Vec<ffi::llama_token> {
    let n_max = text.len() as i32 + 32;
    let mut tokens = vec![0 as ffi::llama_token; n_max as usize];
    let n = ffi::llama_tokenize(
        vocab,
        text.as_ptr().cast(),
        text.len() as i32,
        tokens.as_mut_ptr(),
        n_max,
        add_special,
        parse_special,
    );
    if n < 0 {
        let needed = (-n) as usize;
        tokens.resize(needed, 0);
        let n2 = ffi::llama_tokenize(
            vocab,
            text.as_ptr().cast(),
            text.len() as i32,
            tokens.as_mut_ptr(),
            needed as i32,
            add_special,
            parse_special,
        );
        assert!(n2 >= 0, "llama_tokenize failed: {n2}");
        tokens.truncate(n2 as usize);
    } else {
        tokens.truncate(n as usize);
    }
    tokens
}

unsafe fn token_to_piece_into(
    vocab: *const ffi::llama_vocab,
    token: ffi::llama_token,
    out: &mut Vec<u8>,
) {
    let mut buf = [0u8; 64];
    let n = ffi::llama_token_to_piece(
        vocab,
        token,
        buf.as_mut_ptr().cast(),
        buf.len() as i32,
        0,
        false,
    );
    if n >= 0 {
        out.extend_from_slice(&buf[..n as usize]);
    } else {
        let needed = (-n) as usize;
        let mut big = vec![0u8; needed];
        let n2 = ffi::llama_token_to_piece(
            vocab,
            token,
            big.as_mut_ptr().cast(),
            needed as i32,
            0,
            false,
        );
        if n2 > 0 {
            out.extend_from_slice(&big[..n2 as usize]);
        }
    }
}

unsafe fn decode_chunk(
    ctx: *mut ffi::llama_context,
    tokens: &[ffi::llama_token],
    start_pos: i32,
    output_last_logits: bool,
) {
    let n = tokens.len();
    let mut pos: Vec<ffi::llama_pos> = (0..n).map(|i| start_pos + i as i32).collect();
    let mut n_seq_id = vec![1i32; n];
    let mut seq0: ffi::llama_seq_id = 0;
    let seq0_ptr: *mut ffi::llama_seq_id = &mut seq0;
    let mut seq_id_ptrs: Vec<*mut ffi::llama_seq_id> = vec![seq0_ptr; n];
    let mut logits = vec![0i8; n];
    if output_last_logits && n > 0 {
        logits[n - 1] = 1;
    }

    let batch = ffi::llama_batch {
        n_tokens: n as i32,
        token: tokens.as_ptr().cast_mut(),
        embd: std::ptr::null_mut(),
        pos: pos.as_mut_ptr(),
        n_seq_id: n_seq_id.as_mut_ptr(),
        seq_id: seq_id_ptrs.as_mut_ptr(),
        logits: logits.as_mut_ptr(),
    };

    let rc = ffi::llama_decode(ctx, batch);
    assert!(rc == 0, "llama_decode failed: {rc}");
}

fn main() {
    let args = match parse_args() {
        Ok(a) => a,
        Err(e) => {
            eprintln!("error: {e}");
            eprintln!("usage: probe --model <path.gguf> --prompt <text> --ctx 4096 --gpu on|off --tokens 64");
            std::process::exit(2);
        }
    };

    let model_path = CString::new(args.model.as_str()).expect("model path contains NUL");
    let chunk_size = args.ctx.min(2048) as usize;

    unsafe {
        ffi::llama_backend_init();

        let use_gpu = args.gpu && ffi::llama_supports_gpu_offload();
        let backend_label = if use_gpu { "GPU" } else { "CPU" };

        let mut model_params = ffi::llama_model_default_params();
        model_params.n_gpu_layers = if use_gpu { 99 } else { 0 };
        let model = ffi::llama_model_load_from_file(model_path.as_ptr(), model_params);
        if model.is_null() {
            eprintln!("error: failed to load model {}", args.model);
            ffi::llama_backend_free();
            std::process::exit(1);
        }

        let mut ctx_params = ffi::llama_context_default_params();
        ctx_params.n_ctx = args.ctx;
        ctx_params.n_batch = chunk_size as u32;
        let ctx = ffi::llama_init_from_model(model, ctx_params);
        if ctx.is_null() {
            eprintln!("error: failed to create context");
            ffi::llama_model_free(model);
            ffi::llama_backend_free();
            std::process::exit(1);
        }

        let vocab = ffi::llama_model_get_vocab(model);
        let prompt_tokens = tokenize(vocab, &args.prompt, true, true);
        if prompt_tokens.is_empty() {
            eprintln!("error: prompt tokenized to 0 tokens");
            ffi::llama_free(ctx);
            ffi::llama_model_free(model);
            ffi::llama_backend_free();
            std::process::exit(1);
        }
        if prompt_tokens.len() >= args.ctx as usize {
            eprintln!(
                "error: prompt ({} tokens) exceeds context ({})",
                prompt_tokens.len(),
                args.ctx
            );
            ffi::llama_free(ctx);
            ffi::llama_model_free(model);
            ffi::llama_backend_free();
            std::process::exit(1);
        }

        let mut pos: i32 = 0;
        let total_prompt = prompt_tokens.len();

        let prefill_start = Instant::now();
        for (chunk_idx, chunk) in prompt_tokens.chunks(chunk_size).enumerate() {
            let is_last = (chunk_idx + 1) * chunk_size >= total_prompt;
            decode_chunk(ctx, chunk, pos, is_last);
            pos += chunk.len() as i32;
        }
        let prefill_secs = prefill_start.elapsed().as_secs_f64();

        let sparams = ffi::llama_sampler_chain_default_params();
        let sampler = ffi::llama_sampler_chain_init(sparams);
        ffi::llama_sampler_chain_add(sampler, ffi::llama_sampler_init_top_k(20));
        ffi::llama_sampler_chain_add(sampler, ffi::llama_sampler_init_top_p(0.8, 1));
        ffi::llama_sampler_chain_add(sampler, ffi::llama_sampler_init_temp(0.7));
        ffi::llama_sampler_chain_add(sampler, ffi::llama_sampler_init_dist(42));

        let mut stdout = io::stdout().lock();
        let mut pending = Vec::new();
        let mut generated: u32 = 0;

        let decode_start = Instant::now();
        for _ in 0..args.tokens {
            let token = ffi::llama_sampler_sample(sampler, ctx, -1);
            ffi::llama_sampler_accept(sampler, token);
            if ffi::llama_vocab_is_eog(vocab, token) {
                break;
            }

            token_to_piece_into(vocab, token, &mut pending);
            let _ = flush_utf8(&mut pending, &mut stdout, false);
            generated += 1;

            if generated >= args.tokens || pos >= args.ctx as i32 {
                break;
            }

            decode_chunk(ctx, &[token], pos, true);
            pos += 1;
        }
        let decode_secs = decode_start.elapsed().as_secs_f64();
        let _ = flush_utf8(&mut pending, &mut stdout, true);
        let _ = writeln!(stdout);

        ffi::llama_sampler_free(sampler);
        ffi::llama_free(ctx);
        ffi::llama_model_free(model);
        ffi::llama_backend_free();

        let prefill_tok_s = if prefill_secs > 0.0 {
            total_prompt as f64 / prefill_secs
        } else {
            0.0
        };
        let decode_tok_s = if decode_secs > 0.0 {
            generated as f64 / decode_secs
        } else {
            0.0
        };
        println!(
            "SUMMARY prefill_tok_s={prefill_tok_s:.2} decode_tok_s={decode_tok_s:.2} backend={backend_label} peak_rss_mb={}",
            peak_rss_mb()
        );
    }
}

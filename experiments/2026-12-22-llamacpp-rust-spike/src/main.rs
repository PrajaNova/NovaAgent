use llama_cpp_2::context::params::LlamaContextParams;
use llama_cpp_2::llama_backend::LlamaBackend;
use llama_cpp_2::llama_batch::LlamaBatch;
use llama_cpp_2::model::params::LlamaModelParams;
use llama_cpp_2::model::LlamaModel;
use llama_cpp_2::sampling::LlamaSampler;
use std::io::{self, Write};
use std::num::NonZeroU32;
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
        // macOS reports ru_maxrss in bytes.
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

fn main() {
    let args = match parse_args() {
        Ok(a) => a,
        Err(e) => {
            eprintln!("error: {e}");
            eprintln!("usage: probe --model <path.gguf> --prompt <text> --ctx 4096 --gpu on|off --tokens 64");
            std::process::exit(2);
        }
    };

    let backend = LlamaBackend::init().expect("failed to init llama backend");
    let use_gpu = args.gpu && backend.supports_gpu_offload();
    let backend_label = if use_gpu { "GPU" } else { "CPU" };

    let model_params = LlamaModelParams::default().with_n_gpu_layers(if use_gpu { 99 } else { 0 });
    let model = LlamaModel::load_from_file(&backend, &args.model, &model_params)
        .expect("failed to load model");

    let n_ctx = NonZeroU32::new(args.ctx).expect("--ctx must be > 0");
    let ctx_params = LlamaContextParams::default()
        .with_n_ctx(Some(n_ctx))
        .with_n_batch(args.ctx.min(2048));
    let mut ctx = model
        .new_context(&backend, ctx_params)
        .expect("failed to create context");

    let vocab = model.vocab();
    let prompt_tokens = vocab.tokenize(args.prompt.as_bytes(), true, true);
    if prompt_tokens.is_empty() {
        eprintln!("error: prompt tokenized to 0 tokens");
        std::process::exit(1);
    }
    if prompt_tokens.len() >= args.ctx as usize {
        eprintln!(
            "error: prompt ({} tokens) exceeds context ({})",
            prompt_tokens.len(),
            args.ctx
        );
        std::process::exit(1);
    }

    let mut batch = LlamaBatch::new(args.ctx.min(2048) as usize, 1);
    let mut pos: i32 = 0;

    let prefill_start = Instant::now();
    let chunk_size = args.ctx.min(2048) as usize;
    let total_prompt = prompt_tokens.len();
    for (chunk_idx, chunk) in prompt_tokens.chunks(chunk_size).enumerate() {
        batch.clear();
        let is_last_chunk = (chunk_idx + 1) * chunk_size >= total_prompt;
        for (i, &tok) in chunk.iter().enumerate() {
            let need_logits = is_last_chunk && i + 1 == chunk.len();
            batch.add(tok, pos, &[0], need_logits).expect("batch.add failed");
            pos += 1;
        }
        ctx.decode(&mut batch).expect("prefill decode failed");
    }
    let prefill_secs = prefill_start.elapsed().as_secs_f64();

    let mut sampler = LlamaSampler::chain_simple([
        LlamaSampler::top_k(20),
        LlamaSampler::top_p(0.8, 1),
        LlamaSampler::temp(0.7),
        LlamaSampler::dist(42),
    ]);

    let mut stdout = io::stdout().lock();
    let mut pending = Vec::new();
    let mut generated: u32 = 0;

    let decode_start = Instant::now();
    for _ in 0..args.tokens {
        let token = sampler.sample(&ctx, batch.n_tokens() - 1);
        sampler.accept(token);
        if vocab.is_eog(token) {
            break;
        }

        vocab.token_to_piece_into(token, &mut pending, false, None);
        let _ = flush_utf8(&mut pending, &mut stdout, false);
        generated += 1;

        if generated >= args.tokens || pos >= args.ctx as i32 {
            break;
        }

        batch.clear();
        batch.add(token, pos, &[0], true).expect("batch.add failed");
        pos += 1;
        ctx.decode(&mut batch).expect("decode failed");
    }
    let decode_secs = decode_start.elapsed().as_secs_f64();
    let _ = flush_utf8(&mut pending, &mut stdout, true);
    let _ = writeln!(stdout);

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

#[allow(
    dead_code,
    non_camel_case_types,
    non_snake_case,
    non_upper_case_globals,
    unnecessary_transmutes,
    clippy::all
)]
mod ffi {
    include!(concat!(env!("OUT_DIR"), "/bindings.rs"));
}

use std::ffi::CString;
use std::path::Path;
use std::ptr;
use std::sync::Once;

use nova_ports::{LoadOptions, RuntimeInfo};
use nova_types::LlmError;

use crate::backend::{Backend, SamplerConfig, TokenId};

static BACKEND_INIT: Once = Once::new();

fn ensure_backend_init() {
    BACKEND_INIT.call_once(|| unsafe {
        ffi::llama_backend_init();
    });
}

fn gen_err(message: impl Into<String>) -> LlmError {
    LlmError::GenerationFailed {
        evicted_switch: false,
        evicted_delete: false,
        message: message.into(),
    }
}

pub(crate) struct RealBackend {
    model: *mut ffi::llama_model,
    ctx: *mut ffi::llama_context,
    vocab: *const ffi::llama_vocab,
    sampler: *mut ffi::llama_sampler,
    chunk_size: usize,
    ctx_size: u32,
    pos: i32,
    info: Option<RuntimeInfo>,
}

// Safety: llama.cpp pointers are only accessed while holding LlamaRuntime's Mutex.
unsafe impl Send for RealBackend {}

impl RealBackend {
    pub(crate) fn new() -> Self {
        Self {
            model: ptr::null_mut(),
            ctx: ptr::null_mut(),
            vocab: ptr::null(),
            sampler: ptr::null_mut(),
            chunk_size: 0,
            ctx_size: 0,
            pos: 0,
            info: None,
        }
    }

    fn ensure_sampler(&mut self, cfg: &SamplerConfig) -> *mut ffi::llama_sampler {
        if self.sampler.is_null() {
            unsafe {
                let sparams = ffi::llama_sampler_chain_default_params();
                let sampler = ffi::llama_sampler_chain_init(sparams);
                if cfg.top_k > 0 {
                    ffi::llama_sampler_chain_add(
                        sampler,
                        ffi::llama_sampler_init_top_k(cfg.top_k as i32),
                    );
                }
                if cfg.top_p > 0.0 && cfg.top_p < 1.0 {
                    ffi::llama_sampler_chain_add(
                        sampler,
                        ffi::llama_sampler_init_top_p(cfg.top_p, 1),
                    );
                }
                if cfg.temperature <= 0.0 {
                    ffi::llama_sampler_chain_add(sampler, ffi::llama_sampler_init_greedy());
                } else {
                    ffi::llama_sampler_chain_add(
                        sampler,
                        ffi::llama_sampler_init_temp(cfg.temperature),
                    );
                    ffi::llama_sampler_chain_add(
                        sampler,
                        ffi::llama_sampler_init_dist(ffi::LLAMA_DEFAULT_SEED),
                    );
                }
                self.sampler = sampler;
            }
        }
        self.sampler
    }

    fn decode_chunk(
        &mut self,
        tokens: &[TokenId],
        output_last_logits: bool,
    ) -> Result<(), LlmError> {
        let n = tokens.len();
        if n == 0 {
            return Ok(());
        }
        let start_pos = self.pos;
        let mut pos: Vec<ffi::llama_pos> = (0..n).map(|i| start_pos + i as i32).collect();
        let mut n_seq_id = vec![1i32; n];
        let mut seq0: ffi::llama_seq_id = 0;
        let seq0_ptr: *mut ffi::llama_seq_id = &mut seq0;
        let mut seq_id_ptrs: Vec<*mut ffi::llama_seq_id> = vec![seq0_ptr; n];
        let mut logits = vec![0i8; n];
        if output_last_logits {
            logits[n - 1] = 1;
        }

        let batch = ffi::llama_batch {
            n_tokens: n as i32,
            token: tokens.as_ptr().cast_mut(),
            embd: ptr::null_mut(),
            pos: pos.as_mut_ptr(),
            n_seq_id: n_seq_id.as_mut_ptr(),
            seq_id: seq_id_ptrs.as_mut_ptr(),
            logits: logits.as_mut_ptr(),
        };

        let rc = unsafe { ffi::llama_decode(self.ctx, batch) };
        if rc == 1 {
            return Err(LlmError::ContextOverflow);
        }
        if rc != 0 {
            return Err(gen_err(format!("llama_decode failed with code {rc}")));
        }
        self.pos += n as i32;
        Ok(())
    }
}

impl Drop for RealBackend {
    fn drop(&mut self) {
        self.free();
    }
}

impl Backend for RealBackend {
    fn gpu_available(&self) -> bool {
        ensure_backend_init();
        unsafe { ffi::llama_supports_gpu_offload() }
    }

    fn load(
        &mut self,
        path: &str,
        opts: &LoadOptions,
        use_gpu: bool,
    ) -> Result<RuntimeInfo, LlmError> {
        self.free();
        ensure_backend_init();

        if !Path::new(path).is_file() {
            return Err(LlmError::LoadFailed {
                message: format!("{path}: model file not found"),
            });
        }
        let c_path = CString::new(path).map_err(|_| LlmError::LoadFailed {
            message: format!("{path}: model path contains a NUL byte"),
        })?;

        let requested_ctx = if opts.context_tokens == 0 {
            4096
        } else {
            opts.context_tokens
        };
        let chunk_size = requested_ctx.min(2048);
        let threads = if opts.threads == 0 {
            4
        } else {
            opts.threads as i32
        };

        unsafe {
            let mut model_params = ffi::llama_model_default_params();
            model_params.n_gpu_layers = if use_gpu { 99 } else { 0 };
            let model = ffi::llama_model_load_from_file(c_path.as_ptr(), model_params);
            if model.is_null() {
                return Err(LlmError::LoadFailed {
                    message: format!("{path}: failed to load GGUF model"),
                });
            }

            let mut ctx_params = ffi::llama_context_default_params();
            ctx_params.n_ctx = requested_ctx;
            ctx_params.n_batch = chunk_size;
            ctx_params.n_threads = threads;
            ctx_params.n_threads_batch = threads;
            let ctx = ffi::llama_init_from_model(model, ctx_params);
            if ctx.is_null() {
                ffi::llama_model_free(model);
                return Err(LlmError::LoadFailed {
                    message: format!("{path}: failed to create llama context"),
                });
            }

            let vocab = ffi::llama_model_get_vocab(model);
            let ctx_size = ffi::llama_n_ctx(ctx);
            let model_bytes = ffi::llama_model_size(model);
            let kv_bytes = ffi::llama_state_get_size(ctx) as u64;
            let max_context = ffi::llama_model_n_ctx_train(model).max(0) as u32;
            let info = RuntimeInfo {
                backend: if use_gpu { "GPU" } else { "CPU" }.to_string(),
                model_bytes,
                kv_bytes,
                max_context,
            };

            self.model = model;
            self.ctx = ctx;
            self.vocab = vocab;
            self.chunk_size = chunk_size as usize;
            self.ctx_size = ctx_size;
            self.pos = 0;
            self.info = Some(info.clone());
            Ok(info)
        }
    }

    fn is_loaded(&self) -> bool {
        !self.ctx.is_null()
    }

    fn context_size(&self) -> u32 {
        self.ctx_size
    }

    fn info(&self) -> Option<RuntimeInfo> {
        self.info.clone()
    }

    fn tokenize(&self, text: &str) -> Result<Vec<TokenId>, LlmError> {
        if self.vocab.is_null() {
            return Err(gen_err("model is not loaded"));
        }
        let n_max = text.len() as i32 + 32;
        let mut tokens = vec![0 as ffi::llama_token; n_max as usize];
        unsafe {
            let n = ffi::llama_tokenize(
                self.vocab,
                text.as_ptr().cast(),
                text.len() as i32,
                tokens.as_mut_ptr(),
                n_max,
                true,
                true,
            );
            if n < 0 {
                let needed = (-n) as usize;
                tokens.resize(needed, 0);
                let n2 = ffi::llama_tokenize(
                    self.vocab,
                    text.as_ptr().cast(),
                    text.len() as i32,
                    tokens.as_mut_ptr(),
                    needed as i32,
                    true,
                    true,
                );
                if n2 < 0 {
                    return Err(gen_err(format!("llama_tokenize failed with code {n2}")));
                }
                tokens.truncate(n2 as usize);
            } else {
                tokens.truncate(n as usize);
            }
        }
        Ok(tokens)
    }

    fn prefill(&mut self, tokens: &[TokenId]) -> Result<(), LlmError> {
        if self.ctx.is_null() {
            return Err(gen_err("model is not loaded"));
        }
        self.reset_sampler();
        unsafe {
            let mem = ffi::llama_get_memory(self.ctx);
            if !mem.is_null() {
                ffi::llama_memory_clear(mem, true);
            }
        }
        self.pos = 0;

        let total = tokens.len();
        let chunk_size = self.chunk_size.max(1);
        for (idx, chunk) in tokens.chunks(chunk_size).enumerate() {
            let is_last = (idx + 1) * chunk_size >= total;
            self.decode_chunk(chunk, is_last)?;
        }
        Ok(())
    }

    fn sample(&mut self, sampler: &SamplerConfig) -> Result<Option<TokenId>, LlmError> {
        if self.ctx.is_null() || self.vocab.is_null() {
            return Err(gen_err("model is not loaded"));
        }
        let s = self.ensure_sampler(sampler);
        unsafe {
            let token = ffi::llama_sampler_sample(s, self.ctx, -1);
            ffi::llama_sampler_accept(s, token);
            if ffi::llama_vocab_is_eog(self.vocab, token) {
                return Ok(None);
            }
            Ok(Some(token))
        }
    }

    fn decode_step(&mut self, token: TokenId) -> Result<(), LlmError> {
        if self.ctx.is_null() {
            return Err(gen_err("model is not loaded"));
        }
        self.decode_chunk(&[token], true)
    }

    fn token_to_piece(&self, token: TokenId) -> Result<Vec<u8>, LlmError> {
        if self.vocab.is_null() {
            return Err(gen_err("model is not loaded"));
        }
        let mut buf = [0u8; 64];
        unsafe {
            let n = ffi::llama_token_to_piece(
                self.vocab,
                token,
                buf.as_mut_ptr().cast(),
                buf.len() as i32,
                0,
                false,
            );
            if n >= 0 {
                return Ok(buf[..n as usize].to_vec());
            }
            let needed = (-n) as usize;
            let mut big = vec![0u8; needed];
            let n2 = ffi::llama_token_to_piece(
                self.vocab,
                token,
                big.as_mut_ptr().cast(),
                needed as i32,
                0,
                false,
            );
            if n2 < 0 {
                return Err(gen_err(format!(
                    "llama_token_to_piece failed with code {n2}"
                )));
            }
            big.truncate(n2 as usize);
            Ok(big)
        }
    }

    fn reset_sampler(&mut self) {
        if !self.sampler.is_null() {
            unsafe {
                ffi::llama_sampler_free(self.sampler);
            }
            self.sampler = ptr::null_mut();
        }
    }

    fn free(&mut self) {
        self.reset_sampler();
        if !self.ctx.is_null() {
            unsafe {
                ffi::llama_free(self.ctx);
            }
            self.ctx = ptr::null_mut();
        }
        if !self.model.is_null() {
            unsafe {
                ffi::llama_model_free(self.model);
            }
            self.model = ptr::null_mut();
        }
        self.vocab = ptr::null();
        self.chunk_size = 0;
        self.ctx_size = 0;
        self.pos = 0;
        self.info = None;
    }
}

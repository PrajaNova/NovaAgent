use crate::ffi;

use std::ffi::CString;
use std::path::{Path, PathBuf};
use std::ptr;
use std::sync::Once;
use std::time::Instant;

use nova_ports::{LoadOptions, RuntimeInfo};
use nova_types::LlmError;

use crate::backend::{Backend, ParsedMsg, SamplerConfig, TokenId, TurnStart};
use crate::chat::{NativeChat, NativeTurn};
use crate::disk_cache::{self, DiskWriter, ReadOutcome, WriteJob};
use crate::log;
use crate::media::NativeMedia;
use crate::prompt_cache::{PromptCache, Reuse, Snapshot};

const PROMPT_CACHE_MAX_BYTES: usize = 192 * 1024 * 1024;
/// Stands in `live` for each position a media chunk filled; no real token equals it, so a later prompt
/// never reuses past the media (the user snapshot before it still does).
const MEDIA_TOKEN: TokenId = -1;

static BACKEND_INIT: Once = Once::new();

fn ensure_backend_init() {
    BACKEND_INIT.call_once(|| unsafe {
        #[cfg(target_os = "android")]
        if std::env::var_os("GGML_OPENCL_OPFILTER").is_none() {
            // llama.cpp's OpenCL GATED_DELTA_NET kernel (commit 8fc9d4a) gives wrong results
            // on the S22 Adreno GPU, so Qwen3.5 replies are nonsense; this regex makes ggml
            // run that one op on the CPU. Remove once llama.cpp fixes the kernel
            // (feature 35, native tool calling).
            std::env::set_var("GGML_OPENCL_OPFILTER", "GATED_DELTA_NET");
        }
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
    chat: Option<NativeChat>,
    media: Option<NativeMedia>,
    turn: Option<NativeTurn>,
    fed_text: String,
    chunk_size: usize,
    ctx_size: u32,
    pos: i32,
    live: Vec<TokenId>,
    cache: PromptCache,
    cache_enabled: bool,
    disk_cache_path: Option<PathBuf>,
    disk_cache_key: Option<String>,
    disk_keep_tokens: Option<Vec<TokenId>>,
    last_written_tokens: Option<Vec<TokenId>>,
    disk_restore_failed: bool,
    disk_writer: DiskWriter,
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
            chat: None,
            media: None,
            turn: None,
            fed_text: String::new(),
            chunk_size: 0,
            ctx_size: 0,
            pos: 0,
            live: Vec::new(),
            cache: PromptCache::new(PROMPT_CACHE_MAX_BYTES),
            cache_enabled: true,
            disk_cache_path: None,
            disk_cache_key: None,
            disk_keep_tokens: None,
            last_written_tokens: None,
            disk_restore_failed: false,
            disk_writer: DiskWriter::new(),
            info: None,
        }
    }

    fn clear_memory(&mut self) {
        if !self.ctx.is_null() {
            unsafe {
                let mem = ffi::llama_get_memory(self.ctx);
                if !mem.is_null() {
                    ffi::llama_memory_clear(mem, true);
                }
            }
        }
        self.pos = 0;
        self.live.clear();
    }

    fn capture_snapshot(&self, tokens: &[TokenId]) -> Option<Snapshot> {
        let size = unsafe { ffi::llama_state_seq_get_size_ext(self.ctx, 0, 0) };
        if size == 0 || size > PROMPT_CACHE_MAX_BYTES {
            log::info(&format!(
                "cache skip snapshot tokens={} size_bytes={size} max_bytes={PROMPT_CACHE_MAX_BYTES}",
                tokens.len()
            ));
            return None;
        }
        let mut buf = vec![0u8; size];
        let written =
            unsafe { ffi::llama_state_seq_get_data_ext(self.ctx, buf.as_mut_ptr(), size, 0, 0) };
        if written == 0 || written > size {
            log::info(&format!(
                "cache snapshot failed tokens={} written={written} size={size}",
                tokens.len()
            ));
            return None;
        }
        buf.truncate(written);
        log::info(&format!(
            "cache saved tokens={} bytes={written}",
            tokens.len()
        ));
        Some(Snapshot {
            tokens: tokens.to_vec(),
            state: buf,
        })
    }

    fn decode_range(
        &mut self,
        tokens: &[TokenId],
        output_last_logits: bool,
    ) -> Result<(), LlmError> {
        let total = tokens.len();
        let chunk_size = self.chunk_size.max(1);
        for (idx, chunk) in tokens.chunks(chunk_size).enumerate() {
            let is_last = output_last_logits && (idx + 1) * chunk_size >= total;
            self.decode_chunk(chunk, is_last)?;
        }
        Ok(())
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
            self.clear_memory();
            return Err(LlmError::ContextOverflow);
        }
        if rc != 0 {
            self.clear_memory();
            return Err(gen_err(format!("llama_decode failed with code {rc}")));
        }
        self.pos += n as i32;
        self.live.extend_from_slice(tokens);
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
            if opts.projector.is_some() {
                // Speech runs in sequence 1 next to the prompt's sequence 0, in one shared KV buffer.
                ctx_params.n_seq_max = 2;
                ctx_params.kv_unified = true;
            }
            let ctx = ffi::llama_init_from_model(model, ctx_params);
            if ctx.is_null() {
                ffi::llama_model_free(model);
                return Err(LlmError::LoadFailed {
                    message: format!("{path}: failed to create llama context"),
                });
            }

            let chat = match NativeChat::new(model) {
                Ok(chat) => chat,
                Err(err) => {
                    ffi::llama_free(ctx);
                    ffi::llama_model_free(model);
                    return Err(LlmError::LoadFailed {
                        message: format!("{path}: chat template: {err}"),
                    });
                }
            };

            let media = match opts.projector.as_deref() {
                None => None,
                Some(mmproj) => match NativeMedia::new(model, mmproj, threads) {
                    Ok(m) => Some(m),
                    Err(err) => {
                        drop(chat);
                        ffi::llama_free(ctx);
                        ffi::llama_model_free(model);
                        return Err(LlmError::LoadFailed {
                            message: format!("{mmproj}: projector: {err}"),
                        });
                    }
                },
            };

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
            self.chat = Some(chat);
            self.media = media;
            self.turn = None;
            self.fed_text.clear();
            self.chunk_size = chunk_size as usize;
            self.ctx_size = ctx_size;
            self.pos = 0;
            self.live.clear();
            self.cache.clear();
            self.disk_cache_path = Some(disk_cache::cache_path(Path::new(path)));
            self.disk_cache_key = disk_cache::make_key(
                Path::new(path),
                ctx_size,
                chunk_size,
                &info.backend,
                option_env!("NOVA_LLAMA_COMMIT").unwrap_or(""),
            );
            self.disk_keep_tokens = None;
            self.last_written_tokens = None;
            self.disk_restore_failed = false;
            if self.cache_enabled {
                if let (Some(cache_path), Some(key)) = (
                    self.disk_cache_path.as_deref(),
                    self.disk_cache_key.as_deref(),
                ) {
                    let read_start = Instant::now();
                    match disk_cache::read_snapshot(cache_path, key) {
                        ReadOutcome::Miss => {
                            log::info(&format!(
                                "disk cache read=miss tokens=0 bytes=0 ms={}",
                                read_start.elapsed().as_millis()
                            ));
                        }
                        ReadOutcome::Bad(reason) => {
                            log::info(&format!(
                                "disk cache read=bad tokens=0 bytes=0 ms={} reason={reason}",
                                read_start.elapsed().as_millis()
                            ));
                        }
                        ReadOutcome::Ok(snap) => {
                            let tokens = snap.tokens.len();
                            let bytes = snap.state.len();
                            self.disk_keep_tokens = Some(snap.tokens.clone());
                            self.last_written_tokens = Some(snap.tokens.clone());
                            self.cache.insert_user_from_disk(snap);
                            log::info(&format!(
                                "disk cache read=ok tokens={tokens} bytes={bytes} ms={}",
                                read_start.elapsed().as_millis()
                            ));
                        }
                    }
                }
            }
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

    fn prefill(&mut self, tokens: &[TokenId], keep_prompt: bool) -> Result<usize, LlmError> {
        if self.ctx.is_null() {
            return Err(gen_err("model is not loaded"));
        }

        let mut hit = "none";
        let mut reused = 0usize;
        let mut restored_keep: Option<usize> = None;
        let mut save_ms = 0u128;
        let mut restore_ms = 0u128;

        let reuse = if self.cache_enabled {
            self.cache.choose(tokens, &self.live)
        } else {
            Reuse::None
        };

        match reuse {
            Reuse::None => {
                self.clear_memory();
            }
            Reuse::Live { keep } => {
                debug_assert_eq!(self.pos as usize, self.live.len());
                hit = "live";
                reused = keep;
            }
            Reuse::Snapshot { index, keep } => {
                let restore_start = Instant::now();
                self.clear_memory();
                let (written, expected) = {
                    let snap = self.cache.snapshot(index);
                    let expected = snap.state.len();
                    let written = unsafe {
                        ffi::llama_state_seq_set_data_ext(
                            self.ctx,
                            snap.state.as_ptr(),
                            expected,
                            0,
                            0,
                        )
                    };
                    (written, expected)
                };
                restore_ms = restore_start.elapsed().as_millis();
                if written > 0 && written == expected {
                    hit = "snapshot";
                    reused = keep;
                    restored_keep = Some(keep);
                    self.pos = keep as i32;
                    self.live.extend_from_slice(&tokens[..keep]);
                } else {
                    log::info(&format!(
                        "cache restore failed written={written} expected={expected}"
                    ));
                    if self.cache.is_from_disk(index) {
                        if let Some(path) = self.disk_cache_path.as_deref() {
                            let _ = std::fs::remove_file(path);
                        }
                        self.disk_keep_tokens = None;
                        self.last_written_tokens = None;
                        self.disk_restore_failed = true;
                        log::info("disk cache deleted after failed restore");
                    }
                    self.cache.remove_snapshot(index);
                    self.clear_memory();
                }
            }
        }

        let last_user_pos = if self.cache_enabled {
            self.turn
                .as_ref()
                .and_then(|t| t.message_starts(tokens).ok())
                .and_then(|starts| {
                    starts
                        .iter()
                        .rev()
                        .find(|(role, _)| role == "user")
                        .map(|(_, pos)| *pos)
                })
                .filter(|&u| u > 0 && u < tokens.len())
        } else {
            None
        };
        let user_cp = last_user_pos.filter(|&u| u > reused && !self.cache.has(&tokens[..u]));

        let mut saved_user_pos: Option<usize> = None;
        let mut decode_from = reused;
        if let Some(u) = user_cp {
            self.decode_range(&tokens[decode_from..u], false)?;
            let save_start = Instant::now();
            if let Some(snap) = self.capture_snapshot(&tokens[..u]) {
                self.cache.insert_user_with_keep(snap, keep_prompt);
                saved_user_pos = Some(u);
            }
            save_ms += save_start.elapsed().as_millis();
            decode_from = u;
        }

        if self.cache_enabled && keep_prompt {
            let keep_len = saved_user_pos
                .or_else(|| last_user_pos.filter(|&u| self.cache.mark_keep_by_tokens(&tokens[..u])))
                .or_else(|| {
                    restored_keep.filter(|&k| self.cache.mark_keep_by_tokens(&tokens[..k]))
                });
            if let Some(len) = keep_len {
                self.disk_keep_tokens = Some(tokens[..len].to_vec());
            }
        }

        self.decode_range(&tokens[decode_from..], true)?;

        if self.cache_enabled && !self.cache.has(tokens) {
            let save_start = Instant::now();
            if let Some(snap) = self.capture_snapshot(tokens) {
                self.cache.insert_end(snap);
            }
            save_ms += save_start.elapsed().as_millis();
        }

        log::info(&format!(
            "cache hit={hit} reused={reused} save_ms={save_ms} restore_ms={restore_ms} bytes_total={}",
            self.cache.total_bytes()
        ));
        Ok(reused)
    }

    fn has_media(&self) -> bool {
        self.media.is_some()
    }

    fn prefill_media(
        &mut self,
        prefix: &[TokenId],
        tail: &str,
        media: &[String],
        keep_prompt: bool,
    ) -> Result<(usize, usize), LlmError> {
        if self.media.is_none() {
            return Err(LlmError::NoVision);
        }
        let reused = self.prefill(prefix, keep_prompt)?;
        let start = self.pos;
        let n_batch = self.chunk_size.max(1) as i32;
        let eval_start = Instant::now();
        let end = self
            .media
            .as_ref()
            .expect("checked above")
            .eval(self.ctx, tail, media, start, n_batch)
            .map_err(|e| {
                self.clear_memory();
                gen_err(e)
            })?;
        let filled = (end - start).max(0) as usize;
        self.live.extend(std::iter::repeat_n(MEDIA_TOKEN, filled));
        self.pos = end;
        log::info(&format!(
            "media clips={} positions={filled} ms={}",
            media.len(),
            eval_start.elapsed().as_millis()
        ));
        Ok((reused, end as usize))
    }

    fn speak(&mut self, text: &str, voice: &str) -> Result<nova_types::Speech, LlmError> {
        let media = self.media.as_ref().ok_or(LlmError::NoVision)?;
        media.speak(self.ctx, text, voice).map_err(gen_err)
    }

    fn set_prompt_cache(&mut self, enabled: bool) {
        self.cache_enabled = enabled;
    }

    fn save_disk_cache(&mut self) {
        if !self.cache_enabled {
            return;
        }
        if self.disk_restore_failed {
            self.disk_restore_failed = false;
            return;
        }
        let (Some(path), Some(key)) = (self.disk_cache_path.as_ref(), self.disk_cache_key.as_ref())
        else {
            return;
        };
        let Some(target_tokens) = self.disk_keep_tokens.as_deref() else {
            return;
        };
        if self.last_written_tokens.as_deref() == Some(target_tokens) {
            return;
        }
        let Some(snap) = self.cache.user_by_tokens(target_tokens) else {
            return;
        };
        self.last_written_tokens = Some(snap.tokens.clone());
        self.disk_writer.enqueue(WriteJob {
            path: path.clone(),
            key: key.clone(),
            snap: snap.clone(),
        });
    }

    #[cfg(test)]
    fn corrupt_prompt_cache(&mut self) {
        self.cache.corrupt_all();
    }

    #[cfg(test)]
    fn seq_pos_max(&self, seq: i32) -> i32 {
        if self.ctx.is_null() {
            return -1;
        }
        unsafe {
            let mem = ffi::llama_get_memory(self.ctx);
            if mem.is_null() {
                -1
            } else {
                ffi::llama_memory_seq_pos_max(mem, seq)
            }
        }
    }

    fn begin_turn(
        &mut self,
        request_json: &str,
        sampler: &SamplerConfig,
    ) -> Result<TurnStart, LlmError> {
        self.end_turn();
        if self.model.is_null() {
            return Err(gen_err("model is not loaded"));
        }
        let chat = self
            .chat
            .as_ref()
            .ok_or_else(|| gen_err("chat template is not initialized"))?;
        let (turn, start) =
            NativeTurn::begin(chat, self.model, request_json, sampler).map_err(gen_err)?;
        self.turn = Some(turn);
        self.fed_text.clear();
        Ok(start)
    }

    fn sample(&mut self) -> Result<Option<TokenId>, LlmError> {
        if self.ctx.is_null() || self.vocab.is_null() {
            return Err(gen_err("model is not loaded"));
        }
        let turn = self
            .turn
            .as_mut()
            .ok_or_else(|| gen_err("no active turn"))?;
        let token = turn.sample(self.ctx).map_err(gen_err)?;
        unsafe {
            if ffi::llama_vocab_is_eog(self.vocab, token) {
                return Ok(None);
            }
        }
        Ok(Some(token))
    }

    fn feed(&mut self, text: &str) -> Result<ParsedMsg, LlmError> {
        let turn = self
            .turn
            .as_mut()
            .ok_or_else(|| gen_err("no active turn"))?;
        self.fed_text.push_str(text);
        turn.feed(text).map_err(gen_err)
    }

    fn finish_turn(&mut self) -> Result<ParsedMsg, LlmError> {
        let turn = self
            .turn
            .as_mut()
            .ok_or_else(|| gen_err("no active turn"))?;
        turn.finish().map_err(|_| LlmError::ToolCallParse {
            raw: self.fed_text.clone(),
        })
    }

    fn end_turn(&mut self) {
        self.turn = None;
        self.fed_text.clear();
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
                true,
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
                true,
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

    fn free(&mut self) {
        self.disk_writer.wait_idle();
        self.end_turn();
        self.chat = None;
        self.media = None;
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
        self.live.clear();
        self.cache.clear();
        self.disk_cache_path = None;
        self.disk_cache_key = None;
        self.disk_keep_tokens = None;
        self.last_written_tokens = None;
        self.disk_restore_failed = false;
        self.info = None;
    }
}

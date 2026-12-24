use std::sync::{Arc, Mutex};
use std::time::Instant;

use nova_ports::{GenOptions, LoadOptions, ModelRuntime, RuntimeInfo, TokenSink};
use nova_types::{GenStats, LlmError, LlmRequest};

mod arch;
mod backend;
#[cfg(feature = "native")]
mod chat;
#[cfg(feature = "native")]
#[allow(
    dead_code,
    non_camel_case_types,
    non_snake_case,
    non_upper_case_globals,
    unnecessary_transmutes,
    clippy::all
)]
pub(crate) mod ffi {
    include!(concat!(env!("OUT_DIR"), "/bindings.rs"));
}
mod disk_cache;
// Used by the native chat path; plain builds only run its unit tests.
#[cfg_attr(not(feature = "native"), allow(dead_code))]
mod grammar_enums;
mod log;
#[cfg(feature = "native")]
mod media;
mod prompt_cache;
#[cfg(feature = "native")]
mod real;
mod reply_stream;
mod request_json;
mod stream;
mod wire;

use backend::{Backend, SamplerConfig};
use reply_stream::ReplyStream;
use stream::{StopFilter, Utf8Decoder};

#[cfg(not(feature = "native"))]
struct StubBackend;

#[cfg(not(feature = "native"))]
impl Backend for StubBackend {
    fn gpu_available(&self) -> bool {
        false
    }

    fn load(
        &mut self,
        path: &str,
        _opts: &LoadOptions,
        _use_gpu: bool,
    ) -> Result<RuntimeInfo, LlmError> {
        Err(LlmError::LoadFailed {
            message: format!("{path}: runtime-llamacpp built without `native` feature"),
        })
    }

    fn is_loaded(&self) -> bool {
        false
    }

    fn context_size(&self) -> u32 {
        0
    }

    fn info(&self) -> Option<RuntimeInfo> {
        None
    }

    fn tokenize(&self, _text: &str) -> Result<Vec<backend::TokenId>, LlmError> {
        Err(LlmError::NotDownloaded)
    }

    fn prefill(
        &mut self,
        _tokens: &[backend::TokenId],
        _keep_prompt: bool,
    ) -> Result<usize, LlmError> {
        Err(LlmError::NotDownloaded)
    }

    fn begin_turn(
        &mut self,
        _request_json: &str,
        _sampler: &SamplerConfig,
    ) -> Result<backend::TurnStart, LlmError> {
        Err(LlmError::NotDownloaded)
    }

    fn sample(&mut self) -> Result<Option<backend::TokenId>, LlmError> {
        Err(LlmError::NotDownloaded)
    }

    fn feed(&mut self, _text: &str) -> Result<backend::ParsedMsg, LlmError> {
        Err(LlmError::NotDownloaded)
    }

    fn finish_turn(&mut self) -> Result<backend::ParsedMsg, LlmError> {
        Err(LlmError::NotDownloaded)
    }

    fn end_turn(&mut self) {}

    fn decode_step(&mut self, _token: backend::TokenId) -> Result<(), LlmError> {
        Err(LlmError::NotDownloaded)
    }

    fn token_to_piece(&self, _token: backend::TokenId) -> Result<Vec<u8>, LlmError> {
        Err(LlmError::NotDownloaded)
    }

    fn free(&mut self) {}
}

#[derive(Default)]
struct CancelState {
    gen_id: Option<u64>,
    cancelled: bool,
}

fn with_path_in_load_err(path: &str, err: LlmError) -> LlmError {
    match err {
        LlmError::LoadFailed { message } if !message.contains(path) => LlmError::LoadFailed {
            message: format!("{path}: {message}"),
        },
        other => other,
    }
}

fn gen_err(message: impl Into<String>) -> LlmError {
    LlmError::GenerationFailed {
        evicted_switch: false,
        evicted_delete: false,
        message: message.into(),
    }
}

fn format_gen_line(stats: GenStats, stop: &str) -> String {
    let prefill_tok_s = if stats.prefill_ms == 0 {
        0.0
    } else {
        stats.prompt_tokens as f64 * 1000.0 / stats.prefill_ms as f64
    };
    let decode_tok_s = if stats.decode_ms == 0 {
        0.0
    } else {
        stats.out_tokens as f64 * 1000.0 / stats.decode_ms as f64
    };
    format!(
        "gen prompt_tokens={} reused={} prefill_ms={} prefill_tok_s={prefill_tok_s:.1} out_tokens={} decode_ms={} decode_tok_s={decode_tok_s:.1} stop={stop}",
        stats.prompt_tokens,
        stats.reused_tokens,
        stats.prefill_ms,
        stats.out_tokens,
        stats.decode_ms
    )
}

#[derive(Default, Clone)]
struct LastGenStats {
    prompt_tokens: usize,
    reused: usize,
    prefill_ms: u128,
    #[cfg(test)]
    line: String,
    #[cfg(test)]
    prompt: String,
}

/// On-device inference runtime backed by llama.cpp (C API).
pub struct LlamaRuntime {
    backend: Mutex<Box<dyn Backend>>,
    cached_info: Mutex<Option<RuntimeInfo>>,
    cancel: Mutex<CancelState>,
    last_stats: Mutex<LastGenStats>,
}

impl Default for LlamaRuntime {
    fn default() -> Self {
        Self::new()
    }
}

impl LlamaRuntime {
    pub fn new() -> Self {
        #[cfg(feature = "native")]
        let backend: Box<dyn Backend> = Box::new(real::RealBackend::new());
        #[cfg(not(feature = "native"))]
        let backend: Box<dyn Backend> = Box::new(StubBackend);
        Self::with_backend(backend)
    }

    fn with_backend(backend: Box<dyn Backend>) -> Self {
        Self {
            backend: Mutex::new(backend),
            cached_info: Mutex::new(None),
            cancel: Mutex::new(CancelState::default()),
            last_stats: Mutex::new(LastGenStats::default()),
        }
    }

    #[doc(hidden)]
    pub fn last_gen_metrics(&self) -> (usize, usize, u128) {
        let s = self.last_stats.lock().unwrap_or_else(|e| e.into_inner());
        (s.prompt_tokens, s.reused, s.prefill_ms)
    }

    pub fn set_prompt_cache(&self, enabled: bool) {
        let mut backend = self.backend.lock().unwrap_or_else(|e| e.into_inner());
        backend.set_prompt_cache(enabled);
    }

    #[doc(hidden)]
    pub fn set_seed_for_test(&self, seed: Option<u32>) {
        #[cfg(feature = "native")]
        chat::set_seed_override(seed);
        #[cfg(not(feature = "native"))]
        let _ = seed;
    }

    #[doc(hidden)]
    pub fn render_prompt_tokens(&self, req: &LlmRequest) -> Result<Vec<i32>, LlmError> {
        let mut backend = self.backend.lock().unwrap_or_else(|e| e.into_inner());
        let request_json = request_json::to_chat_json(req).to_string();
        let sampler = SamplerConfig {
            temperature: 0.0,
            top_k: 1,
            top_p: 1.0,
        };
        let start = backend.begin_turn(&request_json, &sampler)?;
        let tokens = backend.tokenize(&start.prompt);
        backend.end_turn();
        tokens
    }

    #[cfg(test)]
    fn corrupt_prompt_cache(&self) {
        let mut backend = self.backend.lock().unwrap_or_else(|e| e.into_inner());
        backend.corrupt_prompt_cache();
    }

    #[cfg(test)]
    fn seq_pos_max(&self, seq: i32) -> i32 {
        let backend = self.backend.lock().unwrap_or_else(|e| e.into_inner());
        backend.seq_pos_max(seq)
    }

    #[cfg(test)]
    fn last_reused(&self) -> usize {
        self.last_stats
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .reused
    }

    #[cfg(test)]
    fn last_prompt_tokens(&self) -> usize {
        self.last_stats
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .prompt_tokens
    }

    #[cfg(test)]
    fn last_gen_line(&self) -> String {
        self.last_stats
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .line
            .clone()
    }

    #[cfg(test)]
    fn last_prompt(&self) -> String {
        self.last_stats
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .prompt
            .clone()
    }

    fn is_cancelled(&self, gen_id: u64) -> bool {
        let state = self.cancel.lock().unwrap_or_else(|e| e.into_inner());
        state.gen_id == Some(gen_id) && state.cancelled
    }

    fn begin_gen(&self, gen_id: u64) {
        let mut state = self.cancel.lock().unwrap_or_else(|e| e.into_inner());
        state.gen_id = Some(gen_id);
        state.cancelled = false;
    }

    fn end_gen(&self, gen_id: u64) {
        let mut state = self.cancel.lock().unwrap_or_else(|e| e.into_inner());
        if state.gen_id == Some(gen_id) {
            state.gen_id = None;
            state.cancelled = false;
        }
    }
}

impl ModelRuntime for LlamaRuntime {
    fn load(&self, path: &str, opts: LoadOptions) -> Result<(), LlmError> {
        let mut backend = self.backend.lock().unwrap_or_else(|e| e.into_inner());
        let start = Instant::now();
        let gpu_unsafe = arch::gpu_unsafe(path);
        if gpu_unsafe {
            log::info("load: model uses GATED_DELTA_NET; running on CPU (broken OpenCL kernel)");
        }
        let try_gpu = !opts.cpu_only && !gpu_unsafe && backend.gpu_available();
        let res = if try_gpu {
            backend
                .load(path, &opts, true)
                .or_else(|_| backend.load(path, &opts, false))
        } else {
            backend.load(path, &opts, false)
        };
        let load_ms = start.elapsed().as_millis();

        match res {
            Ok(info) => {
                let file_mb = std::fs::metadata(path)
                    .map(|m| m.len() / (1024 * 1024))
                    .unwrap_or(0);
                let ctx = backend.context_size();
                let threads = if opts.threads == 0 { 4 } else { opts.threads };
                log::info(&format!(
                    "load ok backend={} file_mb={file_mb} ctx={ctx} threads={threads} load_ms={load_ms}",
                    info.backend
                ));
                *self.cached_info.lock().unwrap_or_else(|e| e.into_inner()) = Some(info);
                Ok(())
            }
            Err(err) => {
                let err = with_path_in_load_err(path, err);
                let msg = match &err {
                    LlmError::LoadFailed { message } => message.clone(),
                    other => format!("{other:?}"),
                };
                log::info(&format!("load failed: {msg}"));
                *self.cached_info.lock().unwrap_or_else(|e| e.into_inner()) = None;
                Err(err)
            }
        }
    }

    fn is_loaded(&self) -> bool {
        self.cached_info
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .is_some()
    }

    fn info(&self) -> Option<RuntimeInfo> {
        self.cached_info
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
    }

    fn generate(
        &self,
        gen_id: u64,
        req: &LlmRequest,
        opts: GenOptions,
        sink: Arc<dyn TokenSink>,
    ) -> Result<(), LlmError> {
        let mut backend = self.backend.lock().unwrap_or_else(|e| e.into_inner());
        if !backend.is_loaded() {
            log::info(&format_gen_line(GenStats::default(), "error"));
            return Err(LlmError::NotDownloaded);
        }
        if (!req.images.is_empty() || !req.audio.is_empty()) && !backend.has_media() {
            return Err(LlmError::NoVision);
        }

        let verbose = log::verbose();
        let mut raw_output = verbose.then(String::new);

        self.begin_gen(gen_id);
        struct GenGuard<'a> {
            rt: &'a LlamaRuntime,
            gen_id: u64,
        }
        impl Drop for GenGuard<'_> {
            fn drop(&mut self) {
                self.rt.end_gen(self.gen_id);
            }
        }
        let _guard = GenGuard { rt: self, gen_id };

        let gen_start = Instant::now();
        let mut prompt_len = 0usize;
        let mut reused = 0usize;
        let mut prefill_ms: u128 = 0;
        let mut decode_start: Option<Instant> = None;
        let mut generated: u32 = 0;
        let mut stop_reason = "error";
        let mut turn_started = false;
        #[cfg(test)]
        let mut last_prompt = String::new();

        let result = (|| -> Result<(), LlmError> {
            let request_json = request_json::to_chat_json(req).to_string();
            let sampler = SamplerConfig {
                temperature: opts.temperature,
                top_k: opts.top_k,
                top_p: opts.top_p,
            };
            let start = backend.begin_turn(&request_json, &sampler)?;
            turn_started = true;
            #[cfg(test)]
            {
                last_prompt = start.prompt.clone();
            }

            if verbose {
                for line in log::chunk_for_log("prompt", &start.prompt) {
                    log::dbg(&line);
                }
            }

            let mut stops = opts.stop;
            for s in start.stops {
                if !s.is_empty() && !stops.contains(&s) {
                    stops.push(s);
                }
            }

            let ctx_size = backend.context_size() as usize;
            let media: Vec<String> = req.images.iter().chain(req.audio.iter()).cloned().collect();
            let (text_part, media_tail) = match start.prompt.find(request_json::MEDIA_MARKER) {
                Some(at) if !media.is_empty() => (&start.prompt[..at], Some(&start.prompt[at..])),
                _ => (start.prompt.as_str(), None),
            };
            let prompt_tokens = backend.tokenize(text_part)?;
            prompt_len = prompt_tokens.len();
            if prompt_tokens.is_empty() {
                return Err(gen_err("prompt tokenized to 0 tokens"));
            }
            if prompt_tokens.len() >= ctx_size {
                return Err(LlmError::ContextOverflow);
            }

            if self.is_cancelled(gen_id) {
                stop_reason = "cancelled";
                return Ok(());
            }
            if opts.max_tokens == 0 {
                stop_reason = "max_tokens";
                return Ok(());
            }

            let mut pos = prompt_tokens.len();
            if let Some(tail) = media_tail {
                let (r, end) =
                    backend.prefill_media(&prompt_tokens, tail, &media, req.keep_prompt)?;
                reused = r;
                pos = end;
                prompt_len = end;
                if pos >= ctx_size {
                    return Err(LlmError::ContextOverflow);
                }
            } else {
                reused = backend.prefill(&prompt_tokens, req.keep_prompt)?;
            }
            prefill_ms = gen_start.elapsed().as_millis();
            decode_start = Some(Instant::now());

            let mut utf8 = Utf8Decoder::default();
            let mut stop_filter = StopFilter::new(stops);
            let mut reply_stream = ReplyStream::default();
            let mut hit_stop = false;
            let mut cancelled = false;
            let mut hit_eos = false;

            let feed_and_emit = |text: &str,
                                 backend: &mut Box<dyn Backend>,
                                 reply_stream: &mut ReplyStream|
             -> Result<(), LlmError> {
                if text.is_empty() {
                    return Ok(());
                }
                let msg = backend.feed(text)?;
                let out = reply_stream.update(&msg);
                if !out.is_empty() {
                    sink.on_chunk(out);
                }
                Ok(())
            };

            while generated < opts.max_tokens {
                if self.is_cancelled(gen_id) {
                    cancelled = true;
                    break;
                }
                let Some(token) = backend.sample()? else {
                    hit_eos = true;
                    break;
                };
                let piece = backend.token_to_piece(token)?;
                let decoded = utf8.push(&piece);
                if let Some(buf) = raw_output.as_mut() {
                    buf.push_str(&decoded);
                }
                let (emit, stopped) = stop_filter.push(&decoded);
                feed_and_emit(&emit, &mut backend, &mut reply_stream)?;
                if stopped {
                    hit_stop = true;
                    break;
                }
                if self.is_cancelled(gen_id) {
                    cancelled = true;
                    break;
                }
                generated += 1;
                if generated >= opts.max_tokens || pos >= ctx_size {
                    break;
                }
                backend.decode_step(token)?;
                pos += 1;
            }

            if !cancelled {
                if self.is_cancelled(gen_id) {
                    cancelled = true;
                } else {
                    if !hit_stop {
                        let tail_utf8 = utf8.finish();
                        if let Some(buf) = raw_output.as_mut() {
                            buf.push_str(&tail_utf8);
                        }
                        let (emit, stopped) = stop_filter.push(&tail_utf8);
                        feed_and_emit(&emit, &mut backend, &mut reply_stream)?;
                        if stopped {
                            hit_stop = true;
                        } else if self.is_cancelled(gen_id) {
                            cancelled = true;
                        } else {
                            let rem = stop_filter.finish();
                            feed_and_emit(&rem, &mut backend, &mut reply_stream)?;
                        }
                    }
                    if !cancelled {
                        let final_msg = backend.finish_turn()?;
                        let out = reply_stream.finish(&final_msg)?;
                        if !out.is_empty() {
                            sink.on_chunk(out);
                        }
                    }
                }
            }

            stop_reason = if cancelled {
                "cancelled"
            } else if hit_stop {
                "stop_string"
            } else if hit_eos {
                "eos"
            } else {
                "max_tokens"
            };
            Ok(())
        })();

        if turn_started {
            backend.end_turn();
        }

        let decode_ms = if let Some(ds) = decode_start {
            ds.elapsed().as_millis()
        } else {
            prefill_ms = gen_start.elapsed().as_millis();
            0
        };
        if result.is_err() {
            stop_reason = "error";
        }
        let stats = GenStats {
            prompt_tokens: prompt_len.min(u32::MAX as usize) as u32,
            reused_tokens: reused.min(u32::MAX as usize) as u32,
            prefill_ms: prefill_ms.min(u64::MAX as u128) as u64,
            out_tokens: generated,
            decode_ms: decode_ms.min(u64::MAX as u128) as u64,
        };
        let gen_line = format_gen_line(stats, stop_reason);
        {
            *self.last_stats.lock().unwrap_or_else(|e| e.into_inner()) = LastGenStats {
                prompt_tokens: prompt_len,
                reused,
                prefill_ms,
                #[cfg(test)]
                line: gen_line.clone(),
                #[cfg(test)]
                prompt: last_prompt,
            };
        }
        log::info(&gen_line);
        if let Some(raw) = raw_output {
            for line in log::chunk_for_log("reply", &raw) {
                log::dbg(&line);
            }
        }
        if result.is_ok() {
            sink.on_stats(stats);
            if stop_reason != "cancelled" {
                backend.save_disk_cache();
            }
        }

        result
    }

    fn cancel(&self, gen_id: u64) {
        let mut state = self.cancel.lock().unwrap_or_else(|e| e.into_inner());
        if state.gen_id == Some(gen_id) {
            state.cancelled = true;
        }
    }

    fn unload(&self) {
        let mut backend = self.backend.lock().unwrap_or_else(|e| e.into_inner());
        backend.free();
        *self.cached_info.lock().unwrap_or_else(|e| e.into_inner()) = None;
    }

    fn has_media(&self) -> bool {
        self.backend
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .has_media()
    }

    fn speak(&self, text: &str, voice: &str) -> Result<nova_types::Speech, LlmError> {
        let mut backend = self.backend.lock().unwrap_or_else(|e| e.into_inner());
        if !backend.is_loaded() {
            return Err(LlmError::NotDownloaded);
        }
        let start = Instant::now();
        let speech = backend.speak(text, voice)?;
        let secs = speech.samples.len() as f64 / speech.sample_rate.max(1) as f64;
        log::info(&format!(
            "speak chars={} audio_ms={} ms={}",
            text.chars().count(),
            (secs * 1000.0) as u64,
            start.elapsed().as_millis()
        ));
        Ok(speech)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use backend::{ParsedCall, ParsedMsg, TokenId, TurnStart};
    use std::collections::VecDeque;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

    struct CollectSink {
        chunks: Mutex<Vec<String>>,
        stats: Mutex<Vec<nova_types::GenStats>>,
        on_chunk_cb: Option<Box<dyn Fn(usize) + Send + Sync>>,
        count: AtomicUsize,
    }

    impl CollectSink {
        fn new() -> Self {
            Self {
                chunks: Mutex::new(Vec::new()),
                stats: Mutex::new(Vec::new()),
                on_chunk_cb: None,
                count: AtomicUsize::new(0),
            }
        }

        fn with_callback(cb: impl Fn(usize) + Send + Sync + 'static) -> Self {
            Self {
                chunks: Mutex::new(Vec::new()),
                stats: Mutex::new(Vec::new()),
                on_chunk_cb: Some(Box::new(cb)),
                count: AtomicUsize::new(0),
            }
        }

        fn joined(&self) -> String {
            self.chunks.lock().unwrap().concat()
        }

        fn chunks(&self) -> Vec<String> {
            self.chunks.lock().unwrap().clone()
        }

        fn stats(&self) -> Vec<nova_types::GenStats> {
            self.stats.lock().unwrap().clone()
        }
    }

    impl TokenSink for CollectSink {
        fn on_chunk(&self, chunk: String) {
            let idx = self.count.fetch_add(1, Ordering::SeqCst) + 1;
            self.chunks.lock().unwrap().push(chunk);
            if let Some(cb) = &self.on_chunk_cb {
                cb(idx);
            }
        }

        fn on_stats(&self, stats: nova_types::GenStats) {
            self.stats.lock().unwrap().push(stats);
        }
    }

    struct FakeBackend {
        loaded: bool,
        info: Option<RuntimeInfo>,
        ctx_size: u32,
        gpu_available: bool,
        fail_gpu_load: bool,
        fail_load_msg: Option<String>,
        prompt_tokens: Vec<TokenId>,
        pieces: Vec<Vec<u8>>,
        cursor: usize,
        decode_calls: Arc<AtomicUsize>,
        prefill_calls: Arc<AtomicUsize>,
        prefill_reused: usize,
        begin_turn_calls: Arc<AtomicUsize>,
        end_turn_calls: Arc<AtomicUsize>,
        freed: Arc<AtomicBool>,
        queued_runs: VecDeque<Vec<Vec<u8>>>,
        template_stops: Vec<String>,
        begin_turn_err: Option<LlmError>,
        fed_text: String,
        feed_queue: VecDeque<ParsedMsg>,
        finish_queue: VecDeque<Result<ParsedMsg, LlmError>>,
    }

    impl Default for FakeBackend {
        fn default() -> Self {
            Self {
                loaded: false,
                info: None,
                ctx_size: 16,
                gpu_available: false,
                fail_gpu_load: false,
                fail_load_msg: None,
                prompt_tokens: vec![1, 2],
                pieces: Vec::new(),
                cursor: 0,
                decode_calls: Arc::new(AtomicUsize::new(0)),
                prefill_calls: Arc::new(AtomicUsize::new(0)),
                prefill_reused: 0,
                begin_turn_calls: Arc::new(AtomicUsize::new(0)),
                end_turn_calls: Arc::new(AtomicUsize::new(0)),
                freed: Arc::new(AtomicBool::new(false)),
                queued_runs: VecDeque::new(),
                template_stops: Vec::new(),
                begin_turn_err: None,
                fed_text: String::new(),
                feed_queue: VecDeque::new(),
                finish_queue: VecDeque::new(),
            }
        }
    }

    impl Backend for FakeBackend {
        fn gpu_available(&self) -> bool {
            self.gpu_available
        }

        fn load(
            &mut self,
            _path: &str,
            opts: &LoadOptions,
            use_gpu: bool,
        ) -> Result<RuntimeInfo, LlmError> {
            if use_gpu && self.fail_gpu_load {
                return Err(LlmError::LoadFailed {
                    message: "OpenCL init failed".into(),
                });
            }
            if let Some(msg) = &self.fail_load_msg {
                return Err(LlmError::LoadFailed {
                    message: msg.clone(),
                });
            }
            self.loaded = true;
            self.ctx_size = opts.context_tokens;
            let info = RuntimeInfo {
                backend: if use_gpu { "GPU" } else { "CPU" }.into(),
                model_bytes: 2_500_000_000,
                kv_bytes: 128_000_000,
                max_context: 32_768,
            };
            self.info = Some(info.clone());
            Ok(info)
        }

        fn is_loaded(&self) -> bool {
            self.loaded
        }

        fn context_size(&self) -> u32 {
            self.ctx_size
        }

        fn info(&self) -> Option<RuntimeInfo> {
            self.info.clone()
        }

        fn tokenize(&self, _text: &str) -> Result<Vec<TokenId>, LlmError> {
            Ok(self.prompt_tokens.clone())
        }

        fn prefill(&mut self, _tokens: &[TokenId], _keep_prompt: bool) -> Result<usize, LlmError> {
            self.prefill_calls.fetch_add(1, Ordering::SeqCst);
            if let Some(next) = self.queued_runs.pop_front() {
                self.pieces = next;
            }
            self.cursor = 0;
            Ok(self.prefill_reused)
        }

        fn begin_turn(
            &mut self,
            _request_json: &str,
            _sampler: &SamplerConfig,
        ) -> Result<TurnStart, LlmError> {
            self.begin_turn_calls.fetch_add(1, Ordering::SeqCst);
            if let Some(err) = self.begin_turn_err.take() {
                return Err(err);
            }
            self.fed_text.clear();
            Ok(TurnStart {
                prompt: "rendered prompt".into(),
                stops: self.template_stops.clone(),
            })
        }

        fn sample(&mut self) -> Result<Option<TokenId>, LlmError> {
            if self.cursor >= self.pieces.len() {
                return Ok(None);
            }
            let id = self.cursor as TokenId;
            self.cursor += 1;
            Ok(Some(id))
        }

        fn feed(&mut self, text: &str) -> Result<ParsedMsg, LlmError> {
            self.fed_text.push_str(text);
            if let Some(msg) = self.feed_queue.pop_front() {
                return Ok(msg);
            }
            Ok(ParsedMsg {
                content: self.fed_text.clone(),
                ..Default::default()
            })
        }

        fn finish_turn(&mut self) -> Result<ParsedMsg, LlmError> {
            if let Some(res) = self.finish_queue.pop_front() {
                return res;
            }
            Ok(ParsedMsg {
                content: self.fed_text.clone(),
                ..Default::default()
            })
        }

        fn end_turn(&mut self) {
            self.end_turn_calls.fetch_add(1, Ordering::SeqCst);
            self.fed_text.clear();
        }

        fn decode_step(&mut self, _token: TokenId) -> Result<(), LlmError> {
            self.decode_calls.fetch_add(1, Ordering::SeqCst);
            Ok(())
        }

        fn token_to_piece(&self, token: TokenId) -> Result<Vec<u8>, LlmError> {
            Ok(self.pieces[token as usize].clone())
        }

        fn free(&mut self) {
            self.loaded = false;
            self.info = None;
            self.freed.store(true, Ordering::SeqCst);
        }
    }

    fn load_opts(ctx: u32, cpu_only: bool) -> LoadOptions {
        LoadOptions {
            context_tokens: ctx,
            cpu_only,
            threads: 0,
            projector: None,
        }
    }

    fn gen_opts(max_tokens: u32, stop: Vec<String>) -> GenOptions {
        GenOptions {
            max_tokens,
            temperature: 0.0,
            top_k: 20,
            top_p: 0.8,
            stop,
        }
    }

    fn text_req(user: &str) -> LlmRequest {
        LlmRequest {
            system: None,
            history: vec![],
            user: user.into(),
            max_tokens: 128,
            stop: vec![],
            temperature: 0.0,
            tools: vec![],
            callable_tools: vec![],
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: None,
            images: vec![],
            audio: Vec::new(),
            thinking_tokens: 0,
        }
    }

    #[test]
    fn media_request_without_projector_is_no_vision() {
        let backend = FakeBackend {
            loaded: true,
            ..Default::default()
        };
        let rt = LlamaRuntime::with_backend(Box::new(backend));
        let mut req = text_req("hi");
        req.audio = vec!["a.wav".into()];
        let sink = Arc::new(CollectSink::new());
        let err = rt.generate(1, &req, gen_opts(8, vec![]), sink).unwrap_err();
        assert_eq!(err, LlmError::NoVision);
    }

    fn omni_rt() -> LlamaRuntime {
        let model = std::env::var("NOVA_TEST_OMNI_GGUF").expect("set NOVA_TEST_OMNI_GGUF");
        let mmproj = std::env::var("NOVA_TEST_OMNI_MMPROJ").expect("set NOVA_TEST_OMNI_MMPROJ");
        let rt = LlamaRuntime::new();
        let mut opts = load_opts(4096, true);
        opts.projector = Some(mmproj);
        rt.load(&model, opts).expect("load Omni with projector");
        assert!(rt.has_media());
        rt
    }

    fn test_data(name: &str) -> String {
        format!("{}/tests/data/{name}", env!("CARGO_MANIFEST_DIR"))
    }

    #[test]
    #[ignore = "requires NOVA_TEST_OMNI_GGUF and NOVA_TEST_OMNI_MMPROJ"]
    fn omni_transcribes_wav() {
        let rt = omni_rt();
        let mut req = text_req("");
        req.system = Some("Perform ASR in English.".into());
        req.audio = vec![test_data("set_timer_10.wav")];
        let sink = Arc::new(CollectSink::new());
        rt.generate(1, &req, gen_opts(128, vec![]), sink.clone())
            .expect("transcribe");
        let text = sink.joined().to_lowercase();
        assert!(
            text.contains("timer") && text.contains("10"),
            "transcript: {text}"
        );
    }

    #[test]
    #[ignore = "requires NOVA_TEST_OMNI_GGUF and NOVA_TEST_OMNI_MMPROJ"]
    fn omni_reads_image() {
        let rt = omni_rt();
        let mut req = text_req("What is the total on this receipt?");
        req.images = vec![test_data("receipt.png")];
        let sink = Arc::new(CollectSink::new());
        rt.generate(1, &req, gen_opts(64, vec![]), sink.clone())
            .expect("read image");
        assert!(sink.joined().contains("20.70"), "reply: {}", sink.joined());
    }

    #[test]
    #[ignore = "requires NOVA_TEST_OMNI_GGUF and NOVA_TEST_OMNI_MMPROJ"]
    fn omni_speaks() {
        let rt = omni_rt();
        let speech = rt.speak("Your timer is set.", "female").expect("speak");
        assert_eq!(speech.sample_rate, 24000);
        let secs = speech.samples.len() as f64 / speech.sample_rate as f64;
        assert!((1.0..4.0).contains(&secs), "seconds: {secs}");
    }

    #[test]
    #[ignore = "requires NOVA_TEST_OMNI_GGUF and NOVA_TEST_OMNI_MMPROJ"]
    fn speech_keeps_prompt_cache() {
        let rt = omni_rt();
        let req = text_req("Say hello.");
        let first = Arc::new(CollectSink::new());
        rt.generate(1, &req, gen_opts(8, vec![]), first.clone())
            .expect("first");
        let first_prompt = rt.last_prompt_tokens();
        let seq0 = rt.seq_pos_max(0);
        assert!(seq0 > 0, "sequence 0 holds the turn");

        rt.speak("Hello.", "female").expect("speak");
        // Speech ran in sequence 1 and was removed; the turn's sequence 0 is untouched.
        assert_eq!(rt.seq_pos_max(0), seq0);
        assert_eq!(rt.seq_pos_max(1), -1);

        // The next turn extends the last one, so it reuses the live cache past the whole first prompt.
        let mut next = text_req("Say bye.");
        next.history = vec![
            nova_types::LlmTurn {
                role: nova_types::LlmRole::User,
                text: "Say hello.".into(),
                tool: None,
            },
            nova_types::LlmTurn {
                role: nova_types::LlmRole::Model,
                text: first.joined(),
                tool: None,
            },
        ];
        rt.generate(2, &next, gen_opts(8, vec![]), Arc::new(CollectSink::new()))
            .expect("second");
        assert!(
            rt.last_reused() >= first_prompt,
            "reused {} of first prompt {first_prompt}",
            rt.last_reused()
        );
    }

    #[test]
    fn tool_call_is_emitted_in_wire_form() {
        let mut fake = FakeBackend::default();
        fake.finish_queue.push_back(Ok(ParsedMsg {
            content: String::new(),
            reasoning: String::new(),
            tool_calls: vec![ParsedCall {
                name: "set_timer".into(),
                arguments: r#"{"seconds":60}"#.into(),
            }],
        }));
        let rt = LlamaRuntime::with_backend(Box::new(fake));
        rt.load("model.gguf", load_opts(16, true)).unwrap();
        let sink = Arc::new(CollectSink::new());
        rt.generate(1, &text_req("timer"), gen_opts(10, vec![]), sink.clone())
            .unwrap();
        assert_eq!(
            sink.joined(),
            wire::call_to_wire("set_timer", r#"{"seconds":60}"#).unwrap()
        );
    }

    #[test]
    fn reasoning_is_wrapped_in_think_tags() {
        let mut fake = FakeBackend {
            pieces: vec![b"a".to_vec(), b"b".to_vec()],
            ..Default::default()
        };
        fake.feed_queue.push_back(ParsedMsg {
            reasoning: "plan".into(),
            ..Default::default()
        });
        fake.feed_queue.push_back(ParsedMsg {
            reasoning: "plan".into(),
            content: "Hi".into(),
            ..Default::default()
        });
        fake.finish_queue.push_back(Ok(ParsedMsg {
            reasoning: "plan".into(),
            content: "Hi".into(),
            ..Default::default()
        }));
        let rt = LlamaRuntime::with_backend(Box::new(fake));
        rt.load("model.gguf", load_opts(16, true)).unwrap();
        let sink = Arc::new(CollectSink::new());
        rt.generate(1, &text_req("hi"), gen_opts(10, vec![]), sink.clone())
            .unwrap();
        assert_eq!(sink.joined(), "<think>\nplan\n</think>\n\nHi");
    }

    #[test]
    fn retracted_content_is_not_repeated() {
        let mut fake = FakeBackend {
            pieces: vec![b"a".to_vec(), b"b".to_vec()],
            ..Default::default()
        };
        fake.feed_queue.push_back(ParsedMsg {
            content: "Hel".into(),
            ..Default::default()
        });
        fake.feed_queue.push_back(ParsedMsg {
            content: "He".into(),
            ..Default::default()
        });
        fake.finish_queue.push_back(Ok(ParsedMsg {
            content: "Hello".into(),
            ..Default::default()
        }));
        let rt = LlamaRuntime::with_backend(Box::new(fake));
        rt.load("model.gguf", load_opts(16, true)).unwrap();
        let sink = Arc::new(CollectSink::new());
        rt.generate(1, &text_req("hi"), gen_opts(10, vec![]), sink.clone())
            .unwrap();
        assert_eq!(sink.joined(), "Hello");
    }

    #[test]
    fn bad_final_parse_is_tool_call_parse_error() {
        let mut fake = FakeBackend {
            pieces: vec![b"partial".to_vec()],
            ..Default::default()
        };
        fake.feed_queue.push_back(ParsedMsg::default());
        fake.finish_queue
            .push_back(Err(LlmError::ToolCallParse { raw: "x".into() }));
        let rt = LlamaRuntime::with_backend(Box::new(fake));
        rt.load("model.gguf", load_opts(16, true)).unwrap();
        let sink = Arc::new(CollectSink::new());
        let err = rt
            .generate(1, &text_req("hi"), gen_opts(10, vec![]), sink.clone())
            .unwrap_err();
        assert_eq!(err, LlmError::ToolCallParse { raw: "x".into() });
        assert!(!sink.joined().contains("<tool_call>"));
    }

    #[test]
    fn template_stops_are_used() {
        let fake = FakeBackend {
            template_stops: vec!["</s>".into()],
            pieces: vec![b"ok ".to_vec(), b"</s>".to_vec(), b" x".to_vec()],
            ..Default::default()
        };
        let rt = LlamaRuntime::with_backend(Box::new(fake));
        rt.load("model.gguf", load_opts(16, true)).unwrap();
        let sink = Arc::new(CollectSink::new());
        rt.generate(1, &text_req("stop"), gen_opts(10, vec![]), sink.clone())
            .unwrap();
        assert_eq!(sink.joined(), "ok ");
    }

    #[test]
    fn turn_is_ended_after_cancel_and_error() {
        let begin_calls = Arc::new(AtomicUsize::new(0));
        let end_calls = Arc::new(AtomicUsize::new(0));
        let mut fake = FakeBackend {
            ctx_size: 32,
            begin_turn_calls: Arc::clone(&begin_calls),
            end_turn_calls: Arc::clone(&end_calls),
            ..Default::default()
        };
        fake.queued_runs
            .push_back(vec![b"t1 ".to_vec(), b"t2 ".to_vec(), b"t3 ".to_vec()]);
        fake.queued_runs.push_back(vec![b"bad".to_vec()]);
        fake.queued_runs.push_back(vec![b"good".to_vec()]);
        // First run cancels so finish_turn is skipped; second run pops Err; third run pops Ok.
        fake.finish_queue
            .push_back(Err(LlmError::ToolCallParse { raw: "bad".into() }));
        fake.finish_queue.push_back(Ok(ParsedMsg {
            content: "good".into(),
            ..Default::default()
        }));

        let rt = Arc::new(LlamaRuntime::with_backend(Box::new(fake)));
        rt.load("model.gguf", load_opts(32, true)).unwrap();

        let rt_cb = Arc::clone(&rt);
        let sink1 = Arc::new(CollectSink::with_callback(move |n| {
            if n == 1 {
                rt_cb.cancel(1);
            }
        }));
        rt.generate(1, &text_req("one"), gen_opts(10, vec![]), sink1)
            .unwrap();
        assert!(end_calls.load(Ordering::SeqCst) >= begin_calls.load(Ordering::SeqCst));

        let err = rt
            .generate(
                2,
                &text_req("two"),
                gen_opts(10, vec![]),
                Arc::new(CollectSink::new()),
            )
            .unwrap_err();
        assert_eq!(err, LlmError::ToolCallParse { raw: "bad".into() });
        assert!(end_calls.load(Ordering::SeqCst) >= begin_calls.load(Ordering::SeqCst));

        let sink3 = Arc::new(CollectSink::new());
        rt.generate(3, &text_req("three"), gen_opts(10, vec![]), sink3.clone())
            .unwrap();
        assert_eq!(sink3.joined(), "good");
    }

    #[test]
    fn begin_turn_error_is_returned_and_turn_not_left_open() {
        let prefill_calls = Arc::new(AtomicUsize::new(0));
        let fake = FakeBackend {
            prefill_calls: Arc::clone(&prefill_calls),
            begin_turn_err: Some(gen_err("bad template")),
            ..Default::default()
        };
        let rt = LlamaRuntime::with_backend(Box::new(fake));
        rt.load("model.gguf", load_opts(16, true)).unwrap();
        let err = rt
            .generate(
                1,
                &text_req("hi"),
                gen_opts(10, vec![]),
                Arc::new(CollectSink::new()),
            )
            .unwrap_err();
        assert_eq!(err, gen_err("bad template"));
        assert_eq!(prefill_calls.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn prompt_over_context_is_an_error() {
        let prefill_calls = Arc::new(AtomicUsize::new(0));
        let decode_calls = Arc::new(AtomicUsize::new(0));
        let fake = FakeBackend {
            prompt_tokens: vec![1; 9],
            prefill_calls: Arc::clone(&prefill_calls),
            decode_calls: Arc::clone(&decode_calls),
            ..Default::default()
        };
        let rt = LlamaRuntime::with_backend(Box::new(fake));
        rt.load("model.gguf", load_opts(8, true)).unwrap();
        let sink = Arc::new(CollectSink::new());
        let err = rt
            .generate(1, &text_req("too long"), gen_opts(4, vec![]), sink)
            .unwrap_err();
        assert_eq!(err, LlmError::ContextOverflow);
        assert_eq!(prefill_calls.load(Ordering::SeqCst), 0);
        assert_eq!(decode_calls.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn cancel_then_generate_immediately() {
        let mut fake = FakeBackend {
            ctx_size: 32,
            ..Default::default()
        };
        fake.queued_runs.push_back(vec![
            b"t1 ".to_vec(),
            b"t2 ".to_vec(),
            b"t3 ".to_vec(),
            b"t4 ".to_vec(),
            b"t5 ".to_vec(),
        ]);
        fake.queued_runs
            .push_back(vec![b"hello".to_vec(), b" world".to_vec()]);
        let rt = Arc::new(LlamaRuntime::with_backend(Box::new(fake)));
        rt.load("model.gguf", load_opts(32, true)).unwrap();

        let rt_for_cb = Arc::clone(&rt);
        let sink1 = Arc::new(CollectSink::with_callback(move |n| {
            if n == 3 {
                rt_for_cb.cancel(1);
            }
        }));
        rt.generate(1, &text_req("first"), gen_opts(10, vec![]), sink1.clone())
            .unwrap();
        assert_eq!(sink1.joined(), "t1 t2 t3 ");

        let sink2 = Arc::new(CollectSink::new());
        rt.generate(2, &text_req("second"), gen_opts(10, vec![]), sink2.clone())
            .unwrap();
        assert_eq!(sink2.joined(), "hello world");
    }

    #[test]
    fn utf8_split_across_pieces_is_joined() {
        let fake = FakeBackend {
            pieces: vec![vec![0xF0, 0x9F], vec![0x98, 0x80]],
            ..Default::default()
        };
        let rt = LlamaRuntime::with_backend(Box::new(fake));
        rt.load("model.gguf", load_opts(16, true)).unwrap();
        let sink = Arc::new(CollectSink::new());
        rt.generate(1, &text_req("emoji"), gen_opts(10, vec![]), sink.clone())
            .unwrap();
        assert_eq!(sink.chunks(), vec!["😀".to_string()]);
    }

    #[test]
    fn stop_string_ends_the_stream() {
        let fake = FakeBackend {
            pieces: vec![
                b"ok ".to_vec(),
                b"</".to_vec(),
                b"s>".to_vec(),
                b" trailing".to_vec(),
            ],
            ..Default::default()
        };
        let rt = LlamaRuntime::with_backend(Box::new(fake));
        rt.load("model.gguf", load_opts(16, true)).unwrap();
        let sink = Arc::new(CollectSink::new());
        rt.generate(
            1,
            &text_req("stop"),
            gen_opts(10, vec!["</s>".to_string()]),
            sink.clone(),
        )
        .unwrap();
        assert_eq!(sink.joined(), "ok ");
    }

    #[test]
    fn gpu_init_failure_falls_back_to_cpu() {
        let fake = FakeBackend {
            gpu_available: true,
            fail_gpu_load: true,
            ..Default::default()
        };
        let rt = LlamaRuntime::with_backend(Box::new(fake));
        rt.load("model.gguf", load_opts(16, false)).unwrap();
        let info = rt.info().expect("info should be present after load");
        assert_eq!(info.backend, "CPU");
    }

    #[test]
    fn corrupt_gguf_is_load_failed() {
        let fake = FakeBackend {
            fail_load_msg: Some("invalid magic".into()),
            ..Default::default()
        };
        let rt = LlamaRuntime::with_backend(Box::new(fake));
        let err = rt.load("corrupt.gguf", load_opts(16, true)).unwrap_err();
        match err {
            LlmError::LoadFailed { message } => {
                assert!(
                    message.contains("corrupt.gguf"),
                    "expected file name in error: {message}"
                );
                assert!(
                    message.contains("invalid magic"),
                    "expected reason in error: {message}"
                );
            }
            other => panic!("expected LoadFailed, got {other:?}"),
        }
        assert!(!rt.is_loaded());
        assert!(rt.info().is_none());
    }

    #[test]
    fn format_gen_line_matches_expected_output() {
        assert_eq!(
            format_gen_line(
                GenStats {
                    prompt_tokens: 120,
                    reused_tokens: 0,
                    prefill_ms: 400,
                    out_tokens: 50,
                    decode_ms: 2000,
                },
                "eos"
            ),
            "gen prompt_tokens=120 reused=0 prefill_ms=400 prefill_tok_s=300.0 out_tokens=50 decode_ms=2000 decode_tok_s=25.0 stop=eos"
        );
        assert_eq!(
            format_gen_line(
                GenStats {
                    prompt_tokens: 15,
                    reused_tokens: 5,
                    prefill_ms: 250,
                    out_tokens: 7,
                    decode_ms: 300,
                },
                "stop_string"
            ),
            "gen prompt_tokens=15 reused=5 prefill_ms=250 prefill_tok_s=60.0 out_tokens=7 decode_ms=300 decode_tok_s=23.3 stop=stop_string"
        );
        assert_eq!(
            format_gen_line(
                GenStats {
                    prompt_tokens: 10,
                    reused_tokens: 0,
                    prefill_ms: 0,
                    out_tokens: 5,
                    decode_ms: 0,
                },
                "cancelled"
            ),
            "gen prompt_tokens=10 reused=0 prefill_ms=0 prefill_tok_s=0.0 out_tokens=5 decode_ms=0 decode_tok_s=0.0 stop=cancelled"
        );
    }

    #[test]
    fn gen_line_reports_reused() {
        let fake = FakeBackend {
            prefill_reused: 5,
            ..Default::default()
        };
        let rt = LlamaRuntime::with_backend(Box::new(fake));
        rt.load("model.gguf", load_opts(16, true)).unwrap();
        rt.generate(
            1,
            &text_req("hi"),
            gen_opts(4, vec![]),
            Arc::new(CollectSink::new()),
        )
        .unwrap();
        assert_eq!(rt.last_reused(), 5);
        assert!(
            rt.last_gen_line().contains("reused=5"),
            "{}",
            rt.last_gen_line()
        );
    }

    #[test]
    fn info_reports_backend_and_memory() {
        let freed = Arc::new(AtomicBool::new(false));
        let fake = FakeBackend {
            gpu_available: true,
            freed: Arc::clone(&freed),
            ..Default::default()
        };
        let rt = LlamaRuntime::with_backend(Box::new(fake));
        assert!(!rt.is_loaded());
        assert!(rt.info().is_none());

        rt.load("model.gguf", load_opts(4096, false)).unwrap();
        assert!(rt.is_loaded());
        let info = rt.info().expect("info after load");
        assert_eq!(info.backend, "GPU");
        assert_eq!(info.model_bytes, 2_500_000_000);
        assert_eq!(info.kv_bytes, 128_000_000);
        assert_eq!(info.max_context, 32_768);

        rt.unload();
        assert!(!rt.is_loaded());
        assert!(rt.info().is_none());
        assert!(freed.load(Ordering::SeqCst));
    }

    #[test]
    #[ignore = "requires NOVA_TEST_GGUF pointing to a local .gguf model"]
    fn real_model_calls_timer_tool() {
        let path = std::env::var("NOVA_TEST_GGUF")
            .expect("set NOVA_TEST_GGUF to a local .gguf model path");
        let rt = LlamaRuntime::new();
        rt.load(&path, load_opts(2048, true))
            .expect("load real model on CPU");
        let info = rt.info().expect("runtime info");
        assert_eq!(info.backend, "CPU");
        let sink = Arc::new(CollectSink::new());
        let mut req = text_req("Set a timer for 60 seconds.");
        req.tools = vec![request_json::tests::set_timer_spec()];
        rt.generate(1, &req, gen_opts(256, vec![]), sink.clone())
            .expect("generate timer tool call");
        let answer = sink.joined();
        println!("REAL_MODEL_TIMER={answer:?}");
        let start = answer
            .find("<tool_call>\n")
            .expect("expected <tool_call> in reply");
        let end = answer[start..]
            .find("\n</tool_call>")
            .expect("expected </tool_call> in reply");
        let body = &answer[start + "<tool_call>\n".len()..start + end];
        let parsed: serde_json::Value = serde_json::from_str(body).expect("wire JSON");
        assert_eq!(parsed["name"], "set_timer");
    }

    fn parse_timer_call(answer: &str) -> serde_json::Value {
        let start = answer
            .find("<tool_call>\n")
            .unwrap_or_else(|| panic!("expected <tool_call> in reply: {answer:?}"));
        let end = answer[start..]
            .find("\n</tool_call>")
            .unwrap_or_else(|| panic!("expected </tool_call> in reply: {answer:?}"));
        let body = &answer[start + "<tool_call>\n".len()..start + end];
        let parsed: serde_json::Value = serde_json::from_str(body).expect("wire JSON");
        assert_eq!(parsed["name"], "set_timer", "reply={answer:?}");
        parsed
    }

    fn assert_timer_60(answer: &str) {
        let parsed = parse_timer_call(answer);
        let secs = &parsed["arguments"]["seconds"];
        assert!(
            secs.as_i64() == Some(60) || secs.as_str() == Some("60"),
            "expected seconds=60, got {parsed:?}"
        );
    }

    fn timer_req() -> LlmRequest {
        let mut req = text_req("Set a timer for 60 seconds.");
        req.tools = vec![request_json::tests::set_timer_spec()];
        req.keep_prompt = true;
        req
    }

    #[test]
    #[ignore = "requires NOVA_TEST_GGUF pointing to a local .gguf model"]
    fn second_identical_request_reuses_prompt() {
        let path = std::env::var("NOVA_TEST_GGUF")
            .expect("set NOVA_TEST_GGUF to a local .gguf model path");
        let cache = disk_cache::cache_path(std::path::Path::new(&path));
        let _ = std::fs::remove_file(&cache);
        let rt = LlamaRuntime::new();
        rt.load(&path, load_opts(2048, true))
            .expect("load real model on CPU");

        let req = timer_req();
        let sink1 = Arc::new(CollectSink::new());
        rt.generate(1, &req, gen_opts(256, vec![]), sink1.clone())
            .expect("first generate");
        assert_eq!(rt.last_reused(), 0);
        assert_timer_60(&sink1.joined());

        let sink2 = Arc::new(CollectSink::new());
        rt.generate(2, &req, gen_opts(256, vec![]), sink2.clone())
            .expect("second generate");
        assert!(
            rt.last_reused() > 0,
            "expected reused > 0 on second identical request, got {}",
            rt.last_reused()
        );
        assert_timer_60(&sink2.joined());
        drop(rt);
        let _ = std::fs::remove_file(&cache);
    }

    #[test]
    #[ignore = "requires NOVA_TEST_GGUF pointing to a local .gguf model"]
    fn tool_round_reuses_previous_prompt() {
        let path = std::env::var("NOVA_TEST_GGUF")
            .expect("set NOVA_TEST_GGUF to a local .gguf model path");
        let rt = LlamaRuntime::new();
        rt.load(&path, load_opts(2048, true))
            .expect("load real model on CPU");

        let req_a = timer_req();
        let sink_a = Arc::new(CollectSink::new());
        rt.generate(1, &req_a, gen_opts(256, vec![]), sink_a.clone())
            .expect("generate A");
        let prompt_a = rt.last_prompt_tokens();

        let mut req_b = req_a.clone();
        req_b.history = vec![
            nova_types::LlmTurn {
                role: nova_types::LlmRole::User,
                text: req_a.user.clone(),
                tool: None,
            },
            nova_types::LlmTurn {
                role: nova_types::LlmRole::Model,
                text: wire::call_to_wire("set_timer", r#"{"seconds":60}"#).unwrap(),
                tool: None,
            },
        ];
        req_b.user = "Timer set for 1 min".into();
        req_b.user_tool = Some("set_timer".into());
        req_b.keep_prompt = false;

        let sink_b = Arc::new(CollectSink::new());
        rt.generate(2, &req_b, gen_opts(256, vec![]), sink_b.clone())
            .expect("generate B with cache");
        let reused_b = rt.last_reused();
        let reply_b = sink_b.joined();
        assert!(
            reused_b >= prompt_a / 2,
            "expected reused_b ({reused_b}) >= prompt_a / 2 ({})",
            prompt_a / 2
        );
        assert!(
            !reply_b.contains("<tool_call>"),
            "expected no tool call in cached B reply: {reply_b:?}"
        );
        assert!(!reply_b.trim().is_empty(), "expected non-empty B reply");

        rt.set_prompt_cache(false);
        let sink_b_nocache = Arc::new(CollectSink::new());
        rt.generate(3, &req_b, gen_opts(256, vec![]), sink_b_nocache.clone())
            .expect("generate B without cache");
        assert_eq!(rt.last_reused(), 0);
        let reply_b_nocache = sink_b_nocache.joined();
        assert!(
            !reply_b_nocache.contains("<tool_call>"),
            "expected no tool call in uncached B reply: {reply_b_nocache:?}"
        );
        assert!(
            !reply_b_nocache.trim().is_empty(),
            "expected non-empty uncached B reply"
        );
    }

    #[test]
    #[ignore = "requires NOVA_TEST_GGUF pointing to a local .gguf model"]
    fn failed_restore_falls_back_to_full_prefill() {
        let path = std::env::var("NOVA_TEST_GGUF")
            .expect("set NOVA_TEST_GGUF to a local .gguf model path");
        let rt = LlamaRuntime::new();
        rt.load(&path, load_opts(2048, true))
            .expect("load real model on CPU");

        let req = timer_req();
        let sink1 = Arc::new(CollectSink::new());
        rt.generate(1, &req, gen_opts(256, vec![]), sink1.clone())
            .expect("first generate");
        assert_timer_60(&sink1.joined());

        rt.corrupt_prompt_cache();

        let sink2 = Arc::new(CollectSink::new());
        rt.generate(2, &req, gen_opts(256, vec![]), sink2.clone())
            .expect("second generate after corruption");
        assert_eq!(rt.last_reused(), 0);
        assert_timer_60(&sink2.joined());
    }

    #[test]
    #[ignore = "requires NOVA_TEST_GGUF pointing to a local .gguf model"]
    fn cache_is_dropped_on_load_and_free() {
        let path = std::env::var("NOVA_TEST_GGUF")
            .expect("set NOVA_TEST_GGUF to a local .gguf model path");
        let rt = LlamaRuntime::new();
        rt.load(&path, load_opts(2048, true))
            .expect("load real model on CPU");

        let req = timer_req();
        rt.generate(1, &req, gen_opts(256, vec![]), Arc::new(CollectSink::new()))
            .expect("first generate");

        rt.unload();
        let _ = std::fs::remove_file(disk_cache::cache_path(std::path::Path::new(&path)));
        rt.load(&path, load_opts(2048, true))
            .expect("reload real model on CPU");

        let sink2 = Arc::new(CollectSink::new());
        rt.generate(2, &req, gen_opts(256, vec![]), sink2.clone())
            .expect("generate after reload");
        assert_eq!(rt.last_reused(), 0);
        assert_timer_60(&sink2.joined());
        let _ = std::fs::remove_file(disk_cache::cache_path(std::path::Path::new(&path)));
    }

    #[test]
    #[ignore = "requires NOVA_TEST_GGUF pointing to a local .gguf model"]
    fn callable_tool_is_in_grammar_not_prompt() {
        let path = std::env::var("NOVA_TEST_GGUF")
            .expect("set NOVA_TEST_GGUF to a local .gguf model path");
        let rt = LlamaRuntime::new();
        rt.load(&path, load_opts(2048, true))
            .expect("load real model on CPU");

        let search_spec = nova_types::ToolSpec {
            name: "search_tools".into(),
            description: "Find tools by keyword.".into(),
            params: vec![nova_types::ParamSpec {
                name: "query".into(),
                param_type: nova_types::ParamType::String,
                description: "Search words.".into(),
                required: true,
                enum_values: vec![],
            }],
            direct_reply: false,
            direct_text: false,
        };
        let get_time_spec = nova_types::ToolSpec {
            name: "get_time".into(),
            description: "Get the current local time.".into(),
            params: vec![],
            direct_reply: false,
            direct_text: false,
        };
        let timer_spec = nova_types::ToolSpec {
            name: "set_timer".into(),
            description: "Start a countdown timer.".into(),
            params: vec![
                nova_types::ParamSpec {
                    name: "seconds".into(),
                    param_type: nova_types::ParamType::Int,
                    description: "Duration in seconds.".into(),
                    required: true,
                    enum_values: vec![],
                },
                nova_types::ParamSpec {
                    name: "label".into(),
                    param_type: nova_types::ParamType::String,
                    description: "Optional label.".into(),
                    required: false,
                    enum_values: vec![],
                },
            ],
            direct_reply: false,
            direct_text: false,
        };

        let req = LlmRequest {
            system: Some("You are NovaAgent. To do anything on the phone, call search_tools first, then call the tool it finds.".into()),
            history: vec![
                nova_types::LlmTurn {
                    role: nova_types::LlmRole::User,
                    text: "set a timer for 2 minutes".into(),
                    tool: None,
                },
                nova_types::LlmTurn {
                    role: nova_types::LlmRole::Model,
                    text: wire::call_to_wire("search_tools", r#"{"query":"timer"}"#).unwrap(),
                    tool: None,
                },
            ],
            user: "Call set_timer(seconds: integer, required; label: string): Start a countdown timer.".into(),
            max_tokens: 256,
            stop: vec![],
            temperature: 0.0,
            tools: vec![search_spec, get_time_spec],
            callable_tools: vec![timer_spec],
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: Some("search_tools".into()),
            images: vec![],
            audio: Vec::new(),
            thinking_tokens: 0,
        };

        let sink = Arc::new(CollectSink::new());
        rt.generate(1, &req, gen_opts(256, vec![]), sink.clone())
            .expect("generate with callable tool");

        let prompt = rt.last_prompt();
        assert!(
            prompt.ends_with("<|im_start|>assistant\n<think>\n\n</think>\n\n"),
            "unexpected generation prompt ending: {prompt:?}"
        );
        let tools_start = prompt.find("<tools>").expect("<tools> block in prompt");
        let tools_end = prompt[tools_start..]
            .find("</tools>")
            .map(|i| tools_start + i)
            .expect("</tools> block in prompt");
        let tools_block = &prompt[tools_start..tools_end];
        assert!(
            !tools_block.contains("\"name\": \"set_timer\""),
            "callable tool leaked into <tools>: {tools_block}"
        );
        assert!(
            tools_block.contains("\"name\": \"search_tools\""),
            "visible tool missing from <tools>: {tools_block}"
        );

        let reply = sink.joined();
        let open = "<tool_call>\n";
        let close = "\n</tool_call>";
        let start = reply
            .find(open)
            .unwrap_or_else(|| panic!("expected <tool_call> in reply: {reply:?}"));
        let body_start = start + open.len();
        let end = reply[body_start..]
            .find(close)
            .map(|i| body_start + i)
            .unwrap_or_else(|| panic!("expected </tool_call> in reply: {reply:?}"));
        let parsed: serde_json::Value =
            serde_json::from_str(&reply[body_start..end]).expect("valid tool_call JSON");
        assert_eq!(parsed["name"], serde_json::json!("set_timer"), "{parsed}");
        let secs = &parsed["arguments"]["seconds"];
        assert!(
            secs.as_i64() == Some(120) || secs.as_str() == Some("120"),
            "expected seconds=120, got {parsed:?}"
        );
    }

    #[cfg(feature = "native")]
    #[test]
    #[ignore = "requires NOVA_TEST_GGUF pointing to a local .gguf model"]
    fn empty_callable_tools_prompt_unchanged() {
        let path = std::env::var("NOVA_TEST_GGUF")
            .expect("set NOVA_TEST_GGUF to a local .gguf model path");
        let c_path = std::ffi::CString::new(path).expect("valid model path");
        let model = unsafe {
            ffi::llama_backend_init();
            let mut params = ffi::llama_model_default_params();
            params.n_gpu_layers = 0;
            ffi::llama_model_load_from_file(c_path.as_ptr(), params)
        };
        assert!(!model.is_null(), "failed to load test model");
        let chat = chat::NativeChat::new(model).expect("init chat");
        let sampler = SamplerConfig {
            temperature: 0.0,
            top_k: 40,
            top_p: 0.95,
        };

        let req = timer_req();
        let mut with_empty = request_json::to_chat_json(&req);
        let without_field = with_empty.to_string();
        with_empty["callable_tools"] = serde_json::json!([]);
        let with_empty_str = with_empty.to_string();

        let (_t1, s1) = chat::NativeTurn::begin(&chat, model, &without_field, &sampler)
            .expect("begin without field");
        let (_t2, s2) = chat::NativeTurn::begin(&chat, model, &with_empty_str, &sampler)
            .expect("begin with empty callable_tools");
        unsafe { ffi::llama_model_free(model) };

        assert_eq!(s1.prompt, s2.prompt, "prompts differ");
        assert_eq!(s1.stops, s2.stops, "stops differ");
    }

    #[cfg(feature = "native")]
    #[test]
    #[ignore = "requires NOVA_TEST_GGUF pointing to a local .gguf model"]
    fn snapshot_survives_unload() {
        let path = std::env::var("NOVA_TEST_GGUF")
            .expect("set NOVA_TEST_GGUF to a local .gguf model path");
        let cache = disk_cache::cache_path(std::path::Path::new(&path));
        let _ = std::fs::remove_file(&cache);
        struct Cleanup(std::path::PathBuf);
        impl Drop for Cleanup {
            fn drop(&mut self) {
                let _ = std::fs::remove_file(&self.0);
            }
        }
        let _cleanup = Cleanup(cache.clone());

        let rt = LlamaRuntime::new();
        rt.load(&path, load_opts(2048, true))
            .expect("load real model on CPU");

        let req = timer_req();
        let sink1 = Arc::new(CollectSink::new());
        rt.generate(1, &req, gen_opts(256, vec![]), sink1.clone())
            .expect("first generate");
        assert_eq!(rt.last_reused(), 0);
        assert_timer_60(&sink1.joined());

        rt.unload();
        assert!(cache.is_file(), "expected disk cache file at {cache:?}");
        rt.load(&path, load_opts(2048, true))
            .expect("reload real model on CPU");

        let sink2 = Arc::new(CollectSink::new());
        rt.generate(2, &req, gen_opts(256, vec![]), sink2.clone())
            .expect("generate after reload");
        assert!(
            rt.last_reused() > 0,
            "expected reused > 0 from disk snapshot, got {}",
            rt.last_reused()
        );
        assert_timer_60(&sink2.joined());
    }

    #[cfg(feature = "native")]
    #[test]
    #[ignore = "requires NOVA_TEST_GGUF pointing to a local .gguf model"]
    fn disk_keeps_first_round_snapshot() {
        let path = std::env::var("NOVA_TEST_GGUF")
            .expect("set NOVA_TEST_GGUF to a local .gguf model path");
        let cache = disk_cache::cache_path(std::path::Path::new(&path));
        let _ = std::fs::remove_file(&cache);
        struct Cleanup(std::path::PathBuf);
        impl Drop for Cleanup {
            fn drop(&mut self) {
                let _ = std::fs::remove_file(&self.0);
            }
        }
        let _cleanup = Cleanup(cache.clone());

        let search_spec = nova_types::ToolSpec {
            name: "search_tools".into(),
            description: "Find tools by keyword.".into(),
            params: vec![nova_types::ParamSpec {
                name: "query".into(),
                param_type: nova_types::ParamType::String,
                description: "Search words.".into(),
                required: true,
                enum_values: vec![],
            }],
            direct_reply: false,
            direct_text: false,
        };
        let get_time_spec = nova_types::ToolSpec {
            name: "get_time".into(),
            description: "Get the current local time.".into(),
            params: vec![],
            direct_reply: false,
            direct_text: false,
        };
        let timer_spec = request_json::tests::set_timer_spec();
        let system = Some("You are NovaAgent. To do anything on the phone, call search_tools first, then call the tool it finds.".into());
        let base_history = vec![
            nova_types::LlmTurn {
                role: nova_types::LlmRole::User,
                text: "hi".into(),
                tool: None,
            },
            nova_types::LlmTurn {
                role: nova_types::LlmRole::Model,
                text: "Hello! How can I help?".into(),
                tool: None,
            },
        ];

        let rt = LlamaRuntime::new();
        rt.load(&path, load_opts(2048, true))
            .expect("load real model on CPU");

        // Request A: first round of a tool turn (keep_prompt = true).
        let mut req_a = text_req("Set a timer for 60 seconds.");
        req_a.system = system.clone();
        req_a.history = base_history.clone();
        req_a.tools = vec![search_spec.clone(), get_time_spec.clone()];
        req_a.keep_prompt = true;
        rt.generate(
            1,
            &req_a,
            gen_opts(64, vec![]),
            Arc::new(CollectSink::new()),
        )
        .expect("generate A");

        // Request B: second round with a tool round and more tools (keep_prompt = false).
        let mut req_b = req_a.clone();
        req_b.history.push(nova_types::LlmTurn {
            role: nova_types::LlmRole::User,
            text: req_a.user.clone(),
            tool: None,
        });
        req_b.history.push(nova_types::LlmTurn {
            role: nova_types::LlmRole::Model,
            text: wire::call_to_wire("search_tools", r#"{"query":"timer"}"#).unwrap(),
            tool: None,
        });
        req_b.user = "Call set_timer: Set a countdown timer.".into();
        req_b.user_tool = Some("search_tools".into());
        req_b.tools = vec![search_spec.clone(), get_time_spec.clone(), timer_spec];
        req_b.keep_prompt = false;
        rt.generate(
            2,
            &req_b,
            gen_opts(64, vec![]),
            Arc::new(CollectSink::new()),
        )
        .expect("generate B");

        rt.unload();
        assert!(cache.is_file(), "expected disk cache file at {cache:?}");
        rt.load(&path, load_opts(2048, true))
            .expect("reload real model on CPU");

        // Request C: A's history plus one more exchange and a new user message.
        let mut req_c = text_req("What is the time?");
        req_c.system = system;
        req_c.history = base_history;
        req_c.history.push(nova_types::LlmTurn {
            role: nova_types::LlmRole::User,
            text: "Set a timer for 60 seconds.".into(),
            tool: None,
        });
        req_c.history.push(nova_types::LlmTurn {
            role: nova_types::LlmRole::Model,
            text: "Timer set for 60 seconds.".into(),
            tool: None,
        });
        req_c.tools = vec![search_spec, get_time_spec];
        req_c.keep_prompt = true;
        rt.generate(
            3,
            &req_c,
            gen_opts(64, vec![]),
            Arc::new(CollectSink::new()),
        )
        .expect("generate C");

        assert!(
            rt.last_reused() > 0,
            "expected disk snapshot from round 1 (A) to be reused by C, got reused=0"
        );
    }

    #[cfg(feature = "native")]
    #[test]
    #[ignore = "requires NOVA_TEST_GGUF pointing to a local .gguf model"]
    fn corrupt_disk_snapshot_falls_back() {
        let path = std::env::var("NOVA_TEST_GGUF")
            .expect("set NOVA_TEST_GGUF to a local .gguf model path");
        let cache = disk_cache::cache_path(std::path::Path::new(&path));
        let _ = std::fs::remove_file(&cache);
        struct Cleanup(std::path::PathBuf);
        impl Drop for Cleanup {
            fn drop(&mut self) {
                let _ = std::fs::remove_file(&self.0);
            }
        }
        let _cleanup = Cleanup(cache.clone());

        let rt = LlamaRuntime::new();
        rt.load(&path, load_opts(2048, true))
            .expect("load real model on CPU");

        let req = timer_req();
        let sink1 = Arc::new(CollectSink::new());
        rt.generate(1, &req, gen_opts(256, vec![]), sink1.clone())
            .expect("first generate");
        assert_timer_60(&sink1.joined());
        rt.unload();

        // Corrupt the header at the start of the state blob while keeping the checksum valid
        // so llama_state_seq_set_data_ext itself rejects the restore.
        let mut bytes = std::fs::read(&cache).expect("read cache file");
        let body_len = bytes.len() - 8;
        let mut pos = disk_cache::MAGIC.len();
        let key_len = u32::from_le_bytes(bytes[pos..pos + 4].try_into().unwrap()) as usize;
        pos += 4 + key_len;
        let tok_count = u32::from_le_bytes(bytes[pos..pos + 4].try_into().unwrap()) as usize;
        pos += 4 + tok_count * 4 + 8;
        for b in &mut bytes[pos..pos + 64.min(body_len - pos)] {
            *b ^= 0xFF;
        }
        let crc = disk_cache::fnv1a_64(&bytes[..body_len]);
        bytes[body_len..].copy_from_slice(&crc.to_le_bytes());
        std::fs::write(&cache, &bytes).expect("write corrupted cache");

        rt.load(&path, load_opts(2048, true))
            .expect("reload real model on CPU");
        let sink2 = Arc::new(CollectSink::new());
        rt.generate(2, &req, gen_opts(256, vec![]), sink2.clone())
            .expect("generate after corrupt disk snapshot");
        assert_eq!(rt.last_reused(), 0);
        assert_timer_60(&sink2.joined());
        assert!(
            !cache.exists(),
            "corrupt disk snapshot file must be deleted"
        );
    }

    #[cfg(feature = "native")]
    #[test]
    #[ignore = "requires NOVA_TEST_GGUF pointing to a local .gguf model"]
    fn call_only_callable_excludes_search_tools() {
        let path = std::env::var("NOVA_TEST_GGUF")
            .expect("set NOVA_TEST_GGUF to a local .gguf model path");
        let cache = disk_cache::cache_path(std::path::Path::new(&path));
        struct Cleanup(std::path::PathBuf);
        impl Drop for Cleanup {
            fn drop(&mut self) {
                let _ = std::fs::remove_file(&self.0);
            }
        }
        let _cleanup = Cleanup(cache);

        let rt = LlamaRuntime::new();
        rt.load(&path, load_opts(2048, true))
            .expect("load real model on CPU");

        let search_spec = nova_types::ToolSpec {
            name: "search_tools".into(),
            description: "Find tools by keyword.".into(),
            params: vec![nova_types::ParamSpec {
                name: "query".into(),
                param_type: nova_types::ParamType::String,
                description: "Search words.".into(),
                required: true,
                enum_values: vec![],
            }],
            direct_reply: false,
            direct_text: false,
        };
        let get_time_spec = nova_types::ToolSpec {
            name: "get_time".into(),
            description: "Get the current local time.".into(),
            params: vec![],
            direct_reply: false,
            direct_text: false,
        };
        let timer_spec = nova_types::ToolSpec {
            name: "set_timer".into(),
            description: "Start a countdown timer.".into(),
            params: vec![
                nova_types::ParamSpec {
                    name: "seconds".into(),
                    param_type: nova_types::ParamType::Int,
                    description: "Duration in seconds.".into(),
                    required: true,
                    enum_values: vec![],
                },
                nova_types::ParamSpec {
                    name: "label".into(),
                    param_type: nova_types::ParamType::String,
                    description: "Optional label.".into(),
                    required: false,
                    enum_values: vec![],
                },
            ],
            direct_reply: false,
            direct_text: false,
        };

        let req = LlmRequest {
            system: Some("You are NovaAgent. To do anything on the phone, call search_tools first, then call the tool it finds.".into()),
            history: vec![
                nova_types::LlmTurn {
                    role: nova_types::LlmRole::User,
                    text: "set a timer for 2 minutes".into(),
                    tool: None,
                },
                nova_types::LlmTurn {
                    role: nova_types::LlmRole::Model,
                    text: wire::call_to_wire("search_tools", r#"{"query":"timer"}"#).unwrap(),
                    tool: None,
                },
            ],
            user: "Call set_timer(seconds: integer, required — Duration in seconds.; label: string — Optional label.): Start a countdown timer.".into(),
            max_tokens: 256,
            stop: vec![],
            temperature: 0.7,
            tools: vec![search_spec, get_time_spec],
            callable_tools: vec![timer_spec],
            call_only_callable: true,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: Some("search_tools".into()),
            images: vec![],
            audio: Vec::new(),
            thinking_tokens: 0,
        };

        for seed in [1u32, 2u32, 3u32] {
            rt.set_seed_for_test(Some(seed));
            let sink = Arc::new(CollectSink::new());
            rt.generate(
                u64::from(seed),
                &req,
                GenOptions {
                    max_tokens: 256,
                    temperature: 0.7,
                    top_k: 20,
                    top_p: 0.8,
                    stop: vec![],
                },
                sink.clone(),
            )
            .expect("generate with call_only_callable");
            let reply = sink.joined();
            assert!(
                !reply.contains("\"name\": \"search_tools\"")
                    && !reply.contains("\"name\":\"search_tools\""),
                "seed {seed} called search_tools despite call_only_callable: {reply:?}"
            );
            assert!(
                !reply.contains("\"name\": \"get_time\"")
                    && !reply.contains("\"name\":\"get_time\""),
                "seed {seed} called get_time despite call_only_callable: {reply:?}"
            );
            let prompt = rt.last_prompt();
            assert!(
                !prompt.contains("\"name\": \"set_timer\""),
                "callable tool leaked into prompt"
            );
        }
        rt.set_seed_for_test(None);
    }

    #[test]
    fn generate_reports_stats() {
        let fake = FakeBackend {
            prompt_tokens: vec![1, 2, 3, 4, 5],
            prefill_reused: 2,
            pieces: vec![b"He".to_vec(), b"llo".to_vec(), b"!".to_vec()],
            ..Default::default()
        };
        let rt = LlamaRuntime::with_backend(Box::new(fake));
        rt.load("model.gguf", load_opts(16, true)).unwrap();

        let sink = Arc::new(CollectSink::new());
        rt.generate(1, &text_req("hi"), gen_opts(10, vec![]), sink.clone())
            .unwrap();
        let reported = sink.stats();
        assert_eq!(reported.len(), 1);
        let s = reported[0];
        let line = rt.last_gen_line();
        assert_eq!(s.prompt_tokens, 5);
        assert_eq!(s.reused_tokens, 2);
        assert_eq!(s.out_tokens, 3);
        assert!(
            line.contains(&format!("prompt_tokens={}", s.prompt_tokens)),
            "{line}"
        );
        assert!(
            line.contains(&format!("reused={}", s.reused_tokens)),
            "{line}"
        );
        assert!(
            line.contains(&format!("prefill_ms={}", s.prefill_ms)),
            "{line}"
        );
        assert!(
            line.contains(&format!("out_tokens={}", s.out_tokens)),
            "{line}"
        );
        assert!(
            line.contains(&format!("decode_ms={}", s.decode_ms)),
            "{line}"
        );

        // Cancelled generate also reports stats once.
        let rt_cancel = Arc::new(LlamaRuntime::with_backend(Box::new(FakeBackend {
            prompt_tokens: vec![1, 2, 3],
            pieces: vec![b"a".to_vec(), b"b".to_vec(), b"c".to_vec()],
            ..Default::default()
        })));
        rt_cancel.load("model.gguf", load_opts(16, true)).unwrap();
        let rt_ref = Arc::clone(&rt_cancel);
        let cancel_sink = Arc::new(CollectSink::with_callback(move |idx| {
            if idx == 1 {
                rt_ref.cancel(2);
            }
        }));
        rt_cancel
            .generate(
                2,
                &text_req("hi"),
                gen_opts(10, vec![]),
                cancel_sink.clone(),
            )
            .unwrap();
        let cstats = cancel_sink.stats();
        assert_eq!(cstats.len(), 1);
        let cline = rt_cancel.last_gen_line();
        assert!(cline.contains("stop=cancelled"), "{cline}");
        assert!(
            cline.contains(&format!("out_tokens={}", cstats[0].out_tokens)),
            "{cline}"
        );
        assert!(
            cline.contains(&format!("decode_ms={}", cstats[0].decode_ms)),
            "{cline}"
        );

        // Error generate does not report stats.
        let fake_err = FakeBackend {
            begin_turn_err: Some(LlmError::ContextOverflow),
            ..Default::default()
        };
        let rt_err = LlamaRuntime::with_backend(Box::new(fake_err));
        rt_err.load("model.gguf", load_opts(16, true)).unwrap();
        let err_sink = Arc::new(CollectSink::new());
        assert!(rt_err
            .generate(3, &text_req("hi"), gen_opts(10, vec![]), err_sink.clone())
            .is_err());
        assert!(err_sink.stats().is_empty());
    }

    #[cfg(feature = "native")]
    #[test]
    #[ignore = "requires NOVA_TEST_GGUF pointing to a local .gguf model"]
    fn real_generate_reports_stats() {
        let path = std::env::var("NOVA_TEST_GGUF")
            .expect("set NOVA_TEST_GGUF to a local .gguf model path");
        let rt = LlamaRuntime::new();
        rt.load(&path, load_opts(2048, true))
            .expect("load real model on CPU");
        let sink = Arc::new(CollectSink::new());
        rt.generate(
            1,
            &text_req("Say hello."),
            gen_opts(32, vec![]),
            sink.clone(),
        )
        .expect("real generate");
        let reported = sink.stats();
        assert_eq!(reported.len(), 1);
        assert!(reported[0].out_tokens > 0, "{reported:?}");
        assert!(reported[0].decode_ms > 0, "{reported:?}");
    }
}

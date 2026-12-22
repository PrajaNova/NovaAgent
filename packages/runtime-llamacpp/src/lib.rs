use std::sync::{Arc, Mutex};
use std::time::Instant;

use nova_ports::{GenOptions, LoadOptions, ModelRuntime, RuntimeInfo, TokenSink};
use nova_types::LlmError;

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
mod log;
#[cfg(feature = "native")]
mod real;
mod request_json;
mod stream;
mod wire;

use backend::{Backend, SamplerConfig};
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

    fn prefill(&mut self, _tokens: &[backend::TokenId]) -> Result<(), LlmError> {
        Err(LlmError::NotDownloaded)
    }

    fn sample(&mut self, _sampler: &SamplerConfig) -> Result<Option<backend::TokenId>, LlmError> {
        Err(LlmError::NotDownloaded)
    }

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

fn format_gen_line(
    prompt_tokens: usize,
    prefill_ms: u128,
    out_tokens: u32,
    decode_ms: u128,
    stop: &str,
) -> String {
    let prefill_tok_s = if prefill_ms == 0 {
        0.0
    } else {
        prompt_tokens as f64 * 1000.0 / prefill_ms as f64
    };
    let decode_tok_s = if decode_ms == 0 {
        0.0
    } else {
        out_tokens as f64 * 1000.0 / decode_ms as f64
    };
    format!(
        "gen prompt_tokens={prompt_tokens} prefill_ms={prefill_ms} prefill_tok_s={prefill_tok_s:.1} out_tokens={out_tokens} decode_ms={decode_ms} decode_tok_s={decode_tok_s:.1} stop={stop}"
    )
}

/// On-device inference runtime backed by llama.cpp (C API).
pub struct LlamaRuntime {
    backend: Mutex<Box<dyn Backend>>,
    cached_info: Mutex<Option<RuntimeInfo>>,
    cancel: Mutex<CancelState>,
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
        }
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
        let try_gpu = !opts.cpu_only && backend.gpu_available();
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
        prompt: &str,
        opts: GenOptions,
        sink: Arc<dyn TokenSink>,
    ) -> Result<(), LlmError> {
        let mut backend = self.backend.lock().unwrap_or_else(|e| e.into_inner());
        if !backend.is_loaded() {
            log::info(&format_gen_line(0, 0, 0, 0, "error"));
            return Err(LlmError::NotDownloaded);
        }

        let verbose = log::verbose();
        let mut raw_output = verbose.then(String::new);
        if verbose {
            for line in log::chunk_for_log("prompt", prompt) {
                log::dbg(&line);
            }
        }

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
        let mut prefill_ms: u128 = 0;
        let mut decode_start: Option<Instant> = None;
        let mut generated: u32 = 0;
        let mut stop_reason = "error";
        let mut prefilled = false;

        let result = (|| -> Result<(), LlmError> {
            let ctx_size = backend.context_size() as usize;
            let prompt_tokens = backend.tokenize(prompt)?;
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

            backend.prefill(&prompt_tokens)?;
            prefilled = true;
            prefill_ms = gen_start.elapsed().as_millis();
            decode_start = Some(Instant::now());

            let sampler = SamplerConfig {
                temperature: opts.temperature,
                top_k: opts.top_k,
                top_p: opts.top_p,
            };
            let mut utf8 = Utf8Decoder::default();
            let mut stop_filter = StopFilter::new(opts.stop);
            let mut pos = prompt_tokens.len();
            let mut hit_stop = false;
            let mut cancelled = false;
            let mut hit_eos = false;

            while generated < opts.max_tokens {
                if self.is_cancelled(gen_id) {
                    cancelled = true;
                    break;
                }
                let Some(token) = backend.sample(&sampler)? else {
                    hit_eos = true;
                    break;
                };
                let piece = backend.token_to_piece(token)?;
                let decoded = utf8.push(&piece);
                if let Some(buf) = raw_output.as_mut() {
                    buf.push_str(&decoded);
                }
                let (emit, stopped) = stop_filter.push(&decoded);
                if !emit.is_empty() {
                    sink.on_chunk(emit);
                }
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

            if !hit_stop && !cancelled {
                if self.is_cancelled(gen_id) {
                    cancelled = true;
                } else {
                    let tail_utf8 = utf8.finish();
                    if let Some(buf) = raw_output.as_mut() {
                        buf.push_str(&tail_utf8);
                    }
                    let (emit, stopped) = stop_filter.push(&tail_utf8);
                    if !emit.is_empty() {
                        sink.on_chunk(emit);
                    }
                    if stopped {
                        hit_stop = true;
                    } else if self.is_cancelled(gen_id) {
                        cancelled = true;
                    } else {
                        let rem = stop_filter.finish();
                        if !rem.is_empty() {
                            sink.on_chunk(rem);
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

        let decode_ms = if let Some(ds) = decode_start {
            ds.elapsed().as_millis()
        } else {
            prefill_ms = gen_start.elapsed().as_millis();
            0
        };
        if result.is_err() {
            stop_reason = "error";
        }
        log::info(&format_gen_line(
            prompt_len,
            prefill_ms,
            generated,
            decode_ms,
            stop_reason,
        ));
        if let Some(raw) = raw_output {
            for line in log::chunk_for_log("reply", &raw) {
                log::dbg(&line);
            }
        }

        if prefilled {
            backend.reset_sampler();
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
}

#[cfg(test)]
mod tests {
    use super::*;
    use backend::TokenId;
    use std::collections::VecDeque;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

    struct CollectSink {
        chunks: Mutex<Vec<String>>,
        on_chunk_cb: Option<Box<dyn Fn(usize) + Send + Sync>>,
        count: AtomicUsize,
    }

    impl CollectSink {
        fn new() -> Self {
            Self {
                chunks: Mutex::new(Vec::new()),
                on_chunk_cb: None,
                count: AtomicUsize::new(0),
            }
        }

        fn with_callback(cb: impl Fn(usize) + Send + Sync + 'static) -> Self {
            Self {
                chunks: Mutex::new(Vec::new()),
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
    }

    impl TokenSink for CollectSink {
        fn on_chunk(&self, chunk: String) {
            let idx = self.count.fetch_add(1, Ordering::SeqCst) + 1;
            self.chunks.lock().unwrap().push(chunk);
            if let Some(cb) = &self.on_chunk_cb {
                cb(idx);
            }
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
        freed: Arc<AtomicBool>,
        queued_runs: VecDeque<Vec<Vec<u8>>>,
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
                freed: Arc::new(AtomicBool::new(false)),
                queued_runs: VecDeque::new(),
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

        fn prefill(&mut self, _tokens: &[TokenId]) -> Result<(), LlmError> {
            self.prefill_calls.fetch_add(1, Ordering::SeqCst);
            if let Some(next) = self.queued_runs.pop_front() {
                self.pieces = next;
            }
            self.cursor = 0;
            Ok(())
        }

        fn sample(&mut self, _sampler: &SamplerConfig) -> Result<Option<TokenId>, LlmError> {
            if self.cursor >= self.pieces.len() {
                return Ok(None);
            }
            let id = self.cursor as TokenId;
            self.cursor += 1;
            Ok(Some(id))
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
            .generate(1, "too long", gen_opts(4, vec![]), sink)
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
        rt.generate(1, "first", gen_opts(10, vec![]), sink1.clone())
            .unwrap();
        assert_eq!(sink1.joined(), "t1 t2 t3 ");

        let sink2 = Arc::new(CollectSink::new());
        rt.generate(2, "second", gen_opts(10, vec![]), sink2.clone())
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
        rt.generate(1, "emoji", gen_opts(10, vec![]), sink.clone())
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
            "stop",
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
            format_gen_line(120, 400, 50, 2000, "eos"),
            "gen prompt_tokens=120 prefill_ms=400 prefill_tok_s=300.0 out_tokens=50 decode_ms=2000 decode_tok_s=25.0 stop=eos"
        );
        assert_eq!(
            format_gen_line(15, 250, 7, 300, "stop_string"),
            "gen prompt_tokens=15 prefill_ms=250 prefill_tok_s=60.0 out_tokens=7 decode_ms=300 decode_tok_s=23.3 stop=stop_string"
        );
        assert_eq!(
            format_gen_line(10, 0, 5, 0, "cancelled"),
            "gen prompt_tokens=10 prefill_ms=0 prefill_tok_s=0.0 out_tokens=5 decode_ms=0 decode_tok_s=0.0 stop=cancelled"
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
    fn real_model_answers_hello() {
        let path = std::env::var("NOVA_TEST_GGUF")
            .expect("set NOVA_TEST_GGUF to a local .gguf model path");
        let rt = LlamaRuntime::new();
        rt.load(&path, load_opts(512, true))
            .expect("load real model on CPU");
        let info = rt.info().expect("runtime info");
        assert_eq!(info.backend, "CPU");
        let sink = Arc::new(CollectSink::new());
        let prompt = "<|im_start|>user\nSay hello in one short sentence.<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n";
        rt.generate(
            1,
            prompt,
            gen_opts(16, vec!["<|im_end|>".into(), "<|endoftext|>".into()]),
            sink.clone(),
        )
        .expect("generate hello");
        let answer = sink.joined();
        println!("REAL_MODEL_ANSWER={answer:?}");
        assert!(!answer.trim().is_empty(), "expected non-empty reply");
    }
}

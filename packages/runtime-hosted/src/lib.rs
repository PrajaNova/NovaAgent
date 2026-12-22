use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use nova_ports::{GenOptions, LoadOptions, ModelRuntime, RuntimeInfo, TokenSink};
use nova_types::{LlmError, LlmRequest};

mod helpers;
pub mod hosted_llm;

use hosted_llm::{detect_format, stream_chat, HostedConfig, HostedTurnState};

/// [`ModelRuntime`] adapter backed by a hosted Anthropic or OpenAI-compatible endpoint.
pub struct HostedRuntime {
    cfg: HostedConfig,
    state: Mutex<HostedTurnState>,
    loaded: AtomicBool,
    active_gen_id: AtomicU64,
    cancel: AtomicBool,
}

impl HostedRuntime {
    pub fn new(cfg: HostedConfig) -> Self {
        Self {
            cfg,
            state: Mutex::new(HostedTurnState::default()),
            loaded: AtomicBool::new(false),
            active_gen_id: AtomicU64::new(0),
            cancel: AtomicBool::new(false),
        }
    }
}

impl ModelRuntime for HostedRuntime {
    fn load(&self, _path: &str, _opts: LoadOptions) -> Result<(), LlmError> {
        detect_format(&self.cfg.base_url)?;
        self.loaded.store(true, Ordering::Release);
        Ok(())
    }

    fn is_loaded(&self) -> bool {
        self.loaded.load(Ordering::Acquire)
    }

    fn info(&self) -> Option<RuntimeInfo> {
        if !self.is_loaded() {
            return None;
        }
        Some(RuntimeInfo {
            backend: "hosted".to_string(),
            model_bytes: 0,
            kv_bytes: 0,
            max_context: 0,
        })
    }

    fn generate(
        &self,
        gen_id: u64,
        prompt: &str,
        opts: GenOptions,
        sink: Arc<dyn TokenSink>,
    ) -> Result<(), LlmError> {
        self.active_gen_id.store(gen_id, Ordering::Release);
        self.cancel.store(false, Ordering::Release);
        let req = LlmRequest {
            system: None,
            history: Vec::new(),
            user: prompt.to_string(),
            max_tokens: opts.max_tokens as i32,
            stop: opts.stop,
            temperature: opts.temperature as f64,
            tools: Vec::new(),
            user_tool: None,
            images: Vec::new(),
            thinking_tokens: 0,
        };
        let mut state = match self.state.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        stream_chat(
            &self.cfg,
            &req,
            &mut state,
            &|text| sink.on_chunk(text),
            &|call| sink.on_chunk(helpers::format_call(&call)),
            &self.cancel,
        )
    }

    fn cancel(&self, gen_id: u64) {
        if self.active_gen_id.load(Ordering::Acquire) == gen_id {
            self.cancel.store(true, Ordering::Release);
        }
    }

    fn unload(&self) {
        self.loaded.store(false, Ordering::Release);
        let mut state = match self.state.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        *state = HostedTurnState::default();
    }
}

use std::collections::HashMap;
use std::sync::atomic::AtomicBool;
use std::sync::Arc;

use nova_types::{
    AppSearchItem, ChatTurn, DownloadError, GenStats, KnownContext, LlmError, LlmInstallRequest,
    LlmOptions, LlmRequest, SlotState, ToolCall, ToolResult, TurnEvent,
};

/// Receives streamed text chunks from a model generation.
pub trait TokenSink: Send + Sync {
    fn on_chunk(&self, chunk: String);
    fn on_stats(&self, _stats: GenStats) {}
}

/// Host callbacks for file lookup, memory gate, lifecycle hooks, and timer scheduling.
pub trait SlotHost: Send + Sync {
    fn model_file(&self) -> Result<Option<String>, LlmError>;
    fn gate(&self, path: String, vision: bool) -> Result<(), LlmError>;
    fn on_loaded(&self, path: String, vision: bool);
    fn after_first_reply(&self, path: String, vision: bool);
    fn on_state_changed(&self, state: SlotState);
    fn on_switching_changed(&self, switching: u32);
    fn schedule_unload(&self, delay_ms: u64, token: u64);
    fn cancel_unload(&self);
    fn set_parked(&self, _parked: bool) {}
}

/// Turn-level interface to the active model slot or hosted model.
pub trait LlmEngine: Send + Sync {
    fn await_switch(&self);
    fn is_available(&self) -> bool;
    fn is_ready(&self) -> bool;
    fn request_reload(&self);
    fn generate(&self, req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError>;
    fn cancel(&self);
}

/// Receives streamed UI events during a turn.
pub trait TurnListener: Send + Sync {
    fn on_event(&self, event: TurnEvent);
}

/// Platform host callbacks needed to execute a turn on the device.
pub trait PhoneHost: Send + Sync {
    fn now_local(&self) -> String;
    fn apps(&self) -> Vec<AppSearchItem>;
    fn options(&self) -> LlmOptions;
    fn model_id(&self) -> String;
    fn known_context(
        &self,
        input: String,
        history: Vec<ChatTurn>,
        max_facts_chars: i32,
    ) -> KnownContext;
    fn run_step(&self, turn_id: i64, call: ToolCall, require_confirm: bool) -> ToolResult;
    /// `is_error` is true when the screen task did not finish its goal.
    fn run_screen_task(&self, turn_id: i64, app: String, goal: String) -> Option<ToolResult>;
    fn after_turn(&self, input: String, history: Vec<ChatTurn>, max_turns: i32);
    fn trace(&self, msg: String);
}

/// Options supplied when loading a model into a [`ModelRuntime`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LoadOptions {
    pub context_tokens: u32,
    pub cpu_only: bool,
    pub threads: u32,
    /// Projector (mmproj) file for images, audio in and speech out; `None` for text only.
    pub projector: Option<String>,
}

/// Sampling and stop-sequence options for a single [`ModelRuntime::generate`] call.
#[derive(Debug, Clone, PartialEq)]
pub struct GenOptions {
    pub max_tokens: u32,
    pub temperature: f32,
    pub top_k: u32,
    pub top_p: f32,
    pub stop: Vec<String>,
}

/// Memory and backend metadata reported by a loaded [`ModelRuntime`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RuntimeInfo {
    pub backend: String,
    pub model_bytes: u64,
    pub kv_bytes: u64,
    pub max_context: u32,
}

/// Token-level inference runtime: structured request in, streamed wire text out.
pub trait ModelRuntime: Send + Sync {
    /// Loads the model file at `path` using the given runtime options.
    fn load(&self, path: &str, opts: LoadOptions) -> Result<(), LlmError>;
    /// Returns `true` if a model is currently loaded and ready to generate.
    fn is_loaded(&self) -> bool;
    /// Returns backend and memory usage metadata when a model is loaded.
    fn info(&self) -> Option<RuntimeInfo>;
    /// Renders `req` with the model's own chat template and streams visible text, reasoning inside `<think>…</think>`, and each tool call as `<tool_call>\n{json}\n</tool_call>`.
    fn generate(
        &self,
        gen_id: u64,
        req: &LlmRequest,
        opts: GenOptions,
        sink: Arc<dyn TokenSink>,
    ) -> Result<(), LlmError>;
    /// Requests cancellation of the generation identified by `gen_id`.
    fn cancel(&self, gen_id: u64);
    /// Unloads the current model and frees its buffers.
    fn unload(&self);
    /// `true` when the loaded model has a projector, so requests may carry images and audio.
    fn has_media(&self) -> bool {
        false
    }
    /// Speaks `text` in `voice` with the loaded model's projector.
    fn speak(&self, _text: &str, _voice: &str) -> Result<nova_types::Speech, LlmError> {
        Err(LlmError::NoVision)
    }
}

/// Source for probing and installing LLM model files.
pub trait ModelSource: Send + Sync {
    /// Returns the file's size from a HEAD request (redirects followed), or `None` if unavailable.
    fn probe_size(&self, url: &str, headers: &HashMap<String, String>) -> Option<u64>;
    /// Downloads, verifies, and installs an LLM model file.
    fn install_llm_model(
        &self,
        req: &LlmInstallRequest<'_>,
        cancel: &AtomicBool,
        on_progress: &dyn Fn(u64, Option<u64>),
    ) -> Result<Option<u64>, DownloadError>;
}

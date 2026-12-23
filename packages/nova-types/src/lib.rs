use std::collections::HashMap;

use serde::{Deserialize, Serialize};

/// Where a tool call or tap request originated.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum TurnSource {
    Brain,
    Local,
    Voice,
    Bubble,
    Task,
}

/// Turn-level state that affects whether a tool may run without asking.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TurnContext {
    pub tainted: bool,
    pub holds_attachment: bool,
    pub source: TurnSource,
    /// App currently in front (label), when known.
    pub front_app: Option<String>,
    /// Target app argument for `use_app`, when present.
    pub target_app: Option<String>,
}

/// Policy decision for a tool call.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum Decision {
    Run,
    AskFirst,
    Refuse,
}

/// Risk level for a screen-control tap target.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum TapRisk {
    Ordinary,
    Risky,
}

/// Parameter value kind for a `ParamSpec`.
/// `TimeHhmm` is `"HH:mm"` 24h; `Datetime` is ISO `"yyyy-MM-ddTHH:mm"` local time.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ParamType {
    String,
    Int,
    TimeHhmm,
    Datetime,
    Enum,
}

/// Specification of one parameter of a tool.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ParamSpec {
    pub name: String,
    pub param_type: ParamType,
    pub description: String,
    pub required: bool,
    pub enum_values: Vec<String>,
}

/// Specification of a tool offered to the model or local parser.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ToolSpec {
    pub name: String,
    pub description: String,
    pub params: Vec<ParamSpec>,
    pub direct_reply: bool,
    pub direct_text: bool,
}

/// One parsed tool invocation.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ToolCall {
    pub tool: String,
    pub args: HashMap<String, String>,
}

/// Who said a turn in `LlmRequest::history`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum LlmRole {
    User,
    Model,
}

/// One turn in `LlmRequest::history`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LlmTurn {
    pub role: LlmRole,
    pub text: String,
    pub tool: Option<String>,
}

/// One generation request to the on-device LLM.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct LlmRequest {
    pub system: Option<String>,
    pub history: Vec<LlmTurn>,
    pub user: String,
    pub max_tokens: i32,
    pub stop: Vec<String>,
    pub temperature: f64,
    pub tools: Vec<ToolSpec>,
    #[serde(default)]
    pub callable_tools: Vec<ToolSpec>,
    #[serde(default)]
    pub call_only_callable: bool,
    #[serde(default)]
    pub require_callable_tool: bool,
    #[serde(default)]
    pub keep_prompt: bool,
    pub user_tool: Option<String>,
    pub images: Vec<String>,
    pub thinking_tokens: i32,
}

/// A short Markdown skill plan read on demand.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Skill {
    pub id: String,
    pub name: String,
    pub description: String,
    pub tools: Vec<String>,
    pub body: String,
}

/// Minimal app metadata needed for `app_search`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AppSearchItem {
    pub id: String,
    pub label: String,
    pub search_key: String,
    pub is_work: bool,
}

/// One match returned by `app_search`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AppSearchHit {
    pub id: String,
    pub label: String,
    pub tier: i32,
}

/// One message in the chat history passed to a turn.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ChatTurn {
    pub from_user: bool,
    pub text: String,
    pub tainted: bool,
    pub from_file: bool,
}

/// Model runtime options read once per turn.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct LlmOptions {
    pub context_tokens: i32,
    pub temperature: f64,
    pub thinking_tokens: i32,
}

impl Default for LlmOptions {
    fn default() -> Self {
        Self {
            context_tokens: 8_192,
            temperature: 0.7,
            thinking_tokens: 0,
        }
    }
}

/// Typed LLM failure surfaced by `LlmEngine::generate`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum LlmError {
    NotDownloaded,
    LoadFailed {
        message: String,
    },
    NotEnoughMemory {
        message: Option<String>,
    },
    OutOfMemory,
    ContextOverflow,
    NoVision,
    ToolCallParse {
        raw: String,
    },
    GenerationFailed {
        evicted_switch: bool,
        evicted_delete: bool,
        message: String,
    },
}

/// Outcome of running one tool step on the host.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
pub enum ToolOutcome {
    #[default]
    Completed,
    Declined,
    TimedOut,
    Refused,
}

/// Result of running one tool step on the host.
#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize)]
pub struct ToolResult {
    pub text: String,
    pub is_error: bool,
    pub outcome: ToolOutcome,
    pub description: Option<String>,
}

/// Token and timing numbers reported for a single model generation.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
pub struct GenStats {
    pub prompt_tokens: u32,
    pub reused_tokens: u32,
    pub prefill_ms: u64,
    pub out_tokens: u32,
    pub decode_ms: u64,
}

/// Optional button on a failed turn's card.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum TurnAction {
    OpenPhoneBrainSettings,
    UseDefaultModel,
}

/// Token and timing numbers summed across every generation round of a reply.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
pub struct ReplyStats {
    pub rounds: u32,
    pub prompt_tokens: u32,
    pub reused_tokens: u32,
    pub out_tokens: u32,
    pub prefill_ms: u64,
    pub decode_ms: u64,
}

impl ReplyStats {
    pub fn add(&mut self, g: GenStats) {
        self.rounds = self.rounds.saturating_add(1);
        self.prompt_tokens = self.prompt_tokens.saturating_add(g.prompt_tokens);
        self.reused_tokens = self.reused_tokens.saturating_add(g.reused_tokens);
        self.out_tokens = self.out_tokens.saturating_add(g.out_tokens);
        self.prefill_ms = self.prefill_ms.saturating_add(g.prefill_ms);
        self.decode_ms = self.decode_ms.saturating_add(g.decode_ms);
    }

    pub fn total_ms(&self) -> u64 {
        self.prefill_ms.saturating_add(self.decode_ms)
    }

    pub fn tokens_per_second(&self) -> Option<f64> {
        if self.decode_ms == 0 || self.out_tokens == 0 {
            None
        } else {
            Some(self.out_tokens as f64 * 1000.0 / self.decode_ms as f64)
        }
    }
}

/// Streamed event produced by a turn.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum TurnEvent {
    Status {
        text: String,
    },
    TextDelta {
        text: String,
    },
    ReplyTainted,
    Stats {
        stats: ReplyStats,
    },
    Done,
    Failed {
        message: String,
        retryable: bool,
        action: Option<TurnAction>,
    },
}

/// Lifecycle state of the phone brain's model slot.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum SlotState {
    Unloaded,
    Loading,
    Ready { backend: String },
    Failed { error: LlmError },
}

/// Why a loaded or loading model is being evicted from the slot.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum EvictReason {
    Switch,
    Delete,
}

/// Memory metadata for a model used by `MemoryGate`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ModelMemorySpec {
    pub name: String,
    pub memory_bytes: Option<i64>,
    pub measured_peak_bytes: Option<i64>,
    pub measured_vision_peak_bytes: Option<i64>,
    pub min_total_ram_gb: Option<i32>,
}

/// Details of a memory gate refusal.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MemoryRefusal {
    pub model_name: String,
    pub need_bytes: i64,
    pub free_bytes: i64,
    pub message: String,
}

/// Memory facts, conversation summary, and unsummarised turns passed to a turn.
#[derive(Debug, Clone, Default)]
pub struct KnownContext {
    pub facts: String,
    pub summary: String,
    pub unsummarised: Vec<ChatTurn>,
    pub front_app: String,
}

/// Failure returned by model download and verification operations.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DownloadError {
    Http { message: String, retryable: bool },
    Io(String),
    Cancelled,
}

impl DownloadError {
    pub fn message(&self) -> &str {
        match self {
            Self::Http { message, .. } => message,
            Self::Io(message) => message,
            Self::Cancelled => "Cancelled",
        }
    }

    pub fn retryable(&self) -> bool {
        match self {
            Self::Http { retryable, .. } => *retryable,
            Self::Io(_) => true,
            Self::Cancelled => false,
        }
    }
}

impl From<std::io::Error> for DownloadError {
    fn from(e: std::io::Error) -> Self {
        Self::Io(e.to_string())
    }
}

/// Parameters for downloading, verifying, and installing an LLM model file.
pub struct LlmInstallRequest<'a> {
    pub url: &'a str,
    pub sha256: Option<&'a str>,
    pub file_name: &'a str,
    pub hf_token: Option<&'a str>,
    pub part_path: &'a std::path::Path,
    pub dest_dir: &'a std::path::Path,
}

/// llama.cpp architectures (at 8fc9d4a) whose graph builds GATED_DELTA_NET.
/// On Android (Adreno OpenCL), these models must run wholly on the CPU.
pub const DELTA_NET_ARCHS: &[&str] = &[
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

/// True when `arch` uses GATED_DELTA_NET layers.
pub fn uses_delta_net(arch: &str) -> bool {
    DELTA_NET_ARCHS.contains(&arch)
}

/// Quantization label of a GGUF file name, upper-cased (`model-q4_k_m.gguf` → `Q4_K_M`).
pub fn quant_label(file_name: &str) -> Option<String> {
    let stem = file_name
        .len()
        .checked_sub(5)
        .filter(|&i| file_name.is_char_boundary(i) && file_name[i..].eq_ignore_ascii_case(".gguf"))
        .map(|i| &file_name[..i])?;
    let bytes = stem.as_bytes();
    for i in 0..bytes.len() {
        let at_boundary = i == 0 || matches!(bytes[i - 1], b'-' | b'_' | b'.');
        if at_boundary && is_quant_token(&stem[i..]) {
            return Some(stem[i..].to_ascii_uppercase());
        }
    }
    None
}

fn is_quant_token(s: &str) -> bool {
    if !s.is_ascii() || s.is_empty() {
        return false;
    }
    let upper = s.to_ascii_uppercase();
    let b = upper.as_bytes();
    if matches!(upper.as_str(), "BF16" | "F16" | "F32") {
        return true;
    }
    if b.starts_with(b"IQ") && b.len() >= 5 && b[2].is_ascii_digit() && b[3] == b'_' {
        return upper[4..]
            .split('_')
            .all(|part| !part.is_empty() && part.bytes().all(|c| c.is_ascii_alphanumeric()));
    }
    if b.starts_with(b"Q") && b.len() >= 2 && b[1].is_ascii_digit() {
        if b.len() == 2 {
            return true;
        }
        return b[2] == b'_'
            && upper[3..].split('_').all(|part| {
                !part.is_empty()
                    && part.bytes().all(|c| {
                        c.is_ascii_digit() || matches!(c, b'K' | b'M' | b'S' | b'L' | b'X' | b'P')
                    })
            });
    }
    false
}

use nova_ports::{LoadOptions, RuntimeInfo};
use nova_types::LlmError;

pub(crate) type TokenId = i32;

#[cfg_attr(not(feature = "native"), allow(dead_code))]
#[derive(Debug, Clone)]
pub(crate) struct SamplerConfig {
    pub temperature: f32,
    pub top_k: u32,
    pub top_p: f32,
}

pub(crate) struct TurnStart {
    pub prompt: String,
    pub stops: Vec<String>,
}

#[derive(Debug, Clone, Default, PartialEq)]
pub(crate) struct ParsedCall {
    pub name: String,
    pub arguments: String,
}

#[derive(Debug, Clone, Default, PartialEq)]
pub(crate) struct ParsedMsg {
    pub content: String,
    pub reasoning: String,
    pub tool_calls: Vec<ParsedCall>,
}

impl ParsedMsg {
    #[cfg_attr(not(feature = "native"), allow(dead_code))]
    pub(crate) fn from_json(s: &str) -> Result<Self, String> {
        let val: serde_json::Value =
            serde_json::from_str(s).map_err(|e| format!("invalid msg json: {e}"))?;
        let obj = val
            .as_object()
            .ok_or_else(|| "msg json is not an object".to_string())?;
        let content = obj
            .get("content")
            .and_then(|v| v.as_str())
            .unwrap_or_default()
            .to_string();
        let reasoning = obj
            .get("reasoning")
            .and_then(|v| v.as_str())
            .unwrap_or_default()
            .to_string();
        let mut tool_calls = Vec::new();
        if let Some(arr) = obj.get("tool_calls").and_then(|v| v.as_array()) {
            for item in arr {
                let name = item
                    .get("name")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| "tool_call missing name".to_string())?
                    .to_string();
                let arguments = item
                    .get("arguments")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default()
                    .to_string();
                tool_calls.push(ParsedCall { name, arguments });
            }
        }
        Ok(Self {
            content,
            reasoning,
            tool_calls,
        })
    }
}

#[allow(dead_code)]
pub(crate) trait Backend: Send {
    fn gpu_available(&self) -> bool;
    fn load(
        &mut self,
        path: &str,
        opts: &LoadOptions,
        use_gpu: bool,
    ) -> Result<RuntimeInfo, LlmError>;
    fn is_loaded(&self) -> bool;
    fn context_size(&self) -> u32;
    fn info(&self) -> Option<RuntimeInfo>;
    fn tokenize(&self, text: &str) -> Result<Vec<TokenId>, LlmError>;
    fn prefill(&mut self, tokens: &[TokenId], keep_prompt: bool) -> Result<usize, LlmError>;
    /// `true` when a projector is loaded (images, audio in, speech out).
    fn has_media(&self) -> bool {
        false
    }
    /// Prefills `prefix` (text before the first media marker, prompt cache as [`Backend::prefill`]),
    /// then `tail` with `media` in marker order. Returns (reused tokens, position after the prompt).
    fn prefill_media(
        &mut self,
        _prefix: &[TokenId],
        _tail: &str,
        _media: &[String],
        _keep_prompt: bool,
    ) -> Result<(usize, usize), LlmError> {
        Err(LlmError::NoVision)
    }
    /// Speaks `text` in `voice` in a second sequence, leaving the prompt's sequence as it was.
    fn speak(&mut self, _text: &str, _voice: &str) -> Result<nova_types::Speech, LlmError> {
        Err(LlmError::NoVision)
    }
    fn set_prompt_cache(&mut self, _enabled: bool) {}
    fn save_disk_cache(&mut self) {}
    #[cfg(test)]
    fn corrupt_prompt_cache(&mut self) {}
    /// The last position held in sequence `seq` of the model's memory, or -1 when it is empty.
    #[cfg(test)]
    fn seq_pos_max(&self, _seq: i32) -> i32 {
        -1
    }
    fn begin_turn(
        &mut self,
        request_json: &str,
        sampler: &SamplerConfig,
    ) -> Result<TurnStart, LlmError>;
    fn sample(&mut self) -> Result<Option<TokenId>, LlmError>;
    fn feed(&mut self, text: &str) -> Result<ParsedMsg, LlmError>;
    fn finish_turn(&mut self) -> Result<ParsedMsg, LlmError>;
    fn end_turn(&mut self);
    fn decode_step(&mut self, token: TokenId) -> Result<(), LlmError>;
    fn token_to_piece(&self, token: TokenId) -> Result<Vec<u8>, LlmError>;
    fn free(&mut self);
}

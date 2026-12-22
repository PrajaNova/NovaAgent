use nova_ports::{LoadOptions, RuntimeInfo};
use nova_types::LlmError;

pub(crate) type TokenId = i32;

#[allow(dead_code)]
#[derive(Debug, Clone)]
pub(crate) struct SamplerConfig {
    pub temperature: f32,
    pub top_k: u32,
    pub top_p: f32,
}

#[allow(dead_code)]
pub(crate) struct TurnStart {
    pub prompt: String,
    pub stops: Vec<String>,
}

#[allow(dead_code)]
#[derive(Debug, Clone, Default, PartialEq)]
pub(crate) struct ParsedCall {
    pub name: String,
    pub arguments: String,
}

#[allow(dead_code)]
#[derive(Debug, Clone, Default, PartialEq)]
pub(crate) struct ParsedMsg {
    pub content: String,
    pub reasoning: String,
    pub tool_calls: Vec<ParsedCall>,
}

#[allow(dead_code)]
impl ParsedMsg {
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
    fn prefill(&mut self, tokens: &[TokenId]) -> Result<(), LlmError>;
    fn sample(&mut self, sampler: &SamplerConfig) -> Result<Option<TokenId>, LlmError>;
    fn decode_step(&mut self, token: TokenId) -> Result<(), LlmError>;
    fn token_to_piece(&self, token: TokenId) -> Result<Vec<u8>, LlmError>;
    fn reset_sampler(&mut self) {}
    fn free(&mut self);
}

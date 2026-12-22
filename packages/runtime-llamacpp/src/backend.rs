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

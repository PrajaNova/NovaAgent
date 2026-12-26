use std::sync::Arc;

use nova_ports::ModelRuntime;

/// Builds the active on-device [`ModelRuntime`] selected by Cargo features.
pub fn build_runtime() -> Arc<dyn ModelRuntime> {
    #[cfg(feature = "runtime-llamacpp")]
    {
        Arc::new(runtime_llamacpp::LlamaRuntime::new())
    }
    #[cfg(not(feature = "runtime-llamacpp"))]
    {
        Arc::new(runtime_fake::FakeRuntime::default())
    }
}

/// Builds an [`Embedder`](nova_ports::Embedder) from a GGUF model path when `runtime-llamacpp` is enabled.
pub fn build_embedder(path: &str) -> Result<Arc<dyn nova_ports::Embedder>, nova_types::LlmError> {
    #[cfg(feature = "runtime-llamacpp")]
    {
        Ok(Arc::new(runtime_llamacpp::LlamaEmbedder::load(path)?))
    }
    #[cfg(not(feature = "runtime-llamacpp"))]
    {
        Err(nova_types::LlmError::LoadFailed {
            message: format!("{path}: compiled without runtime-llamacpp"),
        })
    }
}

/// Builds a hosted [`ModelRuntime`] when the `runtime-hosted` feature is enabled.
#[cfg(feature = "runtime-hosted")]
pub fn build_hosted_runtime(
    cfg: runtime_hosted::hosted_llm::HostedConfig,
) -> Arc<dyn ModelRuntime> {
    Arc::new(runtime_hosted::HostedRuntime::new(cfg))
}

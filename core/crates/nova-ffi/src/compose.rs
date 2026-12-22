use std::sync::Arc;

use nova_ports::{ChatFormat, ModelRuntime};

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

/// Builds the active [`ChatFormat`] for on-device models.
pub fn build_format() -> Arc<dyn ChatFormat> {
    Arc::new(format_qwen::QwenFormat)
}

/// Builds a hosted [`ModelRuntime`] when the `runtime-hosted` feature is enabled.
#[cfg(feature = "runtime-hosted")]
pub fn build_hosted_runtime(
    cfg: runtime_hosted::hosted_llm::HostedConfig,
) -> Arc<dyn ModelRuntime> {
    Arc::new(runtime_hosted::HostedRuntime::new(cfg))
}

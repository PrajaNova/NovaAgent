use std::collections::HashMap;
use std::sync::atomic::AtomicBool;

use nova_ports::ModelSource;
use nova_types::{DownloadError, LlmInstallRequest};

pub mod hf_catalog;
pub mod models;
pub mod resumable_fetch;

/// [`ModelSource`] adapter backed by Hugging Face and resumable HTTP downloads.
pub struct HfSource {
    resumable: resumable_fetch::ResumableFetch,
}

impl HfSource {
    pub fn new() -> Self {
        Self {
            resumable: resumable_fetch::ResumableFetch::new(),
        }
    }

    pub fn resumable(&self) -> &resumable_fetch::ResumableFetch {
        &self.resumable
    }
}

impl Default for HfSource {
    fn default() -> Self {
        Self::new()
    }
}

impl ModelSource for HfSource {
    fn probe_size(&self, url: &str, headers: &HashMap<String, String>) -> Option<u64> {
        self.resumable.probe_size(url, headers)
    }

    fn install_llm_model(
        &self,
        req: &LlmInstallRequest<'_>,
        cancel: &AtomicBool,
        on_progress: &dyn Fn(u64, Option<u64>),
    ) -> Result<Option<u64>, DownloadError> {
        models::install_llm_model(&self.resumable, req, cancel, on_progress)
    }
}

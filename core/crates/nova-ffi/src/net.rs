use std::path::Path;
use std::sync::Arc;

use crate::CancelToken;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiWebHit {
    pub title: String,
    pub url: String,
    pub snippet: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiSearchResult {
    Hits { results: Vec<FfiWebHit> },
    None,
    NotConfigured,
}

impl From<nova_net::brave_search::SearchResult> for FfiSearchResult {
    fn from(v: nova_net::brave_search::SearchResult) -> Self {
        match v {
            nova_net::brave_search::SearchResult::Hits(results) => Self::Hits {
                results: results
                    .into_iter()
                    .map(|h| FfiWebHit {
                        title: h.title,
                        url: h.url,
                        snippet: h.snippet,
                    })
                    .collect(),
            },
            nova_net::brave_search::SearchResult::None => Self::None,
            nova_net::brave_search::SearchResult::NotConfigured => Self::NotConfigured,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiFetchResult {
    Text { content: String, truncated: bool },
    Blocked { reason: String },
    Failed,
}

impl From<nova_net::page_fetch::FetchResult> for FfiFetchResult {
    fn from(v: nova_net::page_fetch::FetchResult) -> Self {
        match v {
            nova_net::page_fetch::FetchResult::Text { content, truncated } => {
                Self::Text { content, truncated }
            }
            nova_net::page_fetch::FetchResult::Blocked { reason } => Self::Blocked { reason },
            nova_net::page_fetch::FetchResult::Failed => Self::Failed,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Error)]
pub enum FfiDownloadError {
    Http { detail: String, retryable: bool },
    Io { detail: String },
    Cancelled,
}

impl std::fmt::Display for FfiDownloadError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Http { detail, .. } => write!(f, "{detail}"),
            Self::Io { detail } => write!(f, "{detail}"),
            Self::Cancelled => write!(f, "Cancelled"),
        }
    }
}

impl From<source_hf::resumable_fetch::DownloadError> for FfiDownloadError {
    fn from(v: source_hf::resumable_fetch::DownloadError) -> Self {
        match v {
            source_hf::resumable_fetch::DownloadError::Http { message, retryable } => Self::Http {
                detail: message,
                retryable,
            },
            source_hf::resumable_fetch::DownloadError::Io(detail) => Self::Io { detail },
            source_hf::resumable_fetch::DownloadError::Cancelled => Self::Cancelled,
        }
    }
}

#[uniffi::export(with_foreign)]
pub trait DownloadListener: Send + Sync {
    fn on_progress(&self, bytes: u64, total: Option<u64>);
    fn on_extracting(&self);
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct VoiceInstallArgs {
    pub url: String,
    pub sha256: String,
    pub archive: bool,
    pub keep_patterns: Vec<String>,
    pub file_name: String,
    pub approx_bytes: u64,
    pub part_path: String,
    pub tmp_dir: String,
    pub dest_dir: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct LlmInstallArgs {
    pub url: String,
    pub sha256: Option<String>,
    pub file_name: String,
    pub hf_token: Option<String>,
    pub part_path: String,
    pub dest_dir: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiHfModelFeatures {
    pub vision: bool,
    pub audio_input: bool,
    pub reasoning: bool,
    pub tools: bool,
    pub long_context: bool,
    pub moe: bool,
    pub gpu_build: bool,
    pub npu_build: bool,
    pub quantization: Option<String>,
    pub context_window: Option<u32>,
    pub languages: Vec<String>,
    pub needs_sign_in: bool,
}

impl From<source_hf::hf_catalog::HfModelFeatures> for FfiHfModelFeatures {
    fn from(v: source_hf::hf_catalog::HfModelFeatures) -> Self {
        Self {
            vision: v.vision,
            audio_input: v.audio_input,
            reasoning: v.reasoning,
            tools: v.tools,
            long_context: v.long_context,
            moe: v.moe,
            gpu_build: v.gpu_build,
            npu_build: v.npu_build,
            quantization: v.quantization,
            context_window: v.context_window,
            languages: v.languages,
            needs_sign_in: v.needs_sign_in,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiHfCatalogEntry {
    pub id: String,
    pub name: String,
    pub sha: String,
    pub file_name: String,
    pub download_url: String,
    pub downloads: u64,
    pub likes: u64,
    pub last_modified: String,
    pub tags: Vec<String>,
    pub features: FfiHfModelFeatures,
}

impl From<source_hf::hf_catalog::HfCatalogEntry> for FfiHfCatalogEntry {
    fn from(v: source_hf::hf_catalog::HfCatalogEntry) -> Self {
        Self {
            id: v.id,
            name: v.name,
            sha: v.sha,
            file_name: v.file_name,
            download_url: v.download_url,
            downloads: v.downloads,
            likes: v.likes,
            last_modified: v.last_modified,
            tags: v.tags,
            features: v.features.into(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiHfFileInfo {
    pub size_bytes: Option<u64>,
    pub sha256: Option<String>,
}

impl From<source_hf::hf_catalog::HfFileInfo> for FfiHfFileInfo {
    fn from(v: source_hf::hf_catalog::HfFileInfo) -> Self {
        Self {
            size_bytes: v.size_bytes,
            sha256: v.sha256,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Error)]
pub enum FfiCatalogError {
    Failed { detail: String },
}

impl std::fmt::Display for FfiCatalogError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Failed { detail } => write!(f, "{detail}"),
        }
    }
}

impl From<source_hf::hf_catalog::HfCatalogError> for FfiCatalogError {
    fn from(v: source_hf::hf_catalog::HfCatalogError) -> Self {
        Self::Failed {
            detail: v.to_string(),
        }
    }
}

#[derive(uniffi::Object)]
pub struct NetClient {
    search: nova_net::brave_search::BraveSearch,
    page_fetcher: nova_net::page_fetch::PageFetcher,
    resumable: source_hf::resumable_fetch::ResumableFetch,
    hf_catalog: source_hf::hf_catalog::HfCatalogClient,
}

#[uniffi::export]
impl NetClient {
    #[uniffi::constructor]
    pub fn new(brave_endpoint: Option<String>) -> Arc<Self> {
        let search = match brave_endpoint {
            Some(ep) => nova_net::brave_search::BraveSearch::new(ep),
            None => nova_net::brave_search::BraveSearch::default(),
        };
        Arc::new(Self {
            search,
            page_fetcher: nova_net::page_fetch::PageFetcher::new(),
            resumable: source_hf::resumable_fetch::ResumableFetch::new(),
            hf_catalog: source_hf::hf_catalog::HfCatalogClient::new(),
        })
    }

    pub fn brave_search(&self, token: String, query: String) -> FfiSearchResult {
        self.search.search(&token, &query).into()
    }

    pub fn fetch_page(&self, url: String) -> FfiFetchResult {
        self.page_fetcher.fetch(&url).into()
    }

    pub fn probe_size(&self, url: String, hf_token: Option<String>) -> Option<u64> {
        let headers = source_hf::models::hf_auth_headers(&url, hf_token.as_deref());
        self.resumable.probe_size(&url, &headers)
    }

    pub fn fetch_hf_catalog(
        &self,
        soc_model: String,
    ) -> Result<Vec<FfiHfCatalogEntry>, FfiCatalogError> {
        self.hf_catalog
            .fetch_catalog(&soc_model)
            .map(|items| items.into_iter().map(Into::into).collect())
            .map_err(Into::into)
    }

    pub fn fetch_hf_file_info(
        &self,
        repo_id: String,
        sha: String,
        file_name: String,
    ) -> Result<FfiHfFileInfo, FfiCatalogError> {
        self.hf_catalog
            .fetch_file_info(&repo_id, &sha, &file_name)
            .map(Into::into)
            .map_err(Into::into)
    }

    pub fn install_voice_model(
        &self,
        args: VoiceInstallArgs,
        cancel: Arc<CancelToken>,
        listener: Arc<dyn DownloadListener>,
    ) -> Result<(), FfiDownloadError> {
        let req = source_hf::models::VoiceInstallRequest {
            url: &args.url,
            sha256: &args.sha256,
            archive: args.archive,
            keep_patterns: &args.keep_patterns,
            file_name: &args.file_name,
            approx_bytes: args.approx_bytes,
            part_path: Path::new(&args.part_path),
            tmp_dir: Path::new(&args.tmp_dir),
            dest_dir: Path::new(&args.dest_dir),
        };
        source_hf::models::install_voice_model(
            &self.resumable,
            &req,
            &cancel.inner,
            &|bytes, total| listener.on_progress(bytes, total),
            &|| listener.on_extracting(),
        )
        .map_err(Into::into)
    }

    pub fn install_llm_model(
        &self,
        args: LlmInstallArgs,
        cancel: Arc<CancelToken>,
        listener: Arc<dyn DownloadListener>,
    ) -> Result<Option<u64>, FfiDownloadError> {
        let req = source_hf::models::LlmInstallRequest {
            url: &args.url,
            sha256: args.sha256.as_deref(),
            file_name: &args.file_name,
            hf_token: args.hf_token.as_deref(),
            part_path: Path::new(&args.part_path),
            dest_dir: Path::new(&args.dest_dir),
        };
        source_hf::models::install_llm_model(
            &self.resumable,
            &req,
            &cancel.inner,
            &|bytes, total| listener.on_progress(bytes, total),
        )
        .map_err(Into::into)
    }
}

#[uniffi::export]
pub fn net_upgrade_to_https(url: String) -> String {
    nova_net::page_fetch::upgrade_to_https(&url)
}

#[uniffi::export]
pub fn net_url_block_reason(url: String) -> Option<String> {
    nova_net::page_fetch::url_block_reason(&url)
}

#[uniffi::export]
pub fn net_html_to_text(html: String) -> String {
    nova_net::page_fetch::html_to_text(&html)
}

#[uniffi::export]
pub fn net_delete_part(part_path: String) {
    source_hf::resumable_fetch::delete_part(Path::new(&part_path));
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiHostedConfig {
    pub base_url: String,
    pub model: String,
    pub api_key: Option<String>,
}

impl From<FfiHostedConfig> for runtime_hosted::hosted_llm::HostedConfig {
    fn from(v: FfiHostedConfig) -> Self {
        Self {
            base_url: v.base_url,
            model: v.model,
            api_key: v.api_key,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiHostedTest {
    Ok { model: String },
    Failed { message: String },
}

#[uniffi::export]
pub fn hosted_test_connection(cfg: FfiHostedConfig) -> FfiHostedTest {
    match runtime_hosted::hosted_llm::test_connection(&cfg.into()) {
        Ok(model) => FfiHostedTest::Ok { model },
        Err(message) => FfiHostedTest::Failed { message },
    }
}

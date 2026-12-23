use std::collections::HashMap;
use std::fmt;
use std::sync::LazyLock;
use std::time::Duration;

use regex::Regex;
use reqwest::blocking::Client;
use serde::{Deserialize, Deserializer};

const HF_BASE_URL: &str = "https://huggingface.co";
const HF_MODELS_API: &str = "https://huggingface.co/api/models";
const HF_TAGS_API: &str = "https://huggingface.co/api/models-tags-by-type";
/// Display order of the Hub's filter groups; groups the Hub adds later follow, by name.
const TAG_GROUP_ORDER: &[&str] = &[
    "pipeline_tag",
    "library",
    "other",
    "license",
    "language",
    "region",
    "deploy",
    "dataset",
];
const PAGE_SIZE: &str = "10";
const EXPAND: &[&str] = &[
    "gguf",
    "downloads",
    "likes",
    "tags",
    "lastModified",
    "siblings",
    "gated",
    "pipeline_tag",
    "sha",
];
const TIMEOUT_SECS: u64 = 20;
const MAX_LANGUAGES: usize = 6;

/// Every `LLM_ARCH_NAMES` entry of llama.cpp's `src/llama-arch.cpp` at commit `8fc9d4a` that runs as a chat
/// text model. Left out: speech/audio and vision encoders, embedding and encoder-only models (bert family,
/// `*-embedding`, `llama-embed`, `t5`, `t5encoder`), draft/assistant heads (`eagle3`, `dflash`,
/// `gemma4-assistant`), diffusion models (`dream`, `llada`, `llada-moe`, `rnd1`), image-input-only models
/// (`deepseek2-ocr`, `paddleocr`, `cogvlm`) and placeholders. Regenerate when llama.cpp is bumped.
pub const LLAMACPP_CHAT_ARCHITECTURES: &[&str] = &[
    "llama",
    "llama4",
    "deci",
    "falcon",
    "grok",
    "gpt2",
    "gptj",
    "gptneox",
    "mpt",
    "baichuan",
    "starcoder",
    "refact",
    "bloom",
    "stablelm",
    "qwen",
    "qwen2",
    "qwen2moe",
    "qwen2vl",
    "sensenova_u1",
    "qwen3",
    "aion",
    "flint",
    "qwen3moe",
    "clover_moe",
    "qwen3next",
    "qwen3vl",
    "qwen3vlmoe",
    "qwen35",
    "qwen35moe",
    "clef",
    "clef-omni",
    "clef2",
    "vllm-decision2",
    "qwen4exp",
    "phi2",
    "phi3",
    "phimoe",
    "plamo",
    "plamo2",
    "plamo3",
    "codeshell",
    "orion",
    "internlm2",
    "minicpm",
    "minicpm3",
    "gemma",
    "gemma2",
    "gemma3",
    "gemma3n",
    "gemma4",
    "starcoder2",
    "mamba",
    "mamba2",
    "maple",
    "jamba",
    "falcon-h1",
    "xverse",
    "command-r",
    "cohere2",
    "cohere2moe",
    "dbrx",
    "olmo",
    "olmo2",
    "olmoe",
    "muse-glimmer",
    "muse-spark",
    "openelm",
    "arctic",
    "deepseek",
    "deepseek2",
    "deepseek32",
    "deepseek4",
    "deepseek41",
    "xing4_0",
    "chatglm",
    "glm4",
    "glm4moe",
    "glm-dsa",
    "bitnet",
    "jais",
    "jais2",
    "nemotron",
    "nemotron_h",
    "nemotron_h_moe",
    "metis16",
    "exaone",
    "exaone4",
    "exaone-moe",
    "rwkv6",
    "rwkv6qwen2",
    "rwkv7",
    "arwkv7",
    "granite",
    "granitemoe",
    "granitehybrid",
    "graniteswitch",
    "granite_swa",
    "chameleon",
    "plm",
    "bailingmoe",
    "bailingmoe2",
    "bailingmoe3",
    "dots1",
    "dots3note",
    "arcee",
    "afmoe",
    "minicpm5_moe",
    "laguna",
    "ernie4_5",
    "ernie4_5-moe",
    "hunyuan-moe",
    "hunyuan-dense",
    "hunyuan_vl",
    "hy_v3",
    "hy_v4",
    "hy_v4_flash",
    "smollm3",
    "gpt-oss",
    "lfm2",
    "lfm2moe",
    "lfm3",
    "quark",
    "zaya1",
    "smallthinker",
    "seed_oss",
    "grovemoe",
    "apertus",
    "minimax-01",
    "hrm_text",
    "limite",
    "minimax-m2",
    "minimax-m3",
    "pangu-embedded",
    "mistral3",
    "mistral4",
    "mistral-large4",
    "nemochonk",
    "mimo2",
    "step35",
    "spark2_5",
    "maincoder",
    "maion-coder",
    "kimi-linear",
    "kimi-k3",
    "kimi-k31",
    "raon1",
    "glm5-next",
    "talkie",
    "mellum",
    "nanbeige",
    "k2-horizon",
    "beam",
    "ergo",
    "bienenelfe1",
    "kolibri1",
    "ricursive",
    "inkling2",
    "inkling2_loop",
    "domynedge",
];

/// Architectures checked on the phone with native tool calling.
pub const TESTED_ARCHITECTURES: &[&str] = &["qwen3", "qwen35"];

/// Speculative-decoding draft heads that some repos keep next to the model.
const DRAFT_PREFIXES: &[&str] = &["dflash-", "dspark-", "mtp-", "eagle-", "eagle3-", "draft-"];

/// LoRA adapter files (`-LoRA.gguf`, `-lora-r2-F16.gguf`): they need a base model.
static LORA_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"[-_.]lora([-_.]|$)").expect("valid lora regex"));

/// Draft models for speculative decoding, named anywhere in the file (on lowercase names). `mtp` stays a prefix
/// only ([`DRAFT_PREFIXES`]): `…-MTP-Q4_K_M.gguf` is a full model that carries its MTP heads.
static DRAFT_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(^|[-_.])(draft|dflash|dspark|eagle3?)([-_.]|$)").expect("valid draft regex")
});

pub use nova_types::{effective_parameter_count, parse_name_parameter_count, quant_label};

static SPLIT_SHARD_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)-\d{5}-of-\d{5}\.gguf$").expect("valid split shard regex"));

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum HfCatalogError {
    Http(String),
    Parse(String),
    NotFound(String),
}

impl fmt::Display for HfCatalogError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Http(msg) => write!(f, "HTTP error: {msg}"),
            Self::Parse(msg) => write!(f, "Parse error: {msg}"),
            Self::NotFound(msg) => write!(f, "Not found: {msg}"),
        }
    }
}

impl std::error::Error for HfCatalogError {}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HfModelFeatures {
    pub vision: bool,
    pub audio_input: bool,
    pub reasoning: bool,
    pub tools: bool,
    pub long_context: bool,
    pub moe: bool,
    pub quantization: Option<String>,
    pub context_window: Option<u32>,
    pub languages: Vec<String>,
    pub needs_sign_in: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HfCatalogEntry {
    pub id: String,
    pub name: String,
    pub sha: String,
    pub architecture: String,
    /// Parameter count from `gguf.total` when reported by the Hub (may be absent or imprecise).
    pub parameter_count: Option<u64>,
    pub file_name: String,
    pub download_url: String,
    pub downloads: u64,
    pub likes: u64,
    pub last_modified: String,
    pub tags: Vec<String>,
    pub features: HfModelFeatures,
    /// The architecture was checked on the phone ([`TESTED_ARCHITECTURES`]).
    pub tested: bool,
    /// Every single-file GGUF in the repo root (no mmproj, imatrix or split shards); `file_name` is one of them.
    pub files: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HfFileInfo {
    pub size_bytes: Option<u64>,
    pub sha256: Option<String>,
}

#[derive(Debug, Deserialize)]
struct RawGguf {
    #[serde(default)]
    architecture: Option<String>,
    #[serde(default)]
    context_length: Option<u32>,
    #[serde(default, deserialize_with = "deserialize_opt_u64")]
    total: Option<u64>,
}

/// Sort order of a Hugging Face search, newest/biggest first.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum HfSort {
    #[default]
    Trending,
    Downloads,
    Likes,
    Updated,
}

impl HfSort {
    fn api_value(self) -> &'static str {
        match self {
            Self::Trending => "trendingScore",
            Self::Downloads => "downloads",
            Self::Likes => "likes",
            Self::Updated => "lastModified",
        }
    }
}

/// One Hugging Face filter tag, as the Hub's own filter list gives it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HfTag {
    pub id: String,
    pub label: String,
}

/// One group of the Hub's filter list (`pipeline_tag`, `library`, `license`, `language`, …).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HfTagGroup {
    pub kind: String,
    pub tags: Vec<HfTag>,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct HfSearchQuery {
    pub text: String,
    pub sort: HfSort,
    pub author: Option<String>,
    /// A `pipeline_tag` id from the Hub's filter list.
    pub pipeline_tag: Option<String>,
    /// Tag ids from the Hub's filter list (license, library, language, …); a model must have all of them.
    pub tags: Vec<String>,
    /// Optional upper bound on GGUF parameter count, sent as `num_parameters=min:0,max:<N>`.
    pub max_parameters: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HfSearchPage {
    pub entries: Vec<HfCatalogEntry>,
    /// Next page's URL; present even when this page's entries were all filtered out.
    pub next_cursor: Option<String>,
}

#[derive(Debug, Deserialize)]
struct RawRepo {
    #[serde(default)]
    id: String,
    #[serde(default)]
    sha: String,
    #[serde(default)]
    gguf: Option<RawGguf>,
    #[serde(default)]
    tags: Vec<String>,
    #[serde(default)]
    pipeline_tag: Option<String>,
    #[serde(default)]
    downloads: u64,
    #[serde(default)]
    likes: u64,
    #[serde(default, deserialize_with = "deserialize_gated")]
    gated: bool,
    #[serde(default, rename = "lastModified")]
    last_modified: String,
    #[serde(default)]
    siblings: Vec<RawSibling>,
}

#[derive(Debug, Deserialize)]
struct RawSibling {
    rfilename: String,
}

#[derive(Debug, Deserialize)]
struct RawTreeEntry {
    #[serde(default)]
    path: String,
    #[serde(default)]
    size: Option<u64>,
    #[serde(default)]
    lfs: Option<RawLfs>,
}

#[derive(Debug, Deserialize)]
struct RawLfs {
    #[serde(default)]
    oid: Option<String>,
    #[serde(default)]
    size: Option<u64>,
}

fn deserialize_gated<'de, D>(deserializer: D) -> Result<bool, D::Error>
where
    D: Deserializer<'de>,
{
    let val = serde_json::Value::deserialize(deserializer)?;
    Ok(match val {
        serde_json::Value::Bool(b) => b,
        serde_json::Value::String(s) => !s.is_empty() && !s.eq_ignore_ascii_case("false"),
        _ => false,
    })
}

fn deserialize_opt_u64<'de, D>(deserializer: D) -> Result<Option<u64>, D::Error>
where
    D: Deserializer<'de>,
{
    let val = serde_json::Value::deserialize(deserializer)?;
    Ok(match val {
        serde_json::Value::Number(n) => n.as_u64().or_else(|| {
            n.as_f64()
                .filter(|f| f.is_finite() && *f >= 0.0)
                .map(|f| f.floor() as u64)
        }),
        _ => None,
    }
    .filter(|&n| n > 0))
}

pub struct HfCatalogClient {
    client: Client,
}

impl Default for HfCatalogClient {
    fn default() -> Self {
        Self::new()
    }
}

impl HfCatalogClient {
    pub fn new() -> Self {
        let client = Client::builder()
            .https_only(true)
            .connect_timeout(Duration::from_secs(10))
            .timeout(Duration::from_secs(TIMEOUT_SECS))
            .build()
            .unwrap_or_else(|_| Client::new());
        Self { client }
    }

    /// First page of the default search (trending GGUF models).
    pub fn fetch_catalog(&self) -> Result<Vec<HfCatalogEntry>, HfCatalogError> {
        self.search(&HfSearchQuery::default(), None, None)
            .map(|p| p.entries)
    }

    /// One page of GGUF models matching `q`, filtered to [`LLAMACPP_CHAT_ARCHITECTURES`]. `cursor` is a
    /// previous page's `next_cursor`. `token` is sent only to huggingface.co.
    pub fn search(
        &self,
        q: &HfSearchQuery,
        cursor: Option<&str>,
        token: Option<&str>,
    ) -> Result<HfSearchPage, HfCatalogError> {
        let url = match cursor {
            Some(c) if is_hf_models_api(c) => with_max_parameters(c, q.max_parameters),
            Some(_) => return Err(HfCatalogError::Http("Invalid page link".into())),
            None => search_url(q),
        };
        let (body, link) = self.get_https(&url, token)?;
        page_from(&body, link.as_deref())
    }

    /// The Hub's own filter list (`/api/models-tags-by-type`).
    pub fn fetch_tag_groups(&self, token: Option<&str>) -> Result<Vec<HfTagGroup>, HfCatalogError> {
        let (body, _) = self.get_https(HF_TAGS_API, token)?;
        parse_tag_groups(&body)
    }

    /// Lazily fetches size and LFS SHA-256 for a single file at the pinned commit `sha`.
    pub fn fetch_file_info(
        &self,
        repo_id: &str,
        sha: &str,
        file_name: &str,
        token: Option<&str>,
    ) -> Result<HfFileInfo, HfCatalogError> {
        if !is_safe_path_part(repo_id) || !is_safe_segment(sha) {
            return Err(HfCatalogError::Http("Invalid repo id or commit sha".into()));
        }
        let url = format!("{HF_BASE_URL}/api/models/{repo_id}/tree/{sha}");
        let (body, _) = self.get_https(&url, token)?;
        parse_tree_file_info(&body, file_name)
    }

    /// Body and `Link` header.
    fn get_https(
        &self,
        url: &str,
        token: Option<&str>,
    ) -> Result<(String, Option<String>), HfCatalogError> {
        if !url.starts_with("https://") {
            return Err(HfCatalogError::Http("Only https URLs are allowed".into()));
        }
        let mut req = self.client.get(url);
        for (k, v) in auth_headers(url, token) {
            req = req.header(k, v);
        }
        let resp = req
            .send()
            .map_err(|e| HfCatalogError::Http(e.to_string()))?;
        if !resp.status().is_success() {
            return Err(HfCatalogError::Http(format!("HTTP {}", resp.status())));
        }
        let link = resp
            .headers()
            .get(reqwest::header::LINK)
            .and_then(|v| v.to_str().ok())
            .map(str::to_string);
        let body = resp
            .text()
            .map_err(|e| HfCatalogError::Http(e.to_string()))?;
        Ok((body, link))
    }
}

/// `Authorization` for huggingface.co only.
fn auth_headers(url: &str, token: Option<&str>) -> HashMap<String, String> {
    crate::models::hf_auth_headers(url, token.filter(|t| !t.is_empty()))
}

fn is_hf_models_api(url: &str) -> bool {
    url::Url::parse(url).is_ok_and(|u| {
        u.scheme() == "https" && u.host_str() == Some("huggingface.co") && u.path() == "/api/models"
    })
}

/// The `/api/models` URL for `q` (first page).
pub fn search_url(q: &HfSearchQuery) -> String {
    let mut url = url::Url::parse(HF_MODELS_API).expect("valid base url");
    {
        let mut pairs = url.query_pairs_mut();
        pairs.append_pair("filter", "gguf");
        let mut sent = vec!["gguf"];
        for tag in q.tags.iter().map(|t| t.trim()) {
            if !tag.is_empty() && !sent.contains(&tag) {
                pairs.append_pair("filter", tag);
                sent.push(tag);
            }
        }
        let text = q.text.trim();
        if !text.is_empty() {
            pairs.append_pair("search", text);
        }
        if let Some(author) = q.author.as_deref().map(str::trim).filter(|a| !a.is_empty()) {
            pairs.append_pair("author", author);
        }
        if let Some(task) = q
            .pipeline_tag
            .as_deref()
            .map(str::trim)
            .filter(|t| !t.is_empty())
        {
            pairs.append_pair("pipeline_tag", task);
        }
        if let Some(max) = q.max_parameters.filter(|&n| n > 0) {
            pairs.append_pair(
                "num_parameters",
                &format!("min:0,max:{}", format_num_parameters(max)),
            );
        }
        pairs.append_pair("sort", q.sort.api_value());
        pairs.append_pair("direction", "-1");
        pairs.append_pair("limit", PAGE_SIZE);
        for field in EXPAND {
            pairs.append_pair("expand[]", field);
        }
    }
    url.into()
}

/// Billions with one decimal, rounded down (`3.4B`, `6B`, at least `0.1B`). The Hub misreads `M`
/// values (`max:3480M` returned unrelated repos), while decimal `B` values filter correctly.
fn format_num_parameters(max: u64) -> String {
    let tenths = (max / 100_000_000).max(1);
    if tenths.is_multiple_of(10) {
        format!("{}B", tenths / 10)
    } else {
        format!("{}.{}B", tenths / 10, tenths % 10)
    }
}

/// Ensures a cursor URL carries `num_parameters` when `max_parameters` is set and the Hub link lacks it.
fn with_max_parameters(url: &str, max_parameters: Option<u64>) -> String {
    let Some(max) = max_parameters.filter(|&n| n > 0) else {
        return url.to_string();
    };
    let Ok(mut parsed) = url::Url::parse(url) else {
        return url.to_string();
    };
    if parsed.query_pairs().any(|(k, _)| k == "num_parameters") {
        return url.to_string();
    }
    parsed.query_pairs_mut().append_pair(
        "num_parameters",
        &format!("min:0,max:{}", format_num_parameters(max)),
    );
    parsed.into()
}

/// The `rel="next"` URL of a `Link` header, if it points at huggingface.co's models API over https.
pub fn parse_next_link(link_header: Option<&str>) -> Option<String> {
    link_header?.split(',').find_map(|part| {
        let (target, params) = part.split_once(';')?;
        if !params.split(';').any(|p| {
            let p = p.trim();
            p == "rel=\"next\"" || p == "rel=next"
        }) {
            return None;
        }
        let url = target.trim().strip_prefix('<')?.strip_suffix('>')?;
        is_hf_models_api(url).then(|| url.to_string())
    })
}

/// Parses one search page.
pub fn page_from(body: &str, link_header: Option<&str>) -> Result<HfSearchPage, HfCatalogError> {
    let entries = parse_catalog_json(body)?;
    Ok(HfSearchPage {
        entries,
        next_cursor: parse_next_link(link_header),
    })
}

fn is_safe_segment(s: &str) -> bool {
    !s.is_empty()
        && !s.contains("..")
        && !s.contains('/')
        && !s.contains('\\')
        && !s.chars().any(char::is_whitespace)
}

fn is_safe_path_part(s: &str) -> bool {
    !s.is_empty()
        && !s.contains("..")
        && !s.contains('\\')
        && !s.chars().any(char::is_whitespace)
        && s.split('/').all(|seg| !seg.is_empty())
}

pub fn parse_catalog_json(json: &str) -> Result<Vec<HfCatalogEntry>, HfCatalogError> {
    let raw: Vec<RawRepo> =
        serde_json::from_str(json).map_err(|e| HfCatalogError::Parse(e.to_string()))?;
    let mut entries = Vec::with_capacity(raw.len());

    for repo in raw {
        if repo.id.is_empty() || repo.sha.is_empty() {
            continue;
        }
        let Some(arch) = repo
            .gguf
            .as_ref()
            .and_then(|g| g.architecture.as_deref())
            .filter(|a| LLAMACPP_CHAT_ARCHITECTURES.contains(a))
        else {
            continue;
        };
        if !is_chat_pipeline(repo.pipeline_tag.as_deref()) {
            continue;
        }
        if is_embedding_repo(&repo.id, &repo.tags) || is_lora_repo(&repo.id, &repo.tags) {
            continue;
        }
        let files = gguf_files(&repo.siblings);
        let Some(file_name) = default_file(&files).cloned() else {
            continue;
        };
        let quantization = quant_label(&file_name);
        let context_window = repo.gguf.as_ref().and_then(|g| g.context_length);
        let reported_params = repo.gguf.as_ref().and_then(|g| g.total);
        let parameter_count = effective_parameter_count(reported_params, &repo.id);
        let features = extract_features(
            repo.pipeline_tag.as_deref(),
            &repo.tags,
            repo.gated,
            quantization,
            context_window,
        );
        let download_url = download_url(&repo.id, &repo.sha, &file_name);
        let name = display_name(&repo.id);
        entries.push(HfCatalogEntry {
            id: repo.id,
            name,
            sha: repo.sha,
            architecture: arch.to_string(),
            parameter_count,
            file_name,
            download_url,
            downloads: repo.downloads,
            likes: repo.likes,
            last_modified: repo.last_modified,
            tags: repo.tags,
            features,
            tested: TESTED_ARCHITECTURES.contains(&arch),
            files,
        });
    }

    Ok(entries)
}

pub fn parse_tree_file_info(json: &str, file_name: &str) -> Result<HfFileInfo, HfCatalogError> {
    let entries: Vec<RawTreeEntry> =
        serde_json::from_str(json).map_err(|e| HfCatalogError::Parse(e.to_string()))?;
    let found = entries
        .into_iter()
        .find(|e| e.path == file_name || e.path.rsplit('/').next() == Some(file_name))
        .ok_or_else(|| HfCatalogError::NotFound(format!("File not found in tree: {file_name}")))?;

    let size_bytes = found
        .size
        .or_else(|| found.lfs.as_ref().and_then(|l| l.size));
    let sha256 = found.lfs.and_then(|l| l.oid).filter(|s| !s.is_empty());
    Ok(HfFileInfo { size_bytes, sha256 })
}

pub fn display_name(repo_id: &str) -> String {
    repo_id.rsplit('/').next().unwrap_or(repo_id).to_string()
}

pub fn is_chat_pipeline(pipeline_tag: Option<&str>) -> bool {
    match pipeline_tag {
        None | Some("") => true,
        Some(tag) => matches!(tag, "text-generation" | "image-text-to-text" | "any-to-any"),
    }
}

fn is_lora_repo(id: &str, tags: &[String]) -> bool {
    LORA_RE.is_match(&id.to_ascii_lowercase())
        || tags.iter().any(|t| t.eq_ignore_ascii_case("lora"))
}

fn is_embedding_repo(id: &str, tags: &[String]) -> bool {
    if id.to_ascii_lowercase().contains("embedding") {
        return true;
    }
    tags.iter().any(|t| {
        let lower = t.to_ascii_lowercase();
        lower.contains("embedding")
            || lower == "feature-extraction"
            || lower == "sentence-similarity"
    })
}

/// Root-level single-file GGUFs, in repo order. Sub-folder files (e.g. MTP draft sidecars) are skipped since
/// `tree/{sha}` lists root entries only.
fn gguf_files(siblings: &[RawSibling]) -> Vec<String> {
    siblings
        .iter()
        .map(|s| &s.rfilename)
        .filter(|name| {
            let lower = name.to_ascii_lowercase();
            !name.contains('/')
                && lower.ends_with(".gguf")
                && !lower.contains("mmproj")
                && !DRAFT_PREFIXES.iter().any(|p| lower.starts_with(p))
                && !LORA_RE.is_match(&lower)
                && !DRAFT_RE.is_match(&lower)
                && !lower.contains("imatrix")
                && !SPLIT_SHARD_RE.is_match(&lower)
        })
        .cloned()
        .collect()
}

/// Q4_0 (fastest on the phone CPU), then Q4_K_M, then Q4_K_S. Else the named quant nearest 4 bits (4, 5, 3, 6, 2,
/// 8 bits, then 16/32-bit), first in the repo's order. A file with no quant in its name only when there is nothing
/// else: such files are often add-ons (MTP heads, drafts) that would pass as the model.
fn default_file(files: &[String]) -> Option<&String> {
    const BITS_ORDER: [char; 6] = ['4', '5', '3', '6', '2', '8'];
    let rank = |f: &String| -> Option<usize> {
        let label = quant_label(f)?;
        let bits = label
            .trim_start_matches("IQ")
            .trim_start_matches('Q')
            .chars()
            .next()?;
        Some(
            BITS_ORDER
                .iter()
                .position(|b| *b == bits)
                .unwrap_or(BITS_ORDER.len()),
        )
    };
    ["Q4_0", "Q4_K_M", "Q4_K_S"]
        .iter()
        .find_map(|q| files.iter().find(|f| quant_label(f).as_deref() == Some(*q)))
        .or_else(|| {
            files
                .iter()
                .filter_map(|f| rank(f).map(|r| (r, f)))
                .min_by_key(|(r, _)| *r)
                .map(|(_, f)| f)
        })
        .or_else(|| files.first())
}

/// Download link for `file_name` at the pinned commit `sha`, each path part URL-encoded.
pub fn download_url(repo_id: &str, sha: &str, file_name: &str) -> String {
    let mut url = url::Url::parse(HF_BASE_URL).expect("valid base url");
    url.path_segments_mut()
        .expect("https base")
        .extend(repo_id.split('/'))
        .push("resolve")
        .push(sha)
        .push(file_name);
    url.into()
}

#[derive(Debug, Deserialize)]
struct RawTag {
    #[serde(default)]
    id: String,
    #[serde(default)]
    label: String,
}

/// Parses `/api/models-tags-by-type` into groups in [`TAG_GROUP_ORDER`], then any other group by name.
pub fn parse_tag_groups(json: &str) -> Result<Vec<HfTagGroup>, HfCatalogError> {
    let raw: HashMap<String, Vec<RawTag>> =
        serde_json::from_str(json).map_err(|e| HfCatalogError::Parse(e.to_string()))?;
    let mut groups: Vec<HfTagGroup> = raw
        .into_iter()
        .map(|(kind, tags)| HfTagGroup {
            kind,
            tags: tags
                .into_iter()
                .filter(|t| !t.id.is_empty())
                .map(|t| {
                    let label = if t.label.trim().is_empty() {
                        t.id.clone()
                    } else {
                        t.label
                    };
                    HfTag { id: t.id, label }
                })
                .collect(),
        })
        .filter(|g| !g.tags.is_empty())
        .collect();
    groups.sort_by_key(|g| {
        let rank = TAG_GROUP_ORDER
            .iter()
            .position(|k| *k == g.kind)
            .unwrap_or(TAG_GROUP_ORDER.len());
        (rank, g.kind.clone())
    });
    Ok(groups)
}

pub fn extract_features(
    pipeline_tag: Option<&str>,
    tags: &[String],
    gated: bool,
    quantization: Option<String>,
    context_window: Option<u32>,
) -> HfModelFeatures {
    let lower_tags: Vec<String> = tags.iter().map(|t| t.to_ascii_lowercase()).collect();
    let has_tag = |needle: &str| lower_tags.iter().any(|t| t == needle);

    let vision = matches!(pipeline_tag, Some("image-text-to-text" | "any-to-any"))
        || has_tag("multimodal")
        || has_tag("vlm")
        || has_tag("vision-language");

    let audio_input = has_tag("audio");
    let reasoning = has_tag("reasoning") || has_tag("thinking");
    let tools = has_tag("agentic") || has_tag("tool-use") || has_tag("function-calling");
    let long_context = has_tag("long-context");
    let moe = has_tag("moe");

    let mut languages = Vec::with_capacity(MAX_LANGUAGES);
    for tag in &lower_tags {
        if tag.len() == 2 && tag.bytes().all(|b| b.is_ascii_lowercase()) && !languages.contains(tag)
        {
            languages.push(tag.clone());
            if languages.len() == MAX_LANGUAGES {
                break;
            }
        }
    }

    HfModelFeatures {
        vision,
        audio_input,
        reasoning,
        tools,
        long_context,
        moe,
        quantization,
        context_window,
        languages,
        needs_sign_in: gated,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE_JSON: &str = include_str!("../tests/testdata/hf_catalog_sample.json");

    #[test]
    fn filters_supported_architectures_and_picks_q4_0_over_q4_k_m_and_skips_mmproj() {
        let entries = parse_catalog_json(SAMPLE_JSON).expect("sample parses");
        let ids: Vec<&str> = entries.iter().map(|e| e.id.as_str()).collect();
        assert_eq!(
            ids,
            vec![
                "unsloth/Qwen3.5-4B-GGUF",
                "orcarouter/Qwen3.8-27B-Uncensored-GGUF",
                "Qwen/Qwen3-4B-GGUF",
                "unsloth/Qwen4-35B-A3B-GGUF",
                "example/Qwen3-OnlyQ8-GGUF",
                "ggml-org/gemma-3-1b-it-GGUF",
            ]
        );

        let qwen35 = &entries[0];
        assert_eq!(qwen35.name, "Qwen3.5-4B-GGUF");
        assert_eq!(qwen35.architecture, "qwen35");
        assert_eq!(qwen35.file_name, "Qwen3.5-4B-Q4_0.gguf");
        assert_eq!(
            qwen35.download_url,
            "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/e87f176479d0855a907a41277aca2f8ee7a09523/Qwen3.5-4B-Q4_0.gguf"
        );
        assert_eq!(qwen35.features.quantization.as_deref(), Some("Q4_0"));
        assert_eq!(qwen35.features.context_window, Some(262_144));
        assert!(qwen35.features.vision);
        assert!(!qwen35.features.needs_sign_in);

        let qwen3 = &entries[2];
        assert_eq!(qwen3.architecture, "qwen3");
        assert_eq!(qwen3.file_name, "Qwen3-4B-Q4_K_M.gguf");
        assert_eq!(qwen3.features.quantization.as_deref(), Some("Q4_K_M"));
        assert_eq!(qwen3.features.context_window, Some(40_960));
    }

    #[test]
    fn skips_split_only_and_unsupported_arch() {
        let entries = parse_catalog_json(SAMPLE_JSON).expect("sample parses");
        let ids: Vec<&str> = entries.iter().map(|e| e.id.as_str()).collect();
        assert!(!ids.contains(&"example/SplitOnly-Qwen3-GGUF"));
        assert!(!ids.contains(&"example/bert-base-GGUF"));
    }

    #[test]
    fn keeps_llamacpp_arch_without_q4_0() {
        let entries = parse_catalog_json(SAMPLE_JSON).expect("sample parses");
        let gemma = entries
            .iter()
            .find(|e| e.id == "ggml-org/gemma-3-1b-it-GGUF")
            .expect("gemma listed");
        assert!(!gemma.tested);
        assert_eq!(gemma.file_name, "gemma-3-1b-it-Q4_K_M.gguf");
        assert_eq!(gemma.files.len(), 2);
        assert_eq!(gemma.features.quantization.as_deref(), Some("Q4_K_M"));
    }

    #[test]
    fn drops_non_chat_arch() {
        let entries = parse_catalog_json(SAMPLE_JSON).expect("sample parses");
        assert!(entries.iter().all(|e| e.architecture != "bert"));
    }

    #[test]
    fn qwen_is_tested() {
        let entries = parse_catalog_json(SAMPLE_JSON).expect("sample parses");
        for e in entries
            .iter()
            .filter(|e| e.architecture == "qwen3" || e.architecture == "qwen35")
        {
            assert!(e.tested, "{} should be tested", e.id);
        }
    }

    #[test]
    fn falls_back_to_first_file_without_q4() {
        let entries = parse_catalog_json(SAMPLE_JSON).expect("sample parses");
        let q8 = entries
            .iter()
            .find(|e| e.id == "example/Qwen3-OnlyQ8-GGUF")
            .expect("q8 listed");
        assert_eq!(q8.file_name, "Qwen3-OnlyQ8-Q8_0.gguf");
        assert_eq!(q8.features.quantization.as_deref(), Some("Q8_0"));
    }

    #[test]
    fn lists_all_root_gguf_files() {
        let entries = parse_catalog_json(SAMPLE_JSON).expect("sample parses");
        assert_eq!(
            entries[0].files,
            vec![
                "Qwen3.5-4B-Q4_0.gguf",
                "Qwen3.5-4B-Q4_K_M.gguf",
                "Qwen3.5-4B-Q4_K_S.gguf"
            ]
        );
    }

    #[test]
    fn skips_draft_and_lora_files() {
        let json = r#"[{"id":"a/m-GGUF","sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","gguf":{"architecture":"llama"},
            "siblings":[{"rfilename":"dflash-m-Q4_0.gguf"},{"rfilename":"dspark-m-Q8_0.gguf"},
            {"rfilename":"mtp-m-Q4_0.gguf"},{"rfilename":"m-LoRA.gguf"},{"rfilename":"m-lora-r2-F16.gguf"},
            {"rfilename":"m-Q4_K_M.gguf"}]}]"#;
        let entries = parse_catalog_json(json).expect("parses");
        assert_eq!(entries[0].files, vec!["m-Q4_K_M.gguf"]);
        assert_eq!(entries[0].file_name, "m-Q4_K_M.gguf");
    }

    #[test]
    fn default_prefers_a_named_quant_near_4_bit_over_an_unnamed_file() {
        // Seen live: HauhauCS/Qwen3.8-27B-…-MTP-GGUF lists its 903 MB "FastMTP" add-on first and has no Q4_0/Q4_K_M/Q4_K_S.
        let files: Vec<String> = [
            "Qwen3.8-27B-Aggressive-FastMTP-32K.gguf",
            "Qwen3.8-27B-Aggressive-IQ2_M.gguf",
            "Qwen3.8-27B-Aggressive-Q3_K_P.gguf",
            "Qwen3.8-27B-Aggressive-Q4_K_P.gguf",
            "Qwen3.8-27B-Aggressive-Q8_K_P.gguf",
        ]
        .map(String::from)
        .to_vec();
        assert_eq!(
            default_file(&files).map(String::as_str),
            Some("Qwen3.8-27B-Aggressive-Q4_K_P.gguf")
        );
        assert_eq!(quant_label("m-Q4_K_P.gguf").as_deref(), Some("Q4_K_P"));
        let only_unnamed = vec!["gemma-4-26B_q4_0-it.gguf".to_string()];
        assert_eq!(
            default_file(&only_unnamed).map(String::as_str),
            Some("gemma-4-26B_q4_0-it.gguf")
        );
        let iq4 = ["m-IQ2_M.gguf", "m-Q5_K_M.gguf", "m-IQ4_XS.gguf"]
            .map(String::from)
            .to_vec();
        assert_eq!(
            default_file(&iq4).map(String::as_str),
            Some("m-IQ4_XS.gguf")
        );
    }

    #[test]
    fn skips_draft_models_named_anywhere_but_keeps_full_mtp_models() {
        // Seen live: JonathanColetti/Qwen3.8-27B-Uncensored-GGUF offered its 1.7 GB draft as the Q4_0 27B model.
        let json = r#"[{"id":"j/Qwen3.8-27B-GGUF","sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","gguf":{"architecture":"qwen35"},
            "siblings":[{"rfilename":"Qwen3.8-27B-draft-Q4_0.gguf"},{"rfilename":"m_DRAFT_Q8_0.gguf"},
            {"rfilename":"m-dflash-Q4_0.gguf"},{"rfilename":"m-eagle3-Q4_0.gguf"},{"rfilename":"mtp-m.gguf"},
            {"rfilename":"Qwen3.8-27B-Q4_K_M.gguf"},{"rfilename":"m-MTP-Q4_K_S.gguf"},{"rfilename":"m-noMTP-Q4_K_M.gguf"},
            {"rfilename":"m-drafty-Q4_0.gguf"}]}]"#;
        let entries = parse_catalog_json(json).expect("parses");
        assert_eq!(
            entries[0].files,
            vec![
                "Qwen3.8-27B-Q4_K_M.gguf",
                "m-MTP-Q4_K_S.gguf",
                "m-noMTP-Q4_K_M.gguf",
                "m-drafty-Q4_0.gguf"
            ]
        );
    }

    #[test]
    fn skips_vision_adapters_named_anywhere() {
        // Seen live: google/gemma-4-26B-A4B-it-qat-q4_0-gguf lists its 1.2 GB adapter first, so it became "the model".
        let json = r#"[{"id":"g/gemma-4-26B-gguf","sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","gguf":{"architecture":"gemma4"},
            "siblings":[{"rfilename":"gemma-4-26B-it-mmproj.gguf"},{"rfilename":"m-mmproj-BF16.gguf"},
            {"rfilename":"m.mmproj-Q8_0.gguf"},{"rfilename":"MMPROJ-F16.gguf"},{"rfilename":"gemma-4-26B_q4_0-it.gguf"}]}]"#;
        let entries = parse_catalog_json(json).expect("parses");
        assert_eq!(entries[0].files, vec!["gemma-4-26B_q4_0-it.gguf"]);
        assert_eq!(entries[0].file_name, "gemma-4-26B_q4_0-it.gguf");
    }

    #[test]
    fn skips_lora_repos() {
        let repo = |id: &str, tags: &str| {
            format!(
                r#"{{"id":"{id}","sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","gguf":{{"architecture":"llama"}},"tags":[{tags}],"siblings":[{{"rfilename":"m.gguf"}}]}}"#
            )
        };
        let body = format!(
            "[{},{},{}]",
            repo("a/Fix-LoRA", ""),
            repo("a/adapter", r#""lora""#),
            repo("a/Explorer-GGUF", "")
        );
        let ids: Vec<String> = parse_catalog_json(&body)
            .expect("parses")
            .into_iter()
            .map(|e| e.id)
            .collect();
        assert_eq!(ids, vec!["a/Explorer-GGUF"]);
    }

    #[test]
    fn quant_label_cases() {
        assert_eq!(quant_label("a-IQ4_XS.gguf").as_deref(), Some("IQ4_XS"));
        assert_eq!(quant_label("a.Q5_K_M.gguf").as_deref(), Some("Q5_K_M"));
        assert_eq!(quant_label("a-bf16.gguf").as_deref(), Some("BF16"));
        assert_eq!(quant_label("a-Q4_0.gguf").as_deref(), Some("Q4_0"));
        assert_eq!(quant_label("a-UD-Q4_K_XL.gguf").as_deref(), Some("Q4_K_XL"));
        assert_eq!(quant_label("readme.gguf"), None);
    }

    #[test]
    fn marks_gated_repo_as_needs_sign_in_and_picks_q4_k_m_without_q4_0() {
        let entries = parse_catalog_json(SAMPLE_JSON).expect("sample parses");
        let gated = &entries[1];
        assert_eq!(gated.id, "orcarouter/Qwen3.8-27B-Uncensored-GGUF");
        assert_eq!(gated.file_name, "Qwen3.8-27B-Uncensored-Q4_K_M.gguf");
        assert_eq!(gated.features.quantization.as_deref(), Some("Q4_K_M"));
        assert!(gated.features.vision);
        assert!(gated.features.reasoning);
        assert!(gated.features.tools);
        assert_eq!(gated.features.languages, vec!["en", "zh"]);
        assert!(gated.features.needs_sign_in);
    }

    #[test]
    fn falls_back_to_q4_k_s_and_skips_subdir_draft_files() {
        let json = r#"[
            {
                "id": "example/Q4KS-And-Subdir-GGUF",
                "sha": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "gguf": { "architecture": "qwen35", "context_length": 32768 },
                "tags": ["gguf"],
                "pipeline_tag": "text-generation",
                "downloads": 10,
                "likes": 1,
                "gated": false,
                "lastModified": "2026-12-10T00:00:00.000Z",
                "siblings": [
                    { "rfilename": "MTP/mtp-Q4_0.gguf" },
                    { "rfilename": "Q4KS-Q4_K_S.gguf" }
                ]
            }
        ]"#;
        let entries = parse_catalog_json(json).expect("parses");
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].file_name, "Q4KS-Q4_K_S.gguf");
        assert_eq!(entries[0].features.quantization.as_deref(), Some("Q4_K_S"));
    }

    #[test]
    fn default_query_url() {
        let url = search_url(&HfSearchQuery::default());
        assert!(url.starts_with("https://huggingface.co/api/models?filter=gguf"));
        for part in [
            "sort=trendingScore",
            "direction=-1",
            "limit=10",
            "expand%5B%5D=gguf",
            "expand%5B%5D=downloads",
            "expand%5B%5D=likes",
            "expand%5B%5D=tags",
            "expand%5B%5D=lastModified",
            "expand%5B%5D=siblings",
            "expand%5B%5D=gated",
            "expand%5B%5D=pipeline_tag",
            "expand%5B%5D=sha",
        ] {
            assert!(url.contains(part), "{url} lacks {part}");
        }
        assert!(!url.contains("search="));
        assert!(!url.contains("author="));
        assert!(!url.contains("pipeline_tag="));
        assert!(!url.contains("num_parameters="));
    }

    #[test]
    fn query_url_and_cursor_include_max_parameters() {
        let q = HfSearchQuery {
            max_parameters: Some(6_070_143_431),
            ..Default::default()
        };
        let url = url::Url::parse(&search_url(&q)).expect("valid url");
        let params: Vec<String> = url
            .query_pairs()
            .filter(|(k, _)| k == "num_parameters")
            .map(|(_, v)| v.into_owned())
            .collect();
        assert_eq!(params, vec!["min:0,max:6B"]);

        let q_small = HfSearchQuery {
            max_parameters: Some(403_476_764),
            ..Default::default()
        };
        let small_url = url::Url::parse(&search_url(&q_small)).expect("valid url");
        let small_params: Vec<String> = small_url
            .query_pairs()
            .filter(|(k, _)| k == "num_parameters")
            .map(|(_, v)| v.into_owned())
            .collect();
        assert_eq!(small_params, vec!["min:0,max:0.4B"]);

        let q_zero = HfSearchQuery {
            max_parameters: Some(0),
            ..Default::default()
        };
        assert!(!search_url(&q_zero).contains("num_parameters="));

        let with_param =
            "https://huggingface.co/api/models?cursor=abc&num_parameters=min%3A0%2Cmax%3A6B";
        assert_eq!(
            with_max_parameters(with_param, Some(5_000_000_000)),
            with_param
        );

        let without_param = "https://huggingface.co/api/models?cursor=abc&limit=50";
        let updated =
            url::Url::parse(&with_max_parameters(without_param, Some(5_930_784_995))).expect("url");
        let cursor_params: Vec<String> = updated
            .query_pairs()
            .filter(|(k, _)| k == "num_parameters")
            .map(|(_, v)| v.into_owned())
            .collect();
        assert_eq!(cursor_params, vec!["min:0,max:5.9B"]);
        assert_eq!(with_max_parameters(without_param, None), without_param);
    }

    #[test]
    fn query_url_encodes_search_text() {
        let q = HfSearchQuery {
            text: "qwen 3 & co#".into(),
            ..Default::default()
        };
        let url = url::Url::parse(&search_url(&q)).expect("valid url");
        let search: Vec<String> = url
            .query_pairs()
            .filter(|(k, _)| k == "search")
            .map(|(_, v)| v.into_owned())
            .collect();
        assert_eq!(search, vec!["qwen 3 & co#"]);
        assert_eq!(url.fragment(), None);
    }

    #[test]
    fn query_url_author_task_and_sort() {
        let q = HfSearchQuery {
            author: Some("unsloth".into()),
            pipeline_tag: Some("text-generation".into()),
            sort: HfSort::Likes,
            ..Default::default()
        };
        let url = search_url(&q);
        assert!(url.contains("author=unsloth"));
        assert!(url.contains("pipeline_tag=text-generation"));
        assert!(url.contains("sort=likes"));
    }

    #[test]
    fn query_url_sends_each_tag_as_filter() {
        let q = HfSearchQuery {
            tags: vec![
                "license:apache-2.0".into(),
                "moe".into(),
                "gguf".into(),
                "moe".into(),
            ],
            ..Default::default()
        };
        let url = url::Url::parse(&search_url(&q)).expect("valid url");
        let filters: Vec<String> = url
            .query_pairs()
            .filter(|(k, _)| k == "filter")
            .map(|(_, v)| v.into_owned())
            .collect();
        assert_eq!(filters, vec!["gguf", "license:apache-2.0", "moe"]);
    }

    #[test]
    fn parses_tag_groups_in_hub_order() {
        let json = r#"{
            "region": [{"id":"region:us","label":"Region: US"}],
            "library": [{"id":"pytorch","label":"PyTorch"}],
            "pipeline_tag": [{"id":"text-generation","label":"Text Generation","subType":"nlp"}],
            "license": [{"id":"license:mit","label":"mit"}],
            "newkind": [{"id":"x","label":""}]
        }"#;
        let groups = parse_tag_groups(json).expect("parses");
        let kinds: Vec<&str> = groups.iter().map(|g| g.kind.as_str()).collect();
        assert_eq!(
            kinds,
            vec!["pipeline_tag", "library", "license", "region", "newkind"]
        );
        assert_eq!(groups[0].tags[0].id, "text-generation");
        assert_eq!(groups[0].tags[0].label, "Text Generation");
        // An empty label falls back to the id.
        assert_eq!(groups[4].tags[0].label, "x");
    }

    #[test]
    fn download_url_encodes_file_name() {
        assert_eq!(
            download_url("a/b", "abc", "my model #1.gguf"),
            "https://huggingface.co/a/b/resolve/abc/my%20model%20%231.gguf"
        );
        assert_eq!(
            download_url("a/b", "abc", "m-Q4_0.gguf"),
            "https://huggingface.co/a/b/resolve/abc/m-Q4_0.gguf"
        );
    }

    #[test]
    fn parses_next_link() {
        let link = r#"<https://huggingface.co/api/models?cursor=abc&limit=50>; rel="next""#;
        assert_eq!(
            parse_next_link(Some(link)).as_deref(),
            Some("https://huggingface.co/api/models?cursor=abc&limit=50")
        );
        assert_eq!(parse_next_link(None), None);
    }

    #[test]
    fn rejects_foreign_next_link() {
        assert_eq!(
            parse_next_link(Some(r#"<https://evil.example/api/models?x>; rel="next""#)),
            None
        );
        assert_eq!(
            parse_next_link(Some(r#"<http://huggingface.co/api/models?x>; rel="next""#)),
            None
        );
        assert_eq!(
            parse_next_link(Some(
                r#"<https://huggingface.co.evil.example/api/models?x>; rel="next""#
            )),
            None
        );
    }

    #[test]
    fn empty_filtered_page_keeps_cursor() {
        let body = r#"[{"id":"x/bert-GGUF","sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","gguf":{"architecture":"bert"},"siblings":[{"rfilename":"b-Q4_0.gguf"}]}]"#;
        let link = r#"<https://huggingface.co/api/models?cursor=n>; rel="next""#;
        let page = page_from(body, Some(link)).expect("parses");
        assert!(page.entries.is_empty());
        assert!(page.next_cursor.is_some());
    }

    #[test]
    fn search_sends_token_only_to_hf() {
        let h = auth_headers("https://huggingface.co/api/models?x", Some("tok"));
        assert_eq!(
            h.get("Authorization").map(String::as_str),
            Some("Bearer tok")
        );
        assert!(auth_headers("https://evil.example/api", Some("tok")).is_empty());
        assert!(auth_headers("https://huggingface.co/api", None).is_empty());
    }

    #[test]
    fn parses_gguf_total_parameter_count() {
        let json = r#"[
            {"id":"a/int-GGUF","sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","gguf":{"architecture":"llama","total":3212749888},"siblings":[{"rfilename":"m-Q4_K_M.gguf"}]},
            {"id":"a/float-GGUF","sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","gguf":{"architecture":"llama","total":2100000000.5},"siblings":[{"rfilename":"m-Q4_0.gguf"}]},
            {"id":"a/zero-GGUF","sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","gguf":{"architecture":"llama","total":0},"siblings":[{"rfilename":"m-Q4_0.gguf"}]},
            {"id":"a/none-GGUF","sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","gguf":{"architecture":"llama"},"siblings":[{"rfilename":"m-Q4_0.gguf"}]},
            {"id":"AtomicChat/Qwen4-35B-A3B-Uncensored-GGUF","sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","gguf":{"architecture":"qwen35","total":26817024},"siblings":[{"rfilename":"model-Q4_0.gguf"}]},
            {"id":"org/Muse-Glimmer-1.5-30B-abliterated-GGUF","sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","gguf":{"architecture":"muse-glimmer","total":100000000},"siblings":[{"rfilename":"model-Q4_K_M.gguf"}]}
        ]"#;
        let entries = parse_catalog_json(json).expect("parses");
        assert_eq!(entries[0].parameter_count, Some(3_212_749_888));
        assert_eq!(entries[1].parameter_count, Some(2_100_000_000));
        assert_eq!(entries[2].parameter_count, None);
        assert_eq!(entries[3].parameter_count, None);
        assert_eq!(entries[4].parameter_count, Some(35_000_000_000));
        assert_eq!(entries[5].parameter_count, Some(30_000_000_000));
    }

    #[test]
    fn parses_tree_file_info() {
        let tree_json = r#"[
            {"type":"file","path":"README.md","size":1234},
            {"type":"file","path":"Qwen3.5-4B-Q4_0.gguf","size":2583221408,"lfs":{"oid":"298fcb5fe7a77ccc79745ae24751560c5ac56874caff4bb39b1f2055bd72b8bb","size":2583221408}}
        ]"#;
        let info = parse_tree_file_info(tree_json, "Qwen3.5-4B-Q4_0.gguf").expect("tree parses");
        assert_eq!(info.size_bytes, Some(2_583_221_408));
        assert_eq!(
            info.sha256.as_deref(),
            Some("298fcb5fe7a77ccc79745ae24751560c5ac56874caff4bb39b1f2055bd72b8bb")
        );
    }
}

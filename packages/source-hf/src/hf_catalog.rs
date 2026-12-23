use std::fmt;
use std::sync::LazyLock;
use std::time::Duration;

use regex::Regex;
use reqwest::blocking::Client;
use serde::{Deserialize, Deserializer};

const HF_BASE_URL: &str = "https://huggingface.co";
// Intentionally omits pipeline_tag=text-generation because multimodal Qwen3.5 GGUFs
// (such as unsloth/Qwen3.5-4B-GGUF) are tagged image-text-to-text, and several Qwen3
// GGUFs omit pipeline_tag; is_chat_pipeline filters the response instead.
const CATALOG_URL: &str = "https://huggingface.co/api/models?filter=gguf&sort=downloads&direction=-1&limit=100&expand[]=gguf&expand[]=downloads&expand[]=likes&expand[]=tags&expand[]=lastModified&expand[]=siblings&expand[]=gated&expand[]=pipeline_tag&expand[]=sha";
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

static QUANT_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
        r"(?i)(?:^|[-_.])(IQ\d_[A-Z0-9]+(?:_[A-Z0-9]+)*|Q\d(?:_[0-9KMSLX]+)*|BF16|F16|F32)\.gguf$",
    )
    .expect("valid quant regex")
});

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

    /// Fetches and filters the public Hugging Face GGUF model catalog (unauthenticated).
    pub fn fetch_catalog(&self) -> Result<Vec<HfCatalogEntry>, HfCatalogError> {
        let body = self.get_https_text(CATALOG_URL)?;
        parse_catalog_json(&body)
    }

    /// Lazily fetches size and LFS SHA-256 for a single file at the pinned commit `sha`.
    pub fn fetch_file_info(
        &self,
        repo_id: &str,
        sha: &str,
        file_name: &str,
    ) -> Result<HfFileInfo, HfCatalogError> {
        if !is_safe_path_part(repo_id) || !is_safe_segment(sha) {
            return Err(HfCatalogError::Http("Invalid repo id or commit sha".into()));
        }
        let url = format!("{HF_BASE_URL}/api/models/{repo_id}/tree/{sha}");
        let body = self.get_https_text(&url)?;
        parse_tree_file_info(&body, file_name)
    }

    fn get_https_text(&self, url: &str) -> Result<String, HfCatalogError> {
        if !url.starts_with("https://") {
            return Err(HfCatalogError::Http("Only https URLs are allowed".into()));
        }
        let resp = self
            .client
            .get(url)
            .send()
            .map_err(|e| HfCatalogError::Http(e.to_string()))?;
        if !resp.status().is_success() {
            return Err(HfCatalogError::Http(format!("HTTP {}", resp.status())));
        }
        resp.text().map_err(|e| HfCatalogError::Http(e.to_string()))
    }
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
        if is_embedding_repo(&repo.id, &repo.tags) {
            continue;
        }
        let files = gguf_files(&repo.siblings);
        let Some(file_name) = default_file(&files).cloned() else {
            continue;
        };
        let quantization = quant_label(&file_name);
        let context_window = repo.gguf.as_ref().and_then(|g| g.context_length);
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
                && !lower.starts_with("mmproj-")
                && !lower.contains("imatrix")
                && !SPLIT_SHARD_RE.is_match(&lower)
        })
        .cloned()
        .collect()
}

/// Q4_0 (fastest on the phone CPU), then Q4_K_M, then Q4_K_S, else the first file.
fn default_file(files: &[String]) -> Option<&String> {
    ["Q4_0", "Q4_K_M", "Q4_K_S"]
        .iter()
        .find_map(|q| files.iter().find(|f| quant_label(f).as_deref() == Some(*q)))
        .or_else(|| files.first())
}

/// Quantization label of a GGUF file name, upper-cased (`model-q4_k_m.gguf` → `Q4_K_M`).
pub fn quant_label(file_name: &str) -> Option<String> {
    QUANT_RE
        .captures(file_name)
        .map(|c| c[1].to_ascii_uppercase())
}

/// Download link for `file_name` at the pinned commit `sha`.
pub fn download_url(repo_id: &str, sha: &str, file_name: &str) -> String {
    format!("{HF_BASE_URL}/{repo_id}/resolve/{sha}/{file_name}")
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

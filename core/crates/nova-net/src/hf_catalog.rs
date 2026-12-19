use std::fmt;
use std::sync::LazyLock;
use std::time::Duration;

use regex::Regex;
use reqwest::blocking::Client;
use serde::{Deserialize, Deserializer};

const HF_CATALOG_URL: &str =
    "https://huggingface.co/api/models?author=litert-community&limit=1000&full=true";
const HF_BASE_URL: &str = "https://huggingface.co";
const TIMEOUT_SECS: u64 = 20;
const MAX_LANGUAGES: usize = 6;

const SPECIFIC_SOCS: &[&str] = &[
    "mt6989", "mt6991", "mt6993", "sm8550", "sm8650", "sm8750", "sm8850",
];
const VENDOR_SOC_MARKERS: &[&str] = &["google_tensor", "intel_", "qualcomm"];

static EKV_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)ekv(\d+)").expect("valid ekv regex"));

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
    pub gpu_build: bool,
    pub npu_build: bool,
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
    pub file_name: String,
    pub download_url: String,
    pub downloads: u64,
    pub likes: u64,
    pub last_modified: String,
    pub tags: Vec<String>,
    pub features: HfModelFeatures,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HfFileInfo {
    pub size_bytes: Option<u64>,
    pub sha256: Option<String>,
}

#[derive(Debug, Deserialize)]
struct RawRepo {
    #[serde(default)]
    id: String,
    #[serde(default)]
    sha: String,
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

    /// Fetches and filters the `litert-community` catalog for the given lowercased `soc_model`.
    /// Sends no auth token on the list call.
    pub fn fetch_catalog(&self, soc_model: &str) -> Result<Vec<HfCatalogEntry>, HfCatalogError> {
        let body = self.get_https_text(HF_CATALOG_URL)?;
        parse_catalog_json(&body, soc_model)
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

pub fn parse_catalog_json(
    json: &str,
    soc_model: &str,
) -> Result<Vec<HfCatalogEntry>, HfCatalogError> {
    let raw: Vec<RawRepo> =
        serde_json::from_str(json).map_err(|e| HfCatalogError::Parse(e.to_string()))?;
    let soc = soc_model.trim().to_ascii_lowercase();
    let mut entries = Vec::with_capacity(raw.len());

    for repo in raw {
        if repo.id.is_empty() || repo.sha.is_empty() {
            continue;
        }
        if !is_chat_pipeline(repo.pipeline_tag.as_deref()) {
            continue;
        }
        if is_embedding_repo(&repo.id, &repo.tags) {
            continue;
        }
        let Some((file_name, is_npu, is_gpu)) = choose_litertlm_file(&repo.siblings, &soc) else {
            continue;
        };
        let features = extract_features(
            repo.pipeline_tag.as_deref(),
            &repo.tags,
            &file_name,
            repo.gated,
            is_npu,
            is_gpu,
        );
        let download_url = format!(
            "{HF_BASE_URL}/{}/resolve/{}/{}",
            repo.id, repo.sha, file_name
        );
        let name = display_name(&repo.id);
        entries.push(HfCatalogEntry {
            id: repo.id,
            name,
            sha: repo.sha,
            file_name,
            download_url,
            downloads: repo.downloads,
            likes: repo.likes,
            last_modified: repo.last_modified,
            tags: repo.tags,
            features,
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
    let repo = repo_id.rsplit('/').next().unwrap_or(repo_id);
    repo.strip_suffix("-litert-lm").unwrap_or(repo).to_string()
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

fn choose_litertlm_file(siblings: &[RawSibling], soc_lower: &str) -> Option<(String, bool, bool)> {
    let mut best: Option<(u8, String, bool, bool)> = None;

    for sibling in siblings {
        let name = &sibling.rfilename;
        let lower = name.to_ascii_lowercase();
        if !lower.ends_with(".litertlm") {
            continue;
        }
        if lower.contains("-web") || lower.contains("_web") {
            continue;
        }

        let is_npu_build = is_npu_filename(&lower);
        if is_npu_build && !matches_soc(&lower, soc_lower) {
            continue;
        }

        let is_gpu = lower.contains("gpu");
        let rank = if is_npu_build {
            0
        } else if is_gpu {
            1
        } else {
            2
        };

        if best
            .as_ref()
            .is_none_or(|(best_rank, ..)| rank < *best_rank)
        {
            best = Some((rank, name.clone(), is_npu_build, is_gpu));
        }
    }

    best.map(|(_, name, is_npu, is_gpu)| (name, is_npu, is_gpu))
}

fn is_npu_filename(lower_name: &str) -> bool {
    SPECIFIC_SOCS.iter().any(|s| lower_name.contains(s))
        || VENDOR_SOC_MARKERS.iter().any(|m| lower_name.contains(m))
}

fn matches_soc(lower_name: &str, soc_lower: &str) -> bool {
    if soc_lower.is_empty() {
        return false;
    }
    if let Some(soc_code) = SPECIFIC_SOCS.iter().find(|&&s| lower_name.contains(s)) {
        return soc_lower.contains(soc_code);
    }
    if lower_name.contains("google_tensor") {
        return soc_lower.contains("tensor");
    }
    if lower_name.contains("intel_") {
        return soc_lower.contains("intel");
    }
    if lower_name.contains("qualcomm") {
        return soc_lower.contains("qualcomm");
    }
    false
}

pub fn extract_features(
    pipeline_tag: Option<&str>,
    tags: &[String],
    file_name: &str,
    gated: bool,
    npu_build: bool,
    gpu_build: bool,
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

    let lower_file = file_name.to_ascii_lowercase();
    let quantization = if lower_file.contains("mixed") {
        Some("mixed".to_string())
    } else if lower_file.contains("int4") || lower_file.contains("q4") {
        Some("4-bit".to_string())
    } else if lower_file.contains("int8") || lower_file.contains("q8") {
        Some("8-bit".to_string())
    } else {
        None
    };

    let context_window = EKV_RE
        .captures(file_name)
        .and_then(|caps| caps.get(1))
        .and_then(|m| m.as_str().parse::<u32>().ok());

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
        gpu_build,
        npu_build,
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
    fn filters_and_prefers_gpu_without_soc() {
        let entries = parse_catalog_json(SAMPLE_JSON, "").expect("sample parses");
        let ids: Vec<&str> = entries.iter().map(|e| e.id.as_str()).collect();
        assert_eq!(
            ids,
            vec![
                "litert-community/gemma-4-E2B-it-litert-lm",
                "litert-community/Qwen3.5-4B",
                "litert-community/SmolLM3-3B",
            ]
        );
        assert!(!ids.iter().any(|id| id.contains("embedding")));

        let gemma = &entries[0];
        assert_eq!(gemma.name, "gemma-4-E2B-it");
        assert_eq!(gemma.file_name, "gemma-4-E2B-it-gpu.litertlm");
        assert_eq!(
            gemma.download_url,
            "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/c6a1202a829ddd234650c1adaebfa7215c935c8b/gemma-4-E2B-it-gpu.litertlm"
        );
        assert!(gemma.features.gpu_build);
        assert!(!gemma.features.npu_build);
        assert!(gemma.features.vision);
        assert!(gemma.features.audio_input);
        assert!(gemma.features.reasoning);
        assert!(gemma.features.tools);
        assert_eq!(
            gemma.features.languages,
            vec!["en", "hi", "zh", "ja", "fr", "es"]
        );
        assert!(!gemma.features.needs_sign_in);
    }

    #[test]
    fn prefers_matching_npu_build_when_soc_matches() {
        let entries = parse_catalog_json(SAMPLE_JSON, "sm8650").expect("sample parses");
        let gemma = &entries[0];
        assert_eq!(gemma.file_name, "gemma-4-E2B-it_sm8650.litertlm");
        assert!(gemma.features.npu_build);
        assert!(!gemma.features.gpu_build);
    }

    #[test]
    fn extracts_quantization_ekv_and_gated() {
        let entries = parse_catalog_json(SAMPLE_JSON, "").expect("sample parses");

        let qwen = &entries[1];
        assert_eq!(
            qwen.file_name,
            "Qwen3.5-4B_mixed_int4_gpu_composite_v0200.litertlm"
        );
        assert_eq!(qwen.features.quantization.as_deref(), Some("mixed"));
        assert!(qwen.features.reasoning);
        assert!(qwen.features.tools);
        assert!(qwen.features.long_context);
        assert!(qwen.features.moe);
        assert_eq!(qwen.features.context_window, None);

        let smol = &entries[2];
        assert_eq!(smol.file_name, "SmolLM3-3B_q4_block32_ekv4096.litertlm");
        assert_eq!(smol.features.quantization.as_deref(), Some("4-bit"));
        assert_eq!(smol.features.context_window, Some(4096));
        assert!(smol.features.needs_sign_in);
    }

    #[test]
    fn parses_tree_file_info() {
        let tree_json = r#"[
            {"type":"file","path":"README.md","size":1234},
            {"type":"file","path":"SmolLM3-3B_q4_block32_ekv4096.litertlm","size":2004664320,"lfs":{"oid":"7ff3bf595a29cc8784d0cb6f68325922e70c2e5f3ac2e0050eb6a0bd5290468c","size":2004664320}}
        ]"#;
        let info = parse_tree_file_info(tree_json, "SmolLM3-3B_q4_block32_ekv4096.litertlm")
            .expect("tree parses");
        assert_eq!(info.size_bytes, Some(2_004_664_320));
        assert_eq!(
            info.sha256.as_deref(),
            Some("7ff3bf595a29cc8784d0cb6f68325922e70c2e5f3ac2e0050eb6a0bd5290468c")
        );
    }
}

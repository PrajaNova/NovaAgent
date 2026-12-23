use std::collections::{HashMap, HashSet};
use std::io::{BufRead, BufReader};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use crate::helpers::{format_call, is_blocked_host, parse_call_turn, to_open_api_json};
use nova_types::{LlmError, LlmRequest, LlmRole, LlmTurn, ToolCall, ToolSpec};
use reqwest::blocking::Client;
use serde_json::{json, Map, Value};
use url::Url;

const ANTHROPIC_HOST: &str = "api.anthropic.com";
const ANTHROPIC_VERSION: &str = "2026-10-21";
const ANTHROPIC_BETA_FALLBACK: &str = "server-side-fallback-2026-07-01";
const DEFAULT_ANTHROPIC_MODEL: &str = "claude-opus-5-5";
const ANTHROPIC_MIN_MAX_TOKENS: i32 = 16_000;
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const TEST_CONNECTION_TIMEOUT: Duration = Duration::from_secs(30);
const MAX_IMAGE_BYTES: u64 = 5 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HostedConfig {
    pub base_url: String,
    pub model: String,
    pub api_key: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ApiFormat {
    Anthropic,
    OpenAi,
}

#[derive(Debug, Clone)]
pub struct KeptAssistantReply {
    pub content_blocks: Vec<Value>,
    pub tool_call_id: Option<String>,
    pub call_wire: Option<String>,
}

/// Per-turn state keeping Anthropic content blocks (including thinking signatures)
/// and tool-call IDs across steps of one turn.
#[derive(Debug, Default)]
pub struct HostedTurnState {
    prev_system: Option<String>,
    prev_tools: Vec<String>,
    kept: Vec<KeptAssistantReply>,
}

fn combined_tools(req: &LlmRequest) -> Vec<&ToolSpec> {
    let mut seen = HashSet::with_capacity(req.tools.len() + req.callable_tools.len());
    let mut out = Vec::with_capacity(req.tools.len() + req.callable_tools.len());
    for spec in req.tools.iter().chain(req.callable_tools.iter()) {
        if seen.insert(spec.name.as_str()) {
            out.push(spec);
        }
    }
    out
}

impl HostedTurnState {
    fn sync_prefix(&mut self, req: &LlmRequest) {
        let tools_key: Vec<String> = combined_tools(req)
            .into_iter()
            .map(to_open_api_json)
            .collect();
        if self.prev_system.as_deref() != req.system.as_deref() || self.prev_tools != tools_key {
            self.kept.clear();
            self.prev_system = req.system.clone();
            self.prev_tools = tools_key;
        }
    }
}

pub fn detect_format(base_url: &str) -> Result<(ApiFormat, String), LlmError> {
    let trimmed = base_url.trim();
    let parsed = Url::parse(trimmed).map_err(|_| gen_err("Hosted model: invalid server URL"))?;
    let scheme = parsed.scheme();
    if scheme != "http" && scheme != "https" {
        return Err(gen_err("Hosted model: URL must use http:// or https://"));
    }
    let Some(host) = parsed.host_str() else {
        return Err(gen_err("Hosted model: invalid server URL"));
    };
    if scheme == "http" && !is_blocked_host(host) {
        return Err(gen_err("Public servers must use https://"));
    }
    if host.eq_ignore_ascii_case(ANTHROPIC_HOST) {
        let base = format!("https://{ANTHROPIC_HOST}");
        return Ok((ApiFormat::Anthropic, base));
    }
    let normalized = trimmed.trim_end_matches('/').to_string();
    Ok((ApiFormat::OpenAi, normalized))
}

fn gen_err(message: impl Into<String>) -> LlmError {
    LlmError::GenerationFailed {
        evicted_switch: false,
        evicted_delete: false,
        message: message.into(),
    }
}

fn map_status_error(status: u16, has_tools: bool, body_hint: &str) -> LlmError {
    let msg = match status {
        401 | 403 => "Hosted model: key not accepted".to_string(),
        404 => "Hosted model: model not found on the server".to_string(),
        429 | 529 => "Hosted model: busy, try again soon".to_string(),
        400 if has_tools && body_mentions_tools(body_hint) => {
            "This model can't use tools. Pick another model or use the phone model.".to_string()
        }
        _ => match extract_api_error_message(body_hint) {
            Some(api_msg) => format!("Hosted model: request failed (HTTP {status}): {api_msg}"),
            None => format!("Hosted model: request failed (HTTP {status})"),
        },
    };
    gen_err(msg)
}

fn extract_api_error_message(body: &str) -> Option<String> {
    let val: Value = serde_json::from_str(body).ok()?;
    val.get("error")?
        .get("message")?
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
}

fn body_mentions_tools(body: &str) -> bool {
    let lower = body.to_ascii_lowercase();
    lower.contains("tools") || lower.contains("tool_choice") || lower.contains("function")
}

fn build_stream_client() -> Client {
    Client::builder()
        .connect_timeout(CONNECT_TIMEOUT)
        .build()
        .unwrap_or_else(|_| Client::new())
}

fn build_test_client() -> Client {
    Client::builder()
        .connect_timeout(CONNECT_TIMEOUT)
        .timeout(TEST_CONNECTION_TIMEOUT)
        .build()
        .unwrap_or_else(|_| Client::new())
}

fn require_anthropic_key(cfg: &HostedConfig) -> Result<&str, LlmError> {
    cfg.api_key
        .as_deref()
        .map(str::trim)
        .filter(|k| !k.is_empty())
        .ok_or_else(|| gen_err("Hosted model: key not accepted"))
}

fn is_haiku(model: &str) -> bool {
    model
        .trim()
        .to_ascii_lowercase()
        .starts_with("claude-haiku-")
}

/// Tests the hosted model connection without sending a chat prompt.
pub fn test_connection(cfg: &HostedConfig) -> Result<String, String> {
    let (format, base) = detect_format(&cfg.base_url).map_err(err_msg)?;
    let client = build_test_client();
    let model = cfg.model.trim();

    match format {
        ApiFormat::Anthropic => {
            let key = require_anthropic_key(cfg).map_err(err_msg)?;
            let effective_model = if model.is_empty() {
                DEFAULT_ANTHROPIC_MODEL
            } else {
                model
            };
            let url = format!("{base}/v1/models/{effective_model}");
            let resp = client
                .get(&url)
                .header("x-api-key", key)
                .header("anthropic-version", ANTHROPIC_VERSION)
                .send()
                .map_err(|_| "Hosted model: server not reachable".to_string())?;
            let status = resp.status().as_u16();
            if !(200..300).contains(&status) {
                return Err(err_msg(map_status_error(status, false, "")));
            }
            Ok(effective_model.to_string())
        }
        ApiFormat::OpenAi => {
            if model.is_empty() {
                return Err("Enter both a server URL and model name".to_string());
            }
            let url = format!("{base}/models");
            let mut req = client.get(&url);
            if let Some(key) = cfg
                .api_key
                .as_deref()
                .map(str::trim)
                .filter(|k| !k.is_empty())
            {
                req = req.header("Authorization", format!("Bearer {key}"));
            }
            let resp = req
                .send()
                .map_err(|_| "Hosted model: server not reachable".to_string())?;
            let status = resp.status().as_u16();
            if !(200..300).contains(&status) {
                return Err(err_msg(map_status_error(status, false, "")));
            }
            if let Ok(body) = resp.text() {
                if let Ok(val) = serde_json::from_str::<Value>(&body) {
                    if let Some(data) = val.get("data").and_then(Value::as_array) {
                        let listed = data
                            .iter()
                            .filter_map(|item| item.get("id").and_then(Value::as_str))
                            .any(|id| id == model);
                        if !listed {
                            return Err("Hosted model: model not found on the server".to_string());
                        }
                    }
                }
            }
            Ok(model.to_string())
        }
    }
}

fn err_msg(e: LlmError) -> String {
    match e {
        LlmError::GenerationFailed { message, .. } => message,
        other => format!("{other:?}"),
    }
}

/// Streams a chat completion for `req`, calling `on_text` for visible deltas
/// and `on_call` for tool invocations.
pub fn stream_chat(
    cfg: &HostedConfig,
    req: &LlmRequest,
    state: &mut HostedTurnState,
    on_text: &dyn Fn(String),
    on_call: &dyn Fn(ToolCall),
    cancel: &AtomicBool,
) -> Result<(), LlmError> {
    if cancel.load(Ordering::Acquire) {
        return Err(gen_err("Cancelled"));
    }
    let (format, base) = detect_format(&cfg.base_url)?;
    state.sync_prefix(req);
    let client = build_stream_client();
    let has_tools = !req.tools.is_empty() || !req.callable_tools.is_empty();

    match format {
        ApiFormat::Anthropic => {
            let key = require_anthropic_key(cfg)?;
            let model = if cfg.model.trim().is_empty() {
                DEFAULT_ANTHROPIC_MODEL
            } else {
                cfg.model.trim()
            };
            let body = build_anthropic_request(model, req, &state.kept)?;
            let mut http_req = client
                .post(format!("{base}/v1/messages"))
                .header("x-api-key", key)
                .header("anthropic-version", ANTHROPIC_VERSION)
                .header("content-type", "application/json");
            if !is_haiku(model) {
                http_req = http_req.header("anthropic-beta", ANTHROPIC_BETA_FALLBACK);
            }
            let payload = serde_json::to_vec(&body)
                .map_err(|_| gen_err("Hosted model: failed to encode request"))?;
            let resp = http_req
                .body(payload)
                .send()
                .map_err(|_| gen_err("Hosted model: server not reachable"))?;
            let status = resp.status().as_u16();
            if !(200..300).contains(&status) {
                let err_body = resp.text().unwrap_or_default();
                return Err(map_status_error(status, has_tools, &err_body));
            }
            let kept_reply = parse_anthropic_sse(BufReader::new(resp), on_text, on_call, cancel)?;
            if kept_reply.call_wire.is_some() {
                state.kept.push(kept_reply);
            }
            Ok(())
        }
        ApiFormat::OpenAi => {
            let model = cfg.model.trim();
            if model.is_empty() {
                return Err(gen_err("Hosted model: model not found on the server"));
            }
            let body = build_openai_request(model, req, &state.kept)?;
            let mut http_req = client
                .post(format!("{base}/chat/completions"))
                .header("content-type", "application/json");
            if let Some(key) = cfg
                .api_key
                .as_deref()
                .map(str::trim)
                .filter(|k| !k.is_empty())
            {
                http_req = http_req.header("Authorization", format!("Bearer {key}"));
            }
            let payload = serde_json::to_vec(&body)
                .map_err(|_| gen_err("Hosted model: failed to encode request"))?;
            let resp = http_req
                .body(payload)
                .send()
                .map_err(|_| gen_err("Hosted model: server not reachable"))?;
            let status = resp.status().as_u16();
            if !(200..300).contains(&status) {
                let err_body = resp.text().unwrap_or_default();
                return Err(map_status_error(status, has_tools, &err_body));
            }
            let kept_reply = parse_openai_sse(BufReader::new(resp), on_text, on_call, cancel)?;
            if kept_reply.call_wire.is_some() {
                state.kept.push(kept_reply);
            }
            Ok(())
        }
    }
}

/// Indices into `req.history` that represent assistant tool-call turns belonging to the
/// current turn's `kept` replies, matched by equal call wire text.
fn kept_alignment(history: &[LlmTurn], kept: &[KeptAssistantReply]) -> HashMap<usize, usize> {
    let mut used = vec![false; kept.len()];
    let mut map = HashMap::new();
    for (idx, turn) in history.iter().enumerate().rev() {
        if turn.role != LlmRole::Model {
            continue;
        }
        if let Some(k_idx) = kept
            .iter()
            .enumerate()
            .rev()
            .find(|(k, r)| !used[*k] && r.call_wire.as_deref() == Some(turn.text.as_str()))
            .map(|(k, _)| k)
        {
            used[k_idx] = true;
            map.insert(idx, k_idx);
        }
    }
    map
}

fn call_to_json_args(call: &ToolCall) -> Map<String, Value> {
    let mut obj = Map::new();
    let mut keys: Vec<&String> = call.args.keys().collect();
    keys.sort();
    for k in keys {
        let v = &call.args[k];
        let jv = if v == "true" {
            Value::Bool(true)
        } else if v == "false" {
            Value::Bool(false)
        } else if let Ok(n) = v.parse::<i64>() {
            Value::Number(n.into())
        } else if let Ok(f) = v.parse::<f64>() {
            if f.is_finite() {
                serde_json::Number::from_f64(f)
                    .map(Value::Number)
                    .unwrap_or_else(|| Value::String(v.clone()))
            } else {
                Value::String(v.clone())
            }
        } else {
            Value::String(v.clone())
        };
        obj.insert(k.clone(), jv);
    }
    obj
}

fn json_args_to_map(val: &Value) -> HashMap<String, String> {
    let mut out = HashMap::new();
    let Some(obj) = val.as_object() else {
        return out;
    };
    for (k, v) in obj {
        match v {
            Value::Null => {}
            Value::String(s) => {
                out.insert(k.clone(), s.clone());
            }
            Value::Bool(b) => {
                out.insert(k.clone(), b.to_string());
            }
            Value::Number(n) => {
                let s = if let Some(i) = n.as_i64() {
                    i.to_string()
                } else if let Some(u) = n.as_u64() {
                    u.to_string()
                } else if let Some(f) = n.as_f64() {
                    if f.is_finite()
                        && f.fract() == 0.0
                        && f >= i64::MIN as f64
                        && f <= i64::MAX as f64
                    {
                        (f as i64).to_string()
                    } else {
                        n.to_string()
                    }
                } else {
                    n.to_string()
                };
                out.insert(k.clone(), s);
            }
            Value::Array(_) | Value::Object(_) => {
                if let Ok(s) = serde_json::to_string(v) {
                    out.insert(k.clone(), s);
                }
            }
        }
    }
    out
}

fn read_image_base64(path: &str) -> Result<(&'static str, String), LlmError> {
    let meta =
        std::fs::metadata(path).map_err(|_| gen_err("Hosted model: failed to read image"))?;
    if meta.len() > MAX_IMAGE_BYTES {
        return Err(gen_err("Hosted model: image too large (max 5 MB)"));
    }
    let bytes = std::fs::read(path).map_err(|_| gen_err("Hosted model: failed to read image"))?;
    let ext = Path::new(path)
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    let media_type = match ext.as_str() {
        "png" => "image/png",
        "gif" => "image/gif",
        "webp" => "image/webp",
        _ => "image/jpeg",
    };
    Ok((media_type, base64_encode(&bytes)))
}

fn base64_encode(input: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(input.len().div_ceil(3) * 4);
    for chunk in input.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = if chunk.len() > 1 { chunk[1] as u32 } else { 0 };
        let b2 = if chunk.len() > 2 { chunk[2] as u32 } else { 0 };
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((n >> 18) & 0x3f) as usize] as char);
        out.push(TABLE[((n >> 12) & 0x3f) as usize] as char);
        out.push(if chunk.len() > 1 {
            TABLE[((n >> 6) & 0x3f) as usize] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            TABLE[(n & 0x3f) as usize] as char
        } else {
            '='
        });
    }
    out
}

pub fn build_anthropic_request(
    model: &str,
    req: &LlmRequest,
    kept: &[KeptAssistantReply],
) -> Result<Value, LlmError> {
    let alignment = kept_alignment(&req.history, kept);
    let mut messages: Vec<Value> = Vec::with_capacity(req.history.len() + 1);
    let mut last_call_id: Option<String> = None;

    for (idx, turn) in req.history.iter().enumerate() {
        match turn.role {
            LlmRole::Model => {
                if let Some(&kept_idx) = alignment.get(&idx) {
                    let reply = &kept[kept_idx];
                    last_call_id = reply
                        .tool_call_id
                        .clone()
                        .or_else(|| Some(format!("call_{idx}")));
                    messages.push(json!({
                        "role": "assistant",
                        "content": reply.content_blocks,
                    }));
                } else if let Some(call) = parse_call_turn(&turn.text) {
                    let id = format!("call_{idx}");
                    last_call_id = Some(id.clone());
                    messages.push(json!({
                        "role": "assistant",
                        "content": [{
                            "type": "tool_use",
                            "id": id,
                            "name": call.tool,
                            "input": call_to_json_args(&call),
                        }],
                    }));
                } else {
                    last_call_id = None;
                    if !turn.text.is_empty() {
                        messages.push(json!({
                            "role": "assistant",
                            "content": [{ "type": "text", "text": turn.text }],
                        }));
                    }
                }
            }
            LlmRole::User => {
                if turn.tool.is_some() {
                    let id = last_call_id
                        .take()
                        .unwrap_or_else(|| format!("call_{}", idx.saturating_sub(1)));
                    messages.push(json!({
                        "role": "user",
                        "content": [{
                            "type": "tool_result",
                            "tool_use_id": id,
                            "content": turn.text,
                        }],
                    }));
                } else if !turn.text.is_empty() {
                    messages.push(json!({
                        "role": "user",
                        "content": [{ "type": "text", "text": turn.text }],
                    }));
                }
            }
        }
    }

    if req.user_tool.is_some() {
        let id = last_call_id
            .take()
            .unwrap_or_else(|| format!("call_{}", req.history.len().saturating_sub(1)));
        messages.push(json!({
            "role": "user",
            "content": [{
                "type": "tool_result",
                "tool_use_id": id,
                "content": req.user,
            }],
        }));
    } else if !req.images.is_empty() {
        let mut blocks = Vec::with_capacity(req.images.len() + 1);
        for path in &req.images {
            let (media_type, data) = read_image_base64(path)?;
            blocks.push(json!({
                "type": "image",
                "source": {
                    "type": "base64",
                    "media_type": media_type,
                    "data": data,
                },
            }));
        }
        if !req.user.is_empty() {
            blocks.push(json!({ "type": "text", "text": req.user }));
        }
        messages.push(json!({ "role": "user", "content": blocks }));
    } else if !req.user.is_empty() {
        messages.push(json!({
            "role": "user",
            "content": [{ "type": "text", "text": req.user }],
        }));
    }

    let effort = if req.thinking_tokens == 0 {
        "low"
    } else {
        "medium"
    };
    let max_tokens = (req.max_tokens + req.thinking_tokens).max(ANTHROPIC_MIN_MAX_TOKENS);

    let mut body = Map::new();
    body.insert("model".into(), json!(model));
    body.insert("max_tokens".into(), json!(max_tokens));
    body.insert("stream".into(), json!(true));
    body.insert("output_config".into(), json!({ "effort": effort }));
    if !is_haiku(model) {
        body.insert("fallbacks".into(), json!("default"));
    }
    if let Some(sys) = &req.system {
        body.insert("system".into(), json!(sys));
    }
    if !req.stop.is_empty() {
        body.insert("stop_sequences".into(), json!(req.stop));
    }
    let all_tools = combined_tools(req);
    if !all_tools.is_empty() {
        let tools: Vec<Value> = all_tools
            .into_iter()
            .filter_map(|spec| serde_json::from_str::<Value>(&to_open_api_json(spec)).ok())
            .map(|v| {
                json!({
                    "name": v["name"],
                    "description": v["description"],
                    "input_schema": v["parameters"],
                })
            })
            .collect();
        body.insert("tools".into(), json!(tools));
        body.insert(
            "tool_choice".into(),
            json!({ "type": "auto", "disable_parallel_tool_use": true }),
        );
    }
    body.insert("messages".into(), Value::Array(messages));
    Ok(Value::Object(body))
}

pub fn build_openai_request(
    model: &str,
    req: &LlmRequest,
    kept: &[KeptAssistantReply],
) -> Result<Value, LlmError> {
    let alignment = kept_alignment(&req.history, kept);
    let mut messages: Vec<Value> = Vec::with_capacity(req.history.len() + 2);
    if let Some(sys) = &req.system {
        messages.push(json!({ "role": "system", "content": sys }));
    }

    let mut last_call_id: Option<String> = None;
    for (idx, turn) in req.history.iter().enumerate() {
        match turn.role {
            LlmRole::Model => {
                if let Some(call) = parse_call_turn(&turn.text) {
                    let id = alignment
                        .get(&idx)
                        .and_then(|&k| kept[k].tool_call_id.clone())
                        .unwrap_or_else(|| format!("call_{idx}"));
                    last_call_id = Some(id.clone());
                    let args_str = serde_json::to_string(&call_to_json_args(&call))
                        .unwrap_or_else(|_| "{}".to_string());
                    messages.push(json!({
                        "role": "assistant",
                        "content": Value::Null,
                        "tool_calls": [{
                            "id": id,
                            "type": "function",
                            "function": {
                                "name": call.tool,
                                "arguments": args_str,
                            },
                        }],
                    }));
                } else {
                    last_call_id = None;
                    if !turn.text.is_empty() {
                        messages.push(json!({ "role": "assistant", "content": turn.text }));
                    }
                }
            }
            LlmRole::User => {
                if turn.tool.is_some() {
                    let id = last_call_id
                        .take()
                        .unwrap_or_else(|| format!("call_{}", idx.saturating_sub(1)));
                    messages.push(json!({
                        "role": "tool",
                        "tool_call_id": id,
                        "content": turn.text,
                    }));
                } else if !turn.text.is_empty() {
                    messages.push(json!({ "role": "user", "content": turn.text }));
                }
            }
        }
    }

    if req.user_tool.is_some() {
        let id = last_call_id
            .take()
            .unwrap_or_else(|| format!("call_{}", req.history.len().saturating_sub(1)));
        messages.push(json!({
            "role": "tool",
            "tool_call_id": id,
            "content": req.user,
        }));
    } else if !req.images.is_empty() {
        let mut parts = Vec::with_capacity(req.images.len() + 1);
        for path in &req.images {
            let (media_type, data) = read_image_base64(path)?;
            parts.push(json!({
                "type": "image_url",
                "image_url": { "url": format!("data:{media_type};base64,{data}") },
            }));
        }
        if !req.user.is_empty() {
            parts.push(json!({ "type": "text", "text": req.user }));
        }
        messages.push(json!({ "role": "user", "content": parts }));
    } else if !req.user.is_empty() {
        messages.push(json!({ "role": "user", "content": req.user }));
    }

    let mut body = Map::new();
    body.insert("model".into(), json!(model));
    body.insert("stream".into(), json!(true));
    if req.max_tokens > 0 {
        body.insert("max_tokens".into(), json!(req.max_tokens));
    }
    body.insert("temperature".into(), json!(req.temperature));
    if !req.stop.is_empty() {
        body.insert("stop".into(), json!(req.stop));
    }
    let all_tools = combined_tools(req);
    if !all_tools.is_empty() {
        let tools: Vec<Value> = all_tools
            .into_iter()
            .filter_map(|spec| serde_json::from_str::<Value>(&to_open_api_json(spec)).ok())
            .map(|v| json!({ "type": "function", "function": v }))
            .collect();
        body.insert("tools".into(), json!(tools));
        body.insert("parallel_tool_calls".into(), json!(false));
    }
    body.insert("messages".into(), Value::Array(messages));
    Ok(Value::Object(body))
}

pub fn parse_anthropic_sse<R: BufRead>(
    reader: R,
    on_text: &dyn Fn(String),
    on_call: &dyn Fn(ToolCall),
    cancel: &AtomicBool,
) -> Result<KeptAssistantReply, LlmError> {
    let mut blocks: Vec<Value> = Vec::new();
    let mut partial_inputs: HashMap<usize, String> = HashMap::new();
    let mut tool_call_id: Option<String> = None;
    let mut call_wire: Option<String> = None;

    for line_res in reader.lines() {
        if cancel.load(Ordering::Acquire) {
            return Err(gen_err("Cancelled"));
        }
        let line = line_res.map_err(|_| gen_err("Hosted model: stream interrupted"))?;
        let trimmed = line.trim();
        let Some(data) = trimmed.strip_prefix("data:") else {
            continue;
        };
        let data = data.trim();
        if data.is_empty() || data == "[DONE]" {
            continue;
        }
        let Ok(ev) = serde_json::from_str::<Value>(data) else {
            continue;
        };
        let ev_type = ev.get("type").and_then(Value::as_str).unwrap_or("");
        match ev_type {
            "content_block_start" => {
                let idx = ev.get("index").and_then(Value::as_u64).unwrap_or(0) as usize;
                if let Some(block) = ev.get("content_block").cloned() {
                    if block.get("type").and_then(Value::as_str) == Some("text") {
                        if let Some(t) = block.get("text").and_then(Value::as_str) {
                            if !t.is_empty() {
                                on_text(t.to_string());
                            }
                        }
                    } else if block.get("type").and_then(Value::as_str) == Some("tool_use") {
                        if let Some(id) = block.get("id").and_then(Value::as_str) {
                            tool_call_id = Some(id.to_string());
                        }
                    }
                    if idx >= blocks.len() {
                        blocks.resize(idx + 1, Value::Null);
                    }
                    blocks[idx] = block;
                }
            }
            "content_block_delta" => {
                let idx = ev.get("index").and_then(Value::as_u64).unwrap_or(0) as usize;
                let Some(delta) = ev.get("delta") else {
                    continue;
                };
                let dtype = delta.get("type").and_then(Value::as_str).unwrap_or("");
                match dtype {
                    "text_delta" => {
                        if let Some(text) = delta.get("text").and_then(Value::as_str) {
                            append_block_str(blocks.get_mut(idx), "text", text);
                            if !text.is_empty() {
                                on_text(text.to_string());
                            }
                        }
                    }
                    "thinking_delta" => {
                        if let Some(text) = delta.get("thinking").and_then(Value::as_str) {
                            append_block_str(blocks.get_mut(idx), "thinking", text);
                        }
                    }
                    "signature_delta" => {
                        if let Some(sig) = delta.get("signature").and_then(Value::as_str) {
                            append_block_str(blocks.get_mut(idx), "signature", sig);
                        }
                    }
                    "input_json_delta" => {
                        if let Some(part) = delta.get("partial_json").and_then(Value::as_str) {
                            partial_inputs.entry(idx).or_default().push_str(part);
                        }
                    }
                    _ => {}
                }
            }
            "content_block_stop" => {
                let idx = ev.get("index").and_then(Value::as_u64).unwrap_or(0) as usize;
                let Some(block) = blocks.get_mut(idx) else {
                    continue;
                };
                if block.get("type").and_then(Value::as_str) == Some("tool_use") {
                    let raw = partial_inputs.remove(&idx).unwrap_or_default();
                    let input_val = if raw.trim().is_empty() {
                        block.get("input").cloned().unwrap_or_else(|| json!({}))
                    } else {
                        serde_json::from_str::<Value>(&raw).unwrap_or_else(|_| json!({}))
                    };
                    if let Some(obj) = block.as_object_mut() {
                        obj.insert("input".to_string(), input_val.clone());
                    }
                    if let Some(name) = block.get("name").and_then(Value::as_str) {
                        let call = ToolCall {
                            tool: name.to_string(),
                            args: json_args_to_map(&input_val),
                        };
                        if call_wire.is_none() {
                            call_wire = Some(format_call(&call));
                        }
                        on_call(call);
                    }
                }
            }
            "message_delta" => {
                if ev
                    .get("delta")
                    .and_then(|d| d.get("stop_reason"))
                    .and_then(Value::as_str)
                    == Some("refusal")
                {
                    return Err(gen_err("The hosted model declined to answer."));
                }
            }
            "error" => {
                let msg = ev
                    .get("error")
                    .and_then(|e| e.get("message"))
                    .and_then(Value::as_str)
                    .unwrap_or("Hosted model error");
                return Err(gen_err(format!("Hosted model: {msg}")));
            }
            "message_stop" => break,
            _ => {}
        }
    }

    blocks.retain(|b| !b.is_null());
    Ok(KeptAssistantReply {
        content_blocks: blocks,
        tool_call_id,
        call_wire,
    })
}

fn append_block_str(block: Option<&mut Value>, field: &str, suffix: &str) {
    let Some(Value::Object(obj)) = block else {
        return;
    };
    let existing = obj
        .get(field)
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    obj.insert(
        field.to_string(),
        Value::String(format!("{existing}{suffix}")),
    );
}

#[derive(Default)]
struct OpenAiPendingCall {
    id: String,
    name: String,
    arguments: String,
}

fn emit_openai_pending(
    pending: &mut Vec<OpenAiPendingCall>,
    on_call: &dyn Fn(ToolCall),
    emitted_call_id: &mut Option<String>,
    emitted_wire: &mut Option<String>,
) {
    for call in pending.drain(..) {
        if call.name.is_empty() {
            continue;
        }
        if emitted_call_id.is_none() && !call.id.is_empty() {
            *emitted_call_id = Some(call.id);
        }
        let args_val = if call.arguments.trim().is_empty() {
            json!({})
        } else {
            serde_json::from_str::<Value>(&call.arguments).unwrap_or_else(|_| json!({}))
        };
        let tc = ToolCall {
            tool: call.name,
            args: json_args_to_map(&args_val),
        };
        if emitted_wire.is_none() {
            *emitted_wire = Some(format_call(&tc));
        }
        on_call(tc);
    }
}

pub fn parse_openai_sse<R: BufRead>(
    reader: R,
    on_text: &dyn Fn(String),
    on_call: &dyn Fn(ToolCall),
    cancel: &AtomicBool,
) -> Result<KeptAssistantReply, LlmError> {
    let mut pending: Vec<OpenAiPendingCall> = Vec::new();
    let mut emitted_call_id: Option<String> = None;
    let mut emitted_wire: Option<String> = None;

    for line_res in reader.lines() {
        if cancel.load(Ordering::Acquire) {
            return Err(gen_err("Cancelled"));
        }
        let line = line_res.map_err(|_| gen_err("Hosted model: stream interrupted"))?;
        let trimmed = line.trim();
        let Some(data) = trimmed.strip_prefix("data:") else {
            continue;
        };
        let data = data.trim();
        if data.is_empty() {
            continue;
        }
        if data == "[DONE]" {
            break;
        }
        let Ok(ev) = serde_json::from_str::<Value>(data) else {
            continue;
        };
        if let Some(err) = ev.get("error") {
            let msg = err
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or("Hosted model error");
            return Err(gen_err(format!("Hosted model: {msg}")));
        }
        let Some(choice) = ev
            .get("choices")
            .and_then(Value::as_array)
            .and_then(|c| c.first())
        else {
            continue;
        };

        if let Some(delta) = choice.get("delta") {
            if let Some(refusal) = delta.get("refusal").and_then(Value::as_str) {
                if !refusal.is_empty() {
                    return Err(gen_err("The hosted model declined to answer."));
                }
            }
            if let Some(content) = delta.get("content").and_then(Value::as_str) {
                if !content.is_empty() {
                    on_text(content.to_string());
                }
            }
            if let Some(calls) = delta.get("tool_calls").and_then(Value::as_array) {
                for c in calls {
                    let idx = c.get("index").and_then(Value::as_u64).unwrap_or(0) as usize;
                    if idx >= pending.len() {
                        pending.resize_with(idx + 1, OpenAiPendingCall::default);
                    }
                    let slot = &mut pending[idx];
                    if let Some(id) = c.get("id").and_then(Value::as_str) {
                        if !id.is_empty() {
                            slot.id = id.to_string();
                        }
                    }
                    if let Some(func) = c.get("function") {
                        if let Some(name) = func.get("name").and_then(Value::as_str) {
                            slot.name.push_str(name);
                        }
                        if let Some(args) = func.get("arguments").and_then(Value::as_str) {
                            slot.arguments.push_str(args);
                        }
                    }
                }
            }
        }

        let finish = choice.get("finish_reason").and_then(Value::as_str);
        if finish == Some("content_filter") {
            return Err(gen_err("The hosted model declined to answer."));
        }
        if finish == Some("tool_calls") {
            emit_openai_pending(
                &mut pending,
                on_call,
                &mut emitted_call_id,
                &mut emitted_wire,
            );
        }
    }

    if !pending.is_empty() {
        emit_openai_pending(
            &mut pending,
            on_call,
            &mut emitted_call_id,
            &mut emitted_wire,
        );
    }

    Ok(KeptAssistantReply {
        content_blocks: Vec::new(),
        tool_call_id: emitted_call_id,
        call_wire: emitted_wire,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use nova_types::{ParamSpec, ParamType, ToolSpec};
    use std::io::Cursor;
    use std::sync::Mutex;

    fn sample_tool() -> ToolSpec {
        ToolSpec {
            name: "set_timer".to_string(),
            description: "Set a countdown timer.".to_string(),
            params: vec![
                ParamSpec {
                    name: "seconds".to_string(),
                    param_type: ParamType::Int,
                    description: "Duration".to_string(),
                    required: true,
                    enum_values: vec![],
                },
                ParamSpec {
                    name: "label".to_string(),
                    param_type: ParamType::String,
                    description: "Label".to_string(),
                    required: false,
                    enum_values: vec![],
                },
            ],
            direct_reply: false,
            direct_text: false,
        }
    }

    fn sample_request_with_history_and_image(img_path: &str) -> LlmRequest {
        let mut call_args = HashMap::new();
        call_args.insert("seconds".to_string(), "60".to_string());
        let call = ToolCall {
            tool: "set_timer".to_string(),
            args: call_args,
        };
        LlmRequest {
            system: Some("You are NovaAgent.".to_string()),
            history: vec![
                LlmTurn {
                    role: LlmRole::User,
                    text: "Set a 1 min timer".to_string(),
                    tool: None,
                },
                LlmTurn {
                    role: LlmRole::Model,
                    text: format_call(&call),
                    tool: None,
                },
                LlmTurn {
                    role: LlmRole::User,
                    text: "Timer set for 60s".to_string(),
                    tool: Some("set_timer".to_string()),
                },
                LlmTurn {
                    role: LlmRole::Model,
                    text: "Done!".to_string(),
                    tool: None,
                },
            ],
            user: "What is in this photo?".to_string(),
            max_tokens: 256,
            stop: vec!["STOP".to_string()],
            temperature: 0.7,
            tools: vec![sample_tool()],
            callable_tools: vec![],
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: None,
            images: vec![img_path.to_string()],
            audio: Vec::new(),
            thinking_tokens: 0,
        }
    }

    #[test]
    fn http_https_rule_enforced() {
        assert_eq!(
            detect_format("http://127.0.0.1:1234/v1").unwrap(),
            (ApiFormat::OpenAi, "http://127.0.0.1:1234/v1".to_string())
        );
        assert_eq!(
            detect_format("http://192.168.1.20:11434/v1/").unwrap(),
            (
                ApiFormat::OpenAi,
                "http://192.168.1.20:11434/v1".to_string()
            )
        );
        assert_eq!(
            detect_format("http://169.254.1.5:8080/v1").unwrap(),
            (ApiFormat::OpenAi, "http://169.254.1.5:8080/v1".to_string())
        );
        assert!(detect_format("http://example.com/v1").is_err());
        assert!(detect_format("http://api.anthropic.com/v1").is_err());
        assert_eq!(
            detect_format("https://api.anthropic.com/v1/").unwrap(),
            (
                ApiFormat::Anthropic,
                "https://api.anthropic.com".to_string()
            )
        );
        assert_eq!(
            detect_format("https://openrouter.ai/api/v1").unwrap(),
            (
                ApiFormat::OpenAi,
                "https://openrouter.ai/api/v1".to_string()
            )
        );
    }

    #[test]
    fn anthropic_request_json_mapping() {
        let dir = tempfile::tempdir().unwrap();
        let img = dir.path().join("pic.png");
        std::fs::write(&img, b"\x89PNG").unwrap();
        let req = sample_request_with_history_and_image(img.to_str().unwrap());

        let body = build_anthropic_request("claude-opus-5-5", &req, &[]).unwrap();
        assert_eq!(body["model"], "claude-opus-5-5");
        assert_eq!(body["max_tokens"], 16_000);
        assert_eq!(body["stream"], true);
        assert_eq!(body["fallbacks"], "default");
        assert_eq!(body["output_config"]["effort"], "low");
        assert!(body.get("temperature").is_none());
        assert!(body.get("top_p").is_none());
        assert!(body.get("thinking").is_none());
        assert_eq!(body["tool_choice"]["type"], "auto");
        assert_eq!(body["tool_choice"]["disable_parallel_tool_use"], true);
        assert_eq!(body["stop_sequences"], json!(["STOP"]));
        assert_eq!(body["tools"][0]["name"], "set_timer");
        assert!(body["tools"][0].get("input_schema").is_some());

        let msgs = body["messages"].as_array().unwrap();
        assert_eq!(msgs.len(), 5);
        assert_eq!(msgs[1]["role"], "assistant");
        assert_eq!(msgs[1]["content"][0]["type"], "tool_use");
        assert_eq!(msgs[1]["content"][0]["id"], "call_1");
        assert_eq!(msgs[1]["content"][0]["input"]["seconds"], 60);
        assert_eq!(msgs[2]["role"], "user");
        assert_eq!(msgs[2]["content"][0]["type"], "tool_result");
        assert_eq!(msgs[2]["content"][0]["tool_use_id"], "call_1");
        assert_eq!(msgs[4]["content"][0]["type"], "image");
        assert_eq!(msgs[4]["content"][0]["source"]["media_type"], "image/png");
        assert_eq!(msgs[4]["content"][1]["text"], "What is in this photo?");

        // Haiku omits fallbacks.
        let haiku_body = build_anthropic_request("claude-haiku-5-5", &req, &[]).unwrap();
        assert!(haiku_body.get("fallbacks").is_none());
    }

    #[test]
    fn openai_request_json_mapping() {
        let dir = tempfile::tempdir().unwrap();
        let img = dir.path().join("photo.jpg");
        std::fs::write(&img, b"jpegbytes").unwrap();
        let req = sample_request_with_history_and_image(img.to_str().unwrap());

        let body = build_openai_request("qwen2.5-coder:7b", &req, &[]).unwrap();
        assert_eq!(body["model"], "qwen2.5-coder:7b");
        assert_eq!(body["max_tokens"], 256);
        assert_eq!(body["temperature"], 0.7);
        assert_eq!(body["parallel_tool_calls"], false);
        assert_eq!(body["stop"], json!(["STOP"]));
        assert_eq!(body["tools"][0]["type"], "function");
        assert_eq!(body["tools"][0]["function"]["name"], "set_timer");

        let msgs = body["messages"].as_array().unwrap();
        assert_eq!(msgs[0]["role"], "system");
        assert_eq!(msgs[2]["role"], "assistant");
        assert_eq!(msgs[2]["tool_calls"][0]["id"], "call_1");
        assert_eq!(msgs[2]["tool_calls"][0]["function"]["name"], "set_timer");
        assert_eq!(msgs[3]["role"], "tool");
        assert_eq!(msgs[3]["tool_call_id"], "call_1");
        assert_eq!(msgs[5]["content"][0]["type"], "image_url");
        assert!(msgs[5]["content"][0]["image_url"]["url"]
            .as_str()
            .unwrap()
            .starts_with("data:image/jpeg;base64,"));
    }

    #[test]
    fn anthropic_sse_text_thinking_and_split_tool_call() {
        let sse = "\
event: content_block_start\n\
data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"\"}}\n\
\n\
event: content_block_delta\n\
data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"Let me think\"}}\n\
\n\
event: content_block_delta\n\
data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig_abc\"}}\n\
\n\
event: content_block_stop\n\
data: {\"type\":\"content_block_stop\",\"index\":0}\n\
\n\
event: content_block_start\n\
data: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\
\n\
event: content_block_delta\n\
data: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"Sure, \"}}\n\
\n\
event: content_block_stop\n\
data: {\"type\":\"content_block_stop\",\"index\":1}\n\
\n\
event: content_block_start\n\
data: {\"type\":\"content_block_start\",\"index\":2,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_99\",\"name\":\"set_timer\",\"input\":{}}}\n\
\n\
event: content_block_delta\n\
data: {\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"seco\"}}\n\
\n\
event: content_block_delta\n\
data: {\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"nds\\\":120.0}\"}}\n\
\n\
event: content_block_stop\n\
data: {\"type\":\"content_block_stop\",\"index\":2}\n\
\n\
event: message_stop\n\
data: {\"type\":\"message_stop\"}\n";

        let texts = Mutex::new(Vec::new());
        let calls = Mutex::new(Vec::new());
        let cancel = AtomicBool::new(false);
        let kept = parse_anthropic_sse(
            Cursor::new(sse),
            &|t| texts.lock().unwrap().push(t),
            &|c| calls.lock().unwrap().push(c),
            &cancel,
        )
        .unwrap();

        assert_eq!(texts.lock().unwrap().join(""), "Sure, ");
        let calls = calls.lock().unwrap();
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].tool, "set_timer");
        assert_eq!(
            calls[0].args.get("seconds").map(String::as_str),
            Some("120")
        );

        // Verify thinking block with signature is kept and sent back on next step.
        assert_eq!(kept.tool_call_id.as_deref(), Some("toolu_99"));
        assert_eq!(kept.content_blocks[0]["type"], "thinking");
        assert_eq!(kept.content_blocks[0]["thinking"], "Let me think");
        assert_eq!(kept.content_blocks[0]["signature"], "sig_abc");

        let next_req = LlmRequest {
            system: Some("sys".to_string()),
            history: vec![
                LlmTurn {
                    role: LlmRole::User,
                    text: "Set timer".to_string(),
                    tool: None,
                },
                LlmTurn {
                    role: LlmRole::Model,
                    text: format_call(&calls[0]),
                    tool: None,
                },
            ],
            user: "Timer set".to_string(),
            max_tokens: 256,
            stop: vec![],
            temperature: 0.7,
            tools: vec![sample_tool()],
            callable_tools: vec![],
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: Some("set_timer".to_string()),
            images: vec![],
            audio: Vec::new(),
            thinking_tokens: 1000,
        };
        let mut state = HostedTurnState {
            prev_system: Some("sys".to_string()),
            prev_tools: vec![to_open_api_json(&sample_tool())],
            kept: vec![kept],
        };
        state.sync_prefix(&next_req);
        let next_body = build_anthropic_request("claude-opus-5-5", &next_req, &state.kept).unwrap();
        let msgs = next_body["messages"].as_array().unwrap();
        assert_eq!(msgs[1]["content"][0]["type"], "thinking");
        assert_eq!(msgs[1]["content"][0]["signature"], "sig_abc");
        assert_eq!(msgs[2]["content"][0]["tool_use_id"], "toolu_99");
        assert_eq!(next_body["output_config"]["effort"], "medium");
        assert_eq!(next_body["max_tokens"], 16_000);
    }

    #[test]
    fn anthropic_sse_refusal_and_error() {
        let refusal_sse =
            "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"refusal\"}}\n";
        let cancel = AtomicBool::new(false);
        let err =
            parse_anthropic_sse(Cursor::new(refusal_sse), &|_| {}, &|_| {}, &cancel).unwrap_err();
        assert_eq!(err_msg(err), "The hosted model declined to answer.");

        let error_sse = "data: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}\n";
        let err =
            parse_anthropic_sse(Cursor::new(error_sse), &|_| {}, &|_| {}, &cancel).unwrap_err();
        assert_eq!(err_msg(err), "Hosted model: Overloaded");
    }

    #[test]
    fn openai_sse_text_split_tool_call_error_and_refusal() {
        let sse = "\
data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"hidden\",\"content\":\"Hi \"}}]}\n\
data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_abc\",\"function\":{\"name\":\"set_\",\"arguments\":\"{\\\"sec\"}}]}}]}\n\
data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"timer\",\"arguments\":\"onds\\\":30}\"}}]}}]}\n\
data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\
data: [DONE]\n";

        let texts = Mutex::new(Vec::new());
        let calls = Mutex::new(Vec::new());
        let cancel = AtomicBool::new(false);
        let kept = parse_openai_sse(
            Cursor::new(sse),
            &|t| texts.lock().unwrap().push(t),
            &|c| calls.lock().unwrap().push(c),
            &cancel,
        )
        .unwrap();

        assert_eq!(texts.lock().unwrap().join(""), "Hi ");
        let calls = calls.lock().unwrap();
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].tool, "set_timer");
        assert_eq!(calls[0].args.get("seconds").map(String::as_str), Some("30"));
        assert_eq!(kept.tool_call_id.as_deref(), Some("call_abc"));

        let err_sse = "data: {\"error\":{\"message\":\"Bad request\"}}\n";
        let err = parse_openai_sse(Cursor::new(err_sse), &|_| {}, &|_| {}, &cancel).unwrap_err();
        assert_eq!(err_msg(err), "Hosted model: Bad request");

        let refusal_sse = "data: {\"choices\":[{\"delta\":{\"refusal\":\"I cannot.\"}}]}\n";
        let err =
            parse_openai_sse(Cursor::new(refusal_sse), &|_| {}, &|_| {}, &cancel).unwrap_err();
        assert_eq!(err_msg(err), "The hosted model declined to answer.");
    }

    #[test]
    fn kept_alignment_handles_text_step_between_tool_steps() {
        let mut args1 = HashMap::new();
        args1.insert("seconds".to_string(), "10".to_string());
        let call1 = ToolCall {
            tool: "set_timer".to_string(),
            args: args1,
        };
        let mut args2 = HashMap::new();
        args2.insert("seconds".to_string(), "20".to_string());
        let call2 = ToolCall {
            tool: "set_timer".to_string(),
            args: args2,
        };
        let wire1 = format_call(&call1);
        let wire2 = format_call(&call2);

        let kept = vec![
            KeptAssistantReply {
                content_blocks: vec![
                    json!({"type": "thinking", "thinking": "t1", "signature": "s1"}),
                ],
                tool_call_id: Some("toolu_1".to_string()),
                call_wire: Some(wire1.clone()),
            },
            KeptAssistantReply {
                content_blocks: vec![
                    json!({"type": "thinking", "thinking": "t2", "signature": "s2"}),
                ],
                tool_call_id: Some("toolu_2".to_string()),
                call_wire: Some(wire2.clone()),
            },
        ];

        let req = LlmRequest {
            system: None,
            history: vec![
                LlmTurn {
                    role: LlmRole::User,
                    text: "First".to_string(),
                    tool: None,
                },
                LlmTurn {
                    role: LlmRole::Model,
                    text: wire1,
                    tool: None,
                },
                LlmTurn {
                    role: LlmRole::User,
                    text: "ok1".to_string(),
                    tool: Some("set_timer".to_string()),
                },
                LlmTurn {
                    role: LlmRole::Model,
                    text: "Just text in between".to_string(),
                    tool: None,
                },
                LlmTurn {
                    role: LlmRole::User,
                    text: "Second".to_string(),
                    tool: None,
                },
                LlmTurn {
                    role: LlmRole::Model,
                    text: wire2,
                    tool: None,
                },
            ],
            user: "ok2".to_string(),
            max_tokens: 128,
            stop: vec![],
            temperature: 0.7,
            tools: vec![sample_tool()],
            callable_tools: vec![],
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: Some("set_timer".to_string()),
            images: vec![],
            audio: Vec::new(),
            thinking_tokens: 0,
        };

        let body = build_anthropic_request("claude-opus-5-5", &req, &kept).unwrap();
        let msgs = body["messages"].as_array().unwrap();
        assert_eq!(msgs[1]["content"][0]["signature"], "s1");
        assert_eq!(msgs[2]["content"][0]["tool_use_id"], "toolu_1");
        assert_eq!(msgs[3]["content"][0]["text"], "Just text in between");
        assert_eq!(msgs[5]["content"][0]["signature"], "s2");
        assert_eq!(msgs[6]["content"][0]["tool_use_id"], "toolu_2");
    }

    #[test]
    fn map_status_error_400_checks_body_for_tools() {
        let img_err = map_status_error(400, true, r#"{"error":{"message":"image exceeds 5 MB"}}"#);
        assert_eq!(
            err_msg(img_err),
            "Hosted model: request failed (HTTP 400): image exceeds 5 MB"
        );

        let tool_err = map_status_error(
            400,
            true,
            r#"{"error":{"message":"tools are not supported"}}"#,
        );
        assert_eq!(
            err_msg(tool_err),
            "This model can't use tools. Pick another model or use the phone model."
        );

        let plain_err = map_status_error(400, true, "bad request");
        assert_eq!(
            err_msg(plain_err),
            "Hosted model: request failed (HTTP 400)"
        );
    }

    #[test]
    fn openai_sse_emits_pending_calls_on_stop_or_done() {
        let sse_stop = "\
data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"set_timer\",\"arguments\":\"{\\\"seconds\\\":15}\"}}]}}]}\n\
data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\
data: [DONE]\n";
        let calls = Mutex::new(Vec::new());
        let cancel = AtomicBool::new(false);
        let kept = parse_openai_sse(
            Cursor::new(sse_stop),
            &|_| {},
            &|c| calls.lock().unwrap().push(c),
            &cancel,
        )
        .unwrap();
        assert_eq!(calls.lock().unwrap().len(), 1);
        assert_eq!(kept.tool_call_id.as_deref(), Some("c1"));
        assert!(kept.call_wire.is_some());

        let sse_done_only = "\
data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c2\",\"function\":{\"name\":\"set_timer\",\"arguments\":\"{\\\"seconds\\\":45}\"}}]}}]}\n\
data: [DONE]\n";
        let calls2 = Mutex::new(Vec::new());
        let kept2 = parse_openai_sse(
            Cursor::new(sse_done_only),
            &|_| {},
            &|c| calls2.lock().unwrap().push(c),
            &cancel,
        )
        .unwrap();
        assert_eq!(calls2.lock().unwrap().len(), 1);
        assert_eq!(kept2.tool_call_id.as_deref(), Some("c2"));
    }

    #[test]
    fn empty_history_turns_and_empty_user_with_image_are_skipped() {
        let dir = tempfile::tempdir().unwrap();
        let img = dir.path().join("pic.png");
        std::fs::write(&img, b"png").unwrap();

        let req = LlmRequest {
            system: None,
            history: vec![
                LlmTurn {
                    role: LlmRole::User,
                    text: "".to_string(),
                    tool: None,
                },
                LlmTurn {
                    role: LlmRole::Model,
                    text: "".to_string(),
                    tool: None,
                },
                LlmTurn {
                    role: LlmRole::User,
                    text: "hello".to_string(),
                    tool: None,
                },
            ],
            user: "".to_string(),
            max_tokens: 64,
            stop: vec![],
            temperature: 0.7,
            tools: vec![],
            callable_tools: vec![],
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: None,
            images: vec![img.to_string_lossy().to_string()],
            audio: Vec::new(),
            thinking_tokens: 0,
        };

        let anthropic = build_anthropic_request("claude-opus-5-5", &req, &[]).unwrap();
        let a_msgs = anthropic["messages"].as_array().unwrap();
        assert_eq!(a_msgs.len(), 2);
        assert_eq!(a_msgs[0]["content"][0]["text"], "hello");
        assert_eq!(a_msgs[1]["content"].as_array().unwrap().len(), 1);
        assert_eq!(a_msgs[1]["content"][0]["type"], "image");

        let openai = build_openai_request("qwen2.5-coder:7b", &req, &[]).unwrap();
        let o_msgs = openai["messages"].as_array().unwrap();
        assert_eq!(o_msgs.len(), 2);
        assert_eq!(o_msgs[0]["content"], "hello");
        assert_eq!(o_msgs[1]["content"].as_array().unwrap().len(), 1);
        assert_eq!(o_msgs[1]["content"][0]["type"], "image_url");
    }

    #[test]
    fn refuses_image_over_5mb() {
        let dir = tempfile::tempdir().unwrap();
        let big = dir.path().join("big.jpg");
        let f = std::fs::File::create(&big).unwrap();
        f.set_len(MAX_IMAGE_BYTES + 1).unwrap();

        let err = read_image_base64(big.to_str().unwrap()).unwrap_err();
        assert_eq!(err_msg(err), "Hosted model: image too large (max 5 MB)");
    }

    #[test]
    fn callable_tools_are_sent_as_tools() {
        let dup = sample_tool();
        let extra = nova_types::ToolSpec {
            name: "get_time".to_string(),
            description: "Current time".to_string(),
            params: vec![],
            direct_reply: false,
            direct_text: false,
        };
        let req = LlmRequest {
            system: Some("sys".to_string()),
            history: vec![],
            user: "hi".to_string(),
            max_tokens: 64,
            stop: vec![],
            temperature: 0.7,
            tools: vec![sample_tool()],
            callable_tools: vec![dup, extra],
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: None,
            images: vec![],
            audio: Vec::new(),
            thinking_tokens: 0,
        };

        let anthropic = build_anthropic_request("claude-opus-5-5", &req, &[]).unwrap();
        let a_names: Vec<&str> = anthropic["tools"]
            .as_array()
            .unwrap()
            .iter()
            .map(|t| t["name"].as_str().unwrap())
            .collect();
        assert_eq!(a_names, vec!["set_timer", "get_time"]);

        let openai = build_openai_request("qwen2.5-coder:7b", &req, &[]).unwrap();
        let o_names: Vec<&str> = openai["tools"]
            .as_array()
            .unwrap()
            .iter()
            .map(|t| t["function"]["name"].as_str().unwrap())
            .collect();
        assert_eq!(o_names, vec!["set_timer", "get_time"]);
    }
}

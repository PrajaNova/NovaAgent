use std::collections::{HashMap, HashSet};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

use nova_types::{ParamType, ToolCall, ToolSpec};
use serde_json::Value;

const OPEN: &str = "<tool_call>";
const CLOSE: &str = "</tool_call>";
const MAX_CALL_CHARS: usize = 4_000;

fn json_str(s: &str) -> String {
    serde_json::to_string(s).unwrap_or_else(|_| "\"\"".to_string())
}

/// Renders a `ToolSpec` in OpenAPI JSON form, preserving key order.
pub(crate) fn to_open_api_json(spec: &ToolSpec) -> String {
    let props = spec
        .params
        .iter()
        .map(|p| {
            let typ = if p.param_type == ParamType::Int {
                "integer"
            } else {
                "string"
            };
            let enum_part = if p.param_type == ParamType::Enum {
                let vals = p
                    .enum_values
                    .iter()
                    .map(|v| json_str(v))
                    .collect::<Vec<_>>()
                    .join(",");
                format!(",\"enum\":[{vals}]")
            } else {
                String::new()
            };
            format!(
                "{}:{{\"type\":\"{typ}\",\"description\":{}{enum_part}}}",
                json_str(&p.name),
                json_str(&p.description)
            )
        })
        .collect::<Vec<_>>()
        .join(",");

    let required = spec
        .params
        .iter()
        .filter(|p| p.required)
        .map(|p| json_str(&p.name))
        .collect::<Vec<_>>()
        .join(",");

    format!(
        "{{\"name\":{},\"description\":{},\"parameters\":{{\"type\":\"object\",\"properties\":{{{props}}},\"required\":[{required}]}}}}",
        json_str(&spec.name),
        json_str(&spec.description)
    )
}

/// Formats `call` as `<tool_call>\n{"name": ..., "arguments": {...}}\n</tool_call>`.
pub(crate) fn format_call(call: &ToolCall) -> String {
    let mut entries: Vec<(&String, &String)> = call.args.iter().collect();
    entries.sort_by(|a, b| a.0.cmp(b.0));
    let args = entries
        .into_iter()
        .map(|(k, v)| {
            let key = json_str(k);
            let val = if is_bare_scalar(v) {
                v.clone()
            } else {
                json_str(v)
            };
            format!("{key}: {val}")
        })
        .collect::<Vec<_>>()
        .join(", ");
    format!(
        "{OPEN}\n{{\"name\": {}, \"arguments\": {{{args}}}}}\n{CLOSE}",
        json_str(&call.tool)
    )
}

/// The call in a replayed model turn, or `None` when the turn is ordinary text.
pub(crate) fn parse_call_turn(text: &str) -> Option<ToolCall> {
    let t = text.trim();
    if !t.starts_with(OPEN) || !t.ends_with(CLOSE) {
        return None;
    }
    parse_call_json(&t[OPEN.len()..t.len() - CLOSE.len()])
}

fn parse_call_json(text: &str) -> Option<ToolCall> {
    let raw = text.trim();
    if raw.is_empty() || raw.chars().count() > MAX_CALL_CHARS {
        return None;
    }
    let Value::Object(obj) = serde_json::from_str::<Value>(raw).ok()? else {
        return None;
    };
    if obj.len() != 2 || !obj.contains_key("name") || !obj.contains_key("arguments") {
        return None;
    }
    if has_duplicate_keys(raw) {
        return None;
    }
    let Value::String(name) = obj.get("name")? else {
        return None;
    };
    if name.trim().is_empty() {
        return None;
    }
    let Value::Object(args) = obj.get("arguments")? else {
        return None;
    };
    let mut out = HashMap::with_capacity(args.len());
    for (k, v) in args {
        match v {
            Value::Null => continue,
            Value::String(s) => {
                out.insert(k.clone(), s.clone());
            }
            Value::Number(n) => {
                out.insert(k.clone(), n.to_string());
            }
            Value::Bool(b) => {
                out.insert(k.clone(), b.to_string());
            }
            Value::Array(_) | Value::Object(_) => return None,
        }
    }
    Some(ToolCall {
        tool: name.clone(),
        args: out,
    })
}

fn has_duplicate_keys(raw: &str) -> bool {
    let bytes = raw.as_bytes();
    let mut stack: Vec<Option<HashSet<String>>> = Vec::new();
    let mut expect_key = false;
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'{' => {
                stack.push(Some(HashSet::new()));
                expect_key = true;
            }
            b'[' => {
                stack.push(None);
                expect_key = false;
            }
            b'}' | b']' => {
                stack.pop();
                expect_key = false;
            }
            b',' => {
                expect_key = matches!(stack.last(), Some(Some(_)));
            }
            b'"' => {
                let Some(end) = string_end(bytes, i) else {
                    return false;
                };
                if expect_key {
                    let Ok(key) = serde_json::from_str::<String>(&raw[i..=end]) else {
                        return false;
                    };
                    if let Some(Some(keys)) = stack.last_mut() {
                        if !keys.insert(key) {
                            return true;
                        }
                    }
                    expect_key = false;
                }
                i = end;
            }
            _ => {}
        }
        i += 1;
    }
    false
}

fn string_end(bytes: &[u8], start: usize) -> Option<usize> {
    let mut i = start + 1;
    while i < bytes.len() {
        if bytes[i] == b'"' {
            return Some(i);
        }
        i += if bytes[i] == b'\\' { 2 } else { 1 };
    }
    None
}

fn is_bare_scalar(v: &str) -> bool {
    if v == "true" || v == "false" {
        return true;
    }
    let s = v.strip_prefix('-').unwrap_or(v);
    if s.is_empty() {
        return false;
    }
    let int_part = match s.split_once('.') {
        Some((i, f)) => {
            if f.is_empty() || !f.bytes().all(|b| b.is_ascii_digit()) {
                return false;
            }
            i
        }
        None => s,
    };
    if int_part == "0" {
        return true;
    }
    let mut bytes = int_part.bytes();
    matches!(bytes.next(), Some(b'1'..=b'9')) && bytes.all(|b| b.is_ascii_digit())
}

pub(crate) fn is_blocked_host(host: &str) -> bool {
    let h = host.trim().to_ascii_lowercase();
    let h = h.strip_prefix('[').unwrap_or(&h);
    let h = h.strip_suffix(']').unwrap_or(h);
    if h.is_empty() {
        return true;
    }
    if h == "localhost" || h.ends_with(".localhost") {
        return true;
    }
    if h.ends_with(".local") || h.ends_with(".internal") || h.ends_with(".lan") {
        return true;
    }
    if let Ok(ip) = h.parse::<IpAddr>() {
        return is_blocked_ip(ip);
    }
    if h == "::1" || h.starts_with("fc") || h.starts_with("fd") || h.starts_with("fe80") {
        return true;
    }
    !h.contains('.')
}

fn is_blocked_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_blocked_v4(v4),
        IpAddr::V6(v6) => is_blocked_v6(v6),
    }
}

fn is_blocked_v4(v4: Ipv4Addr) -> bool {
    let [a, b, _, _] = v4.octets();
    a == 127
        || a == 10
        || a == 0
        || (a == 169 && b == 254)
        || (a == 172 && (16..=31).contains(&b))
        || (a == 192 && b == 168)
}

fn is_blocked_v6(v6: Ipv6Addr) -> bool {
    if let Some(mapped) = v6.to_ipv4_mapped() {
        return is_blocked_v4(mapped);
    }
    let seg0 = v6.segments()[0];
    v6.is_loopback()
        || v6.is_unspecified()
        || (seg0 & 0xfe00) == 0xfc00
        || (seg0 & 0xffc0) == 0xfe80
}

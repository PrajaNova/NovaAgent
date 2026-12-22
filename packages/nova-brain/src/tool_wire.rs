use std::sync::LazyLock;

use nova_types::ToolCall;
use regex::Regex;

use crate::tool_call_parser;

const OPEN: &str = "<tool_call>";
const CLOSE: &str = "</tool_call>";

static BARE_NUMBER_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^-?(0|[1-9]\d*)(\.\d+)?$").expect("valid BARE_NUMBER_RE"));

/// Formats `call` as `<tool_call>\n{"name": ..., "arguments": {...}}\n</tool_call>`.
/// Numbers and booleans stay bare; everything else is a JSON string.
pub fn format_call(call: &ToolCall) -> String {
    let mut entries: Vec<(&String, &String)> = call.args.iter().collect();
    entries.sort_by(|a, b| a.0.cmp(b.0));
    let args = entries
        .into_iter()
        .map(|(k, v)| {
            let key = serde_json::to_string(k).unwrap_or_else(|_| "\"\"".to_string());
            let val = if is_bare_scalar(v) {
                v.clone()
            } else {
                serde_json::to_string(v).unwrap_or_else(|_| "\"\"".to_string())
            };
            format!("{key}: {val}")
        })
        .collect::<Vec<_>>()
        .join(", ");
    let tool = serde_json::to_string(&call.tool).unwrap_or_else(|_| "\"\"".to_string());
    format!("{OPEN}\n{{\"name\": {tool}, \"arguments\": {{{args}}}}}\n{CLOSE}")
}

/// The call in a replayed model turn, or `None` when the turn is ordinary text.
pub fn parse_call_turn(text: &str) -> Option<ToolCall> {
    let t = text.trim();
    if !t.starts_with(OPEN) || !t.ends_with(CLOSE) {
        return None;
    }
    tool_call_parser::parse(&t[OPEN.len()..t.len() - CLOSE.len()])
}

pub fn parse_call(body: &str) -> Option<ToolCall> {
    tool_call_parser::parse(body)
}

fn is_bare_scalar(v: &str) -> bool {
    v == "true" || v == "false" || BARE_NUMBER_RE.is_match(v)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    #[test]
    fn round_trips_call_through_wire_format() {
        let mut args = HashMap::new();
        args.insert("seconds".to_string(), "120".to_string());
        args.insert("loud".to_string(), "true".to_string());
        args.insert("label".to_string(), "tea".to_string());
        let call = ToolCall {
            tool: "set_timer".to_string(),
            args: args.clone(),
        };
        let wire = format_call(&call);
        assert_eq!(Some(call), parse_call_turn(&wire));
        assert_eq!(None, parse_call_turn("just talking"));
    }
}

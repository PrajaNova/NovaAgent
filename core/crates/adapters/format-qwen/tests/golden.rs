use std::collections::HashMap;
use std::fs;
use std::path::Path;

use format_qwen::QwenFormat;
use nova_ports::ChatFormat;
use nova_types::{LlmRequest, ToolCall};

fn fixture_dir() -> &'static Path {
    Path::new(concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures"))
}

fn load_request(name: &str) -> LlmRequest {
    let path = fixture_dir().join(format!("{name}.json"));
    let json = fs::read_to_string(&path)
        .unwrap_or_else(|e| panic!("failed to read {}: {e}", path.display()));
    serde_json::from_str(&json)
        .unwrap_or_else(|e| panic!("failed to parse {}: {e}", path.display()))
}

fn load_expected(name: &str) -> String {
    let path = fixture_dir().join(format!("{name}.txt"));
    fs::read_to_string(&path).unwrap_or_else(|e| panic!("failed to read {}: {e}", path.display()))
}

fn assert_matches_golden(name: &str) {
    let req = load_request(name);
    let expected = load_expected(name);
    let prompt = QwenFormat.render(&req);
    assert_eq!(QwenFormat.id(), "qwen3.5");
    assert_eq!(prompt.text, expected, "mismatch for fixture {name}");
    assert!(
        prompt.stop.iter().any(|s| s == "<|im_end|>"),
        "expected <|im_end|> in stop markers: {:?}",
        prompt.stop
    );
}

#[test]
fn renders_plain_chat() {
    assert_matches_golden("plain");
}

#[test]
fn renders_system_prompt() {
    assert_matches_golden("system");
}

#[test]
fn renders_tool_list() {
    assert_matches_golden("tools");
}

#[test]
fn renders_tool_call_and_result() {
    assert_matches_golden("tool_call");
    assert_matches_golden("tool_result");
}

#[test]
fn renders_thinking_off() {
    assert_matches_golden("thinking_off");
    assert_matches_golden("thinking_on");
}

#[test]
fn parse_extracts_tool_call() {
    let raw = "<think>\nI should set a timer.\n</think>\n\n<tool_call>\n{\"name\": \"set_timer\", \"arguments\": {\"seconds\": 60, \"label\": \"tea\"}}\n</tool_call>";
    let reply = QwenFormat.parse(raw);
    assert_eq!(reply.text, "");
    assert_eq!(reply.thinking, "I should set a timer.");
    assert_eq!(
        reply.tool_calls,
        vec![ToolCall {
            tool: "set_timer".to_string(),
            args: HashMap::from([
                ("seconds".to_string(), "60".to_string()),
                ("label".to_string(), "tea".to_string()),
            ]),
        }]
    );
}

#[test]
fn parse_strips_thinking() {
    let raw = "<think>\n17 * 20 = 340, 17 * 3 = 51, sum = 391.\n</think>\n\n391";
    let reply = QwenFormat.parse(raw);
    assert_eq!(reply.text, "391");
    assert_eq!(reply.thinking, "17 * 20 = 340, 17 * 3 = 51, sum = 391.");
    assert!(reply.tool_calls.is_empty());
}

#[test]
fn parse_plain_text_has_no_tool_calls() {
    let raw = "Hello! I am NovaAgent.";
    let reply = QwenFormat.parse(raw);
    assert_eq!(reply.text, "Hello! I am NovaAgent.");
    assert_eq!(reply.thinking, "");
    assert!(reply.tool_calls.is_empty());
}

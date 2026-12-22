use std::collections::{HashMap, HashSet};

use nova_types::ToolCall;
use serde_json::Value;

pub const MAX_CALL_CHARS: usize = 4_000;

/// Parses one Qwen tool call, the JSON inside `<tool_call>…</tool_call>`:
/// `{"name": "<tool>", "arguments": {<scalar args>}}`.
pub fn parse(text: &str) -> Option<ToolCall> {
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

/// True when any object in `raw` (already valid JSON) repeats a key, comparing decoded key text.
pub fn has_duplicate_keys(raw: &str) -> bool {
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

/// Hides tool-call markup from a streamed reply (fed after `ThinkFilter`), with state across chunks.
#[derive(Debug, Clone)]
pub struct ToolCallFilter {
    open: String,
    close: String,
    bare_json: bool,
    buf: String,
    started: bool,
    bare: bool,
    in_call: bool,
    call: Option<String>,
    saw_call: bool,
}

impl Default for ToolCallFilter {
    fn default() -> Self {
        Self::new("<tool_call>", "</tool_call>", true)
    }
}

impl ToolCallFilter {
    pub fn new(open: impl Into<String>, close: impl Into<String>, bare_json: bool) -> Self {
        Self {
            open: open.into(),
            close: close.into(),
            bare_json,
            buf: String::new(),
            started: false,
            bare: false,
            in_call: false,
            call: None,
            saw_call: false,
        }
    }

    pub fn call(&self) -> Option<&str> {
        self.call.as_deref()
    }

    pub fn saw_call(&self) -> bool {
        self.saw_call
    }

    pub fn feed(&mut self, chunk: &str) -> String {
        self.buf.push_str(chunk);
        let mut out = String::new();
        loop {
            if !self.started {
                let Some(first) = self.buf.chars().find(|c| !c.is_whitespace()) else {
                    break;
                };
                self.started = true;
                self.bare = self.bare_json && first == '{';
            }
            if self.bare {
                if self.buf.chars().count() > MAX_CALL_CHARS {
                    self.bare = false;
                } else {
                    break;
                }
            }
            if self.in_call {
                let Some(end) = self.buf.find(&self.close) else {
                    if self.buf.chars().count() > MAX_CALL_CHARS {
                        let keep_chars = self.close.chars().count();
                        let cut = self
                            .buf
                            .char_indices()
                            .rev()
                            .nth(keep_chars.saturating_sub(1))
                            .map(|(idx, _)| idx)
                            .unwrap_or(0);
                        self.buf.drain(..cut);
                    }
                    break;
                };
                if self.call.is_none() && self.buf[..end].chars().count() <= MAX_CALL_CHARS {
                    self.call = Some(self.buf[..end].trim().to_string());
                }
                self.buf.drain(..end + self.close.len());
                self.in_call = false;
                continue;
            }
            let open_idx = self.buf.find(&self.open);
            let stray_idx = self.buf.find(&self.close);
            match (stray_idx, open_idx) {
                (Some(stray), _) if open_idx.is_none_or(|open| stray < open) => {
                    if !self.saw_call {
                        out.push_str(&self.buf[..stray]);
                    }
                    self.buf.drain(..stray + self.close.len());
                }
                (_, Some(open)) => {
                    if !self.saw_call {
                        out.push_str(&self.buf[..open]);
                    }
                    self.buf.drain(..open + self.open.len());
                    self.in_call = true;
                    self.saw_call = true;
                }
                _ => {
                    let keep = self
                        .partial_suffix(&self.open)
                        .max(self.partial_suffix(&self.close));
                    let cut = self.buf.len() - keep;
                    if !self.saw_call {
                        out.push_str(&self.buf[..cut]);
                    }
                    self.buf.drain(..cut);
                    break;
                }
            }
        }
        out
    }

    pub fn flush(&mut self) -> String {
        let rest = std::mem::take(&mut self.buf);
        if self.in_call {
            String::new()
        } else if self.bare {
            self.bare = false;
            if parse(&rest).is_some() {
                self.call = Some(rest.trim().to_string());
                self.saw_call = true;
                String::new()
            } else if rest.contains("\"name\"") {
                self.saw_call = true;
                String::new()
            } else {
                rest
            }
        } else if self.saw_call {
            String::new()
        } else {
            rest
        }
    }

    fn partial_suffix(&self, tag: &str) -> usize {
        let max_n = tag.len().saturating_sub(1).min(self.buf.len());
        for n in (1..=max_n).rev() {
            if tag.is_char_boundary(n) && self.buf.as_bytes().ends_with(&tag.as_bytes()[..n]) {
                return n;
            }
        }
        0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn call(tool: &str, pairs: &[(&str, &str)]) -> ToolCall {
        ToolCall {
            tool: tool.to_string(),
            args: pairs
                .iter()
                .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
                .collect(),
        }
    }

    fn run_filter(chunks: &[&str]) -> (String, ToolCallFilter) {
        let mut f = ToolCallFilter::default();
        let mut out = String::new();
        for c in chunks {
            out.push_str(&f.feed(c));
        }
        out.push_str(&f.flush());
        (out, f)
    }

    #[test]
    fn parses_qwen_call_with_scalar_args() {
        assert_eq!(
            Some(call("set_alarm", &[("time", "07:30"), ("label", "gym")])),
            parse(r#"{"name": "set_alarm", "arguments": {"time": "07:30", "label": "gym"}}"#),
        );
        assert_eq!(
            Some(call("set_timer", &[("seconds", "60"), ("loud", "true")])),
            parse(r#"{"name":"set_timer","arguments":{"seconds":60,"loud":true}}"#),
        );
        assert_eq!(
            Some(call("list_notes", &[])),
            parse(r#"{"name":"list_notes","arguments":{"x":null}}"#),
        );
    }

    #[test]
    fn rejects_malformed_or_partial_json() {
        let bad = [
            r#"{"name": "set_alarm", "arguments": {"time": "07:30",}}"#,
            r#"{"name": "set_alarm", "arguments": {"time": "07:30"}"#,
            r#"{name: "set_alarm", arguments: {}}"#,
            r#"{"name": 'set_alarm', "arguments": {}}"#,
            r#"{"name": "set_alarm"}"#,
            r#"{"name": "", "arguments": {}}"#,
            r#"{"name": 5, "arguments": {}}"#,
            r#"{"name": "a", "arguments": []}"#,
            r#"{"name": "a", "arguments": {"x": {"y": 1}}}"#,
            r#"{"name": "a", "arguments": {"x": [1]}}"#,
            r#"{"name": "a", "arguments": {}, "extra": 1}"#,
            r#"[{"name": "a", "arguments": {}}]"#,
            r#"{"name": "a", "arguments": {}} trailing"#,
            "",
        ];
        for s in bad {
            assert_eq!(None, parse(s), "expected None for {s}");
        }
    }

    #[test]
    fn rejects_duplicate_keys_at_any_depth() {
        assert_eq!(
            None,
            parse(r#"{"name": "call", "name": "message", "arguments": {}}"#)
        );
        assert_eq!(
            None,
            parse(r#"{"name": "message", "arguments": {"who": "mom", "who": "boss"}}"#)
        );
        assert_eq!(
            None,
            parse(r#"{"name": "call", "arguments": {"who": "a", "who": "b"}}"#)
        );
        assert!(has_duplicate_keys(r#"{"a": [{"b": 1, "b": 2}]}"#));
        assert!(!has_duplicate_keys(
            r#"{"a": {"b": 1}, "b": {"a": 1}, "c": ["a", "a"]}"#
        ));
        assert!(!has_duplicate_keys(
            r#"{"a": "x\"y", "b": "{\"a\":1,\"a\":2}"}"#
        ));
    }

    #[test]
    fn rejects_oversized_calls() {
        let big = "x".repeat(MAX_CALL_CHARS);
        assert_eq!(
            None,
            parse(&format!(
                r#"{{"name": "note", "arguments": {{"text": "{big}"}}}}"#
            ))
        );
    }

    #[test]
    fn filter_hides_call_markup_split_across_chunks() {
        let (text, f) = run_filter(&[
            "Sure. <to",
            "ol_c",
            "all>\n{\"name\": \"list_notes\",",
            " \"arguments\": {}}\n</tool",
            "_call>",
        ]);
        assert_eq!("Sure. ", text);
        assert_eq!(Some(r#"{"name": "list_notes", "arguments": {}}"#), f.call());
        assert!(f.saw_call());
    }

    #[test]
    fn filter_holds_a_partial_opening_tag_then_releases_it_when_it_is_not_a_tag() {
        let mut f = ToolCallFilter::default();
        assert_eq!("a ", f.feed("a <tool"));
        assert_eq!("<tools are great", f.feed("s are great"));
        assert_eq!("", f.flush());
        assert!(!f.saw_call());
    }

    #[test]
    fn filter_hides_everything_after_a_call_and_unclosed_calls() {
        let (after, f1) =
            run_filter(&[r#"<tool_call>{"name":"a","arguments":{}}</tool_call> Done! Alarm set."#]);
        assert_eq!("", after);
        assert_eq!(Some(r#"{"name":"a","arguments":{}}"#), f1.call());

        let (unclosed, f2) = run_filter(&[r#"Ok <tool_call>{"name": "a", "argu"#]);
        assert_eq!("Ok ", unclosed);
        assert_eq!(None, f2.call());
        assert!(f2.saw_call());

        let (stray, _) = run_filter(&["hi</tool_call> there"]);
        assert_eq!("hi there", stray);
    }

    #[test]
    fn bare_json_reply_is_a_call_only_when_it_is_the_whole_reply() {
        let (text, f) = run_filter(&[r#"  {"name": "list_notes", "#, r#""arguments": {}}  "#]);
        assert_eq!("", text);
        assert_eq!(Some(r#"{"name": "list_notes", "arguments": {}}"#), f.call());

        let (plain, g) = run_filter(&[r#"{"a": 1} is JSON"#]);
        assert_eq!(r#"{"a": 1} is JSON"#, plain);
        assert_eq!(None, g.call());

        let (broken, h) = run_filter(&[r#"{"name": "call", "arguments": {"who": "#]);
        assert_eq!("", broken);
        assert_eq!(None, h.call());
        assert!(h.saw_call());

        let (prose, p) = run_filter(&[r#"Here: {"name": "call", "arguments": {}}"#]);
        assert_eq!(r#"Here: {"name": "call", "arguments": {}}"#, prose);
        assert_eq!(None, p.call());
    }
}

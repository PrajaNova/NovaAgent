pub mod think_filter;
pub mod tool_call_parser;

use std::fmt::Write as _;

use nova_ports::{ChatFormat, Prompt, Reply};
use nova_types::{LlmRequest, LlmRole, ParamType, ToolSpec};
use serde_json::{Map, Value};

use crate::think_filter::ThinkFilter;
use crate::tool_call_parser::ToolCallFilter;

const IM_START: &str = "<|im_start|>";
const IM_END: &str = "<|im_end|>";
const ENDOFTEXT: &str = "<|endoftext|>";
const TOOL_CALL_OPEN: &str = "<tool_call>";
const TOOL_CALL_CLOSE: &str = "</tool_call>";

const TOOLS_HEADER: &str = "\
# Tools

You have access to the following functions:

<tools>";

const TOOLS_FOOTER: &str = "\n</tools>\n\n\
If you choose to call a function ONLY reply in the following format with NO suffix:

<tool_call>
<function=example_function_name>
<parameter=example_parameter_1>
value_1
</parameter>
<parameter=example_parameter_2>
This is the value for the second parameter
that can span
multiple lines
</parameter>
</function>
</tool_call>

<IMPORTANT>
Reminder:
- Function calls MUST follow the specified format: an inner <function=...></function> block must be nested within <tool_call></tool_call> XML tags
- Required parameters MUST be specified
- You may provide optional reasoning for your function call in natural language BEFORE the function call, but NOT after
- If there is no function call available, answer the question like normal with your current knowledge and do not tell the user about function calls
</IMPORTANT>";

/// [`ChatFormat`] implementation matching the Qwen3.5 GGUF Jinja chat template.
#[derive(Debug, Default, Clone, Copy)]
pub struct QwenFormat;

enum Msg {
    User(String),
    Assistant {
        content: String,
        tool_calls: Vec<ParsedCall>,
    },
    Tool(String),
}

struct ParsedCall {
    name: String,
    arguments: Map<String, Value>,
}

impl ChatFormat for QwenFormat {
    fn id(&self) -> &'static str {
        "qwen3.5"
    }

    fn render(&self, req: &LlmRequest) -> Prompt {
        let mut out = String::new();
        let system = req
            .system
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty());

        if !req.tools.is_empty() {
            out.push_str(IM_START);
            out.push_str("system\n");
            out.push_str(TOOLS_HEADER);
            for tool in &req.tools {
                out.push('\n');
                out.push_str(&tool_to_openai_json(tool));
            }
            out.push_str(TOOLS_FOOTER);
            if let Some(sys) = system {
                out.push_str("\n\n");
                out.push_str(sys);
            }
            out.push_str(IM_END);
            out.push('\n');
        } else if let Some(sys) = system {
            let _ = writeln!(out, "{IM_START}system\n{sys}{IM_END}");
        }

        let messages = build_messages(req);
        let last_query_index = find_last_query_index(&messages);

        for (i, msg) in messages.iter().enumerate() {
            match msg {
                Msg::User(content) => {
                    let _ = writeln!(out, "{IM_START}user\n{}{IM_END}", content.trim());
                }
                Msg::Assistant {
                    content,
                    tool_calls,
                } => {
                    let (reasoning, body) = split_reasoning(content.trim());
                    let _ = writeln!(out, "{IM_START}assistant");
                    if i > last_query_index {
                        let _ = write!(out, "<think>\n{reasoning}\n</think>\n\n{body}");
                    } else {
                        out.push_str(body);
                    }
                    for (tc_idx, tc) in tool_calls.iter().enumerate() {
                        if tc_idx == 0 {
                            if !body.trim().is_empty() {
                                out.push_str("\n\n");
                            }
                        } else {
                            out.push('\n');
                        }
                        let _ = write!(out, "{TOOL_CALL_OPEN}\n<function={}>\n", tc.name);
                        for (k, v) in &tc.arguments {
                            let _ = writeln!(out, "<parameter={k}>\n{}\n</parameter>", arg_str(v));
                        }
                        out.push_str("</function>\n");
                        out.push_str(TOOL_CALL_CLOSE);
                    }
                    out.push_str(IM_END);
                    out.push('\n');
                }
                Msg::Tool(content) => {
                    if i == 0 || !matches!(messages[i - 1], Msg::Tool(_)) {
                        out.push_str(IM_START);
                        out.push_str("user");
                    }
                    let _ = write!(
                        out,
                        "\n<tool_response>\n{}\n</tool_response>",
                        content.trim()
                    );
                    if i + 1 == messages.len() || !matches!(messages[i + 1], Msg::Tool(_)) {
                        out.push_str(IM_END);
                        out.push('\n');
                    }
                }
            }
        }

        out.push_str(IM_START);
        out.push_str("assistant\n");
        if req.thinking_tokens > 0 {
            out.push_str("<think>\n");
        } else {
            out.push_str("<think>\n\n</think>\n\n");
        }

        let mut stop = vec![IM_END.to_string(), ENDOFTEXT.to_string()];
        for s in &req.stop {
            if !stop.contains(s) {
                stop.push(s.clone());
            }
        }

        Prompt { text: out, stop }
    }

    fn parse(&self, raw: &str) -> Reply {
        let mut think = ThinkFilter::default();
        let mut visible = think.feed(raw);
        visible.push_str(&think.flush());
        let thinking = think.take_thinking().trim().to_string();

        let mut call_filter = ToolCallFilter::default();
        let mut text = call_filter.feed(&visible);
        text.push_str(&call_filter.flush());

        let tool_calls = call_filter
            .call()
            .and_then(tool_call_parser::parse)
            .into_iter()
            .collect();

        Reply {
            text: text.trim().to_string(),
            thinking,
            tool_calls,
        }
    }
}

fn build_messages(req: &LlmRequest) -> Vec<Msg> {
    let mut messages = Vec::with_capacity(req.history.len() + 1);
    for turn in &req.history {
        match turn.role {
            LlmRole::User => {
                if turn.tool.is_some() {
                    messages.push(Msg::Tool(turn.text.clone()));
                } else {
                    messages.push(Msg::User(turn.text.clone()));
                }
            }
            LlmRole::Model => {
                if let Some(call) = parse_replayed_call(&turn.text) {
                    messages.push(Msg::Assistant {
                        content: String::new(),
                        tool_calls: vec![call],
                    });
                } else {
                    messages.push(Msg::Assistant {
                        content: turn.text.clone(),
                        tool_calls: Vec::new(),
                    });
                }
            }
        }
    }
    if req.user_tool.is_some() {
        messages.push(Msg::Tool(req.user.clone()));
    } else if !req.user.is_empty() {
        messages.push(Msg::User(req.user.clone()));
    }
    messages
}

fn find_last_query_index(messages: &[Msg]) -> usize {
    for (i, msg) in messages.iter().enumerate().rev() {
        if let Msg::User(content) = msg {
            let trimmed = content.trim();
            if !(trimmed.starts_with("<tool_response>") && trimmed.ends_with("</tool_response>")) {
                return i;
            }
        }
    }
    messages.len().saturating_sub(1)
}

fn split_reasoning(content: &str) -> (&str, &str) {
    if let Some((before, _)) = content.split_once("</think>") {
        let reasoning = before
            .trim_end_matches('\n')
            .rsplit("<think>")
            .next()
            .unwrap_or("")
            .trim_start_matches('\n')
            .trim();
        let body = content
            .rsplit("</think>")
            .next()
            .unwrap_or("")
            .trim_start_matches('\n');
        (reasoning, body)
    } else {
        ("", content)
    }
}

fn parse_replayed_call(text: &str) -> Option<ParsedCall> {
    let t = text.trim();
    let inner = t
        .strip_prefix(TOOL_CALL_OPEN)?
        .strip_suffix(TOOL_CALL_CLOSE)?
        .trim();
    let Value::Object(mut obj) = serde_json::from_str::<Value>(inner).ok()? else {
        return None;
    };
    if obj.len() != 2 {
        return None;
    }
    let Value::String(name) = obj.remove("name")? else {
        return None;
    };
    let Value::Object(arguments) = obj.remove("arguments")? else {
        return None;
    };
    Some(ParsedCall { name, arguments })
}

fn arg_str(value: &Value) -> String {
    match value {
        Value::String(s) => s.clone(),
        Value::Bool(true) => "True".to_string(),
        Value::Bool(false) => "False".to_string(),
        Value::Number(n) => n.to_string(),
        Value::Null => "None".to_string(),
        Value::Array(_) | Value::Object(_) => format_json_py(value),
    }
}

/// Formats a JSON value using Python `json.dumps(ensure_ascii=False)` spacing (`", "`, `": "`).
fn format_json_py(value: &Value) -> String {
    match value {
        Value::Null => "null".to_string(),
        Value::Bool(b) => b.to_string(),
        Value::Number(n) => n.to_string(),
        Value::String(s) => serde_json::to_string(s).unwrap_or_else(|_| "\"\"".to_string()),
        Value::Array(items) => {
            let inner = items
                .iter()
                .map(format_json_py)
                .collect::<Vec<_>>()
                .join(", ");
            format!("[{inner}]")
        }
        Value::Object(map) => {
            let inner = map
                .iter()
                .map(|(k, v)| {
                    let ks = serde_json::to_string(k).unwrap_or_else(|_| "\"\"".to_string());
                    format!("{ks}: {}", format_json_py(v))
                })
                .collect::<Vec<_>>()
                .join(", ");
            format!("{{{inner}}}")
        }
    }
}

fn json_str(s: &str) -> String {
    serde_json::to_string(s).unwrap_or_else(|_| "\"\"".to_string())
}

/// Renders a `ToolSpec` as OpenAI function JSON matching Python `json.dumps(ensure_ascii=False)`.
fn tool_to_openai_json(spec: &ToolSpec) -> String {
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
                    .join(", ");
                format!(", \"enum\": [{vals}]")
            } else {
                String::new()
            };
            format!(
                "{}: {{\"type\": \"{typ}\", \"description\": {}{enum_part}}}",
                json_str(&p.name),
                json_str(&p.description)
            )
        })
        .collect::<Vec<_>>()
        .join(", ");

    let required = spec
        .params
        .iter()
        .filter(|p| p.required)
        .map(|p| json_str(&p.name))
        .collect::<Vec<_>>()
        .join(", ");

    format!(
        "{{\"type\": \"function\", \"function\": {{\"name\": {}, \"description\": {}, \"parameters\": {{\"type\": \"object\", \"properties\": {{{props}}}, \"required\": [{required}]}}}}}}",
        json_str(&spec.name),
        json_str(&spec.description)
    )
}

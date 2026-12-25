use nova_types::{LlmRequest, LlmRole, ParamType, ToolSpec};
use serde_json::{json, Map, Value};

const CALL_OPEN: &str = "<tool_call>";
const CALL_CLOSE: &str = "</tool_call>";

/// Converts an [`LlmRequest`] into the OpenAI-compatible JSON payload expected by `nova_turn_begin`.
pub(crate) fn to_chat_json(req: &LlmRequest) -> Value {
    let mut messages = Vec::new();
    if let Some(sys) = req.system.as_deref() {
        let trimmed = sys.trim();
        if !trimmed.is_empty() {
            messages.push(json!({"role": "system", "content": trimmed}));
        }
    }

    let mut call_index = 0usize;
    let mut last_call_id: Option<String> = None;

    let tool_ref = tool_ref_enabled();
    let callable_names: Vec<&str> = req
        .callable_tools
        .iter()
        .map(|spec| spec.name.as_str())
        .collect();
    let callable_filter = tool_ref.then_some(callable_names.as_slice());

    for turn in &req.history {
        match turn.role {
            LlmRole::User => {
                if let Some(name) = turn.tool.as_deref() {
                    messages.push(tool_message(
                        last_call_id.as_deref(),
                        name,
                        &turn.text,
                        callable_filter,
                    ));
                } else {
                    messages.push(json!({"role": "user", "content": turn.text}));
                }
            }
            LlmRole::Model => {
                if let Some((name, args_json)) = parse_history_call(&turn.text) {
                    let id = format!("call_{call_index}");
                    call_index += 1;
                    last_call_id = Some(id.clone());
                    messages.push(json!({
                        "role": "assistant",
                        "content": "",
                        "tool_calls": [{
                            "id": id,
                            "type": "function",
                            "function": {
                                "name": name,
                                "arguments": args_json
                            }
                        }]
                    }));
                } else {
                    messages.push(json!({"role": "assistant", "content": turn.text}));
                }
            }
        }
    }

    if let Some(name) = req.user_tool.as_deref() {
        messages.push(tool_message(
            last_call_id.as_deref(),
            name,
            &req.user,
            callable_filter,
        ));
    } else if !req.user.is_empty() {
        messages.push(json!({"role": "user", "content": req.user}));
    }

    let tools: Vec<Value> = req.tools.iter().map(tool_to_json).collect();

    let mut out = json!({
        "messages": messages,
        "tools": tools,
        "enable_thinking": req.thinking_tokens > 0
    });
    if !req.callable_tools.is_empty() {
        let callable: Vec<Value> = req
            .callable_tools
            .iter()
            .map(|spec| {
                let mut tool = tool_to_json(spec);
                if tool_ref {
                    tool["function"]["defer_loading"] = Value::Bool(true);
                }
                tool
            })
            .collect();
        out["callable_tools"] = Value::Array(callable);
    }
    if req.call_only_callable {
        out["call_only_callable"] = Value::Bool(true);
        if req.require_callable_tool {
            out["tool_choice"] = Value::String("required".to_string());
        }
    }
    out
}

#[cfg(test)]
thread_local! {
    static TOOL_REF_OVERRIDE: std::cell::Cell<Option<bool>> = const { std::cell::Cell::new(None) };
}

fn tool_ref_enabled() -> bool {
    #[cfg(test)]
    if let Some(v) = TOOL_REF_OVERRIDE.with(std::cell::Cell::get) {
        return v;
    }
    !matches!(std::env::var("NOVA_TOOL_REF").as_deref(), Ok("0"))
}

fn tool_message(
    call_id: Option<&str>,
    name: &str,
    content: &str,
    callable_names: Option<&[&str]>,
) -> Value {
    let mut msg = json!({
        "role": "tool",
        "tool_call_id": call_id.unwrap_or(""),
        "name": name,
        "content": content
    });
    if name == "search_tools" {
        if let Some(parts) =
            callable_names.and_then(|names| search_tools_content_parts(content, names))
        {
            // Plain text stays in `content`; the shim swaps in `tool_ref_content` only when the
            // model template source contains `<additional_tools>`.
            msg["tool_ref_content"] = parts;
        }
    }
    msg
}

fn parse_call_line_name(line: &str) -> Option<&str> {
    let rest = line.strip_prefix("Best match: ").unwrap_or(line);
    let rest = rest.strip_prefix("Call ")?;
    let (name, _) = rest.split_once('(')?;
    if name.is_empty() || !name.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_') {
        return None;
    }
    Some(name)
}

/// Converts a `search_tools` result into LFM3 content parts when any `"Call name("` line names
/// a tool in `callable_names`; returns `None` when nothing matches so the text stays unchanged.
fn search_tools_content_parts(content: &str, callable_names: &[&str]) -> Option<Value> {
    if callable_names.is_empty() {
        return None;
    }
    let mut found: Vec<&str> = Vec::new();
    let mut kept_lines: Vec<&str> = Vec::new();
    for line in content.lines() {
        if let Some(name) = parse_call_line_name(line) {
            if callable_names.contains(&name) {
                if !found.contains(&name) {
                    found.push(name);
                }
                if let Some(at) = line.find("Installed app matching your search:") {
                    kept_lines.push(&line[at..]);
                }
                continue;
            }
        }
        kept_lines.push(line);
    }
    if found.is_empty() {
        return None;
    }
    let mut text_lines = Vec::with_capacity(kept_lines.len() + 1);
    text_lines.push(format!("Found: {}", found.join(", ")));
    text_lines.extend(kept_lines.iter().map(|line| line.to_string()));
    let mut parts = Vec::with_capacity(found.len() + 1);
    parts.push(json!({"type": "text", "text": text_lines.join("\n")}));
    for name in found {
        parts.push(json!({"type": "tool_reference", "name": name}));
    }
    Some(Value::Array(parts))
}

fn parse_history_call(text: &str) -> Option<(String, String)> {
    let trimmed = text.trim();
    if !trimmed.starts_with(CALL_OPEN) || !trimmed.ends_with(CALL_CLOSE) {
        return None;
    }
    let body = trimmed[CALL_OPEN.len()..trimmed.len() - CALL_CLOSE.len()].trim();
    let val: Value = serde_json::from_str(body).ok()?;
    let obj = val.as_object()?;
    let name = obj.get("name")?.as_str()?.to_string();
    let args = obj.get("arguments")?;
    if !args.is_object() {
        return None;
    }
    let args_json = serde_json::to_string(args).ok()?;
    Some((name, args_json))
}

fn tool_to_json(spec: &ToolSpec) -> Value {
    let mut properties = Map::new();
    let mut required = Vec::new();
    for param in &spec.params {
        let typ = match param.param_type {
            ParamType::Int => "integer",
            _ => "string",
        };
        let mut prop = Map::new();
        prop.insert("type".to_string(), Value::String(typ.to_string()));
        prop.insert(
            "description".to_string(),
            Value::String(param.description.clone()),
        );
        if param.param_type == ParamType::Enum {
            prop.insert("enum".to_string(), json!(param.enum_values));
        }
        properties.insert(param.name.clone(), Value::Object(prop));
        if param.required {
            required.push(Value::String(param.name.clone()));
        }
    }
    json!({
        "type": "function",
        "function": {
            "name": spec.name,
            "description": spec.description,
            "parameters": {
                "type": "object",
                "properties": properties,
                "required": required
            }
        }
    })
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use nova_types::{LlmRequest, LlmRole, LlmTurn, ParamSpec, ParamType, ToolSpec};
    use serde_json::json;

    fn base_req() -> LlmRequest {
        LlmRequest {
            system: None,
            history: vec![],
            user: String::new(),
            max_tokens: 128,
            stop: vec![],
            temperature: 0.0,
            tools: vec![],
            callable_tools: vec![],
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: None,
            images: vec![],
            thinking_tokens: 0,
        }
    }

    pub(crate) fn set_timer_spec() -> ToolSpec {
        ToolSpec {
            name: "set_timer".into(),
            description: "Set a countdown timer".into(),
            params: vec![
                ParamSpec {
                    name: "seconds".into(),
                    param_type: ParamType::Int,
                    description: "Duration in seconds".into(),
                    required: true,
                    enum_values: vec![],
                },
                ParamSpec {
                    name: "unit".into(),
                    param_type: ParamType::Enum,
                    description: "Unit".into(),
                    required: false,
                    enum_values: vec!["s".into(), "m".into()],
                },
                ParamSpec {
                    name: "label".into(),
                    param_type: ParamType::String,
                    description: "Optional label".into(),
                    required: false,
                    enum_values: vec![],
                },
            ],
            direct_reply: false,
            direct_text: false,
        }
    }

    #[test]
    fn system_and_user_become_messages() {
        let mut req = base_req();
        req.system = Some("S".into());
        req.user = "hi".into();
        let out = to_chat_json(&req);
        assert_eq!(
            out,
            json!({
                "messages": [
                    {"role": "system", "content": "S"},
                    {"role": "user", "content": "hi"}
                ],
                "tools": [],
                "enable_thinking": false
            })
        );
    }

    #[test]
    fn history_call_and_result_become_tool_messages() {
        let mut req = base_req();
        req.history = vec![
            LlmTurn {
                role: LlmRole::User,
                text: "set a tea timer".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::Model,
                text: "<tool_call>\n{\"name\": \"set_timer\", \"arguments\": {\"seconds\": 60}}\n</tool_call>".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::User,
                text: "Timer set".into(),
                tool: Some("set_timer".into()),
            },
        ];
        let out = to_chat_json(&req);
        let msgs = out["messages"].as_array().unwrap();
        assert_eq!(msgs.len(), 3);
        assert_eq!(
            msgs[1],
            json!({
                "role": "assistant",
                "content": "",
                "tool_calls": [{
                    "id": "call_0",
                    "type": "function",
                    "function": {
                        "name": "set_timer",
                        "arguments": "{\"seconds\":60}"
                    }
                }]
            })
        );
        assert_eq!(
            msgs[2],
            json!({
                "role": "tool",
                "tool_call_id": "call_0",
                "name": "set_timer",
                "content": "Timer set"
            })
        );
    }

    #[test]
    fn user_tool_is_final_tool_message() {
        let mut req = base_req();
        req.history = vec![LlmTurn {
            role: LlmRole::Model,
            text: "<tool_call>\n{\"name\": \"x\", \"arguments\": {}}\n</tool_call>".into(),
            tool: None,
        }];
        req.user_tool = Some("x".into());
        req.user = "Done".into();
        let out = to_chat_json(&req);
        let msgs = out["messages"].as_array().unwrap();
        assert_eq!(
            msgs.last().unwrap(),
            &json!({
                "role": "tool",
                "tool_call_id": "call_0",
                "name": "x",
                "content": "Done"
            })
        );
    }

    #[test]
    fn model_text_turn_stays_text() {
        let mut req = base_req();
        req.history = vec![LlmTurn {
            role: LlmRole::Model,
            text: "Hello there".into(),
            tool: None,
        }];
        let out = to_chat_json(&req);
        assert_eq!(
            out["messages"][0],
            json!({"role": "assistant", "content": "Hello there"})
        );
    }

    #[test]
    fn tool_spec_becomes_openai_function() {
        let mut req = base_req();
        req.tools = vec![set_timer_spec()];
        let out = to_chat_json(&req);
        let params = &out["tools"][0]["function"]["parameters"];
        assert_eq!(
            params,
            &json!({
                "type": "object",
                "properties": {
                    "seconds": {"type": "integer", "description": "Duration in seconds"},
                    "unit": {"type": "string", "description": "Unit", "enum": ["s", "m"]},
                    "label": {"type": "string", "description": "Optional label"}
                },
                "required": ["seconds"]
            })
        );
        let keys: Vec<&str> = params["properties"]
            .as_object()
            .unwrap()
            .keys()
            .map(String::as_str)
            .collect();
        assert_eq!(keys, vec!["seconds", "unit", "label"]);
    }

    #[test]
    fn thinking_follows_thinking_tokens() {
        let mut req = base_req();
        req.thinking_tokens = 100;
        assert_eq!(to_chat_json(&req)["enable_thinking"], json!(true));
    }

    #[test]
    fn callable_tools_serialized_only_when_present() {
        let _on = ToolRefGuard::set(Some(true));
        let empty = to_chat_json(&base_req());
        assert!(
            empty.get("callable_tools").is_none(),
            "empty callable_tools should be omitted: {empty}"
        );

        let mut req = base_req();
        req.callable_tools = vec![set_timer_spec()];
        let out = to_chat_json(&req);
        assert_eq!(out["tools"], json!([]));
        let callable = out["callable_tools"].as_array().expect("callable_tools");
        assert_eq!(callable.len(), 1);
        assert_eq!(callable[0]["function"]["name"], json!("set_timer"));
        assert_eq!(callable[0]["function"]["defer_loading"], json!(true));
    }

    struct ToolRefGuard;
    impl ToolRefGuard {
        fn set(val: Option<bool>) -> Self {
            TOOL_REF_OVERRIDE.with(|c| c.set(val));
            Self
        }
    }
    impl Drop for ToolRefGuard {
        fn drop(&mut self) {
            TOOL_REF_OVERRIDE.with(|c| c.set(None));
        }
    }

    #[test]
    fn tool_ref_defaults_on_keeps_plain_content_and_respects_disable() {
        let mut req = base_req();
        req.history = vec![
            LlmTurn {
                role: LlmRole::User,
                text: "set a timer".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::Model,
                text: "<tool_call>\n{\"name\": \"search_tools\", \"arguments\": {\"query\": \"timer\"}}\n</tool_call>".into(),
                tool: None,
            },
        ];
        req.user_tool = Some("search_tools".into());
        let plain =
            "Best match: Call set_timer(seconds: integer, required): Set a countdown timer.";
        req.user = plain.into();
        req.callable_tools = vec![set_timer_spec()];

        // Default (NOVA_TOOL_REF unset) is on.
        {
            let _default = ToolRefGuard::set(None);
            let out = to_chat_json(&req);
            assert_eq!(
                out["callable_tools"][0]["function"]["defer_loading"],
                json!(true)
            );
            let last = out["messages"].as_array().unwrap().last().unwrap();
            assert_eq!(last["content"], json!(plain));
            assert_eq!(
                last["tool_ref_content"],
                json!([
                    {"type": "text", "text": "Found: set_timer"},
                    {"type": "tool_reference", "name": "set_timer"}
                ])
            );
        }

        // Disabled (NOVA_TOOL_REF=0) omits both defer_loading and tool_ref_content.
        {
            let _off = ToolRefGuard::set(Some(false));
            let out = to_chat_json(&req);
            assert!(out["callable_tools"][0]["function"]
                .get("defer_loading")
                .is_none());
            let last = out["messages"].as_array().unwrap().last().unwrap();
            assert_eq!(last["content"], json!(plain));
            assert!(last.get("tool_ref_content").is_none());
        }
    }

    #[test]
    fn search_tools_parts_replaces_callable_call_lines_with_tool_references() {
        let content = "\
Best match: Call set_timer(seconds: integer, required): Set a countdown timer.
Call clock(action: string, required): Manage alarms and timers.
Call other_tool(x: string): Not currently callable.
Skill routines (read with skill_read, only for tasks with several steps): Multi-step routines.";
        let parts = search_tools_content_parts(content, &["set_timer", "clock"])
            .expect("expected parts conversion");
        assert_eq!(
            parts,
            json!([
                {
                    "type": "text",
                    "text": "Found: set_timer, clock\nCall other_tool(x: string): Not currently callable.\nSkill routines (read with skill_read, only for tasks with several steps): Multi-step routines."
                },
                {"type": "tool_reference", "name": "set_timer"},
                {"type": "tool_reference", "name": "clock"}
            ])
        );

        // No matching callable tool (or plain non-signature lines) leaves content untouched.
        assert_eq!(search_tools_content_parts(content, &["unknown"]), None);
        assert_eq!(search_tools_content_parts(content, &[]), None);
        assert_eq!(
            search_tools_content_parts("Call set_timer: Set a timer (seconds).", &["set_timer"]),
            None
        );
    }
}

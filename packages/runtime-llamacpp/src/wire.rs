use serde_json::{json, Value};

/// Formats a parsed tool call as the brain's internal `<tool_call>` wire block.
/// Returns `None` if `arguments` is not a JSON object (blank string means `{}`).
#[allow(dead_code)]
pub(crate) fn call_to_wire(name: &str, arguments: &str) -> Option<String> {
    let args: Value = if arguments.trim().is_empty() {
        json!({})
    } else {
        serde_json::from_str(arguments).ok()?
    };
    if !args.is_object() {
        return None;
    }
    let payload = json!({"name": name, "arguments": args});
    Some(format!("<tool_call>\n{payload}\n</tool_call>"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::{json, Value};

    #[test]
    fn call_to_wire_round_trips() {
        let wire = call_to_wire("set_timer", r#"{"seconds":60,"label":"tea"}"#).unwrap();
        assert!(wire.starts_with("<tool_call>\n"));
        assert!(wire.ends_with("\n</tool_call>"));
        let inner = &wire["<tool_call>\n".len()..wire.len() - "\n</tool_call>".len()];
        let parsed: Value = serde_json::from_str(inner).unwrap();
        assert_eq!(
            parsed,
            json!({"name": "set_timer", "arguments": {"seconds": 60, "label": "tea"}})
        );
    }

    #[test]
    fn empty_arguments_is_empty_object() {
        let wire = call_to_wire("get_time", "").unwrap();
        let inner = &wire["<tool_call>\n".len()..wire.len() - "\n</tool_call>".len()];
        let parsed: Value = serde_json::from_str(inner).unwrap();
        assert_eq!(parsed, json!({"name": "get_time", "arguments": {}}));
    }

    #[test]
    fn non_object_arguments_is_none() {
        assert_eq!(call_to_wire("x", "[1]"), None);
    }
}

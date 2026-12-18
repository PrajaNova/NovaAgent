use nova_types::{ParamType, ToolSpec};

fn json_str(s: &str) -> String {
    serde_json::to_string(s).unwrap_or_else(|_| "\"\"".to_string())
}

/// Renders a `ToolSpec` in OpenAPI JSON form for LiteRT-LM, preserving key order.
pub fn to_open_api_json(spec: &ToolSpec) -> String {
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

#[cfg(test)]
mod tests {
    use super::*;
    use nova_types::{ParamSpec, Risk};

    #[test]
    fn describes_timer_with_integer_and_required_seconds() {
        let timer = ToolSpec {
            name: "set_timer".to_string(),
            description: "Set a countdown timer.".to_string(),
            params: vec![
                ParamSpec {
                    name: "seconds".to_string(),
                    param_type: ParamType::Int,
                    description: "Duration in seconds".to_string(),
                    required: true,
                    enum_values: vec![],
                },
                ParamSpec {
                    name: "label".to_string(),
                    param_type: ParamType::String,
                    description: "Optional label".to_string(),
                    required: false,
                    enum_values: vec![],
                },
            ],
            risk: Risk::Safe,
            direct_reply: false,
            direct_text: false,
        };
        let json = to_open_api_json(&timer);
        assert!(json.contains(r#""seconds":{"type":"integer""#), "{json}");
        assert!(json.contains(r#""required":["seconds"]"#), "{json}");
    }

    #[test]
    fn enum_values_are_listed() {
        let media = ToolSpec {
            name: "media".to_string(),
            description: "Control playback.".to_string(),
            params: vec![ParamSpec {
                name: "action".to_string(),
                param_type: ParamType::Enum,
                description: "Playback action".to_string(),
                required: true,
                enum_values: vec![
                    "play".to_string(),
                    "pause".to_string(),
                    "next".to_string(),
                    "previous".to_string(),
                ],
            }],
            risk: Risk::Safe,
            direct_reply: false,
            direct_text: false,
        };
        let json = to_open_api_json(&media);
        assert!(
            json.contains(r#""enum":["play","pause","next","previous"]"#),
            "{json}"
        );
    }
}

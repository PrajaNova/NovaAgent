use nova_types::{ParamSpec, ParamType, ToolCall, ToolSpec};

/// Returns `None` if `call` is valid against `specs`, otherwise the error message.
pub fn validate(specs: &[ToolSpec], call: &ToolCall) -> Option<String> {
    let Some(spec) = specs.iter().find(|s| s.name == call.tool) else {
        return Some(format!("Unknown tool: {}", call.tool));
    };
    for key in call.args.keys() {
        if !spec.params.iter().any(|p| p.name == *key) {
            return Some(format!("Unknown parameter '{key}' for {}", spec.name));
        }
    }
    for p in &spec.params {
        let Some(value) = call.args.get(&p.name) else {
            if p.required {
                return Some(format!(
                    "Missing required parameter '{}' for {}",
                    p.name, spec.name
                ));
            }
            continue;
        };
        if spec.name == "youtube"
            && p.name == "query"
            && call
                .args
                .get("action")
                .is_some_and(|a| !a.trim().eq_ignore_ascii_case("search"))
        {
            continue;
        }
        if let Some(err) = check_value(p, value) {
            return Some(err);
        }
    }
    None
}

/// Drops blank optional parameters and normalizes enum values (trimmed and lowercased) for a known tool.
pub fn normalize(specs: &[ToolSpec], call: &ToolCall) -> ToolCall {
    let Some(spec) = specs.iter().find(|s| s.name == call.tool) else {
        return call.clone();
    };
    let args = call
        .args
        .iter()
        .filter_map(|(k, v)| {
            let param = spec.params.iter().find(|p| p.name == *k);
            if param.is_some_and(|p| !p.required) && v.trim().is_empty() {
                return None;
            }
            let normalized = if param.is_some_and(|p| p.param_type == ParamType::Enum) {
                v.trim().to_lowercase()
            } else {
                v.clone()
            };
            Some((k.clone(), normalized))
        })
        .collect();
    ToolCall {
        tool: call.tool.clone(),
        args,
    }
}

pub(crate) fn is_valid_param(p: &ParamSpec, value: &str) -> bool {
    check_value(p, value).is_none()
}

fn check_value(p: &ParamSpec, value: &str) -> Option<String> {
    match p.param_type {
        ParamType::String => {
            if value.trim().is_empty() {
                Some(format!("Parameter '{}' is empty", p.name))
            } else {
                None
            }
        }
        ParamType::Int => {
            if !value.is_empty()
                && value.bytes().all(|b| b.is_ascii_digit())
                && value.parse::<i32>().is_ok()
            {
                None
            } else {
                Some(format!(
                    "Parameter '{}' must be a non-negative integer",
                    p.name
                ))
            }
        }
        ParamType::TimeHhmm => {
            if is_valid_time_hhmm(value) {
                None
            } else {
                Some(format!(
                    "Parameter '{}' must be HH:mm (00:00-23:59)",
                    p.name
                ))
            }
        }
        ParamType::Datetime => {
            if is_valid_local_datetime(value) {
                None
            } else {
                Some(format!("Parameter '{}' must be yyyy-MM-ddTHH:mm", p.name))
            }
        }
        ParamType::Enum => {
            let trimmed = value.trim().to_lowercase();
            if p.enum_values.iter().any(|e| e.to_lowercase() == trimmed) {
                None
            } else {
                Some(format!(
                    "Parameter '{}' must be one of {}",
                    p.name,
                    p.enum_values.join(", ")
                ))
            }
        }
    }
}

fn parse_u32_exact(bytes: &[u8]) -> Option<u32> {
    if bytes.is_empty() || !bytes.iter().all(u8::is_ascii_digit) {
        return None;
    }
    std::str::from_utf8(bytes).ok()?.parse::<u32>().ok()
}

fn is_valid_time_hhmm(s: &str) -> bool {
    let b = s.as_bytes();
    if b.len() != 5 || b[2] != b':' {
        return false;
    }
    let Some(hh) = parse_u32_exact(&b[0..2]) else {
        return false;
    };
    let Some(mm) = parse_u32_exact(&b[3..5]) else {
        return false;
    };
    hh <= 23 && mm <= 59
}

fn max_day_in_month(year: u32, month: u32) -> u32 {
    match month {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        2 => {
            let is_leap =
                year.is_multiple_of(4) && (!year.is_multiple_of(100) || year.is_multiple_of(400));
            if is_leap {
                29
            } else {
                28
            }
        }
        _ => 0,
    }
}

/// Matches `java.time.LocalDateTime.parse` for `yyyy-MM-ddTHH:mm[:ss[.fraction]]`.
fn is_valid_local_datetime(s: &str) -> bool {
    let b = s.as_bytes();
    if b.len() < 16 {
        return false;
    }
    if b[4] != b'-' || b[7] != b'-' || !matches!(b[10], b'T' | b't') || b[13] != b':' {
        return false;
    }
    let (Some(year), Some(month), Some(day), Some(hour), Some(minute)) = (
        parse_u32_exact(&b[0..4]),
        parse_u32_exact(&b[5..7]),
        parse_u32_exact(&b[8..10]),
        parse_u32_exact(&b[11..13]),
        parse_u32_exact(&b[14..16]),
    ) else {
        return false;
    };
    if !(1..=12).contains(&month) || !(1..=max_day_in_month(year, month)).contains(&day) {
        return false;
    }
    if hour > 23 || minute > 59 {
        return false;
    }
    let rest = &b[16..];
    if rest.is_empty() {
        return true;
    }
    if rest.len() < 3 || rest[0] != b':' {
        return false;
    }
    let Some(second) = parse_u32_exact(&rest[1..3]) else {
        return false;
    };
    if second > 59 {
        return false;
    }
    let frac = &rest[3..];
    if frac.is_empty() {
        return true;
    }
    frac[0] == b'.'
        && (1..=9).contains(&(frac.len() - 1))
        && frac[1..].iter().all(u8::is_ascii_digit)
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use crate::tool_specs::all_specs;

    use super::*;

    fn call(tool: &str, pairs: &[(&str, &str)]) -> ToolCall {
        ToolCall {
            tool: tool.to_string(),
            args: pairs
                .iter()
                .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
                .collect::<HashMap<_, _>>(),
        }
    }

    #[test]
    fn has_39_unique_tools() {
        let specs = all_specs();
        assert_eq!(specs.len(), 39);
        let names: std::collections::HashSet<&str> =
            specs.iter().map(|s| s.name.as_str()).collect();
        assert_eq!(names.len(), 39);
    }

    #[test]
    fn model_sees_22_unique_tools() {
        let specs = crate::tool_specs::model_specs();
        let names: std::collections::HashSet<&str> =
            specs.iter().map(|s| s.name.as_str()).collect();
        assert_eq!(specs.len(), 22, "{names:?}");
        assert_eq!(names.len(), 22);
        for merged in crate::merged_tools::MERGED_TOOLS {
            let spec = specs.iter().find(|s| s.name == *merged).unwrap();
            let action = &spec.params[0];
            assert_eq!(action.name, "action", "{merged}");
            assert!(action.required, "{merged}");
            assert_eq!(action.param_type, ParamType::Enum, "{merged}");
        }
    }

    #[test]
    fn find_files_needs_no_query_and_knows_screenshots() {
        let specs = all_specs();
        assert_eq!(
            validate(&specs, &call("find_files", &[("kind", "screenshot")])),
            None
        );
        assert_eq!(validate(&specs, &call("find_files", &[])), None);
        assert_eq!(
            validate(
                &specs,
                &call("open_file", &[("path", "/storage/emulated/0/DCIM/a.jpg")])
            ),
            None
        );
    }

    #[test]
    fn valid_timer() {
        let specs = all_specs();
        assert_eq!(
            validate(&specs, &call("set_timer", &[("seconds", "600")])),
            None
        );
    }

    #[test]
    fn rejects_unknown_tool() {
        let specs = all_specs();
        assert!(validate(&specs, &call("hack", &[])).is_some());
    }

    #[test]
    fn rejects_missing_required() {
        let specs = all_specs();
        assert!(validate(&specs, &call("message", &[("who", "mom")])).is_some());
    }

    #[test]
    fn rejects_bad_time() {
        let specs = all_specs();
        assert!(validate(&specs, &call("set_alarm", &[("time", "25:00")])).is_some());
    }

    #[test]
    fn rejects_unknown_param() {
        let specs = all_specs();
        assert!(validate(&specs, &call("note", &[("text", "x"), ("evil", "y")])).is_some());
    }

    #[test]
    fn enum_case_insensitive_normalize() {
        let specs = all_specs();
        let n = normalize(&specs, &call("media", &[("action", "PAUSE")]));
        assert_eq!(n.args.get("action").map(String::as_str), Some("pause"));
    }

    #[test]
    fn blank_optional_param_is_dropped() {
        let specs = all_specs();
        let n = normalize(
            &specs,
            &call(
                "whatsapp",
                &[("action", "send"), ("contact", "  "), ("text", "hi")],
            ),
        );
        assert!(!n.args.contains_key("contact"));
        assert_eq!(validate(&specs, &n), None);
    }

    #[test]
    fn blank_required_param_still_fails() {
        let specs = all_specs();
        let n = normalize(&specs, &call("note", &[("text", "  ")]));
        assert_eq!(
            validate(&specs, &n),
            Some("Parameter 'text' is empty".to_string())
        );
    }

    #[test]
    fn valid_time_and_bounds() {
        let specs = all_specs();
        assert_eq!(
            validate(&specs, &call("set_alarm", &[("time", "00:00")])),
            None
        );
        assert_eq!(
            validate(
                &specs,
                &call("set_alarm", &[("time", "23:59"), ("label", "x")])
            ),
            None
        );
        assert!(validate(&specs, &call("set_alarm", &[("time", "7:5")])).is_some());
        assert!(validate(&specs, &call("set_alarm", &[("time", "12:60")])).is_some());
    }

    #[test]
    fn int_must_be_non_negative_integer() {
        let specs = all_specs();
        assert_eq!(
            validate(&specs, &call("set_timer", &[("seconds", "0")])),
            None
        );
        assert!(validate(&specs, &call("set_timer", &[("seconds", "-5")])).is_some());
        assert!(validate(&specs, &call("set_timer", &[("seconds", "1.5")])).is_some());
        assert!(validate(&specs, &call("delete_note", &[("id", "abc")])).is_some());
    }

    #[test]
    fn datetime_accepts_minutes_seconds_and_fraction() {
        let specs = all_specs();
        assert_eq!(
            validate(
                &specs,
                &call("remind", &[("text", "x"), ("at", "2026-12-14T09:30")])
            ),
            None
        );
        assert_eq!(
            validate(
                &specs,
                &call("remind", &[("text", "x"), ("at", "2026-12-14T09:30:15")])
            ),
            None
        );
        assert_eq!(
            validate(
                &specs,
                &call(
                    "remind",
                    &[("text", "x"), ("at", "2026-12-14T09:30:15.123456789")]
                )
            ),
            None
        );
        assert_eq!(
            validate(
                &specs,
                &call("remind", &[("text", "x"), ("at", "2024-02-29T09:30")])
            ),
            None
        );
        assert!(validate(
            &specs,
            &call("remind", &[("text", "x"), ("at", "2026-02-29T09:30")])
        )
        .is_some());
        assert!(validate(
            &specs,
            &call("remind", &[("text", "x"), ("at", "tomorrow")])
        )
        .is_some());
        assert!(validate(
            &specs,
            &call("remind", &[("text", "x"), ("at", "2026-13-40T09:30")])
        )
        .is_some());
        assert!(validate(
            &specs,
            &call("remind", &[("text", "x"), ("at", "2026-12-14T09:30.")])
        )
        .is_some());
        assert!(validate(
            &specs,
            &call("remind", &[("text", "x"), ("at", "2026-12-14T09:30.123")])
        )
        .is_some());
        assert!(validate(
            &specs,
            &call(
                "remind",
                &[("text", "x"), ("at", "2026-12-14T09:30:15.1234567890")]
            )
        )
        .is_some());
    }

    #[test]
    fn youtube_allows_empty_query_and_zero_index_except_search() {
        let specs = all_specs();
        for action in ["list", "play", "resume", "pause", "back"] {
            assert_eq!(
                validate(
                    &specs,
                    &call(
                        "youtube",
                        &[("action", action), ("query", ""), ("index", "0")]
                    )
                ),
                None,
                "action {action} should pass with empty query and index 0"
            );
        }
        assert_eq!(
            validate(
                &specs,
                &call(
                    "youtube",
                    &[("action", "pause"), ("query", "pause"), ("index", "0")]
                )
            ),
            None
        );
        assert!(validate(
            &specs,
            &call(
                "youtube",
                &[("action", "search"), ("query", ""), ("index", "0")]
            )
        )
        .is_some());
        assert!(validate(
            &specs,
            &call(
                "youtube",
                &[("action", "dislike"), ("query", ""), ("index", "1")]
            )
        )
        .is_some());
    }

    #[test]
    fn enum_rejects_outside_list() {
        let specs = all_specs();
        assert!(validate(&specs, &call("media", &[("action", "explode")])).is_some());
        assert_eq!(
            validate(&specs, &call("media", &[("action", "NEXT")])),
            None
        );
    }

    #[test]
    fn optional_params_may_be_omitted() {
        let specs = all_specs();
        assert_eq!(
            validate(&specs, &call("navigate", &[("destination", "home")])),
            None
        );
        assert_eq!(validate(&specs, &call("list_notes", &[])), None);
    }

    #[test]
    fn phone_tool_schemas() {
        let specs = all_specs();
        assert_eq!(
            validate(&specs, &call("find_files", &[("query", "invoice")])),
            None
        );
        assert_eq!(
            validate(
                &specs,
                &call(
                    "find_files",
                    &[("query", "x"), ("folder", "Download"), ("kind", "PDF")]
                )
            ),
            None
        );
        assert!(validate(
            &specs,
            &call("find_files", &[("query", "x"), ("folder", "Android")])
        )
        .is_some());
        assert!(validate(
            &specs,
            &call("find_files", &[("query", "x"), ("kind", "exe")])
        )
        .is_some());
        assert_eq!(validate(&specs, &call("find_files", &[])), None);
        assert_eq!(
            validate(
                &specs,
                &call("read_file", &[("path", "/sdcard/Download/a.txt")])
            ),
            None
        );
        assert!(validate(&specs, &call("read_file", &[("path", " ")])).is_some());
        assert_eq!(validate(&specs, &call("device_info", &[])), None);
        assert!(validate(&specs, &call("device_info", &[("x", "y")])).is_some());
        assert_eq!(
            validate(
                &specs,
                &call("toggle", &[("setting", "wifi"), ("on", "true")])
            ),
            None
        );
        assert_eq!(
            validate(
                &specs,
                &call("toggle", &[("setting", "MOBILE_DATA"), ("on", "False")])
            ),
            None
        );
        assert!(validate(
            &specs,
            &call("toggle", &[("setting", "airplane"), ("on", "true")])
        )
        .is_some());
        assert!(validate(
            &specs,
            &call("toggle", &[("setting", "wifi"), ("on", "yes please")])
        )
        .is_some());
        assert!(validate(&specs, &call("toggle", &[("setting", "wifi")])).is_some());
    }
}

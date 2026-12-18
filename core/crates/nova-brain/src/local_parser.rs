use std::collections::HashMap;
use std::sync::LazyLock;

use nova_types::{AppSearchItem, ParamSpec, ParamType, ToolCall, ToolSpec};
use regex::{Captures, Regex};

use crate::app_search;
use crate::prompts::parse_iso_local_datetime;

const PAGES: &str = "wifi|wi-fi|bluetooth|display|battery|sound|apps|notifications|location|data";
const TIME: &str = r"(\d{1,2})(?::(\d{2}))?\s*(am|pm)?";
const DUR: &str = r"((?:\d+\s*(?:hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\s*)+)";

static WS: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s+").expect("valid WS"));
static AND: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)\s+and\s+").expect("valid AND"));

static SETTINGS: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(&format!(r"(?i)^(?:open\s+)?({PAGES})\s+settings?$")).unwrap());
static MEDIA: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)^(play|resume|pause|stop|next|skip|previous|prev)(?:\s+(?:the\s+)?(?:music|song|track|media))?$").unwrap()
});
static FLASH_A: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)^(?:turn\s+)?(flashlight|torch)\s+(on|off)$").unwrap());
static FLASH_B: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)^turn\s+(on|off)\s+(?:the\s+)?(?:flashlight|torch)$").unwrap()
});
static TIMER_A: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(&format!(
        r"(?i)^(?:set\s+)?(?:a\s+)?timer(?:\s+for)?\s+{DUR}$"
    ))
    .unwrap()
});
static TIMER_B: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(&format!(r"(?i)^set\s+(?:a\s+)?{DUR}\s*timer$")).unwrap());
static DUR_PART: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)(\d+)\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\s*").unwrap()
});
static ALARM_A: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(&format!(
        r"(?i)^(?:set\s+)?(?:an?\s+)?alarm(?:\s+(?:for|at))?\s+{TIME}$"
    ))
    .unwrap()
});
static ALARM_B: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(&format!(r"(?i)^wake\s+me(?:\s+up)?\s+(?:at|by)\s+{TIME}$")).unwrap()
});
static CALL: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)^(?:call|dial|phone)\s+(.+)$").unwrap());
static MESSAGE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)^(?:text|message|sms)\s+(\S+)\s+(.+)$").unwrap());
static NOTE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)^note[:\s]\s*(.+)$").unwrap());
static SEARCH: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)^(?:search(?:\s+for)?|google)\s+(.+)$").unwrap());
static NAVIGATE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)^(?:navigate(?:\s+to)?|directions\s+to|take\s+me\s+to)\s+(.+)$").unwrap()
});
static OPEN: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)^(?:open|launch|start)\s+(.+)$").unwrap());
static TIME_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^([01]\d|2[0-3]):[0-5]\d$").unwrap());

/// No-AI command grammar. Returns `None` when the input is not recognised or any call is invalid.
pub fn parse(
    input: &str,
    now_iso: &str,
    apps: &[AppSearchItem],
    specs: &[ToolSpec],
) -> Option<Vec<ToolCall>> {
    let text = WS.replace_all(input.trim(), " ").into_owned();
    if text.is_empty() {
        return None;
    }
    if let Some(calls) = parse_one(&text, now_iso, apps, specs) {
        return Some(calls);
    }
    let parts: Vec<&str> = AND.split(&text).collect();
    if parts.len() < 2 {
        return None;
    }
    let mut out = Vec::new();
    for part in parts {
        out.extend(parse_one(part.trim(), now_iso, apps, specs)?);
    }
    if !out.is_empty() && out.iter().all(|c| validate_call(c, specs)) {
        Some(out)
    } else {
        None
    }
}

fn parse_one(
    text: &str,
    now_iso: &str,
    apps: &[AppSearchItem],
    specs: &[ToolSpec],
) -> Option<Vec<ToolCall>> {
    let candidates: Option<Vec<ToolCall>> = if let Some(c) = SETTINGS.captures(text) {
        Some(one(
            "open_settings",
            &[("page", &c[1].to_lowercase().replace("wi-fi", "wifi"))],
        ))
    } else if let Some(c) = MEDIA.captures(text) {
        let w = c[1].to_lowercase();
        let action = match w.as_str() {
            "play" | "resume" => "play",
            "pause" | "stop" => "pause",
            "next" | "skip" => "next",
            _ => "previous",
        };
        Some(one("media", &[("action", action)]))
    } else if let Some(c) = FLASH_A.captures(text) {
        Some(one("flashlight", &[("state", &c[2].to_lowercase())]))
    } else if let Some(c) = FLASH_B.captures(text) {
        Some(one("flashlight", &[("state", &c[1].to_lowercase())]))
    } else if let Some(c) = TIMER_A.captures(text) {
        duration(&c[1])
    } else if let Some(c) = TIMER_B.captures(text) {
        duration(&c[1])
    } else if let Some(c) = ALARM_A.captures(text) {
        alarm(&c, now_iso, false)
    } else if let Some(c) = ALARM_B.captures(text) {
        alarm(&c, now_iso, true)
    } else if let Some(c) = CALL.captures(text) {
        Some(one("phone_call", &[("who", c[1].trim())]))
    } else if let Some(c) = MESSAGE.captures(text) {
        Some(one("message", &[("who", &c[1]), ("text", c[2].trim())]))
    } else if let Some(c) = NOTE.captures(text) {
        Some(one("note", &[("text", c[1].trim())]))
    } else if let Some(c) = SEARCH.captures(text) {
        Some(one("web_search", &[("query", c[1].trim())]))
    } else if let Some(c) = NAVIGATE.captures(text) {
        Some(one("navigate", &[("destination", c[1].trim())]))
    } else if let Some(c) = OPEN.captures(text) {
        open_app(&c[1], apps)
    } else {
        None
    };

    if let Some(calls) = candidates {
        if calls.iter().all(|c| validate_call(c, specs)) {
            return Some(calls);
        }
    }
    bare_app(text, apps).filter(|calls| calls.iter().all(|c| validate_call(c, specs)))
}

fn bare_app(name: &str, apps: &[AppSearchItem]) -> Option<Vec<ToolCall>> {
    let top = app_search::filter(name, apps).into_iter().next()?;
    (top.tier == app_search::EXACT).then(|| one("open_app", &[("name", &top.label)]))
}

fn open_app(name: &str, apps: &[AppSearchItem]) -> Option<Vec<ToolCall>> {
    let top = app_search::filter(name, apps).into_iter().next()?;
    (top.tier <= app_search::PREFIX).then(|| one("open_app", &[("name", &top.label)]))
}

fn duration(s: &str) -> Option<Vec<ToolCall>> {
    let mut total: i64 = 0;
    let mut pos = 0;
    for caps in DUR_PART.captures_iter(s) {
        let m = caps.get(0)?;
        if m.start() != pos {
            return None;
        }
        pos = m.end();
        let n: i64 = caps[1].parse().ok()?;
        let unit: i64 = match caps[2].chars().next()?.to_ascii_lowercase() {
            'h' => 3600,
            'm' => 60,
            _ => 1,
        };
        total = total.checked_add(n.checked_mul(unit)?)?;
        if total > i32::MAX as i64 {
            return None;
        }
    }
    if pos != s.len() || total <= 0 {
        return None;
    }
    Some(one("set_timer", &[("seconds", &total.to_string())]))
}

fn alarm(caps: &Captures<'_>, now_iso: &str, wake_me: bool) -> Option<Vec<ToolCall>> {
    let mut h: u32 = caps.get(1)?.as_str().parse().ok()?;
    let min: u32 = caps
        .get(2)
        .map(|m| m.as_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("0")
        .parse()
        .ok()?;
    let ap = caps
        .get(3)
        .map(|m| m.as_str().to_lowercase())
        .unwrap_or_default();
    if min > 59 {
        return None;
    }
    if !ap.is_empty() {
        if !(1..=12).contains(&h) {
            return None;
        }
        h = (h % 12) + if ap == "pm" { 12 } else { 0 };
    } else if h > 23 {
        return None;
    } else if (1..=12).contains(&h) && !wake_me {
        let (_, _, _, now_h, now_m) = parse_iso_local_datetime(now_iso)?;
        let am_h = h % 12;
        let pm_h = am_h + 12;
        let am_key = next_occurrence_key(now_h, now_m, am_h, min);
        let pm_key = next_occurrence_key(now_h, now_m, pm_h, min);
        h = if pm_key < am_key { pm_h } else { am_h };
    } else if h == 12 && wake_me {
        h = 0;
    }
    Some(one("set_alarm", &[("time", &format!("{h:02}:{min:02}"))]))
}

fn next_occurrence_key(now_h: u32, now_m: u32, h: u32, m: u32) -> (u8, u32, u32) {
    let day_offset = if (h, m) > (now_h, now_m) { 0 } else { 1 };
    (day_offset, h, m)
}

fn one(tool: &str, pairs: &[(&str, &str)]) -> Vec<ToolCall> {
    let mut args = HashMap::with_capacity(pairs.len());
    for (k, v) in pairs {
        args.insert((*k).to_string(), (*v).to_string());
    }
    vec![ToolCall {
        tool: tool.to_string(),
        args,
    }]
}

fn validate_call(call: &ToolCall, specs: &[ToolSpec]) -> bool {
    let Some(spec) = specs.iter().find(|s| s.name == call.tool) else {
        return false;
    };
    for key in call.args.keys() {
        if !spec.params.iter().any(|p| &p.name == key) {
            return false;
        }
    }
    for p in &spec.params {
        match call.args.get(&p.name) {
            None => {
                if p.required {
                    return false;
                }
            }
            Some(value) => {
                if !check_value(p, value) {
                    return false;
                }
            }
        }
    }
    true
}

fn check_value(p: &ParamSpec, value: &str) -> bool {
    match p.param_type {
        ParamType::String => !value.trim().is_empty(),
        ParamType::Int => {
            !value.is_empty()
                && value.chars().all(|c| c.is_ascii_digit())
                && value.parse::<i32>().is_ok()
        }
        ParamType::TimeHhmm => TIME_RE.is_match(value),
        ParamType::Datetime => parse_iso_local_datetime(value).is_some(),
        ParamType::Enum => p
            .enum_values
            .iter()
            .any(|v| v.eq_ignore_ascii_case(value.trim())),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use nova_types::Risk;

    fn param(name: &str, param_type: ParamType, required: bool, enum_values: &[&str]) -> ParamSpec {
        ParamSpec {
            name: name.to_string(),
            param_type,
            description: String::new(),
            required,
            enum_values: enum_values.iter().map(|s| (*s).to_string()).collect(),
        }
    }

    fn spec(name: &str, params: Vec<ParamSpec>) -> ToolSpec {
        ToolSpec {
            name: name.to_string(),
            description: String::new(),
            params,
            risk: Risk::Safe,
            direct_reply: false,
            direct_text: false,
        }
    }

    fn test_specs() -> Vec<ToolSpec> {
        vec![
            spec(
                "open_app",
                vec![param("name", ParamType::String, true, &[])],
            ),
            spec(
                "open_settings",
                vec![param(
                    "page",
                    ParamType::Enum,
                    true,
                    &[
                        "wifi",
                        "bluetooth",
                        "display",
                        "battery",
                        "sound",
                        "apps",
                        "notifications",
                        "location",
                        "data",
                    ],
                )],
            ),
            spec(
                "media",
                vec![param(
                    "action",
                    ParamType::Enum,
                    true,
                    &["play", "pause", "next", "previous"],
                )],
            ),
            spec(
                "flashlight",
                vec![param("state", ParamType::Enum, true, &["on", "off"])],
            ),
            spec(
                "set_timer",
                vec![
                    param("seconds", ParamType::Int, true, &[]),
                    param("label", ParamType::String, false, &[]),
                ],
            ),
            spec(
                "set_alarm",
                vec![
                    param("time", ParamType::TimeHhmm, true, &[]),
                    param("label", ParamType::String, false, &[]),
                ],
            ),
            spec(
                "phone_call",
                vec![param("who", ParamType::String, true, &[])],
            ),
            spec(
                "message",
                vec![
                    param("who", ParamType::String, true, &[]),
                    param("text", ParamType::String, true, &[]),
                ],
            ),
            spec("note", vec![param("text", ParamType::String, true, &[])]),
            spec(
                "web_search",
                vec![param("query", ParamType::String, true, &[])],
            ),
            spec(
                "navigate",
                vec![param("destination", ParamType::String, true, &[])],
            ),
        ]
    }

    fn test_apps() -> Vec<AppSearchItem> {
        vec![
            ("Spotify", "com.spotify", false),
            ("Maps", "com.maps", false),
            ("Phone", "com.phone", false),
            ("Gmail", "com.gmail", true),
            ("Gmail", "com.gmail", false),
        ]
        .into_iter()
        .map(|(label, pkg, work)| AppSearchItem {
            id: format!("{pkg}/Main#{}", if work { 10 } else { 0 }),
            label: label.to_string(),
            search_key: app_search::normalize(label),
            is_work: work,
        })
        .collect()
    }

    fn c(tool: &str, pairs: &[(&str, &str)]) -> Vec<ToolCall> {
        one(tool, pairs)
    }

    #[test]
    fn table() {
        let now = "2026-12-14T09:00";
        let apps = test_apps();
        let specs = test_specs();
        let cases: Vec<(&str, Option<Vec<ToolCall>>)> = vec![
            ("open spotify", Some(c("open_app", &[("name", "Spotify")]))),
            ("Spotify", Some(c("open_app", &[("name", "Spotify")]))),
            ("launch spot", Some(c("open_app", &[("name", "Spotify")]))),
            ("open gmail", Some(c("open_app", &[("name", "Gmail")]))),
            ("call mom", Some(c("phone_call", &[("who", "mom")]))),
            (
                "text riya i'm late and sorry",
                Some(c(
                    "message",
                    &[("who", "riya"), ("text", "i'm late and sorry")],
                )),
            ),
            (
                "message +919876543210 hi",
                Some(c("message", &[("who", "+919876543210"), ("text", "hi")])),
            ),
            ("timer 10 min", Some(c("set_timer", &[("seconds", "600")]))),
            (
                "set a timer for 10 minutes",
                Some(c("set_timer", &[("seconds", "600")])),
            ),
            ("timer 90 sec", Some(c("set_timer", &[("seconds", "90")]))),
            (
                "timer 1 hr 30 min",
                Some(c("set_timer", &[("seconds", "5400")])),
            ),
            ("alarm 7am", Some(c("set_alarm", &[("time", "07:00")]))),
            ("wake me at 7", Some(c("set_alarm", &[("time", "07:00")]))),
            ("alarm 6:45 pm", Some(c("set_alarm", &[("time", "18:45")]))),
            ("alarm 12am", Some(c("set_alarm", &[("time", "00:00")]))),
            ("alarm 12pm", Some(c("set_alarm", &[("time", "12:00")]))),
            ("alarm 18:30", Some(c("set_alarm", &[("time", "18:30")]))),
            ("alarm 25:00", None),
            ("play", Some(c("media", &[("action", "play")]))),
            ("pause", Some(c("media", &[("action", "pause")]))),
            ("next", Some(c("media", &[("action", "next")]))),
            ("previous song", Some(c("media", &[("action", "previous")]))),
            ("flashlight on", Some(c("flashlight", &[("state", "on")]))),
            ("torch off", Some(c("flashlight", &[("state", "off")]))),
            ("note Buy Milk", Some(c("note", &[("text", "Buy Milk")]))),
            (
                "search kotlin flows",
                Some(c("web_search", &[("query", "kotlin flows")])),
            ),
            (
                "google weather delhi",
                Some(c("web_search", &[("query", "weather delhi")])),
            ),
            (
                "navigate to office",
                Some(c("navigate", &[("destination", "office")])),
            ),
            (
                "directions to airport",
                Some(c("navigate", &[("destination", "airport")])),
            ),
            (
                "wifi settings",
                Some(c("open_settings", &[("page", "wifi")])),
            ),
            (
                "battery settings",
                Some(c("open_settings", &[("page", "battery")])),
            ),
            (
                "set a 5 min timer and play music",
                Some(vec![
                    ToolCall {
                        tool: "set_timer".to_string(),
                        args: HashMap::from([("seconds".to_string(), "300".to_string())]),
                    },
                    ToolCall {
                        tool: "media".to_string(),
                        args: HashMap::from([("action".to_string(), "play".to_string())]),
                    },
                ]),
            ),
            ("what's the capital of peru", None),
            ("open nonexistentapp", None),
            ("", None),
            ("timer 0 sec", None),
            ("play and nonsense", None),
        ];
        for (input, expected) in cases {
            assert_eq!(expected, parse(input, now, &apps, &specs), "input={input}");
        }
    }

    #[test]
    fn ambiguous_alarms_use_now() {
        let apps = test_apps();
        let specs = test_specs();
        let at =
            |hhmm: &str, input: &str| parse(input, &format!("2026-12-14T{hhmm}"), &apps, &specs);
        let seven = Some(c("set_alarm", &[("time", "07:00")]));
        let nineteen = Some(c("set_alarm", &[("time", "19:00")]));
        assert_eq!(seven, at("06:00", "alarm 7"));
        assert_eq!(nineteen, at("09:00", "alarm 7"));
        assert_eq!(nineteen, at("14:00", "alarm 7"));
        assert_eq!(seven, at("21:00", "alarm 7"));
        assert_eq!(
            Some(c("set_alarm", &[("time", "00:00")])),
            at("14:00", "alarm 12")
        );
        assert_eq!(
            Some(c("set_alarm", &[("time", "18:45")])),
            at("14:00", "set an alarm for 6:45")
        );
        assert_eq!(seven, at("14:00", "wake me at 7"));
        assert_eq!(seven, at("21:00", "wake me up at 7"));
        assert_eq!(
            Some(c("set_alarm", &[("time", "00:00")])),
            at("14:00", "alarm 0")
        );
        assert_eq!(
            Some(c("set_alarm", &[("time", "13:00")])),
            at("14:00", "alarm 13")
        );
    }

    #[test]
    fn invalid_times_and_huge_timers() {
        let apps = test_apps();
        let specs = test_specs();
        for i in [
            "alarm 7:60",
            "alarm 0am",
            "alarm 13pm",
            "timer 99999999999999999999 hr",
            "timer 9999999999 hr",
        ] {
            assert_eq!(None, parse(i, "2026-12-14T09:00", &apps, &specs), "{i}");
        }
    }
}

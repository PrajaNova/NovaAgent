//! The model sees 23 tools. Seven of them take an `action` and stand for older tools
//! (`clock` alarm is `set_alarm`, and so on). Hosts and `nova-policy` only know the older tools,
//! so every call is turned back with [`to_exec`] before policy, time parsing or the host see it.

use std::collections::HashMap;
use std::sync::LazyLock;

use nova_types::{ToolCall, ToolSpec};

use regex::Regex;

use crate::{tool_specs, when_args};

/// A digit duration in the user's message: "10 minutes", "10-minute", "10min", "1.5 hours".
/// Decimals are matched so "1.5 hours" never reads as "5 hours".
static DIGIT_DURATION: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
        r"(?i)\b(\d+(?:[.,]\d+)?)\s*-?\s*(secs?|seconds?|s|mins?|minutes?|m|hrs?|hours?|h)\b",
    )
    .expect("valid DIGIT_DURATION")
});
/// A duration in words: "two hours", "thirty-minute", "half an hour", "an hour", "a minute".
static WORD_DURATION: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
        r"(?i)\b(?:an?|half|quarter|couple|few|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|hundred)(?:\s*-?\s*(?:an?|of\s+an?))?\s*-?\s*(?:secs?|seconds?|mins?|minutes?|hrs?|hours?)\b",
    )
    .expect("valid WORD_DURATION")
});

/// Merged tool names the model sees.
pub const MERGED_TOOLS: &[&str] = &[
    "clock",
    "calendar",
    "notes",
    "files",
    "maps",
    "web",
    "phone_settings",
];

/// Host tools the model is never offered: `screen_confirm` is only called by the host's screen
/// task (`PhoneBrain` asks it to approve a risky tap), never by the model.
pub const HOST_ONLY: &[&str] = &["screen_confirm"];

/// One merged `tool` + `action` and the older tool it runs as.
pub(crate) struct Route {
    pub(crate) tool: &'static str,
    pub(crate) action: &'static str,
    pub(crate) exec: &'static str,
    /// `(merged param, old param)`; merged params not listed here are dropped.
    pub(crate) args: &'static [(&'static str, &'static str)],
    /// `(old param, value)` added to the old call.
    pub(crate) fixed: &'static [(&'static str, &'static str)],
}

const fn r(
    tool: &'static str,
    action: &'static str,
    exec: &'static str,
    args: &'static [(&'static str, &'static str)],
    fixed: &'static [(&'static str, &'static str)],
) -> Route {
    Route {
        tool,
        action,
        exec,
        args,
        fixed,
    }
}

const FIND_ARGS: &[(&str, &str)] = &[
    ("query", "query"),
    ("folder", "folder"),
    ("kind", "kind"),
    ("period", "period"),
    ("date", "date"),
    ("limit", "limit"),
    ("showing", "showing"),
];
const DELETE_FILES_ARGS: &[(&str, &str)] = &[
    ("query", "query"),
    ("folder", "folder"),
    ("kind", "kind"),
    ("period", "period"),
    ("date", "date"),
];
const ROUTE_ARGS: &[(&str, &str)] = &[("destination", "destination"), ("mode", "mode")];
const LEVEL_ARGS: &[(&str, &str)] = &[("level", "level"), ("stream", "stream")];

/// Every merged action, in the order of each tool's `action` enum.
pub(crate) const ROUTES: &[Route] = &[
    r(
        "clock",
        "alarm",
        "set_alarm",
        &[("time", "time"), ("text", "label")],
        &[],
    ),
    r(
        "clock",
        "timer",
        "set_timer",
        &[("seconds", "seconds"), ("text", "label")],
        &[],
    ),
    r(
        "clock",
        "reminder",
        "remind",
        &[("text", "text"), ("time", "at")],
        &[],
    ),
    r(
        "calendar",
        "add",
        "add_event",
        &[
            ("title", "title"),
            ("start", "start"),
            ("end", "end"),
            ("location", "location"),
        ],
        &[],
    ),
    r(
        "calendar",
        "read",
        "read_calendar",
        &[("range", "range")],
        &[],
    ),
    r("notes", "save", "note", &[("text", "text")], &[]),
    r("notes", "list", "list_notes", &[], &[]),
    r("notes", "delete", "delete_note", &[("id", "id")], &[]),
    r("files", "find", "find_files", FIND_ARGS, &[]),
    r("files", "read", "read_file", &[("path", "path")], &[]),
    r("files", "open", "open_file", &[("path", "path")], &[]),
    r(
        "files",
        "create",
        "create_file",
        &[("name", "name"), ("format", "kind"), ("content", "content")],
        &[],
    ),
    r("files", "delete", "delete_files", DELETE_FILES_ARGS, &[]),
    r("maps", "show", "navigate", ROUTE_ARGS, &[]),
    r("maps", "routes", "compare_routes", ROUTE_ARGS, &[]),
    r("web", "search", "web_search", &[("query", "query")], &[]),
    r("web", "read_page", "fetch_page", &[("url", "url")], &[]),
    r(
        "phone_settings",
        "flashlight_on",
        "flashlight",
        &[],
        &[("state", "on")],
    ),
    r(
        "phone_settings",
        "flashlight_off",
        "flashlight",
        &[],
        &[("state", "off")],
    ),
    r(
        "phone_settings",
        "brightness_up",
        "display_sound",
        LEVEL_ARGS,
        &[("action", "brightness_up")],
    ),
    r(
        "phone_settings",
        "brightness_down",
        "display_sound",
        LEVEL_ARGS,
        &[("action", "brightness_down")],
    ),
    r(
        "phone_settings",
        "brightness_set",
        "display_sound",
        LEVEL_ARGS,
        &[("action", "brightness_set")],
    ),
    r(
        "phone_settings",
        "volume_up",
        "display_sound",
        LEVEL_ARGS,
        &[("action", "volume_up")],
    ),
    r(
        "phone_settings",
        "volume_down",
        "display_sound",
        LEVEL_ARGS,
        &[("action", "volume_down")],
    ),
    r(
        "phone_settings",
        "volume_set",
        "display_sound",
        LEVEL_ARGS,
        &[("action", "volume_set")],
    ),
    r(
        "phone_settings",
        "mute",
        "display_sound",
        LEVEL_ARGS,
        &[("action", "mute")],
    ),
    r(
        "phone_settings",
        "turn_on",
        "toggle",
        &[("setting", "setting")],
        &[("on", "true")],
    ),
    r(
        "phone_settings",
        "turn_off",
        "toggle",
        &[("setting", "setting")],
        &[("on", "false")],
    ),
    r(
        "phone_settings",
        "open_page",
        "open_settings",
        &[("page", "page")],
        &[],
    ),
    r("phone_settings", "info", "device_info", &[], &[]),
];

fn route_of(call: &ToolCall) -> Option<&'static Route> {
    if !MERGED_TOOLS.contains(&call.tool.as_str()) {
        return None;
    }
    let action = call.args.get("action")?.trim().to_ascii_lowercase();
    ROUTES
        .iter()
        .find(|r| r.tool == call.tool && r.action == action)
}

/// True for an old tool that stands behind a merged tool (`set_alarm`, `toggle`, ...).
pub fn is_exec_tool(name: &str) -> bool {
    ROUTES.iter().any(|r| r.exec == name)
}

/// The merged tool an older tool belongs to, e.g. `clock` for `set_alarm`.
pub fn merged_name_of(exec: &str) -> Option<&'static str> {
    ROUTES.iter().find(|r| r.exec == exec).map(|r| r.tool)
}

/// Returns the older tool's call for a merged call; any other call comes back unchanged
/// (also a merged call with a missing or unknown action, which validation then rejects).
pub fn to_exec(call: &ToolCall) -> ToolCall {
    let Some(route) = route_of(call) else {
        return call.clone();
    };
    let mut args: HashMap<String, String> = route
        .args
        .iter()
        .filter_map(|(m, o)| call.args.get(*m).map(|v| ((*o).to_string(), v.clone())))
        .collect();
    for (o, v) in route.fixed {
        args.insert((*o).to_string(), (*v).to_string());
    }
    ToolCall {
        tool: route.exec.to_string(),
        args,
    }
}

/// Merged actions that delete: they keep every key the model wrote, so a filter they don't use
/// is refused (by validation or [`unused_key_error`]) instead of being dropped, which would
/// delete a wider set.
const DESTRUCTIVE: &[(&str, &str)] = &[("files", "delete"), ("notes", "delete")];

fn is_destructive(route: &Route) -> bool {
    DESTRUCTIVE
        .iter()
        .any(|(t, a)| route.tool == *t && route.action == *a)
}

/// Filler `who` values the model writes for broad `notifications` lookups (`summary`, `read`,
/// `suggest`). Never applied to `reply`, where an unmatched person must fail.
const NOTIF_WHO_FILLER: &[&str] = &[
    "me",
    "my",
    "mine",
    "i",
    "you",
    "all",
    "everyone",
    "anyone",
    "everything",
    "notification",
    "notifications",
    "alert",
    "alerts",
    "message",
    "messages",
    "unread",
    "new",
    "latest",
    "recent",
    "app",
    "apps",
    "phone",
    "him",
    "her",
    "them",
];

fn alnum_words(s: &str) -> impl Iterator<Item = String> + '_ {
    s.split(|c: char| !c.is_alphanumeric())
        .filter(|w| !w.is_empty())
        .map(str::to_lowercase)
}

/// Turns the shapes small models often write into the merged call they mean, before validation:
/// `phone_settings turn_on/turn_off` with `setting` flashlight or torch is `flashlight_on/off`,
/// a `clock timer` with a `time` duration ("90s", "1h30m"; a bare number in the unit `input`
/// names, else minutes) gets `seconds`, and `files find/delete` takes `name` as `query`. An alias
/// only fills a key the model left out. For `notifications` `summary`/`read`/`suggest`, drops a
/// filler `who` or one with no word in `input`. Other calls that are not a known merged action
/// come back unchanged.
pub fn accept_shapes(call: &ToolCall, input: &str) -> ToolCall {
    if call.tool == "notifications" {
        let action = call
            .args
            .get("action")
            .map(|a| a.trim().to_ascii_lowercase());
        if matches!(action.as_deref(), Some("summary" | "read" | "suggest")) {
            if let Some(who) = call.args.get("who") {
                let lowered = who.trim().to_lowercase();
                let is_filler = NOTIF_WHO_FILLER.contains(&lowered.as_str());
                let in_input = if is_filler {
                    false
                } else {
                    let input_words: Vec<String> = alnum_words(input).collect();
                    alnum_words(who).any(|w| input_words.contains(&w))
                };
                if is_filler || !in_input {
                    let mut out = call.clone();
                    out.args.remove("who");
                    return out;
                }
            }
        }
        return call.clone();
    }
    let Some(route) = route_of(call) else {
        return call.clone();
    };
    let mut route = route;
    let mut args = call.args.clone();
    let missing = |args: &HashMap<String, String>, key: &str| {
        args.get(key).is_none_or(|v| v.trim().is_empty())
    };
    match (route.tool, route.action) {
        ("phone_settings", "turn_on" | "turn_off") => {
            let setting = args
                .get("setting")
                .map(|v| v.trim().to_ascii_lowercase())
                .unwrap_or_default();
            if matches!(setting.as_str(), "flashlight" | "torch") {
                let action = if route.action == "turn_on" {
                    "flashlight_on"
                } else {
                    "flashlight_off"
                };
                if let Some(r) = ROUTES
                    .iter()
                    .find(|r| r.tool == "phone_settings" && r.action == action)
                {
                    route = r;
                    args.insert("action".to_string(), action.to_string());
                }
            }
        }
        ("clock", "timer") if missing(&args, "seconds") => {
            if let Some(secs) = args.get("time").and_then(|t| timer_secs(t, input)) {
                args.insert("seconds".to_string(), secs.to_string());
            }
        }
        ("files", "find" | "delete") if missing(&args, "query") => {
            // Moved, not copied: a delete refuses a `name` it does not use.
            if let Some(name) = args.remove("name").filter(|v| !v.trim().is_empty()) {
                args.insert("query".to_string(), name);
            }
        }
        _ => {}
    }
    // Only so the merged call passes validation against the model's spec: the host's args are
    // already cut to the route's keys by `to_exec`. Deletes keep them (see `DESTRUCTIVE`).
    if !is_destructive(route) {
        args.retain(|k, _| k == "action" || route.args.iter().any(|(m, _)| m == k));
    }
    ToolCall {
        tool: call.tool.clone(),
        args,
    }
}

/// For a deleting merged action: an error naming a key of the merged tool that this action does
/// not use (`files delete` with `name` next to `query`), in the merged call's words. Keys outside
/// the merged tool are already refused by validation.
pub fn unused_key_error(call: &ToolCall) -> Option<String> {
    let route = route_of(call).filter(|r| is_destructive(r))?;
    let mut keys: Vec<&String> = call
        .args
        .keys()
        .filter(|k| *k != "action" && !route.args.iter().any(|(m, _)| m == k))
        .collect();
    keys.sort();
    keys.first().map(|k| {
        format!(
            "Unknown parameter '{k}' for {} {}",
            route.tool, route.action
        )
    })
}

/// A timer length from a `time` the model wrote. A duration with a unit ("10 minutes", "90s",
/// "1h30m", "half an hour") must parse fully. A bare whole number is used only when the user's
/// `input` says exactly that number with a unit ("10 minutes", "10-minute") and holds no other
/// duration; its unit is then used. Anything else gives `None`: `seconds` stays missing, the
/// call is refused and the model retries with `seconds`.
fn timer_secs(time: &str, input: &str) -> Option<i64> {
    let t = time.trim();
    if t.is_empty() || !t.chars().all(|c| c.is_ascii_digit()) {
        return when_args::duration_secs(t);
    }
    let n: i64 = t.parse().ok()?;
    if n <= 0 || WORD_DURATION.is_match(input) {
        return None;
    }
    let mut said = DIGIT_DURATION.captures_iter(input);
    let (Some(caps), None) = (said.next(), said.next()) else {
        return None;
    };
    if caps[1].parse::<i64>().ok()? != n {
        return None;
    }
    let unit = match caps[2].chars().next()?.to_ascii_lowercase() {
        's' => 1,
        'm' => 60,
        _ => 3600,
    };
    n.checked_mul(unit)
}

/// Parses time words (`7am`, `tomorrow 9am`, `5 minutes`) the way the older tool's spec wants
/// them and writes the result back into the merged call. Other calls use `model_specs`.
pub fn normalize_when(
    call: &ToolCall,
    host_specs: &[ToolSpec],
    model_specs: &[ToolSpec],
    now_iso: &str,
) -> ToolCall {
    let Some(route) = route_of(call) else {
        return when_args::normalize_when(call, model_specs, now_iso);
    };
    let exec = when_args::normalize_when(&to_exec(call), host_specs, now_iso);
    let mut out = call.clone();
    for (m, o) in route.args {
        if let (Some(slot), Some(v)) = (out.args.get_mut(*m), exec.args.get(*o)) {
            slot.clone_from(v);
        }
    }
    out
}

/// Rewrites a validation error about the older call (`Missing required parameter 'at' for
/// remind`) in the merged call's words (`... 'time' for clock reminder`).
pub fn explain_error(call: &ToolCall, err: &str) -> String {
    let Some(route) = route_of(call) else {
        return err.to_string();
    };
    let mut out = err.replace(
        &format!("for {}", route.exec),
        &format!("for {} {}", route.tool, route.action),
    );
    for (m, o) in route.args {
        out = out.replace(&format!("'{o}'"), &format!("'{m}'"));
    }
    out
}

/// The tools offered to the model, built from the host's tool list in its order: each group of
/// older tools becomes its merged tool (with only the actions the host has), host-only tools are
/// left out, and every other host tool is kept as it is.
pub fn model_specs(host_specs: &[ToolSpec]) -> Vec<ToolSpec> {
    let merged = tool_specs::merged_specs();
    let mut out: Vec<ToolSpec> = Vec::new();
    for spec in host_specs {
        if HOST_ONLY.contains(&spec.name.as_str()) {
            continue;
        }
        let Some(name) = merged_name_of(&spec.name) else {
            if !out.iter().any(|s| s.name == spec.name) {
                out.push(spec.clone());
            }
            continue;
        };
        if out.iter().any(|s| s.name == name) {
            continue;
        }
        let Some(mut m) = merged.iter().find(|s| s.name == name).cloned() else {
            continue;
        };
        if let Some(action) = m.params.iter_mut().find(|p| p.name == "action") {
            action.enum_values.retain(|a| {
                ROUTES.iter().any(|r| {
                    r.tool == name && r.action == a && host_specs.iter().any(|h| h.name == r.exec)
                })
            });
        }
        out.push(m);
    }
    out
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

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

    fn exec(tool: &str, action: &str, pairs: &[(&str, &str)]) -> ToolCall {
        let mut args = vec![("action", action)];
        args.extend_from_slice(pairs);
        to_exec(&call(tool, &args))
    }

    #[test]
    fn clock_alarm() {
        assert_eq!(
            exec("clock", "alarm", &[("time", "07:30"), ("text", "gym")]),
            call("set_alarm", &[("time", "07:30"), ("label", "gym")])
        );
    }

    #[test]
    fn clock_timer() {
        assert_eq!(
            exec("clock", "timer", &[("seconds", "120"), ("text", "tea")]),
            call("set_timer", &[("seconds", "120"), ("label", "tea")])
        );
    }

    #[test]
    fn clock_reminder() {
        assert_eq!(
            exec(
                "clock",
                "reminder",
                &[("text", "call mom"), ("time", "2026-12-24T18:00")]
            ),
            call(
                "remind",
                &[("text", "call mom"), ("at", "2026-12-24T18:00")]
            )
        );
    }

    #[test]
    fn calendar_add() {
        let args = [
            ("title", "Lunch"),
            ("start", "2026-12-25T13:00"),
            ("end", "2026-12-25T14:00"),
            ("location", "Cafe"),
        ];
        assert_eq!(exec("calendar", "add", &args), call("add_event", &args));
    }

    #[test]
    fn calendar_read() {
        assert_eq!(
            exec("calendar", "read", &[("range", "week")]),
            call("read_calendar", &[("range", "week")])
        );
    }

    #[test]
    fn notes_save() {
        assert_eq!(
            exec("notes", "save", &[("text", "buy milk")]),
            call("note", &[("text", "buy milk")])
        );
    }

    #[test]
    fn notes_list() {
        assert_eq!(exec("notes", "list", &[]), call("list_notes", &[]));
    }

    #[test]
    fn notes_delete() {
        assert_eq!(
            exec("notes", "delete", &[("id", "3")]),
            call("delete_note", &[("id", "3")])
        );
    }

    #[test]
    fn files_find() {
        let args = [
            ("query", "resume"),
            ("folder", "Download"),
            ("kind", "pdf"),
            ("period", "today"),
            ("date", "2026-12-23"),
            ("limit", "1"),
            ("showing", "a TV guide"),
        ];
        assert_eq!(exec("files", "find", &args), call("find_files", &args));
    }

    #[test]
    fn files_delete() {
        let args = [
            ("query", "old"),
            ("folder", "DCIM"),
            ("kind", "screenshot"),
            ("period", "yesterday"),
            ("date", "2026-12-22"),
        ];
        assert_eq!(exec("files", "delete", &args), call("delete_files", &args));
    }

    #[test]
    fn files_create() {
        assert_eq!(
            exec(
                "files",
                "create",
                &[
                    ("name", "packing list"),
                    ("format", "md"),
                    ("content", "socks")
                ]
            ),
            call(
                "create_file",
                &[
                    ("name", "packing list"),
                    ("kind", "md"),
                    ("content", "socks")
                ]
            )
        );
    }

    #[test]
    fn files_open() {
        assert_eq!(
            exec("files", "open", &[("path", "/sdcard/DCIM/a.jpg")]),
            call("open_file", &[("path", "/sdcard/DCIM/a.jpg")])
        );
    }

    #[test]
    fn files_read() {
        assert_eq!(
            exec("files", "read", &[("path", "/sdcard/Download/a.txt")]),
            call("read_file", &[("path", "/sdcard/Download/a.txt")])
        );
    }

    #[test]
    fn maps_show() {
        assert_eq!(
            exec(
                "maps",
                "show",
                &[("destination", "airport"), ("mode", "driving")]
            ),
            call(
                "navigate",
                &[("destination", "airport"), ("mode", "driving")]
            )
        );
    }

    #[test]
    fn maps_routes() {
        assert_eq!(
            exec(
                "maps",
                "routes",
                &[("destination", "office"), ("mode", "transit")]
            ),
            call(
                "compare_routes",
                &[("destination", "office"), ("mode", "transit")]
            )
        );
    }

    #[test]
    fn web_search() {
        assert_eq!(
            exec("web", "search", &[("query", "weather Pune")]),
            call("web_search", &[("query", "weather Pune")])
        );
    }

    #[test]
    fn web_read_page() {
        assert_eq!(
            exec("web", "read_page", &[("url", "https://example.com")]),
            call("fetch_page", &[("url", "https://example.com")])
        );
    }

    #[test]
    fn phone_settings_flashlight() {
        assert_eq!(
            exec("phone_settings", "flashlight_on", &[]),
            call("flashlight", &[("state", "on")])
        );
        assert_eq!(
            exec("phone_settings", "flashlight_off", &[]),
            call("flashlight", &[("state", "off")])
        );
    }

    #[test]
    fn phone_settings_display_sound() {
        for action in [
            "brightness_up",
            "brightness_down",
            "volume_up",
            "volume_down",
            "mute",
        ] {
            assert_eq!(
                exec("phone_settings", action, &[]),
                call("display_sound", &[("action", action)]),
                "{action}"
            );
        }
        assert_eq!(
            exec("phone_settings", "brightness_set", &[("level", "40")]),
            call(
                "display_sound",
                &[("action", "brightness_set"), ("level", "40")]
            )
        );
        assert_eq!(
            exec(
                "phone_settings",
                "volume_set",
                &[("level", "20"), ("stream", "alarm")]
            ),
            call(
                "display_sound",
                &[
                    ("action", "volume_set"),
                    ("level", "20"),
                    ("stream", "alarm")
                ]
            )
        );
    }

    #[test]
    fn phone_settings_toggle() {
        assert_eq!(
            exec("phone_settings", "turn_on", &[("setting", "wifi")]),
            call("toggle", &[("setting", "wifi"), ("on", "true")])
        );
        assert_eq!(
            exec("phone_settings", "turn_off", &[("setting", "bluetooth")]),
            call("toggle", &[("setting", "bluetooth"), ("on", "false")])
        );
    }

    #[test]
    fn phone_settings_open_page() {
        assert_eq!(
            exec("phone_settings", "open_page", &[("page", "battery")]),
            call("open_settings", &[("page", "battery")])
        );
    }

    #[test]
    fn phone_settings_info() {
        assert_eq!(
            exec("phone_settings", "info", &[]),
            call("device_info", &[])
        );
    }

    #[test]
    fn action_is_trimmed_and_case_insensitive() {
        assert_eq!(
            exec("clock", " Timer ", &[("seconds", "60")]),
            call("set_timer", &[("seconds", "60")])
        );
    }

    #[test]
    fn args_of_other_actions_are_dropped() {
        assert_eq!(
            exec(
                "clock",
                "alarm",
                &[("time", "07:00"), ("seconds", "60"), ("evil", "x")]
            ),
            call("set_alarm", &[("time", "07:00")])
        );
    }

    #[test]
    fn unknown_or_missing_action_and_other_tools_are_unchanged() {
        for c in [
            call("clock", &[("action", "snooze"), ("time", "07:00")]),
            call("clock", &[("time", "07:00")]),
            call("whatsapp", &[("action", "send"), ("text", "hi")]),
            call("set_timer", &[("seconds", "60")]),
            call("nope", &[]),
        ] {
            assert_eq!(to_exec(&c), c);
        }
    }

    fn shaped(tool: &str, pairs: &[(&str, &str)]) -> ToolCall {
        to_exec(&accept_shapes(&call(tool, pairs), ""))
    }

    #[test]
    fn turn_on_flashlight_setting_is_flashlight_on() {
        for setting in ["flashlight", "torch", " Torch "] {
            assert_eq!(
                shaped(
                    "phone_settings",
                    &[("action", "turn_on"), ("setting", setting)]
                ),
                call("flashlight", &[("state", "on")]),
                "{setting}"
            );
        }
    }

    #[test]
    fn flashlight_is_a_merged_setting_but_never_a_host_toggle() {
        let enum_of = |specs: &[ToolSpec], tool: &str| {
            specs
                .iter()
                .find(|s| s.name == tool)
                .and_then(|s| s.params.iter().find(|p| p.name == "setting"))
                .unwrap()
                .enum_values
                .clone()
        };
        let merged = enum_of(&crate::tool_specs::model_specs(), "phone_settings");
        assert!(merged.iter().any(|v| v == "flashlight"), "{merged:?}");
        assert!(!merged.iter().any(|v| v == "torch"), "{merged:?}");
        let host = crate::tool_specs::all_specs();
        assert!(!enum_of(&host, "toggle").iter().any(|v| v == "flashlight"));
        let specs = crate::tool_specs::model_specs();
        for action in ["turn_on", "turn_off"] {
            let c = accept_shapes(
                &call(
                    "phone_settings",
                    &[("action", action), ("setting", "flashlight")],
                ),
                "",
            );
            assert_eq!(crate::tool_registry::validate(&specs, &c), None);
            let exec = to_exec(&c);
            assert_eq!(exec.tool, "flashlight", "{action}");
            assert_eq!(crate::tool_registry::validate(&host, &exec), None);
        }
    }

    #[test]
    fn turn_off_torch_setting_is_flashlight_off() {
        for setting in ["torch", "flashlight"] {
            assert_eq!(
                shaped(
                    "phone_settings",
                    &[("action", "turn_off"), ("setting", setting)]
                ),
                call("flashlight", &[("state", "off")]),
                "{setting}"
            );
        }
    }

    #[test]
    fn turn_on_other_settings_stays_a_toggle() {
        assert_eq!(
            shaped(
                "phone_settings",
                &[("action", "turn_on"), ("setting", "wifi")]
            ),
            call("toggle", &[("setting", "wifi"), ("on", "true")])
        );
    }

    #[test]
    fn timer_time_of_day_stays_an_error() {
        for time in ["7:30", "7am", "0"] {
            assert_eq!(
                shaped("clock", &[("action", "timer"), ("time", time)]),
                call("set_timer", &[]),
                "{time}"
            );
        }
    }

    #[test]
    fn timer_seconds_given_wins_over_time() {
        assert_eq!(
            shaped(
                "clock",
                &[("action", "timer"), ("seconds", "120"), ("time", "10")]
            ),
            call("set_timer", &[("seconds", "120")])
        );
    }

    #[test]
    fn files_name_is_query_when_query_is_missing() {
        assert_eq!(
            shaped("files", &[("action", "find"), ("name", "resume")]),
            call("find_files", &[("query", "resume")])
        );
        assert_eq!(
            shaped(
                "files",
                &[("action", "find"), ("name", "cv"), ("query", "resume")]
            ),
            call("find_files", &[("query", "resume")])
        );
        assert_eq!(
            shaped(
                "files",
                &[("action", "create"), ("name", "list"), ("format", "md")]
            ),
            call("create_file", &[("name", "list"), ("kind", "md")])
        );
    }

    /// What the turn loop refuses for a shaped merged call: model-spec validation, then
    /// [`unused_key_error`].
    fn refusal(c: &ToolCall) -> Option<String> {
        let shaped = accept_shapes(c, "");
        crate::tool_registry::validate(&crate::tool_specs::model_specs(), &shaped)
            .or_else(|| unused_key_error(&shaped))
    }

    #[test]
    fn deletes_still_refuse_keys_they_do_not_use() {
        for c in [
            call(
                "files",
                &[
                    ("action", "delete"),
                    ("query", "report"),
                    ("extension", "pdf"),
                ],
            ),
            call(
                "files",
                &[("action", "delete"), ("query", "report"), ("name", "q3")],
            ),
            call(
                "files",
                &[("action", "delete"), ("query", "report"), ("format", "pdf")],
            ),
            call("notes", &[("action", "delete"), ("id", "3"), ("text", "x")]),
            call("notes", &[("action", "delete"), ("id", "3"), ("evil", "x")]),
        ] {
            assert!(refusal(&c).is_some(), "{c:?}");
        }
    }

    #[test]
    fn delete_name_alone_is_query_and_passes() {
        let c = call("files", &[("action", "delete"), ("name", "report")]);
        assert_eq!(refusal(&c), None);
        assert_eq!(
            to_exec(&accept_shapes(&c, "")),
            call("delete_files", &[("query", "report")])
        );
    }

    #[test]
    fn find_with_extra_keys_still_passes() {
        for c in [
            call(
                "files",
                &[
                    ("action", "find"),
                    ("query", "report"),
                    ("extension", "pdf"),
                ],
            ),
            call(
                "files",
                &[("action", "find"), ("query", "report"), ("name", "q3")],
            ),
        ] {
            assert_eq!(refusal(&c), None, "{c:?}");
        }
    }

    #[test]
    fn timer_time_duration_is_seconds() {
        for (time, secs) in [
            ("10 minutes", "600"),
            ("90s", "90"),
            ("1h30m", "5400"),
            ("1 hour", "3600"),
            ("half an hour", "1800"),
        ] {
            assert_eq!(
                shaped("clock", &[("action", "timer"), ("time", time)]),
                call("set_timer", &[("seconds", secs)]),
                "{time}"
            );
        }
    }

    fn timer_from(input: &str, time: &str) -> ToolCall {
        to_exec(&accept_shapes(
            &call("clock", &[("action", "timer"), ("time", time)]),
            input,
        ))
    }

    #[test]
    fn timer_number_is_used_only_as_the_user_said_it() {
        for (input, time, secs) in [
            ("set a timer for 10 minutes", "10", "600"),
            ("set a timer for 30 seconds", "30", "30"),
            ("a 10-minute timer", "10", "600"),
            ("timer 10min", "10", "600"),
            ("timer for 2 hrs", "2", "7200"),
            ("set a timer for 10 minutes", "10 minutes", "600"),
            ("set a timer for an hour and a half", "1h30m", "5400"),
        ] {
            assert_eq!(
                timer_from(input, time),
                call("set_timer", &[("seconds", secs)]),
                "{input} / {time}"
            );
        }
    }

    #[test]
    fn timer_number_the_user_did_not_say_with_one_unit_is_refused() {
        for (input, time) in [
            ("timer for 5 minutes", "10"),
            ("set a timer for half an hour", "30"),
            ("timer for 1.5 hours", "1"),
            ("timer for 1.5 hours", "1.5"),
            ("timer for 10, my meeting is in 2 hours", "10"),
            ("set a timer for an hour and 30 minutes", "30"),
            ("timer for two hours 30 seconds", "30"),
            ("timer for 10", "10"),
            ("", "10"),
            ("timer for 10 minutes and 30 seconds", "10"),
            ("timer for 10 minutes, not 10 seconds", "10"),
        ] {
            assert_eq!(
                timer_from(input, time),
                call("set_timer", &[]),
                "{input} / {time}"
            );
        }
    }

    #[test]
    fn extra_keys_do_not_fail_validation_of_a_complete_merged_call() {
        let specs = crate::tool_specs::model_specs();
        for c in [
            call(
                "phone_settings",
                &[("action", "turn_on"), ("setting", "wifi"), ("level", "50")],
            ),
            call(
                "files",
                &[("action", "find"), ("query", "resume"), ("format", "docx")],
            ),
            call(
                "clock",
                &[("action", "alarm"), ("time", "07:00"), ("evil", "x")],
            ),
        ] {
            let shaped = accept_shapes(&c, "");
            assert_eq!(
                crate::tool_registry::validate(&specs, &shaped),
                None,
                "{c:?}"
            );
            assert_eq!(to_exec(&shaped), to_exec(&c), "{c:?}");
        }
    }

    #[test]
    fn accept_shapes_leaves_unknown_actions_and_other_tools() {
        for c in [
            call("clock", &[("action", "snooze"), ("evil", "x")]),
            call("whatsapp", &[("action", "send"), ("name", "x")]),
            call("set_timer", &[("time", "10")]),
        ] {
            assert_eq!(accept_shapes(&c, ""), c);
        }
    }

    #[test]
    fn notifications_who_filler_is_dropped_except_reply() {
        // The two phone cases: dropped even when the word appears in input.
        assert_eq!(
            accept_shapes(
                &call("notifications", &[("action", "summary"), ("who", "me")]),
                "what did I miss"
            ),
            call("notifications", &[("action", "summary")])
        );
        assert_eq!(
            accept_shapes(
                &call(
                    "notifications",
                    &[("action", "summary"), ("who", "Notifications")]
                ),
                "read my unread notifications"
            ),
            call("notifications", &[("action", "summary")])
        );
        // Filler check applies to read and suggest too, and non-matching words are dropped.
        assert_eq!(
            accept_shapes(
                &call("notifications", &[("action", "read"), ("who", "unread")]),
                "read my unread alerts"
            ),
            call("notifications", &[("action", "read")])
        );
        assert_eq!(
            accept_shapes(
                &call("notifications", &[("action", "suggest"), ("who", "Alice")]),
                "suggest a reply"
            ),
            call("notifications", &[("action", "suggest")])
        );
        // Kept when the user said it.
        let wa = call(
            "notifications",
            &[("action", "summary"), ("who", "WhatsApp")],
        );
        assert_eq!(accept_shapes(&wa, "show my whatsapp notifications"), wa);
        let mom = call("notifications", &[("action", "read"), ("who", "Mom")]);
        assert_eq!(accept_shapes(&mom, "what did mom send"), mom);
        // Reply must never drop `who`.
        let reply = call("notifications", &[("action", "reply"), ("who", "me")]);
        assert_eq!(accept_shapes(&reply, "what did I miss"), reply);
    }

    #[test]
    fn every_route_points_at_a_policy_tool_and_known_params() {
        let host = crate::tool_specs::all_specs();
        let model = crate::tool_specs::model_specs();
        for r in ROUTES {
            assert!(MERGED_TOOLS.contains(&r.tool), "{}", r.tool);
            assert!(
                nova_policy::classify_tool(r.exec).is_some(),
                "{} not in TOOL_TABLE",
                r.exec
            );
            let old = host
                .iter()
                .find(|s| s.name == r.exec)
                .unwrap_or_else(|| panic!("no host spec {}", r.exec));
            let merged = model.iter().find(|s| s.name == r.tool).unwrap();
            let action = merged.params.iter().find(|p| p.name == "action").unwrap();
            assert!(action.required, "{}: action must be required", r.tool);
            assert!(
                action.enum_values.iter().any(|a| a == r.action),
                "{}.{} missing from the action enum",
                r.tool,
                r.action
            );
            for (m, o) in r.args {
                assert!(
                    merged.params.iter().any(|p| p.name == *m),
                    "{}.{}: no merged param {m}",
                    r.tool,
                    r.action
                );
                assert!(
                    old.params.iter().any(|p| p.name == *o),
                    "{}: no old param {o}",
                    r.exec
                );
            }
            for (o, _) in r.fixed {
                assert!(
                    old.params.iter().any(|p| p.name == *o),
                    "{}: no old param {o}",
                    r.exec
                );
            }
            for p in old.params.iter().filter(|p| p.required) {
                assert!(
                    r.args.iter().any(|(_, o)| *o == p.name)
                        || r.fixed.iter().any(|(o, _)| *o == p.name),
                    "{}.{}: required {} of {} is not mapped",
                    r.tool,
                    r.action,
                    p.name,
                    r.exec
                );
            }
        }
        for m in MERGED_TOOLS {
            let merged = model.iter().find(|s| s.name == *m).unwrap();
            let action = merged.params.iter().find(|p| p.name == "action").unwrap();
            for a in &action.enum_values {
                assert!(
                    ROUTES.iter().any(|r| r.tool == *m && r.action == a),
                    "{m}.{a} has no route"
                );
            }
        }
    }

    #[test]
    fn model_specs_hide_old_and_host_only_tools() {
        let model = model_specs(&crate::tool_specs::all_specs());
        let names: Vec<&str> = model.iter().map(|s| s.name.as_str()).collect();
        for r in ROUTES {
            assert!(!names.contains(&r.exec), "{} offered", r.exec);
        }
        for h in HOST_ONLY {
            assert!(!names.contains(h), "{h} offered");
        }
        for m in MERGED_TOOLS {
            assert!(names.contains(m), "{m} missing");
        }
    }

    #[test]
    fn model_specs_keep_only_actions_the_host_has() {
        let host: Vec<ToolSpec> = crate::tool_specs::all_specs()
            .into_iter()
            .filter(|s| matches!(s.name.as_str(), "set_timer" | "remind" | "get_time"))
            .collect();
        let model = model_specs(&host);
        let names: Vec<&str> = model.iter().map(|s| s.name.as_str()).collect();
        assert_eq!(names, vec!["clock", "get_time"]);
        let action = model[0].params.iter().find(|p| p.name == "action").unwrap();
        assert_eq!(action.enum_values, vec!["timer", "reminder"]);
    }

    #[test]
    fn model_specs_keep_unknown_host_tools() {
        let mut host = crate::tool_specs::all_specs();
        host.push(ToolSpec {
            name: "mcp_weather".into(),
            description: "x".into(),
            params: vec![],
            direct_reply: false,
            direct_text: false,
        });
        let model = model_specs(&host);
        assert!(model.iter().any(|s| s.name == "mcp_weather"));
        assert_eq!(model.len(), 24);
    }
}

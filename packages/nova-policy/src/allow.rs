//! The ✓✓ "always allow" list (owner decision 2026-12-20, AGENTS.md "Confirm cards").
//!
//! ✓✓ on a confirm card saves the tool and its *target* (a message to Mom; a screen tap by app and
//! button). That same action then runs without asking, but only in a turn that is not tainted: once a
//! turn has read files, notes, notifications, the screen, the calendar or the web it still asks.
//!
//! What can be saved, and the target each tool is keyed by (args are those of the tool call the
//! confirm card shows, i.e. the older tool behind a merged one):
//!
//! | policy key            | target args          | label                        |
//! |-----------------------|----------------------|------------------------------|
//! | `message`             | `who`                | Message to Mom               |
//! | `phone_call`          | `who`                | Call Mom                     |
//! | `send_email`          | `to`                 | Email to bob@x.com           |
//! | `notifications.reply` | `who`                | Reply to Mom                 |
//! | `navigate`            | `destination`        | Directions to Airport        |
//! | `compare_routes`      | `destination`        | Routes to Airport            |
//! | `toggle`              | `setting`, `on`      | Turn wifi on                 |
//! | `use_app`             | `app`                | Act in WhatsApp              |
//! | `screen_confirm`      | `app`, `button`      | Tap Send in WhatsApp         |
//!
//! A required target arg that is missing or blank makes the call not savable. Everything else can
//! never be always-allowed: deletes (`delete_note`, `delete_files`, `forget`, `delete_rule`),
//! `schedule_task` / `change_rule` (a rule later runs with no checks), action tools with no or an
//! `notifications`, `youtube`), MCP server tools (they always ask), unknown tools, and tools that never
//! ask in a clean turn anyway (harmless, read-only, user-data reads, web, and the WhatsApp send/reply
//! that run without asking for now).

use nova_types::{Decision, ToolCall, TurnContext};

use crate::{decide, policy_key, ToolClass, TOOL_TABLE};

/// One saved ✓✓ entry.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AllowEntry {
    /// Stable key, `"<policy key>|<normalised target>"`, e.g. `message|mom` or
    /// `screen_confirm|whatsapp|send`.
    pub key: String,
    /// The policy key of the tool (`message`, `notifications.reply`, ...).
    pub tool: String,
    /// The target as the user saw it (trimmed), e.g. `Mom` or `WhatsApp / Send`.
    pub target: String,
    /// Human label for the settings list, e.g. "Message to Mom", "Tap Send in WhatsApp".
    pub label: String,
}

/// Tools that delete, forget or manage rules: never savable, whatever the target.
pub const NEVER_ALWAYS_ALLOW: &[&str] = &[
    "delete_note",
    "delete_files",
    "forget",
    "schedule_task",
    "change_rule",
    "delete_rule",
];

/// True for MCP server tools (owner decision 2026-12-19: they always ask first). Their names start
/// with `mcp_`, `mcp.` or `mcp:`.
pub fn is_mcp_tool(tool: &str) -> bool {
    let t = tool.trim().to_ascii_lowercase();
    t.starts_with("mcp_") || t.starts_with("mcp.") || t.starts_with("mcp:")
}

fn arg<'a>(call: &'a ToolCall, name: &str) -> Option<&'a str> {
    call.args
        .get(name)
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
}

/// Lowercases, collapses whitespace and drops the `|` separator so targets compare loosely.
fn norm(s: &str) -> String {
    s.replace('|', " ")
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase()
}

fn on_off(v: &str) -> Option<&'static str> {
    match v.trim().to_ascii_lowercase().as_str() {
        "true" | "on" | "1" | "yes" => Some("on"),
        "false" | "off" | "0" | "no" => Some("off"),
        _ => None,
    }
}

/// Builds the allow-list entry for a tool call, or `None` when the call can never be always-allowed.
pub fn allow_entry(call: &ToolCall) -> Option<AllowEntry> {
    if is_mcp_tool(&call.tool) {
        return None;
    }
    let key_tool = policy_key(&call.tool, arg(call, "action"));
    if NEVER_ALWAYS_ALLOW.contains(&key_tool.as_str())
        // Exact row only: an unknown action falls back to its base tool's row, which is not savable.
        || !matches!(
            TOOL_TABLE.iter().find(|(n, _)| *n == key_tool),
            Some((_, ToolClass::Outward))
        )
    {
        return None;
    }
    let one = |name: &str, label: &dyn Fn(&str) -> String| {
        arg(call, name).map(|t| (vec![norm(t)], t.to_string(), label(t)))
    };
    let (parts, target, label) = match key_tool.as_str() {
        "message" => one("who", &|t| format!("Message to {t}"))?,
        "phone_call" => one("who", &|t| format!("Call {t}"))?,
        "send_email" => one("to", &|t| format!("Email to {t}"))?,
        "notifications.reply" => one("who", &|t| format!("Reply to {t}"))?,
        "whatsapp.send" => one("contact", &|t| format!("WhatsApp to {t}"))?,
        "whatsapp.reply" => one("contact", &|t| format!("WhatsApp reply to {t}"))?,
        "navigate" => one("destination", &|t| format!("Directions to {t}"))?,
        "compare_routes" => one("destination", &|t| format!("Routes to {t}"))?,
        "use_app" => one("app", &|t| format!("Act in {t}"))?,
        "toggle" => {
            let setting = arg(call, "setting")?;
            let state = on_off(arg(call, "on")?)?;
            (
                vec![norm(setting), state.to_string()],
                format!("{setting} {state}"),
                format!("Turn {setting} {state}"),
            )
        }
        "screen_confirm" => {
            let app = arg(call, "app")?;
            let button = arg(call, "button")?;
            (
                vec![norm(app), norm(button)],
                format!("{app} / {button}"),
                format!("Tap {button} in {app}"),
            )
        }
        _ => return None,
    };
    let key = std::iter::once(key_tool.clone())
        .chain(parts)
        .collect::<Vec<_>>()
        .join("|");
    Some(AllowEntry {
        key,
        tool: key_tool,
        target,
        label,
    })
}

/// The allow-list key of a tool call, or `None` when it can never be always-allowed.
pub fn allow_key(call: &ToolCall) -> Option<String> {
    allow_entry(call).map(|e| e.key)
}

/// True when ✓✓ may be offered (and saved) for this call.
pub fn can_always_allow(call: &ToolCall) -> bool {
    allow_entry(call).is_some()
}

/// Decides a whole tool call: `decide` on its policy key, and then, when that asks, a saved ✓✓ entry
/// for the call turns it into `Run`, but only in a turn that is not tainted.
pub fn decide_call(call: &ToolCall, ctx: TurnContext, allow_list: &[String]) -> Decision {
    let tainted = ctx.tainted;
    let key_tool = policy_key(&call.tool, arg(call, "action"));
    let decision = decide(&key_tool, ctx);
    if decision != Decision::AskFirst || tainted {
        return decision;
    }
    match allow_key(call) {
        Some(k) if allow_list.contains(&k) => Decision::Run,
        _ => decision,
    }
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use nova_types::TurnSource;

    use super::*;

    fn call(tool: &str, args: &[(&str, &str)]) -> ToolCall {
        ToolCall {
            tool: tool.to_string(),
            args: args
                .iter()
                .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
                .collect::<HashMap<_, _>>(),
        }
    }

    fn ctx(tainted: bool) -> TurnContext {
        TurnContext {
            tainted,
            holds_attachment: false,
            source: TurnSource::Brain,
            front_app: None,
            target_app: None,
        }
    }

    #[test]
    fn keys_and_labels_per_tool() {
        let cases = [
            (
                call("message", &[("who", " Mom "), ("text", "hi")]),
                "message|mom",
                "Mom",
                "Message to Mom",
            ),
            (
                call("phone_call", &[("who", "Dad")]),
                "phone_call|dad",
                "Dad",
                "Call Dad",
            ),
            (
                call("send_email", &[("to", "Bob@X.com"), ("body", "b")]),
                "send_email|bob@x.com",
                "Bob@X.com",
                "Email to Bob@X.com",
            ),
            (
                call(
                    "notifications",
                    &[("action", "reply"), ("who", "Mom"), ("text", "ok")],
                ),
                "notifications.reply|mom",
                "Mom",
                "Reply to Mom",
            ),
            (
                call("navigate", &[("destination", "The  Airport")]),
                "navigate|the airport",
                "The  Airport",
                "Directions to The  Airport",
            ),
            (
                call("compare_routes", &[("destination", "Office")]),
                "compare_routes|office",
                "Office",
                "Routes to Office",
            ),
            (
                call("toggle", &[("setting", "wifi"), ("on", "true")]),
                "toggle|wifi|on",
                "wifi on",
                "Turn wifi on",
            ),
            (
                call("use_app", &[("app", "WhatsApp"), ("task", "x")]),
                "use_app|whatsapp",
                "WhatsApp",
                "Act in WhatsApp",
            ),
            (
                call(
                    "screen_confirm",
                    &[("app", "WhatsApp"), ("button", "Send"), ("what", "x")],
                ),
                "screen_confirm|whatsapp|send",
                "WhatsApp / Send",
                "Tap Send in WhatsApp",
            ),
        ];
        for (c, key, target, label) in cases {
            let e = allow_entry(&c).unwrap_or_else(|| panic!("{} should be savable", c.tool));
            assert_eq!(e.key, key);
            assert_eq!(e.target, target);
            assert_eq!(e.label, label);
            assert!(can_always_allow(&c));
        }
    }

    #[test]
    fn key_ignores_message_text_and_case() {
        let a = allow_key(&call("message", &[("who", "Mom"), ("text", "hi")]));
        let b = allow_key(&call("message", &[("who", "mom"), ("text", "bye")]));
        assert_eq!(a, b);
        assert_ne!(a, allow_key(&call("message", &[("who", "Dad")])));
        assert_ne!(
            allow_key(&call("toggle", &[("setting", "wifi"), ("on", "true")])),
            allow_key(&call("toggle", &[("setting", "wifi"), ("on", "false")]))
        );
    }

    #[test]
    fn missing_target_is_not_savable() {
        for c in [
            call("message", &[("text", "hi")]),
            call("message", &[("who", "  ")]),
            call("send_email", &[("body", "b")]),
            call("notifications", &[("action", "reply"), ("text", "ok")]),
            call("toggle", &[("setting", "wifi")]),
            call("toggle", &[("setting", "wifi"), ("on", "maybe")]),
            call("screen_confirm", &[("what", "In WhatsApp: tap Send")]),
            call("screen_confirm", &[("app", "WhatsApp")]),
        ] {
            assert!(!can_always_allow(&c), "{c:?}");
        }
    }

    #[test]
    fn deletes_are_never_savable() {
        for c in [
            call("delete_note", &[("id", "3")]),
            call("delete_files", &[("query", "x")]),
            call("forget", &[("what", "my address")]),
            call("schedule_task", &[("contact", "Mom")]),
            call("change_rule", &[("rule", "umbrella")]),
            call("delete_rule", &[("rule", "price watch")]),
        ] {
            assert!(!can_always_allow(&c), "{}", c.tool);
            assert_eq!(
                decide_call(&c, ctx(false), &[format!("{}|x", c.tool), c.tool.clone()]),
                Decision::AskFirst
            );
        }
    }

    #[test]
    fn mcp_tools_are_never_savable() {
        for name in ["mcp_weather", "mcp.github.create_issue", "MCP:x"] {
            let c = call(name, &[("who", "Mom")]);
            assert!(is_mcp_tool(name));
            assert!(!can_always_allow(&c), "{name}");
            assert_ne!(
                decide_call(&c, ctx(false), &[format!("{name}|mom")]),
                Decision::Run
            );
        }
    }

    #[test]
    fn non_asking_and_unknown_tools_are_not_savable() {
        for c in [
            call("set_alarm", &[]),
            call("note", &[("text", "x")]),
            call("read_file", &[("path", "/x")]),
            call("web_search", &[("query", "x")]),
            call("whatsapp", &[("action", "send")]),
            call("whatsapp", &[("contact", "Mom")]),
            call("notifications", &[("who", "Mom")]),
            call("youtube", &[("action", "dance")]),
            call("launch_missiles", &[("who", "Mom")]),
        ] {
            assert!(!can_always_allow(&c), "{c:?}");
        }
    }

    #[test]
    fn saved_entry_runs_only_in_untainted_turn() {
        let c = call("message", &[("who", "Mom"), ("text", "hi")]);
        let list = vec![allow_key(&c).unwrap()];
        assert_eq!(decide_call(&c, ctx(false), &[]), Decision::AskFirst);
        assert_eq!(decide_call(&c, ctx(false), &list), Decision::Run);
        assert_eq!(decide_call(&c, ctx(true), &list), Decision::AskFirst);
        let other = call("message", &[("who", "Dad"), ("text", "hi")]);
        assert_eq!(decide_call(&other, ctx(false), &list), Decision::AskFirst);
    }

    #[test]
    fn screen_tap_entry_runs_only_for_same_app_and_button() {
        let c = call("screen_confirm", &[("app", "WhatsApp"), ("button", "Send")]);
        let list = vec![allow_key(&c).unwrap()];
        assert_eq!(decide_call(&c, ctx(false), &list), Decision::Run);
        assert_eq!(decide_call(&c, ctx(true), &list), Decision::AskFirst);
        let other = call("screen_confirm", &[("app", "Telegram"), ("button", "Send")]);
        assert_eq!(decide_call(&other, ctx(false), &list), Decision::AskFirst);
    }

    #[test]
    fn decide_call_keeps_other_decisions() {
        assert_eq!(
            decide_call(&call("set_alarm", &[]), ctx(false), &[]),
            Decision::Run
        );
        assert_eq!(
            decide_call(&call("launch_missiles", &[]), ctx(false), &[]),
            Decision::Refuse
        );
        let wa = call("whatsapp", &[("action", "send"), ("contact", "Mom")]);
        assert_eq!(decide_call(&wa, ctx(true), &[]), Decision::AskFirst);
    }

    #[test]
    fn whatsapp_send_entry_runs_only_for_same_contact_in_untainted_turn() {
        for action in ["send", "reply"] {
            let c = call(
                "whatsapp",
                &[("action", action), ("contact", "Mom"), ("text", "hi")],
            );
            let list = vec![allow_key(&c).unwrap()];
            assert_eq!(decide_call(&c, ctx(false), &[]), Decision::AskFirst);
            assert_eq!(decide_call(&c, ctx(false), &list), Decision::Run);
            assert_eq!(decide_call(&c, ctx(true), &list), Decision::AskFirst);
            let other = call(
                "whatsapp",
                &[("action", action), ("contact", "Dad"), ("text", "hi")],
            );
            assert_eq!(decide_call(&other, ctx(false), &list), Decision::AskFirst);
        }
    }
}

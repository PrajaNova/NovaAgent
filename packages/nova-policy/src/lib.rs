mod allow;
mod undo;

use std::sync::LazyLock;

use nova_types::{Decision, TapRisk, TurnContext, TurnSource};
use regex::Regex;

pub use allow::{
    allow_entry, allow_key, can_always_allow, decide_call, is_mcp_tool, AllowEntry,
    NEVER_ALWAYS_ALLOW,
};
pub use undo::{undo_for, Undo};

/// Classification of a tool in the single policy table.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ToolClass {
    /// Runs without asking when the turn is clean; asks once tainted.
    Harmless,
    /// View-only / device-info tools; always run without asking and do not taint the turn.
    ReadOnly,
    /// Reads user/screen/calendar/file data; always runs without asking and its output taints the turn.
    ReadsUserData,
    /// Fetches from the web; runs when clean and no attachment is held, asks when tainted or holding an attachment.
    Web,
    /// Acts externally, changes system state, sends, deletes, forgets, schedules, or confirms a risky tap; always asks first (every confirm card is tap-only).
    Outward,
}

/// Tools whose policy class depends on their `action` argument (e.g. `whatsapp.send`).
pub const ACTION_TOOLS: &[&str] = &["whatsapp", "youtube", "notifications"];

/// YouTube actions that run without asking, even in a tainted turn (owner decision 2026-12-21,
/// extended 2026-12-23): `play` only plays from NovaAgent's own list, and `resume`/`pause`/`back`
/// only press a key in YouTube.
pub const YOUTUBE_ALWAYS_RUN: &[&str] = &[
    "youtube.play",
    "youtube.resume",
    "youtube.pause",
    "youtube.back",
];

/// Returns `"<tool>.<action>"` for tools in `ACTION_TOOLS` with a non-empty action,
/// otherwise `tool` unchanged.
pub fn policy_key(tool: &str, action: Option<&str>) -> String {
    if ACTION_TOOLS.contains(&tool) {
        if let Some(a) = action.map(str::trim).filter(|a| !a.is_empty()) {
            return format!("{tool}.{}", a.to_ascii_lowercase());
        }
    }
    tool.to_string()
}

/// Every tool known to the agent and its policy class.
pub const TOOL_TABLE: &[(&str, ToolClass)] = &[
    // Harmless
    ("set_alarm", ToolClass::Harmless),
    ("set_timer", ToolClass::Harmless),
    ("open_app", ToolClass::Harmless),
    ("note", ToolClass::Harmless),
    ("flashlight", ToolClass::Harmless),
    ("display_sound", ToolClass::Harmless),
    ("media", ToolClass::Harmless),
    ("remind", ToolClass::Harmless),
    ("open_settings", ToolClass::Harmless),
    ("open_link", ToolClass::Harmless),
    ("add_event", ToolClass::Harmless),
    ("create_file", ToolClass::Harmless),
    ("youtube.play", ToolClass::Harmless),
    ("youtube.resume", ToolClass::Harmless),
    ("youtube.pause", ToolClass::Harmless),
    ("youtube.back", ToolClass::Harmless),
    // ReadOnly
    ("open_file", ToolClass::ReadOnly),
    ("skill_read", ToolClass::ReadOnly),
    ("search_tools", ToolClass::ReadOnly),
    ("get_time", ToolClass::ReadOnly),
    ("device_info", ToolClass::ReadOnly),
    ("list_rules", ToolClass::ReadOnly),
    // ReadsUserData
    ("find_files", ToolClass::ReadsUserData),
    ("read_file", ToolClass::ReadsUserData),
    ("list_notes", ToolClass::ReadsUserData),
    ("read_screen", ToolClass::ReadsUserData),
    ("read_calendar", ToolClass::ReadsUserData),
    ("youtube.search", ToolClass::ReadsUserData),
    ("youtube.list", ToolClass::ReadsUserData),
    ("whatsapp.read", ToolClass::ReadsUserData),
    ("whatsapp.summarize", ToolClass::ReadsUserData),
    ("notifications.summary", ToolClass::ReadsUserData),
    ("notifications.read", ToolClass::ReadsUserData),
    ("notifications.suggest", ToolClass::ReadsUserData),
    // Web
    ("web_search", ToolClass::Web),
    ("fetch_page", ToolClass::Web),
    // Outward (always asks; every confirm card is tap-only)
    ("navigate", ToolClass::Outward),
    ("compare_routes", ToolClass::Outward),
    ("use_app", ToolClass::Outward),
    ("phone_call", ToolClass::Outward),
    ("toggle", ToolClass::Outward),
    ("message", ToolClass::Outward),
    ("send_email", ToolClass::Outward),
    ("notifications", ToolClass::Outward),
    ("notifications.reply", ToolClass::Outward),
    ("delete_note", ToolClass::Outward),
    ("delete_files", ToolClass::Outward),
    ("forget", ToolClass::Outward),
    ("schedule_task", ToolClass::Outward),
    ("change_rule", ToolClass::Outward),
    ("delete_rule", ToolClass::Outward),
    ("screen_confirm", ToolClass::Outward),
    ("whatsapp", ToolClass::Outward),
    ("whatsapp.send", ToolClass::Outward),
    ("whatsapp.reply", ToolClass::Outward),
    ("youtube", ToolClass::Outward),
];

/// Looks up a tool's (or policy key's) class in `TOOL_TABLE`.
/// Unknown actions on `ACTION_TOOLS` fall back to the base tool's row (Outward).
pub fn classify_tool(tool: &str) -> Option<ToolClass> {
    if let Some((_, class)) = TOOL_TABLE.iter().find(|(name, _)| *name == tool) {
        return Some(*class);
    }
    if let Some((base, _)) = tool.split_once('.') {
        if ACTION_TOOLS.contains(&base) {
            return TOOL_TABLE
                .iter()
                .find(|(name, _)| *name == base)
                .map(|(_, class)| *class);
        }
    }
    None
}

/// Returns true when running `tool` introduces untrusted/user data that taints later actions in the turn.
pub fn taints_turn(tool: &str) -> bool {
    matches!(
        classify_tool(tool),
        Some(ToolClass::ReadsUserData | ToolClass::Web)
    ) || tool == "compare_routes"
}

/// True only for typed chat turns (`TurnSource::Brain`).
/// Voice, bubble, local, and scheduled tasks always stay on the phone model.
pub fn may_use_hosted(source: TurnSource) -> bool {
    matches!(source, TurnSource::Brain)
}

/// Decides whether a tool call may run, must ask first, or is refused.
///
/// All sources follow this same table, with two exceptions. Every send (WhatsApp included,
/// owner decision 2026-12-25) and every delete asks first; reads and summaries never ask.
/// - Keys in `YOUTUBE_ALWAYS_RUN` (`youtube.play`, `youtube.resume`, `youtube.pause`,
///   `youtube.back`) always run, even in a tainted turn (owner decision, 2026-12-21, extended
///   2026-12-23): `play` only plays from NovaAgent's own list, and `resume`, `pause` and `back`
///   only press a key in YouTube.
/// - `use_app` in an untainted `Bubble` turn: the spoken bubble command is permission for
///   ordinary taps, typing, and scrolling in the app in front (risky taps still ask via
///   `screen_confirm`).
pub fn decide(tool: &str, ctx: TurnContext) -> Decision {
    let Some(class) = classify_tool(tool) else {
        return Decision::Refuse;
    };
    // Owner decision (2026-12-21, extended 2026-12-23): always run; play only plays from
    // NovaAgent's own list, and resume/pause/back only press a key in YouTube.
    if YOUTUBE_ALWAYS_RUN.contains(&tool) {
        return Decision::Run;
    }
    match class {
        ToolClass::ReadOnly | ToolClass::ReadsUserData => Decision::Run,
        ToolClass::Harmless => {
            if ctx.tainted {
                Decision::AskFirst
            } else {
                Decision::Run
            }
        }
        ToolClass::Web => {
            if ctx.tainted || ctx.holds_attachment {
                Decision::AskFirst
            } else {
                Decision::Run
            }
        }
        ToolClass::Outward => {
            if tool == "use_app"
                && ctx.source == TurnSource::Bubble
                && !ctx.tainted
                && is_front_app(ctx.front_app.as_deref(), ctx.target_app.as_deref())
            {
                Decision::Run
            } else {
                Decision::AskFirst
            }
        }
    }
}

/// Decides a tool call inside a fired rule (`TurnSource::Task`, nobody watching).
///
/// Owner decision 2026-12-23 (`docs/superpowers/specs/2026-12-23-scheduled-rules-design.md`): rules send by
/// themselves, and the card that created the rule is the permission. So the rule's own saved action
/// (`saved_action_key`, e.g. `whatsapp.send` or `notifications.reply`) runs; read-only, user-data and web reads
/// run; everything else is refused. Nothing ever asks, as nobody is there to answer.
pub fn decide_rule_step(tool_key: &str, saved_action_key: Option<&str>) -> Decision {
    if saved_action_key == Some(tool_key) {
        return Decision::Run;
    }
    match classify_tool(tool_key) {
        Some(ToolClass::ReadOnly | ToolClass::ReadsUserData | ToolClass::Web) => Decision::Run,
        _ => Decision::Refuse,
    }
}

/// Rule-making tools refused inside a scheduled "Do a task" rule (`action = agent`).
pub const TASK_RULE_BLOCKED: &[&str] = &["schedule_task", "change_rule", "delete_rule"];

/// Decides a tool call inside a scheduled "Do a task" rule (`action = agent`, nobody watching).
///
/// Owner decision 2026-12-25: a scheduled task rule must never create, change or delete rules by
/// itself. Tools in `TASK_RULE_BLOCKED` are refused; every other tool keeps running with no check,
/// as before.
pub fn decide_task_rule_step(tool: &str) -> Decision {
    if TASK_RULE_BLOCKED.contains(&tool) {
        Decision::Refuse
    } else {
        Decision::Run
    }
}

/// Decides whether a tool call's action is allowed by a picked skill's `actions` list.
///
/// Owner decision 2026-12-26: a picked skill that names actions of a tool (e.g. `calendar.read`)
/// allows only those actions of it while the skill is on. If no entry of `allowed` starts with
/// `"{tool}."`, the tool is not limited and returns `Run`.
pub fn decide_skill_action(allowed: &[String], tool: &str, action: Option<&str>) -> Decision {
    let prefix = format!("{tool}.");
    if !allowed.iter().any(|entry| entry.starts_with(&prefix)) {
        return Decision::Run;
    }
    match action {
        Some(a)
            if allowed
                .iter()
                .any(|entry| entry.strip_prefix(&prefix) == Some(a)) =>
        {
            Decision::Run
        }
        _ => Decision::Refuse,
    }
}

/// Decides the tap on an "ask me first" rule notification's button (owner decision 2026-12-24): the tap
/// allows exactly the action the rule saved, once; anything else is refused.
pub fn decide_ask_me_tap(tool_key: &str, saved_action_key: &str) -> Decision {
    if tool_key == saved_action_key && classify_tool(tool_key).is_some() {
        Decision::Run
    } else {
        Decision::Refuse
    }
}

fn is_front_app(front: Option<&str>, target: Option<&str>) -> bool {
    match (front.map(str::trim), target.map(str::trim)) {
        (Some(f), Some(t)) => !f.is_empty() && f.eq_ignore_ascii_case(t),
        _ => false,
    }
}

/// Calculator symbol keys handled by `ScreenCommands::sumKeys` that are safe to tap without a card.
const CALCULATOR_SYMBOLS: &[&str] = &["+", "-", "−", "–", "×", "*", "÷", "/", "=", "%", "."];

static RISKY_TAP_WORDS: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
        r"(?i)\b(send|senden|reply|forward|pay|buy|purchase|order|checkout|check out|subscribe|unsubscribe|cancel subscription|donate|transfer|delete|remove|erase|discard|reset|format|force stop|disable|enable|turn on|turn off|clear (all|data|cache|storage|history|chat)|uninstall|install|update|post|publish|share|submit|confirm|book|call|dial|accept|agree|allow|approve|invite|comment|tweet|continue|proceed|exit group|leave|move to bin|empty bin|archive|sign out|log out|block|report|unfollow|restart|power off|ok|yes)\b",
    )
    .expect("valid RISKY_TAP_WORDS regex")
});

/// Classifies a screen-control tap label as `Ordinary` or `Risky`.
pub fn tap_risk(label: &str) -> TapRisk {
    let trimmed = label.trim();
    if trimmed.is_empty() {
        return TapRisk::Risky;
    }
    if trimmed
        .chars()
        .any(|c| c.is_alphabetic() && !c.is_ascii_alphabetic())
    {
        return TapRisk::Risky;
    }
    if CALCULATOR_SYMBOLS.contains(&trimmed) {
        return TapRisk::Ordinary;
    }
    if !trimmed.chars().any(|c| c.is_alphanumeric()) {
        return TapRisk::Risky;
    }
    if RISKY_TAP_WORDS.is_match(trimmed) {
        return TapRisk::Risky;
    }
    TapRisk::Ordinary
}

#[cfg(test)]
mod tests {
    use nova_types::TurnSource;

    use super::*;

    fn ctx(tainted: bool, holds_attachment: bool, source: TurnSource) -> TurnContext {
        TurnContext {
            tainted,
            holds_attachment,
            source,
            front_app: None,
            target_app: None,
        }
    }

    fn bubble_use_app_ctx(
        tainted: bool,
        source: TurnSource,
        front_app: Option<&str>,
        target_app: Option<&str>,
    ) -> TurnContext {
        TurnContext {
            tainted,
            holds_attachment: false,
            source,
            front_app: front_app.map(str::to_string),
            target_app: target_app.map(str::to_string),
        }
    }

    #[test]
    fn table_has_no_duplicates() {
        for (i, (a, _)) in TOOL_TABLE.iter().enumerate() {
            for (b, _) in &TOOL_TABLE[i + 1..] {
                assert_ne!(a, b, "duplicate tool {a} in TOOL_TABLE");
            }
        }
    }

    #[test]
    fn unknown_tool_is_refused() {
        assert_eq!(
            decide("launch_missiles", ctx(false, false, TurnSource::Brain)),
            Decision::Refuse
        );
    }

    #[test]
    fn clean_harmless_and_reads_run() {
        for tool in [
            "set_alarm",
            "set_timer",
            "open_app",
            "note",
            "flashlight",
            "device_info",
            "read_file",
            "web_search",
            "fetch_page",
        ] {
            assert_eq!(
                decide(tool, ctx(false, false, TurnSource::Brain)),
                Decision::Run,
                "{tool} should run when clean"
            );
        }
    }

    #[test]
    fn tainted_turn_keeps_reads_card_free_and_asks_for_actions_and_web() {
        for tool in [
            "find_files",
            "read_file",
            "open_file",
            "list_notes",
            "device_info",
            "notifications.read",
            "read_screen",
            "read_calendar",
            "skill_read",
        ] {
            assert_eq!(
                decide(tool, ctx(true, false, TurnSource::Brain)),
                Decision::Run,
                "{tool} must stay card-free when turn is tainted"
            );
        }
        for tool in ["set_alarm", "web_search", "fetch_page"] {
            assert_eq!(
                decide(tool, ctx(true, false, TurnSource::Brain)),
                Decision::AskFirst,
                "{tool} must ask when turn is tainted"
            );
        }
    }

    #[test]
    fn attachment_in_chat_asks_for_web_tools() {
        for tool in ["web_search", "fetch_page"] {
            assert_eq!(
                decide(tool, ctx(false, true, TurnSource::Brain)),
                Decision::AskFirst,
                "{tool} must ask when chat holds an attachment"
            );
        }
        assert_eq!(
            decide("set_alarm", ctx(false, true, TurnSource::Brain)),
            Decision::Run
        );
    }

    #[test]
    fn local_source_follows_same_table_as_brain() {
        assert_eq!(
            decide("navigate", ctx(false, false, TurnSource::Local)),
            Decision::AskFirst
        );
        assert_eq!(
            decide("compare_routes", ctx(false, false, TurnSource::Local)),
            Decision::AskFirst
        );
        assert_eq!(
            decide("set_alarm", ctx(false, false, TurnSource::Local)),
            Decision::Run
        );
    }

    #[test]
    fn outward_tools_always_ask() {
        for tool in [
            "navigate",
            "compare_routes",
            "use_app",
            "phone_call",
            "toggle",
            "message",
            "send_email",
            "notifications",
            "delete_note",
            "delete_files",
            "forget",
            "schedule_task",
            "change_rule",
            "delete_rule",
            "screen_confirm",
            "whatsapp",
            "youtube",
        ] {
            assert_eq!(
                decide(tool, ctx(false, false, TurnSource::Brain)),
                Decision::AskFirst,
                "{tool} must always ask"
            );
        }
    }

    #[test]
    fn tap_risk_positives_and_negatives() {
        let risky = [
            "",
            "   ",
            "Send",
            "Senden",
            "Delete",
            "Pay",
            "Post",
            "Unsubscribe",
            "Cancel subscription",
            "Exit group",
            "Leave",
            "Clear chat",
            "Move to bin",
            "Empty bin",
            "Archive",
            "Approve",
            "Invite",
            "Comment",
            "Tweet",
            "Continue",
            "Proceed",
            "Turn on",
            "Enable",
            "OK",
            "Yes",
            "भेजें",
            "➤",
            "🗑",
        ];
        for label in risky {
            assert_eq!(
                tap_risk(label),
                TapRisk::Risky,
                "expected Risky for {label:?}"
            );
        }

        let ordinary = [
            "÷", "+", "-", "−", "×", "*", "/", "=", "%", ".", "Display", "Posts", "5", "Settings",
            "Next", "Search", "Chats", "Profile",
        ];
        for label in ordinary {
            assert_eq!(
                tap_risk(label),
                TapRisk::Ordinary,
                "expected Ordinary for {label:?}"
            );
        }
    }

    #[test]
    fn may_use_hosted_only_for_brain() {
        assert!(may_use_hosted(TurnSource::Brain));
        assert!(!may_use_hosted(TurnSource::Local));
        assert!(!may_use_hosted(TurnSource::Voice));
        assert!(!may_use_hosted(TurnSource::Bubble));
        assert!(!may_use_hosted(TurnSource::Task));
    }

    #[test]
    fn bubble_use_app_runs_only_for_front_app_when_untainted() {
        assert_eq!(
            decide(
                "use_app",
                bubble_use_app_ctx(false, TurnSource::Bubble, Some("YouTube"), Some("YouTube"))
            ),
            Decision::Run
        );
        assert_eq!(
            decide(
                "use_app",
                bubble_use_app_ctx(false, TurnSource::Bubble, Some("YouTube"), Some("youtube"))
            ),
            Decision::Run
        );
        assert_eq!(
            decide(
                "use_app",
                bubble_use_app_ctx(false, TurnSource::Bubble, Some("YouTube"), Some("WhatsApp"))
            ),
            Decision::AskFirst
        );
        assert_eq!(
            decide(
                "use_app",
                bubble_use_app_ctx(false, TurnSource::Bubble, None, Some("YouTube"))
            ),
            Decision::AskFirst
        );
        assert_eq!(
            decide(
                "use_app",
                bubble_use_app_ctx(false, TurnSource::Bubble, Some("YouTube"), None)
            ),
            Decision::AskFirst
        );
        assert_eq!(
            decide(
                "use_app",
                bubble_use_app_ctx(true, TurnSource::Bubble, Some("YouTube"), Some("YouTube"))
            ),
            Decision::AskFirst
        );
        for source in [
            TurnSource::Brain,
            TurnSource::Local,
            TurnSource::Voice,
            TurnSource::Task,
        ] {
            assert_eq!(
                decide(
                    "use_app",
                    bubble_use_app_ctx(false, source, Some("YouTube"), Some("YouTube"))
                ),
                Decision::AskFirst,
                "use_app must ask for {source:?}"
            );
        }
        for tool in ["message", "screen_confirm", "delete_note"] {
            assert_eq!(
                decide(tool, ctx(false, false, TurnSource::Bubble)),
                Decision::AskFirst,
                "{tool} must still ask in Bubble"
            );
        }
    }

    #[test]
    fn display_sound_is_harmless() {
        assert_eq!(classify_tool("display_sound"), Some(ToolClass::Harmless));
    }

    #[test]
    fn youtube_play_pause_back_run_even_when_tainted() {
        for key in YOUTUBE_ALWAYS_RUN {
            for holds_attachment in [false, true] {
                for source in [TurnSource::Brain, TurnSource::Bubble] {
                    assert_eq!(
                        decide(key, ctx(true, holds_attachment, source)),
                        Decision::Run,
                        "{key} must run when tainted (attach={holds_attachment}, source={source:?})"
                    );
                }
            }
        }
    }

    #[test]
    fn search_and_read_taint() {
        assert!(taints_turn("youtube.search"));
        assert!(taints_turn("youtube.list"));
        assert!(taints_turn("whatsapp.read"));
        assert!(!taints_turn("youtube.play"));
        assert!(!taints_turn("youtube.resume"));
        assert!(!taints_turn("youtube.back"));
    }

    #[test]
    fn search_tools_is_readonly_runs_without_asking_and_does_not_taint() {
        assert_eq!(classify_tool("search_tools"), Some(ToolClass::ReadOnly));
        assert_eq!(classify_tool("search_tools"), classify_tool("skill_read"));
        assert!(!taints_turn("search_tools"));
        for tainted in [false, true] {
            for holds_attachment in [false, true] {
                for source in [
                    TurnSource::Brain,
                    TurnSource::Local,
                    TurnSource::Voice,
                    TurnSource::Bubble,
                    TurnSource::Task,
                ] {
                    assert_eq!(
                        decide("search_tools", ctx(tainted, holds_attachment, source)),
                        Decision::Run,
                        "search_tools must run without asking (tainted={tainted}, attach={holds_attachment}, source={source:?})"
                    );
                }
            }
        }
        // ReadOnly tools never ask, so they are not outward / always-allow-able actions.
        assert_ne!(classify_tool("search_tools"), Some(ToolClass::Outward));
    }

    #[test]
    fn get_time_is_readonly_runs_without_asking_and_does_not_taint() {
        assert_eq!(classify_tool("get_time"), Some(ToolClass::ReadOnly));
        assert_eq!(classify_tool("get_time"), classify_tool("search_tools"));
        assert!(!taints_turn("get_time"));
        for tainted in [false, true] {
            for holds_attachment in [false, true] {
                for source in [
                    TurnSource::Brain,
                    TurnSource::Local,
                    TurnSource::Voice,
                    TurnSource::Bubble,
                    TurnSource::Task,
                ] {
                    assert_eq!(
                        decide("get_time", ctx(tainted, holds_attachment, source)),
                        Decision::Run,
                        "get_time must run without asking (tainted={tainted}, attach={holds_attachment}, source={source:?})"
                    );
                }
            }
        }
        assert_ne!(classify_tool("get_time"), Some(ToolClass::Outward));
    }

    #[test]
    fn policy_key_only_for_action_tools() {
        assert_eq!(policy_key("whatsapp", Some("send")), "whatsapp.send");
        assert_eq!(policy_key("whatsapp", Some(" READ ")), "whatsapp.read");
        assert_eq!(policy_key("youtube", Some(" List ")), "youtube.list");
        assert_eq!(policy_key("whatsapp", Some("")), "whatsapp");
        assert_eq!(policy_key("whatsapp", Some("   ")), "whatsapp");
        assert_eq!(policy_key("whatsapp", None), "whatsapp");
        assert_eq!(policy_key("set_timer", Some("start")), "set_timer");
        assert_eq!(policy_key("message", None), "message");
    }

    #[test]
    fn whatsapp_send_and_reply_always_ask() {
        // Owner decision 2026-12-25: every send asks first, WhatsApp included, tainted or not.
        for action in ["send", "reply"] {
            let key = policy_key("whatsapp", Some(action));
            assert_eq!(classify_tool(&key), Some(ToolClass::Outward));
            assert!(!taints_turn(&key));
            for tainted in [false, true] {
                for holds_attachment in [false, true] {
                    for source in [
                        TurnSource::Brain,
                        TurnSource::Local,
                        TurnSource::Voice,
                        TurnSource::Bubble,
                        TurnSource::Task,
                    ] {
                        assert_eq!(
                            decide(&key, ctx(tainted, holds_attachment, source)),
                            Decision::AskFirst,
                            "{key} must ask first (tainted={tainted}, attach={holds_attachment}, source={source:?})"
                        );
                    }
                }
            }
        }
    }

    #[test]
    fn sends_and_deletes_ask_but_reads_and_summaries_run() {
        for key in [
            "message",
            "send_email",
            "whatsapp.send",
            "whatsapp.reply",
            "notifications.reply",
            "delete_note",
            "delete_files",
        ] {
            assert_eq!(
                decide(key, ctx(false, false, TurnSource::Brain)),
                Decision::AskFirst,
                "{key} must ask"
            );
        }
        for key in [
            "whatsapp.read",
            "whatsapp.summarize",
            "notifications.read",
            "notifications.summary",
            "list_notes",
            "read_calendar",
            "find_files",
            "read_file",
        ] {
            for tainted in [false, true] {
                assert_eq!(
                    decide(key, ctx(tainted, false, TurnSource::Brain)),
                    Decision::Run,
                    "{key} must run without asking"
                );
            }
        }
    }

    #[test]
    fn other_outward_tools_still_ask() {
        for key in [
            "message",
            "send_email",
            "notifications",
            "notifications.reply",
            "use_app",
            "whatsapp",
            "youtube",
        ] {
            assert_eq!(classify_tool(key), Some(ToolClass::Outward));
            assert_eq!(
                decide(key, ctx(false, false, TurnSource::Brain)),
                Decision::AskFirst,
                "{key} must still ask"
            );
        }
    }

    #[test]
    fn whatsapp_reads_run_and_taint() {
        for action in ["read", "summarize"] {
            let key = policy_key("whatsapp", Some(action));
            assert_eq!(classify_tool(&key), Some(ToolClass::ReadsUserData));
            assert!(taints_turn(&key), "{key} must taint the turn");
            for tainted in [false, true] {
                for holds_attachment in [false, true] {
                    for source in [
                        TurnSource::Brain,
                        TurnSource::Local,
                        TurnSource::Voice,
                        TurnSource::Bubble,
                        TurnSource::Task,
                    ] {
                        assert_eq!(
                            decide(&key, ctx(tainted, holds_attachment, source)),
                            Decision::Run,
                            "{key} must run (tainted={tainted}, attach={holds_attachment}, source={source:?})"
                        );
                    }
                }
            }
        }
    }

    #[test]
    fn notifications_actions_classes() {
        for a in ["summary", "read", "suggest"] {
            let key = policy_key("notifications", Some(a));
            assert_eq!(classify_tool(&key), Some(ToolClass::ReadsUserData), "{key}");
            assert!(taints_turn(&key), "{key} must taint the turn");
        }
        let key = policy_key("notifications", Some("reply"));
        assert_eq!(classify_tool(&key), Some(ToolClass::Outward));
        for key in [
            policy_key("notifications", None),
            policy_key("notifications", Some("unknown")),
        ] {
            assert_eq!(classify_tool(&key), Some(ToolClass::Outward));
            assert_eq!(
                decide(&key, ctx(false, false, TurnSource::Brain)),
                Decision::AskFirst,
                "{key} must ask"
            );
        }
        assert_eq!(classify_tool("whatsapp.unread"), Some(ToolClass::Outward));
    }

    #[test]
    fn whatsapp_without_action_asks() {
        for key in [
            policy_key("whatsapp", None),
            policy_key("whatsapp", Some("")),
            policy_key("whatsapp", Some("unknown")),
        ] {
            assert_eq!(classify_tool(&key), Some(ToolClass::Outward));
            assert_eq!(
                decide(&key, ctx(false, false, TurnSource::Brain)),
                Decision::AskFirst,
                "{key} must ask"
            );
        }
    }

    #[test]
    fn unknown_youtube_action_asks() {
        assert_eq!(
            decide("youtube.dislike", ctx(false, false, TurnSource::Brain)),
            Decision::AskFirst
        );
    }
    #[test]
    fn rule_saved_action_runs() {
        assert_eq!(
            decide_rule_step("whatsapp.send", Some("whatsapp.send")),
            Decision::Run
        );
        assert_eq!(
            decide_rule_step("notifications.reply", Some("notifications.reply")),
            Decision::Run
        );
    }

    #[test]
    fn rule_other_outward_refused() {
        assert_eq!(
            decide_rule_step("whatsapp.send", Some("notifications.reply")),
            Decision::Refuse
        );
        for tool in [
            "message",
            "delete_note",
            "phone_call",
            "whatsapp.send",
            "schedule",
            "change_rule",
            "delete_rule",
        ] {
            assert_eq!(decide_rule_step(tool, None), Decision::Refuse, "{tool}");
        }
        assert_eq!(decide_rule_step("set_alarm", None), Decision::Refuse);
        assert_eq!(decide_rule_step("no_such_tool", None), Decision::Refuse);
    }

    #[test]
    fn list_rules_is_readonly_and_allowed_in_rules() {
        assert_eq!(classify_tool("list_rules"), Some(ToolClass::ReadOnly));
        assert!(!taints_turn("list_rules"));
        assert_eq!(decide_rule_step("list_rules", None), Decision::Run);
        assert_eq!(
            decide("list_rules", ctx(true, false, TurnSource::Brain)),
            Decision::Run
        );
    }

    #[test]
    fn rule_reads_run() {
        for tool in [
            "read_calendar",
            "list_notes",
            "notifications.summary",
            "notifications.read",
            "device_info",
            "get_time",
            "web_search",
            "fetch_page",
        ] {
            assert_eq!(decide_rule_step(tool, None), Decision::Run, "{tool}");
        }
    }

    #[test]
    fn rule_never_asks() {
        for (tool, _) in TOOL_TABLE {
            for saved in [None, Some("whatsapp.send"), Some("notifications.reply")] {
                assert_ne!(decide_rule_step(tool, saved), Decision::AskFirst, "{tool}");
            }
        }
    }

    #[test]
    fn task_rule_step_blocks_only_rule_making_tools() {
        for tool in TASK_RULE_BLOCKED {
            assert_eq!(decide_task_rule_step(tool), Decision::Refuse, "{tool}");
        }
        for tool in [
            "list_rules",
            "web_search",
            "fetch_page",
            "list_notes",
            "read_file",
            "get_time",
            "set_alarm",
            "no_such_tool",
        ] {
            assert_eq!(decide_task_rule_step(tool), Decision::Run, "{tool}");
        }
    }

    #[test]
    fn ask_me_tap_only_saved_action() {
        assert_eq!(
            decide_ask_me_tap("whatsapp.send", "whatsapp.send"),
            Decision::Run
        );
        assert_eq!(
            decide_ask_me_tap("message", "whatsapp.send"),
            Decision::Refuse
        );
        assert_eq!(
            decide_ask_me_tap("read_calendar", "whatsapp.send"),
            Decision::Refuse
        );
    }

    #[test]
    fn skill_action_allows_only_listed_actions_of_limited_tools() {
        let allowed = vec!["calendar.read".to_string(), "notes.list".to_string()];
        // Unlimited tool runs regardless of action.
        assert_eq!(
            decide_skill_action(&allowed, "get_time", None),
            Decision::Run
        );
        assert_eq!(
            decide_skill_action(&allowed, "clock", Some("alarm")),
            Decision::Run
        );
        // Allowed action runs.
        assert_eq!(
            decide_skill_action(&allowed, "calendar", Some("read")),
            Decision::Run
        );
        // Other action refused.
        assert_eq!(
            decide_skill_action(&allowed, "calendar", Some("add")),
            Decision::Refuse
        );
        // Missing action refused.
        assert_eq!(
            decide_skill_action(&allowed, "calendar", None),
            Decision::Refuse
        );
    }
}

use std::sync::OnceLock;

use nova_types::{LlmRole, LlmTurn, ToolCall};
use regex::Regex;

use crate::prompts::parse_iso_local_datetime;

use super::taint::sanitize_markup;
use super::WHATSAPP_FOLLOW_UP_RETRY_HINT;

pub(super) const RECALL_MINUTES: i64 = 10;
/// Most tool turns the exchange log keeps (newest win).
pub(super) const MAX_LOGGED_EXCHANGES: usize = 12;
pub(super) const RECALL_SCAN_TURNS: usize = 6;
pub(crate) const RECALL_TOOLS: [&str; 3] = ["whatsapp", "youtube", "notifications"];

pub(super) fn recall_tools(exchange: &[LlmTurn]) -> &'static [&'static str] {
    for t in exchange.iter().rev() {
        match t.tool.as_deref() {
            Some("whatsapp") => return &["whatsapp"],
            Some("youtube") => return &["youtube"],
            _ => {}
        }
    }
    if exchange
        .iter()
        .any(|t| t.tool.as_deref() == Some("notifications"))
    {
        &["notifications"]
    } else {
        &[]
    }
}

#[derive(Debug, Clone, PartialEq)]
pub(super) struct Remembered {
    pub user_text: String,
    pub reply_text: String,
    pub exchange: Vec<LlmTurn>,
    pub at: String,
}

pub(super) fn is_whatsapp_call(call: &ToolCall, result: &str) -> bool {
    match call.tool.as_str() {
        "whatsapp" => true,
        "notifications" => {
            let app_matches = call
                .args
                .get("who")
                .is_some_and(|a| a.to_ascii_lowercase().contains("whatsapp"));
            app_matches || result.to_ascii_lowercase().contains("whatsapp")
        }
        _ => false,
    }
}

fn days_from_civil(y: i32, m: u32, d: u32) -> i64 {
    let y = y as i64 - i64::from(m <= 2);
    let era = y.div_euclid(400);
    let yoe = y.rem_euclid(400);
    let m = m as i64;
    let d = d as i64;
    let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

pub(super) fn minutes_between(from_iso: &str, to_iso: &str) -> Option<i64> {
    let (y1, m1, d1, h1, min1) = parse_iso_local_datetime(from_iso)?;
    let (y2, m2, d2, h2, min2) = parse_iso_local_datetime(to_iso)?;
    let t1 = days_from_civil(y1, m1, d1) * 1440 + h1 as i64 * 60 + min1 as i64;
    let t2 = days_from_civil(y2, m2, d2) * 1440 + h2 as i64 * 60 + min2 as i64;
    Some(t2 - t1)
}

pub(super) fn is_fresh(r: &Remembered, now_iso: &str) -> bool {
    matches!(minutes_between(&r.at, now_iso), Some(m) if (0..RECALL_MINUTES).contains(&m))
}

pub(super) fn trim_whatsapp_results(exchange: Vec<LlmTurn>) -> Vec<LlmTurn> {
    exchange
        .into_iter()
        .map(|mut t| {
            if t.tool.as_deref() == Some("whatsapp") {
                if let Some(first) = t.text.lines().next() {
                    t.text = first.to_string();
                }
            }
            t
        })
        .collect()
}

pub(super) fn asks_to_summarize(input: &str) -> bool {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)\b(summarize|summarise|summary)\b").unwrap())
        .is_match(input)
}

pub(super) fn whatsapp_retry_hint(input: &str) -> &'static str {
    if asks_to_summarize(input) {
        "Call whatsapp with action summarize now."
    } else {
        WHATSAPP_FOLLOW_UP_RETRY_HINT
    }
}

/// Any `notifications` call is recall-eligible, so "send 2" after a `suggest`
/// still has the tool, whatever app the chat was in.
pub(super) fn is_notifications_call(call: &ToolCall) -> bool {
    call.tool == "notifications"
}

pub(super) fn is_youtube_call(call: &ToolCall) -> bool {
    call.tool == "youtube"
}

pub(super) fn is_follow_up(input: &str) -> bool {
    static RE: OnceLock<Regex> = OnceLock::new();
    let re = RE.get_or_init(|| {
        Regex::new(
            r"(?i)\b(another|again|him|her|he|she|they|them|that|this|it|reply|replied|said|say|says|chat|message|messages|whatsapp|summarize|summarise|summary|last|send|read)\b",
        )
        .unwrap()
    });
    re.is_match(input)
}

pub(super) fn is_youtube_follow_up(input: &str) -> bool {
    static RE: OnceLock<Regex> = OnceLock::new();
    let re = RE.get_or_init(|| {
        Regex::new(
            r"(?i)(?:^\s*\d+\s*$|\b(?:pause|resume|continue|play|stop|back|next|list|screen|videos?|the\s+(?:first|second|third)|number\s+\d+)\b)",
        )
        .unwrap()
    });
    re.is_match(input)
}

pub(super) fn is_recall_follow_up(youtube: bool, input: &str) -> bool {
    if youtube {
        is_youtube_follow_up(input)
    } else {
        is_follow_up(input)
    }
}

pub(super) fn insert_into(history: &[LlmTurn], r: &Remembered) -> Option<Vec<LlmTurn>> {
    if history.len() < 2 {
        return None;
    }
    let user = sanitize_markup(&r.user_text);
    let reply = sanitize_markup(&r.reply_text);
    let start = history.len().saturating_sub(RECALL_SCAN_TURNS);
    let idx = (start..history.len() - 1).rev().find(|&i| {
        history[i].role == LlmRole::User
            && history[i].tool.is_none()
            && history[i].text == user
            && history[i + 1].role == LlmRole::Model
            && history[i + 1].tool.is_none()
            && history[i + 1].text == reply
    })?;
    let mut out = Vec::with_capacity(history.len() + r.exchange.len());
    out.extend_from_slice(&history[..=idx]);
    out.extend_from_slice(&r.exchange);
    out.extend_from_slice(&history[idx + 1..]);
    Some(out)
}

fn is_pair_at(history: &[LlmTurn], i: usize, user: &str, reply: &str) -> bool {
    i + 1 < history.len()
        && history[i].role == LlmRole::User
        && history[i].tool.is_none()
        && history[i].text == user
        && history[i + 1].role == LlmRole::Model
        && history[i + 1].tool.is_none()
        && history[i + 1].text == reply
}

/// Whether `r`'s user message is immediately followed by its reply anywhere in `history`.
pub(super) fn has_pair(history: &[LlmTurn], r: &Remembered) -> bool {
    let user = sanitize_markup(&r.user_text);
    let reply = sanitize_markup(&r.reply_text);
    (0..history.len()).any(|i| is_pair_at(history, i, &user, &reply))
}

/// Puts each logged exchange right after its user message, searching the whole `history`.
/// Newer entries claim later matching pairs first, so a repeated request maps to the same
/// place every turn; entries whose pair is missing are skipped.
pub(super) fn insert_all(history: &[LlmTurn], log: &[Remembered]) -> Vec<LlmTurn> {
    let mut at: Vec<Option<&Remembered>> = vec![None; history.len()];
    for r in log.iter().rev() {
        let user = sanitize_markup(&r.user_text);
        let reply = sanitize_markup(&r.reply_text);
        if let Some(i) = (0..history.len())
            .rev()
            .find(|&i| at[i].is_none() && is_pair_at(history, i, &user, &reply))
        {
            at[i] = Some(r);
        }
    }
    let extra: usize = at.iter().flatten().map(|r| r.exchange.len()).sum();
    let mut out = Vec::with_capacity(history.len() + extra);
    for (t, r) in history.iter().zip(&at) {
        out.push(t.clone());
        if let Some(r) = r {
            out.extend_from_slice(&r.exchange);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use nova_types::LlmRole;

    use super::*;

    fn call(tool: &str, args: &[(&str, &str)]) -> ToolCall {
        let mut map = HashMap::new();
        for (k, v) in args {
            map.insert((*k).to_string(), (*v).to_string());
        }
        ToolCall {
            tool: tool.to_string(),
            args: map,
        }
    }

    fn turn(role: LlmRole, text: &str, tool: Option<&str>) -> LlmTurn {
        LlmTurn {
            role,
            text: text.to_string(),
            tool: tool.map(str::to_string),
        }
    }

    #[test]
    fn whatsapp_calls_are_recognised() {
        assert!(is_whatsapp_call(&call("whatsapp", &[]), "ok"));
        assert!(is_whatsapp_call(
            &call("notifications", &[("who", "WhatsApp")]),
            ""
        ));
        assert!(is_whatsapp_call(
            &call("notifications", &[("action", "read")]),
            "#2 WhatsApp Business · MAHENDRA BAGHEL: How are you doing"
        ));
        assert!(!is_whatsapp_call(&call("set_timer", &[]), "ok"));
        assert!(!is_whatsapp_call(
            &call("notifications", &[]),
            "#1 Gmail · Bob: hi"
        ));
    }

    #[test]
    fn recall_keeps_notifications_after_suggest() {
        let ex = vec![
            turn(LlmRole::Model, "notifications", None),
            turn(LlmRole::User, "Mom: lunch?", Some("notifications")),
        ];
        assert_eq!(recall_tools(&ex), &["notifications"]);
    }

    #[test]
    fn unread_question_gets_generic_whatsapp_hint() {
        assert_eq!(
            whatsapp_retry_hint("any unread messages?"),
            WHATSAPP_FOLLOW_UP_RETRY_HINT
        );
        assert!(!whatsapp_retry_hint("any unread messages?").contains("unread now"));
    }

    #[test]
    fn notifications_calls_are_recall_eligible() {
        assert!(is_notifications_call(&call("notifications", &[])));
        assert!(!is_notifications_call(&call("whatsapp", &[])));
    }

    #[test]
    fn minutes_across_midnight() {
        assert_eq!(
            minutes_between("2026-12-31T23:55", "2027-01-01T00:03"),
            Some(8)
        );
        assert_eq!(
            minutes_between("2026-02-28T23:50", "2026-03-01T00:05"),
            Some(15)
        );
        assert_eq!(
            minutes_between("2024-02-28T23:50", "2024-03-01T00:05"),
            Some(1455)
        );
        assert_eq!(minutes_between("bad", "2027-01-01T00:03"), None);
    }

    #[test]
    fn fresh_for_ten_minutes() {
        let r = Remembered {
            user_text: "u".into(),
            reply_text: "m".into(),
            exchange: vec![],
            at: "2026-12-22T16:17".into(),
        };
        assert!(is_fresh(&r, "2026-12-22T16:17"));
        assert!(is_fresh(&r, "2026-12-22T16:26"));
        assert!(!is_fresh(&r, "2026-12-22T16:27"));
        assert!(!is_fresh(&r, "2026-12-22T16:10"));
    }

    #[test]
    fn exchange_goes_between_pair() {
        let history = vec![
            turn(LlmRole::User, "hi", None),
            turn(LlmRole::Model, "Hello!", None),
            turn(LlmRole::User, "send test 1", None),
            turn(LlmRole::Model, "Sent.", None),
        ];
        let exchange = vec![
            turn(LlmRole::Model, "call", None),
            turn(LlmRole::User, "result", Some("whatsapp")),
        ];
        let r = Remembered {
            user_text: "send test 1".into(),
            reply_text: "Sent.".into(),
            exchange: exchange.clone(),
            at: "2026-12-22T16:17".into(),
        };
        let got = insert_into(&history, &r).expect("pair should be found");
        assert_eq!(
            got,
            vec![
                turn(LlmRole::User, "hi", None),
                turn(LlmRole::Model, "Hello!", None),
                turn(LlmRole::User, "send test 1", None),
                exchange[0].clone(),
                exchange[1].clone(),
                turn(LlmRole::Model, "Sent.", None),
            ]
        );
    }

    #[test]
    fn pair_missing_means_no_insert() {
        let history = vec![
            turn(LlmRole::User, "hi", None),
            turn(LlmRole::Model, "Hello!", None),
            turn(LlmRole::User, "send test 1", None),
            turn(LlmRole::Model, "Sent.", None),
        ];
        let r = Remembered {
            user_text: "something else".into(),
            reply_text: "Sent.".into(),
            exchange: vec![],
            at: "2026-12-22T16:17".into(),
        };
        assert_eq!(insert_into(&history, &r), None);
    }

    #[test]
    fn old_pair_out_of_scan_is_ignored() {
        let history = vec![
            turn(LlmRole::User, "send test 1", None),
            turn(LlmRole::Model, "Sent.", None),
            turn(LlmRole::User, "u1", None),
            turn(LlmRole::Model, "m1", None),
            turn(LlmRole::User, "u2", None),
            turn(LlmRole::Model, "m2", None),
            turn(LlmRole::User, "u3", None),
            turn(LlmRole::Model, "m3", None),
            turn(LlmRole::User, "u4", None),
            turn(LlmRole::Model, "m4", None),
        ];
        let r = Remembered {
            user_text: "send test 1".into(),
            reply_text: "Sent.".into(),
            exchange: vec![],
            at: "2026-12-22T16:17".into(),
        };
        assert_eq!(insert_into(&history, &r), None);
    }

    #[test]
    fn is_follow_up_words() {
        assert!(is_follow_up("send another one saying test 2"));
        assert!(is_follow_up("what did he say"));
        assert!(is_follow_up("summarize that chat"));
        assert!(is_follow_up("reply to that saying got it"));
        assert!(!is_follow_up("hello"));
        assert!(!is_follow_up("what's the time"));
        assert!(!is_follow_up("set a timer for 2 minutes"));
    }

    #[test]
    fn is_youtube_follow_up_words() {
        for msg in [
            "pause",
            "pause the video",
            "resume",
            "continue",
            "play",
            "play 2",
            "stop",
            "back",
            "go back",
            "next",
            "list",
            "what videos are on the screen",
            "2",
            " 3 ",
            "the first",
            "the second one",
            "the third",
            "number 2",
        ] {
            assert!(is_youtube_follow_up(msg), "expected match for {msg:?}");
        }
        for msg in [
            "hello",
            "what's the time",
            "set a timer for 2 minutes",
            "send another one saying test 2",
        ] {
            assert!(!is_youtube_follow_up(msg), "unexpected match for {msg:?}");
        }
    }

    #[test]
    fn recall_tools_most_recent_between_whatsapp_and_youtube() {
        let wa_then_yt = vec![
            turn(LlmRole::User, "sent", Some("whatsapp")),
            turn(LlmRole::User, "list", Some("youtube")),
        ];
        assert_eq!(recall_tools(&wa_then_yt), &["youtube"]);

        let yt_then_wa = vec![
            turn(LlmRole::User, "list", Some("youtube")),
            turn(LlmRole::User, "sent", Some("whatsapp")),
        ];
        assert_eq!(recall_tools(&yt_then_wa), &["whatsapp"]);
    }

    #[test]
    fn trim_whatsapp_results_preserves_youtube_list() {
        let list = "Top two: A, and B.\n1. A | ch\n2. B | ch";
        let out = trim_whatsapp_results(vec![
            turn(LlmRole::User, "Sent.\nExtra", Some("whatsapp")),
            turn(LlmRole::User, list, Some("youtube")),
        ]);
        assert_eq!(out[0].text, "Sent.");
        assert_eq!(out[1].text, list);
    }

    fn entry(user: &str, reply: &str, exchange: Vec<LlmTurn>) -> Remembered {
        Remembered {
            user_text: user.into(),
            reply_text: reply.into(),
            exchange,
            at: "2026-12-22T16:17".into(),
        }
    }

    #[test]
    fn insert_all_puts_every_exchange_after_its_user_message() {
        let mut history = vec![
            turn(LlmRole::User, "send test 1", None),
            turn(LlmRole::Model, "Sent.", None),
        ];
        for i in 0..5 {
            history.push(turn(LlmRole::User, &format!("u{i}"), None));
            history.push(turn(LlmRole::Model, &format!("m{i}"), None));
        }
        let ex1 = vec![
            turn(LlmRole::Model, "call1", None),
            turn(LlmRole::User, "r1", Some("whatsapp")),
        ];
        let ex2 = vec![
            turn(LlmRole::Model, "call2", None),
            turn(LlmRole::User, "r2", Some("set_timer")),
        ];
        let log = vec![
            entry("send test 1", "Sent.", ex1.clone()),
            entry("u4", "m4", ex2.clone()),
            entry("gone", "Sent.", vec![turn(LlmRole::Model, "x", None)]),
        ];
        let got = insert_all(&history, &log);
        assert_eq!(got.len(), history.len() + 4);
        assert_eq!(&got[1..3], &ex1[..]);
        assert_eq!(got[3], history[1]);
        let n = got.len();
        assert_eq!(&got[n - 3..n - 1], &ex2[..]);
        assert_eq!(got[n - 1], history[history.len() - 1]);
        assert_eq!(insert_all(&history, &log), got);
    }

    #[test]
    fn insert_all_repeated_request_maps_newest_to_latest() {
        let history = vec![
            turn(LlmRole::User, "timer", None),
            turn(LlmRole::Model, "Set.", None),
            turn(LlmRole::User, "timer", None),
            turn(LlmRole::Model, "Set.", None),
        ];
        let old = vec![turn(LlmRole::User, "old", Some("set_timer"))];
        let new = vec![turn(LlmRole::User, "new", Some("set_timer"))];
        let got = insert_all(
            &history,
            &[
                entry("timer", "Set.", old.clone()),
                entry("timer", "Set.", new.clone()),
            ],
        );
        assert_eq!(got[1], old[0]);
        assert_eq!(got[4], new[0]);
        assert!(has_pair(&history, &entry("timer", "Set.", vec![])));
        assert!(!has_pair(&history, &entry("timer", "Nope.", vec![])));
    }
}

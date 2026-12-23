use std::sync::OnceLock;

use nova_types::{LlmRole, LlmTurn, ToolCall};
use regex::Regex;

use crate::prompts::parse_iso_local_datetime;

use super::taint::sanitize_markup;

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

/// Whether `r`'s user message and reply are among the last `RECALL_SCAN_TURNS` turns of `history`.
pub(super) fn pair_in_scan(history: &[LlmTurn], r: &Remembered) -> bool {
    if history.len() < 2 {
        return false;
    }
    let user = sanitize_markup(&r.user_text);
    let reply = sanitize_markup(&r.reply_text);
    let start = history.len().saturating_sub(RECALL_SCAN_TURNS);
    (start..history.len() - 1)
        .rev()
        .any(|i| is_pair_at(history, i, &user, &reply))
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

/// The last `notifications suggest`: which notification to reply to and the options the reply
/// listed, so "send 2" resolves from core state and not from the chat history.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct Suggested {
    pub id: u32,
    pub who: String,
    pub options: Vec<String>,
    pub at: String,
}

impl Suggested {
    /// From a `suggest` result ("Chat: Mom (Messages), reply id 3 ...") and the reply that
    /// listed the options ("1. ... 2. ..."). None unless both are there.
    pub(super) fn from_turn(result: &str, reply: &str, at: &str) -> Option<Self> {
        static RE: OnceLock<Regex> = OnceLock::new();
        let re =
            RE.get_or_init(|| Regex::new(r"(?m)^Chat: (.*) \([^()]*\), reply id (\d+)$").unwrap());
        let caps = re.captures(result)?;
        let options = numbered_options(reply);
        if options.len() < 2 {
            return None;
        }
        Some(Self {
            id: caps[2].parse().ok()?,
            who: caps[1].trim().to_string(),
            options,
            at: at.to_string(),
        })
    }

    pub(super) fn is_fresh(&self, now_iso: &str) -> bool {
        matches!(minutes_between(&self.at, now_iso), Some(m) if (0..RECALL_MINUTES).contains(&m))
    }

    /// Fills a `notifications reply` from this suggestion: the option the user picked
    /// ("send 2"; else a bare pick the model wrote as text) and the notification id.
    pub(super) fn resolve(&self, call: &mut ToolCall, input: &str) {
        let is_reply = call
            .args
            .get("action")
            .is_some_and(|a| a.trim().eq_ignore_ascii_case("reply"));
        if call.tool != "notifications" || !is_reply {
            return;
        }
        let text = call.args.get("text").map(|t| t.trim()).unwrap_or("");
        let pick = pick_number(input).or_else(|| pick_number(text));
        let picked = pick.and_then(|n| self.options.get(n.wrapping_sub(1)));
        let same_chat = call.args.get("who").is_none_or(|w| {
            let (w, who) = (w.trim().to_lowercase(), self.who.to_lowercase());
            w.is_empty() || who.contains(&w) || w.contains(&who)
        });
        // An id the model set is kept unless it is this suggestion's or an option number.
        let id_ok = call.args.get("id").is_none_or(|id| {
            id.trim()
                .parse::<usize>()
                .is_ok_and(|n| n == self.id as usize || (1..=self.options.len()).contains(&n))
        });
        if let Some(option) = picked.filter(|_| same_chat && id_ok) {
            call.args.insert("text".to_string(), option.clone());
            call.args.insert("id".to_string(), self.id.to_string());
        } else if same_chat && !call.args.contains_key("id") {
            call.args.insert("id".to_string(), self.id.to_string());
        }
    }
}

/// The options of a numbered list, in order: one per line, or all on the line where "1." starts
/// the line or follows a colon ("1. A 2. B 3. C", "Options: 1. A 2. B"). Numbers inside prose
/// ("at 1. Then 2.") are not options.
pub(super) fn numbered_options(text: &str) -> Vec<String> {
    let bytes = text.as_bytes();
    // A line start, or right after a colon ("Here are three options: 1. A 2. B").
    let line_start = |i: usize| {
        let before = text[..i].trim_end_matches([' ', '\t']);
        before.is_empty() || before.ends_with('\n') || before.ends_with(':')
    };
    let mut starts: Vec<(usize, usize)> = Vec::new();
    let mut from = 0;
    let mut one_line = false;
    for n in 1..=9u8 {
        let digit = b'0' + n;
        let found = (from..bytes.len()).find(|&i| {
            bytes[i] == digit
                && (i == 0 || bytes[i - 1].is_ascii_whitespace())
                && matches!(bytes.get(i + 1), Some(b'.' | b')'))
                && bytes.get(i + 2).is_some_and(|c| c.is_ascii_whitespace())
                && if n == 1 || !one_line {
                    line_start(i)
                } else {
                    !text[from..i].contains('\n')
                }
        });
        let found = match found {
            None if n == 2 => {
                // No second option at a line start: try "1. A 2. B" on the first option's line.
                one_line = true;
                (from..bytes.len()).find(|&i| {
                    bytes[i] == digit
                        && bytes[i - 1].is_ascii_whitespace()
                        && matches!(bytes.get(i + 1), Some(b'.' | b')'))
                        && bytes.get(i + 2).is_some_and(|c| c.is_ascii_whitespace())
                        && !text[from..i].contains('\n')
                })
            }
            f => f,
        };
        let Some(i) = found else { break };
        starts.push((i, i + 2));
        from = i + 2;
    }
    starts
        .iter()
        .enumerate()
        .map(|(k, &(_, body))| {
            let end = starts.get(k + 1).map_or(text.len(), |&(next, _)| next);
            text[body..end]
                .trim()
                .trim_matches(|c| matches!(c, '"' | '\u{201c}' | '\u{201d}'))
                .trim()
                .to_string()
        })
        .filter(|o| !o.is_empty())
        .collect()
}

/// The option number in a pick such as "send 2", "2", "option 2" or "the second one".
pub(super) fn pick_number(text: &str) -> Option<usize> {
    static RE: OnceLock<Regex> = OnceLock::new();
    let re = RE.get_or_init(|| {
        Regex::new(
            r"(?i)^\s*(?:(?:ok|okay|yes)[,\s]+)?(?:(?:send|reply|pick|choose|use|go\s+with)\s+(?:with\s+)?)?(?:the\s+)?(?:#|option\s+|number\s+|no\.?\s*)?(\d|first|second|third|1st|2nd|3rd)(?:\s+one)?(?:\s+option)?\s*(?:please)?\s*[.!]?\s*$",
        )
        .unwrap()
    });
    let caps = re.captures(text)?;
    match caps[1].to_ascii_lowercase().as_str() {
        "first" | "1st" => Some(1),
        "second" | "2nd" => Some(2),
        "third" | "3rd" => Some(3),
        d => d.parse().ok().filter(|n| *n > 0),
    }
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
    fn pair_in_scan_finds_recent_pair() {
        let history = vec![
            turn(LlmRole::User, "hi", None),
            turn(LlmRole::Model, "Hello!", None),
            turn(LlmRole::User, "send test 1", None),
            turn(LlmRole::Model, "Sent.", None),
        ];
        let r = Remembered {
            user_text: "send test 1".into(),
            reply_text: "Sent.".into(),
            exchange: vec![],
            at: "2026-12-22T16:17".into(),
        };
        assert!(pair_in_scan(&history, &r));
    }

    #[test]
    fn pair_missing_is_not_in_scan() {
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
        assert!(!pair_in_scan(&history, &r));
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
        assert!(!pair_in_scan(&history, &r));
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

    #[test]
    fn has_pair_needs_reply_right_after_user() {
        let history = vec![
            turn(LlmRole::User, "timer", None),
            turn(LlmRole::Model, "Set.", None),
        ];
        let r = |reply: &str| Remembered {
            user_text: "timer".into(),
            reply_text: reply.into(),
            exchange: vec![],
            at: "2026-12-22T16:17".into(),
        };
        assert!(has_pair(&history, &r("Set.")));
        assert!(!has_pair(&history, &r("Nope.")));
    }

    const SUGGEST_RESULT: &str =
        "Chat: Mom (Messages), reply id 3\n- lunch?\nWrite 3 short replies";

    fn suggested() -> Suggested {
        Suggested::from_turn(
            SUGGEST_RESULT,
            "1. Can't today, sorry 2. Call you later 3. On my way",
            "2026-12-22T16:17",
        )
        .expect("suggestion")
    }

    #[test]
    fn suggestion_keeps_id_who_and_options() {
        let s = suggested();
        assert_eq!(s.id, 3);
        assert_eq!(s.who, "Mom");
        assert_eq!(
            s.options,
            vec!["Can't today, sorry", "Call you later", "On my way"]
        );
        let lines = Suggested::from_turn(SUGGEST_RESULT, "1) \"Yes\"\n2) No\n", "t").unwrap();
        assert_eq!(lines.options, vec!["Yes", "No"]);
        assert_eq!(Suggested::from_turn(SUGGEST_RESULT, "Sure.", "t"), None);
        let colon = Suggested::from_turn(
            SUGGEST_RESULT,
            "Here are three options: 1. Yes 2. No 3. Later",
            "t",
        )
        .unwrap();
        assert_eq!(colon.options, vec!["Yes", "No", "Later"]);
        assert_eq!(Suggested::from_turn("Mom: hi", "1. a 2. b", "t"), None);
        assert!(s.is_fresh("2026-12-22T16:26"));
        assert!(!s.is_fresh("2026-12-22T16:27"));
    }

    #[test]
    fn picks_are_numbers_or_ordinals() {
        for (text, n) in [
            ("send 2", 2),
            ("2", 2),
            ("Send option 3.", 3),
            ("the second one", 2),
            ("ok send the first one", 1),
            ("reply with number 1", 1),
        ] {
            assert_eq!(pick_number(text), Some(n), "{text:?}");
        }
        for text in [
            "send 2 dollars to Bob",
            "set a timer for 2 minutes",
            "hi",
            "",
        ] {
            assert_eq!(pick_number(text), None, "{text:?}");
        }
    }

    #[test]
    fn send_n_fills_option_text_and_id() {
        let mut c = call("notifications", &[("action", "reply"), ("text", "send 2")]);
        suggested().resolve(&mut c, "send 2");
        assert_eq!(c.args["text"], "Call you later");
        assert_eq!(c.args["id"], "3");

        let mut c = call(
            "notifications",
            &[("action", "reply"), ("id", "2"), ("text", "2")],
        );
        suggested().resolve(&mut c, "the second one");
        assert_eq!(c.args["text"], "Call you later");
        assert_eq!(c.args["id"], "3", "an option number is not an id");
    }

    #[test]
    fn own_words_keep_text_and_get_id_for_same_chat() {
        let mut c = call(
            "notifications",
            &[
                ("action", "reply"),
                ("who", "mom"),
                ("text", "Running late"),
            ],
        );
        suggested().resolve(&mut c, "reply to mom running late");
        assert_eq!(c.args["text"], "Running late");
        assert_eq!(c.args["id"], "3");

        let mut c = call(
            "notifications",
            &[("action", "reply"), ("who", "Bob"), ("text", "hi")],
        );
        suggested().resolve(&mut c, "reply to bob hi");
        assert!(
            !c.args.contains_key("id"),
            "another chat keeps its own target"
        );

        let mut c = call("notifications", &[("action", "read")]);
        suggested().resolve(&mut c, "send 2");
        assert!(!c.args.contains_key("text"));
    }

    #[test]
    fn pick_for_another_chat_is_not_overridden() {
        let mut c = call(
            "notifications",
            &[("action", "reply"), ("who", "Bob"), ("text", "2")],
        );
        suggested().resolve(&mut c, "send 2");
        assert_eq!(c.args["text"], "2");
        assert!(!c.args.contains_key("id"));

        // An id from a later read is another notification.
        let mut c = call(
            "notifications",
            &[("action", "reply"), ("id", "17"), ("text", "2")],
        );
        suggested().resolve(&mut c, "send 2");
        assert_eq!(c.args["text"], "2");
        assert_eq!(c.args["id"], "17");
    }

    #[test]
    fn options_start_at_a_line_start() {
        assert!(numbered_options("Meet at 1. Then 2. ok").is_empty());
        assert_eq!(
            numbered_options("Here are three options: 1. A 2. B 3. C"),
            vec!["A", "B", "C"]
        );
        assert_eq!(
            numbered_options("You could say:\n1. A\n2. B"),
            vec!["A", "B"]
        );
        assert_eq!(numbered_options("Sure:\n1. A\n2. B"), vec!["A", "B"]);
        assert_eq!(numbered_options("1. A 2. B 3. C"), vec!["A", "B", "C"]);
        assert_eq!(
            numbered_options("1. A\n2. B, at 3. pm"),
            vec!["A", "B, at 3. pm"]
        );
    }
}

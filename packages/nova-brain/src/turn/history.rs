use std::collections::HashMap;

use nova_types::{ChatTurn, LlmRequest, LlmRole, LlmTurn, ToolCall};

use crate::native_tools::to_open_api_json;
use crate::tool_wire;

use super::claims::{is_options_list, is_refusal};
use super::loop_::build_request;
use super::recall::{is_fresh, Remembered};
use super::taint::sanitize_markup;
use super::{
    TurnCtx, TurnState, LATIN_MAX_CODE_POINT, MAX_CALL_REPLAY_CHARS, NOT_MODEL_OUTPUT, SCREEN_CUT,
    TEMPLATE_TOKENS_PER_MESSAGE, TOKENS_PER_IMAGE,
};

pub(super) const MAX_HISTORY_EXCHANGES: usize = 3;
pub(super) const MAX_HISTORY_RESULT_CHARS: usize = 200;

fn is_history_excluded_tool(tool: &str) -> bool {
    matches!(tool, "search_tools" | "skill_read" | "get_time")
}

/// Real tool call/result pairs from a logged exchange, leaving out `search_tools`, `skill_read`
/// and `get_time` (including the router's synthetic `search_tools` pair), with results capped.
pub(super) fn replay_pairs(exchange: &[LlmTurn]) -> Vec<LlmTurn> {
    let mut out = Vec::new();
    let mut i = 0;
    while i + 1 < exchange.len() {
        let (call, res) = (&exchange[i], &exchange[i + 1]);
        if call.role == LlmRole::Model && call.tool.is_none() && res.role == LlmRole::User {
            if let Some(tool) = res.tool.as_deref() {
                if !is_history_excluded_tool(tool)
                    && tool_wire::parse_call_turn(&call.text).is_some_and(|c| c.tool == tool)
                {
                    out.push(call.clone());
                    out.push(LlmTurn {
                        role: LlmRole::User,
                        text: cap(&res.text, MAX_HISTORY_RESULT_CHARS),
                        tool: Some(tool.to_string()),
                    });
                    i += 2;
                    continue;
                }
            }
        }
        i += 1;
    }
    out
}

/// Splices up to the last `MAX_HISTORY_EXCHANGES` fresh logged tool exchanges into plain
/// history, placing each turn's real tool call and capped result between its user message and
/// its reply. Freshness uses the same `is_fresh` check that drives taint.
pub(super) fn splice_exchanges(
    turns: Vec<LlmTurn>,
    logged: &[Remembered],
    now: &str,
) -> Vec<LlmTurn> {
    let candidates: Vec<(String, String, Vec<LlmTurn>)> = logged
        .iter()
        .filter(|r| is_fresh(r, now))
        .filter_map(|r| {
            let pairs = replay_pairs(&r.exchange);
            if pairs.is_empty() {
                return None;
            }
            Some((
                sanitize_markup(&r.user_text),
                sanitize_markup(&r.reply_text),
                pairs,
            ))
        })
        .collect();
    if candidates.is_empty() || turns.len() < 2 {
        return turns;
    }

    let mut used = vec![false; candidates.len()];
    let mut splices: Vec<(usize, usize)> = Vec::new();
    let mut i = turns.len() - 1;
    while i > 0 && splices.len() < MAX_HISTORY_EXCHANGES {
        i -= 1;
        if turns[i].role == LlmRole::User
            && turns[i].tool.is_none()
            && turns[i + 1].role == LlmRole::Model
            && turns[i + 1].tool.is_none()
        {
            if let Some(ci) = (0..candidates.len()).rev().find(|&ci| {
                !used[ci]
                    && candidates[ci].0 == turns[i].text
                    && candidates[ci].1 == turns[i + 1].text
            }) {
                used[ci] = true;
                splices.push((i, ci));
                i = i.saturating_sub(1);
            }
        }
    }
    if splices.is_empty() {
        return turns;
    }
    splices.sort_unstable_by_key(|(pos, _)| *pos);

    let mut out = Vec::with_capacity(turns.len() + splices.len() * 2);
    let mut si = 0;
    for (idx, turn) in turns.into_iter().enumerate() {
        out.push(turn);
        if si < splices.len() && splices[si].0 == idx {
            out.extend(candidates[splices[si].1].2.iter().cloned());
            si += 1;
        }
    }
    out
}

pub(super) fn refit_turns(ctx: &TurnCtx<'_>, state: &mut TurnState) {
    let prev_turns = std::mem::take(&mut state.turns);
    state.turns = fit(prev_turns, ctx.window, ctx.config.max_tokens, |h| {
        build_request(ctx, state, h)
    })
    .unwrap_or_default();
}

pub(super) fn recent(history: &[ChatTurn], max: usize) -> Vec<LlmTurn> {
    let mut filtered: Vec<&ChatTurn> = Vec::with_capacity(history.len());
    for t in history {
        if t.text.trim().is_empty() || (!t.from_user && NOT_MODEL_OUTPUT.contains(&t.text.trim())) {
            continue;
        }
        if !t.from_user
            && ((is_refusal(&t.text) && !is_options_list(&t.text))
                || t.text.contains("you didn't answer in time"))
        {
            if filtered.last().is_some_and(|prev| prev.from_user) {
                filtered.pop();
            }
            continue;
        }
        filtered.push(t);
    }
    let start = filtered.len().saturating_sub(max);
    let mapped = filtered[start..]
        .iter()
        .map(|t| LlmTurn {
            role: if t.from_user {
                LlmRole::User
            } else {
                LlmRole::Model
            },
            text: sanitize_markup(&t.text),
            tool: None,
        })
        .collect();
    clean(mapped)
}

pub(super) fn clean(turns: Vec<LlmTurn>) -> Vec<LlmTurn> {
    let mut merged: Vec<LlmTurn> = Vec::with_capacity(turns.len());
    for t in turns {
        if let Some(last) = merged.last_mut() {
            if last.role == t.role && last.tool.is_none() && t.tool.is_none() {
                last.text.push('\n');
                last.text.push_str(&t.text);
                continue;
            }
        }
        merged.push(t);
    }
    while merged
        .first()
        .is_some_and(|t| t.role == LlmRole::Model || t.tool.is_some())
    {
        merged.remove(0);
    }
    merged
}

pub(super) fn fit<F>(
    turns: Vec<LlmTurn>,
    window: i32,
    max_tokens: i32,
    make_request: F,
) -> Option<Vec<LlmTurn>>
where
    F: Fn(&[LlmTurn]) -> LlmRequest,
{
    let fits = |h: &[LlmTurn]| estimated_prompt_tokens(&make_request(h)) + max_tokens <= window;
    let mut h = turns;
    while !h.is_empty() && !fits(&h) {
        h = drop_oldest(h);
    }
    if fits(&h) {
        Some(h)
    } else {
        None
    }
}

/// Drops the oldest turn whole: its user message and its reply.
pub(super) fn drop_oldest(turns: Vec<LlmTurn>) -> Vec<LlmTurn> {
    if turns.is_empty() {
        return turns;
    }
    clean(turns.into_iter().skip(1).collect())
}

pub fn estimated_prompt_tokens(req: &LlmRequest) -> i32 {
    let mut latin: i32 = 0;
    let mut json: i32 = 0;
    let mut other: i32 = 0;
    let mut count = |text: &str| {
        for (n, raw_line) in text.split('\n').enumerate() {
            let line = raw_line.strip_suffix('\r').unwrap_or(raw_line);
            let mut l: i32 = if n == 0 { 0 } else { 1 };
            for ch in line.chars() {
                let cp = ch as u32;
                if cp <= LATIN_MAX_CODE_POINT && !ch.is_ascii_digit() {
                    l += 1;
                } else {
                    other += 1;
                }
            }
            if line.contains("{\"") {
                json += l;
            } else {
                latin += l;
            }
        }
    };
    if let Some(sys) = &req.system {
        count(sys);
    }
    for turn in &req.history {
        count(&turn.text);
    }
    count(&req.user);
    for tool in &req.tools {
        count(&to_open_api_json(tool));
    }
    let messages = req.history.len() as i32 + 1 + if req.system.is_some() { 1 } else { 0 };
    (latin * 2 + 6) / 7
        + (json * 2 + 4) / 5
        + other
        + messages * TEMPLATE_TOKENS_PER_MESSAGE
        + req.images.len() as i32 * TOKENS_PER_IMAGE
}

pub(super) fn replay_call(call: &ToolCall) -> String {
    let safe_args: HashMap<String, String> = call
        .args
        .iter()
        .map(|(k, v)| (k.clone(), sanitize_markup(v)))
        .collect();
    let safe = ToolCall {
        tool: sanitize_markup(&call.tool),
        args: safe_args.clone(),
    };
    let full = tool_wire::format_call(&safe);
    if full.chars().count() <= MAX_CALL_REPLAY_CHARS {
        return full;
    }
    let mut budget = MAX_CALL_REPLAY_CHARS;
    let mut keys: Vec<String> = safe_args.keys().cloned().collect();
    keys.sort();
    let mut trimmed = HashMap::with_capacity(safe_args.len());
    for k in keys {
        if let Some(v) = safe_args.get(&k) {
            let v_len = v.chars().count();
            let keep = v_len.min(budget);
            trimmed.insert(k, take_chars(v, keep));
            budget -= keep;
        }
    }
    let mut out = tool_wire::format_call(&ToolCall {
        tool: safe.tool.clone(),
        args: trimmed.clone(),
    });
    while out.chars().count() > MAX_CALL_REPLAY_CHARS {
        let longest_key = trimmed
            .iter()
            .filter(|(_, v)| !v.is_empty())
            .max_by_key(|(_, v)| v.chars().count())
            .map(|(k, _)| k.clone());
        let Some(k) = longest_key else {
            break;
        };
        let excess = out
            .chars()
            .count()
            .saturating_sub(MAX_CALL_REPLAY_CHARS)
            .max(1);
        if let Some(v) = trimmed.get_mut(&k) {
            let v_len = v.chars().count();
            let drop_n = v_len.min(excess);
            *v = take_chars(v, v_len - drop_n);
        }
        out = tool_wire::format_call(&ToolCall {
            tool: safe.tool.clone(),
            args: trimmed.clone(),
        });
    }
    out
}

pub(super) fn cap(text: &str, max: usize) -> String {
    let safe = sanitize_markup(text);
    if safe.chars().count() <= max {
        safe
    } else {
        format!("{}…", take_chars(&safe, max))
    }
}

pub fn cap_lines(text: &str, max: usize) -> String {
    let safe = sanitize_markup(text);
    if safe.chars().count() <= max {
        return safe;
    }
    let keep = max.saturating_sub(SCREEN_CUT.chars().count());
    let cut = take_chars(&safe, keep);
    let prefix = cut
        .rsplit_once('\n')
        .map(|(before, _)| before)
        .unwrap_or(&cut);
    format!("{prefix}\n{SCREEN_CUT}")
}

fn take_chars(s: &str, n: usize) -> String {
    s.chars().take(n).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn req_with(history: &[LlmTurn]) -> LlmRequest {
        LlmRequest {
            system: None,
            history: history.to_vec(),
            user: "next".into(),
            max_tokens: 10,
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

    #[test]
    fn trim_never_leaves_orphan_tool_result() {
        let turns = vec![
            LlmTurn {
                role: LlmRole::User,
                text: "send test 1".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::Model,
                text: "<tool_call>send</tool_call>".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::User,
                text: "Sent to MAHENDRA".into(),
                tool: Some("whatsapp".into()),
            },
            LlmTurn {
                role: LlmRole::Model,
                text: "Sent.".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::User,
                text: "hello".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::Model,
                text: "Hi!".into(),
                tool: None,
            },
        ];
        // Window fits [U(tool), M, U, M] so without dropping leading tool results, fit() would stop at turns[2].
        let with_orphan = req_with(&turns[2..]);
        let window = estimated_prompt_tokens(&with_orphan) + 10;
        let fitted = fit(turns, window, 10, req_with).expect("fits");
        let first = fitted.first().expect("non-empty fitted history");
        assert_eq!(first.role, LlmRole::User);
        assert_eq!(first.tool, None);
        assert_eq!(first.text, "hello");
    }

    fn chat_turn(from_user: bool, text: &str) -> ChatTurn {
        ChatTurn {
            from_user,
            text: text.into(),
            tainted: false,
            from_file: false,
        }
    }

    #[test]
    fn refusal_pair_dropped_from_history() {
        let history = vec![
            chat_turn(true, "send x"),
            chat_turn(false, "I can't send messages."),
            chat_turn(true, "hello"),
            chat_turn(false, "Hi!"),
        ];
        let got = recent(&history, 6);
        assert_eq!(
            got,
            vec![
                LlmTurn {
                    role: LlmRole::User,
                    text: "hello".into(),
                    tool: None,
                },
                LlmTurn {
                    role: LlmRole::Model,
                    text: "Hi!".into(),
                    tool: None,
                },
            ]
        );
    }

    #[test]
    fn timeout_pair_dropped_from_history() {
        let history = vec![
            chat_turn(true, "send x"),
            chat_turn(
                false,
                "I didn't send a WhatsApp message: you didn't answer in time.",
            ),
            chat_turn(true, "hello"),
            chat_turn(false, "Hi!"),
        ];
        let got = recent(&history, 6);
        assert_eq!(
            got,
            vec![
                LlmTurn {
                    role: LlmRole::User,
                    text: "hello".into(),
                    tool: None,
                },
                LlmTurn {
                    role: LlmRole::Model,
                    text: "Hi!".into(),
                    tool: None,
                },
            ]
        );
    }

    #[test]
    fn normal_pairs_kept() {
        let history = vec![
            chat_turn(true, "send x"),
            chat_turn(false, "Sent to Mom."),
            chat_turn(true, "hello"),
            chat_turn(false, "Hi!"),
        ];
        let got = recent(&history, 6);
        assert_eq!(got.len(), 4);
        assert_eq!(got[0].text, "send x");
        assert_eq!(got[1].text, "Sent to Mom.");
        assert_eq!(got[2].text, "hello");
        assert_eq!(got[3].text, "Hi!");
    }

    fn call_turn(tool: &str, args: &str) -> LlmTurn {
        LlmTurn {
            role: LlmRole::Model,
            text: format!(
                "<tool_call>\n{{\"name\": \"{tool}\", \"arguments\": {args}}}\n</tool_call>"
            ),
            tool: None,
        }
    }

    fn result_turn(tool: &str, text: &str) -> LlmTurn {
        LlmTurn {
            role: LlmRole::User,
            text: text.into(),
            tool: Some(tool.into()),
        }
    }

    fn remembered(user: &str, reply: &str, exchange: Vec<LlmTurn>, at: &str) -> Remembered {
        Remembered {
            user_text: user.into(),
            reply_text: reply.into(),
            exchange,
            at: at.into(),
        }
    }

    #[test]
    fn splice_inserts_only_fresh_real_calls_capped_and_limited_to_three() {
        let now = "2026-12-25T10:10";
        let long_result = "a".repeat(320);
        let turns = vec![
            LlmTurn {
                role: LlmRole::User,
                text: "stale torch".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::Model,
                text: "Stale on.".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::User,
                text: "t1".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::Model,
                text: "r1".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::User,
                text: "t2".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::Model,
                text: "r2".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::User,
                text: "t3".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::Model,
                text: "r3".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::User,
                text: "t4".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::Model,
                text: "r4".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::User,
                text: "time".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::Model,
                text: "10:10".into(),
                tool: None,
            },
        ];
        let logged = vec![
            // Older than RECALL_MINUTES (10m): must not splice.
            remembered(
                "stale torch",
                "Stale on.",
                vec![
                    call_turn("flashlight", r#"{"state":"on"}"#),
                    result_turn("flashlight", "Torch on."),
                ],
                "2026-12-25T10:00",
            ),
            // 4th most recent fresh entry: outside the last 3.
            remembered(
                "t1",
                "r1",
                vec![
                    call_turn("flashlight", r#"{"state":"on"}"#),
                    result_turn("flashlight", "ok1"),
                ],
                "2026-12-25T10:05",
            ),
            remembered(
                "t2",
                "r2",
                vec![
                    call_turn("search_tools", r#"{"query":"torch"}"#),
                    result_turn("search_tools", "Call flashlight()"),
                    call_turn("skill_read", r#"{"id":"x"}"#),
                    result_turn("skill_read", "steps"),
                    call_turn("flashlight", r#"{"state":"off"}"#),
                    result_turn("flashlight", &long_result),
                ],
                "2026-12-25T10:06",
            ),
            remembered(
                "t3",
                "r3",
                vec![
                    call_turn("device_info", r#"{}"#),
                    result_turn("device_info", "Battery 80%"),
                ],
                "2026-12-25T10:07",
            ),
            remembered(
                "t4",
                "r4",
                vec![
                    call_turn("notes", r#"{"action":"save","text":"milk"}"#),
                    result_turn("notes", "Saved."),
                ],
                "2026-12-25T10:08",
            ),
            remembered(
                "time",
                "10:10",
                vec![
                    call_turn("get_time", r#"{}"#),
                    result_turn("get_time", "10:10"),
                ],
                "2026-12-25T10:09",
            ),
        ];

        let out = splice_exchanges(turns, &logged, now);
        // stale torch, t1, and get_time remain plain (no tool turns spliced).
        let tools_in_out: Vec<&str> = out.iter().filter_map(|t| t.tool.as_deref()).collect();
        assert_eq!(tools_in_out, vec!["flashlight", "device_info", "notes"]);

        // Capped result is ~200 chars + ellipsis.
        let fl_res = out
            .iter()
            .find(|t| t.tool.as_deref() == Some("flashlight"))
            .unwrap();
        assert_eq!(fl_res.text.chars().count(), MAX_HISTORY_RESULT_CHARS + 1);
        assert!(fl_res.text.ends_with('…'));

        // Order for t2 is: U("t2"), M(call flashlight), U(res flashlight), M("r2").
        let t2_idx = out.iter().position(|t| t.text == "t2").unwrap();
        assert_eq!(out[t2_idx + 1].role, LlmRole::Model);
        assert!(out[t2_idx + 1].text.contains("flashlight"));
        assert_eq!(out[t2_idx + 2].tool.as_deref(), Some("flashlight"));
        assert_eq!(out[t2_idx + 3].text, "r2");
    }

    #[test]
    fn splice_matches_duplicate_turns_newest_first_and_fits_without_orphans() {
        let now = "2026-12-25T10:10";
        let turns = vec![
            LlmTurn {
                role: LlmRole::User,
                text: "torch".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::Model,
                text: "Done.".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::User,
                text: "torch".into(),
                tool: None,
            },
            LlmTurn {
                role: LlmRole::Model,
                text: "Done.".into(),
                tool: None,
            },
        ];
        let logged = vec![remembered(
            "torch",
            "Done.",
            vec![
                call_turn("flashlight", r#"{"state":"off"}"#),
                result_turn("flashlight", "Torch off."),
            ],
            "2026-12-25T10:09",
        )];

        let spliced = splice_exchanges(turns, &logged, now);
        // Only the newest duplicate matched the single fresh log entry.
        assert_eq!(spliced.len(), 6);
        assert_eq!(spliced[0].text, "torch");
        assert_eq!(spliced[1].text, "Done.");
        assert_eq!(spliced[2].text, "torch");
        assert_eq!(spliced[4].tool.as_deref(), Some("flashlight"));
        assert_eq!(spliced[5].text, "Done.");

        // Dropping the oldest turn removes only [U, M]; dropping again removes the whole spliced turn.
        let after_one = drop_oldest(spliced);
        assert_eq!(after_one.first().unwrap().text, "torch");
        assert_eq!(after_one.first().unwrap().tool, None);
        assert_eq!(after_one.len(), 4);
        assert!(drop_oldest(after_one).is_empty());
    }
}

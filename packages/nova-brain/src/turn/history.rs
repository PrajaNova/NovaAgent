use std::collections::HashMap;

use nova_types::{ChatTurn, LlmRequest, LlmRole, LlmTurn, ToolCall};

use crate::native_tools::to_open_api_json;
use crate::tool_wire;

use super::loop_::build_request;
use super::taint::sanitize_markup;
use super::{
    TurnCtx, TurnState, LATIN_MAX_CODE_POINT, MAX_CALL_REPLAY_CHARS, NOT_MODEL_OUTPUT, SCREEN_CUT,
    TEMPLATE_TOKENS_PER_MESSAGE, TOKENS_PER_IMAGE,
};

pub(super) fn refit_turns(ctx: &TurnCtx<'_>, state: &mut TurnState) {
    let prev_turns = std::mem::take(&mut state.turns);
    state.turns = fit(prev_turns, ctx.window, ctx.config.max_tokens, |h| {
        build_request(ctx, state, h)
    })
    .unwrap_or_default();
}

pub(super) fn recent(history: &[ChatTurn], max: usize) -> Vec<LlmTurn> {
    let filtered: Vec<&ChatTurn> = history
        .iter()
        .filter(|t| {
            !t.text.trim().is_empty() && (t.from_user || !NOT_MODEL_OUTPUT.contains(&t.text.trim()))
        })
        .collect();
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
        h = clean(h.into_iter().skip(1).collect());
    }
    if fits(&h) {
        Some(h)
    } else {
        None
    }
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
                tool: Some("send_whatsapp".into()),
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
}

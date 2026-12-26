use std::collections::HashMap;
use std::sync::atomic::Ordering;
use std::sync::OnceLock;

use nova_policy::{decide_skill_action, policy_key, taints_turn};
use nova_types::{
    Decision, LlmRequest, LlmRole, LlmTurn, Skill, ToolCall, ToolOutcome, ToolSpec, TurnEvent,
    TurnSource,
};
use regex::Regex;

use crate::merged_tools;
use crate::prompts;
use crate::search_tools;
use crate::skills;
use crate::tool_registry;

use super::confirm::{cancelled_tool_reply, check_permission};
use super::history::{cap, cap_lines, estimated_prompt_tokens, refit_turns, replay_call};
use super::loop_::build_request;
use super::taint::sanitize_markup;
use super::{
    Known, TurnConfig, TurnCtx, TurnState, COULDNT, MAX_FREE_SEARCHES, MAX_READ_CHARS,
    MAX_RESULT_CHARS, MAX_RESULT_SCALE, MAX_SKILL_READS, MAX_SKILL_ROUNDS, MAX_TOOL_ROUNDS,
    OLD_SCREEN, SMALL_CONTEXT, TOO_MANY_STEPS,
};

/// How tools found by `search_tools` or `skill_read` are presented on later rounds.
/// See feature 42 (faster turns).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FoundToolsMode {
    Shown,
    CallableLazy,
    CallableRequired,
}

/// Active mode for found tools. `CallableLazy` keeps the listed tools (`search_tools`, `get_time`)
/// and the system prompt the same on every round and turn, so the prompt only grows and its cache
/// is reused (round-2 gate: lazy 107/108 vs shown 108/108 tool cases, plain questions 21/24 both).
const FOUND_TOOLS_CALL_MODE: FoundToolsMode = FoundToolsMode::CallableLazy;

thread_local! {
    static FOUND_TOOLS_MODE_OVERRIDE: std::cell::Cell<Option<FoundToolsMode>> =
        const { std::cell::Cell::new(None) };
}

pub(crate) fn found_tools_call_mode() -> FoundToolsMode {
    FOUND_TOOLS_MODE_OVERRIDE
        .with(std::cell::Cell::get)
        .unwrap_or(FOUND_TOOLS_CALL_MODE)
}

pub(crate) fn found_tools_callable_only() -> bool {
    found_tools_call_mode() != FoundToolsMode::Shown
}

/// Skills whose steps go into the system prompt. In callable modes the steps stay only in the
/// `skill_read` result, so the system prompt never changes within a turn.
pub(crate) fn prompt_skills(active: &[Skill]) -> &[Skill] {
    if found_tools_callable_only() {
        &[]
    } else {
        active
    }
}

#[doc(hidden)]
pub fn set_found_tools_call_mode_for_test(mode: Option<FoundToolsMode>) {
    FOUND_TOOLS_MODE_OVERRIDE.with(|c| c.set(mode));
}

pub(super) fn parse_and_trace_call(
    ctx: &TurnCtx<'_>,
    parsed_call: Option<ToolCall>,
    call_body: Option<&str>,
) -> Option<ToolCall> {
    let parsed_call = parsed_call
        .map(|c| {
            let before = (c.tool == "whatsapp")
                .then(|| c.args.get("contact").cloned())
                .flatten();
            let normalized = normalize_model_call(c, ctx.input, ctx.config);
            if let Some(dropped) = before {
                if !normalized.args.contains_key("contact") {
                    ctx.host
                        .trace(format!("turn={} contact_dropped={dropped}", ctx.turn_id));
                }
            }
            normalized
        })
        .map(|c| merged_tools::accept_shapes(&c, ctx.input))
        .map(|c| merged_tools::normalize_when(&c, ctx.host_specs, &ctx.config.specs, ctx.now))
        .map(|mut c| {
            if let Some(s) = ctx.suggested {
                s.resolve(&mut c, ctx.input);
            }
            c
        });

    if let Some(body) = call_body {
        let preview: String = body.chars().take(200).collect();
        let (tool_name, args_dbg) = match &parsed_call {
            Some(c) => (c.tool.as_str(), format!("{:?}", c.args)),
            None => ("null", "null".to_string()),
        };
        ctx.host.trace(format!(
            "turn={} call={tool_name} args={args_dbg} model_wrote={preview}",
            ctx.turn_id
        ));
    }

    parsed_call
}

const REPEAT_PREFIX: &str = "Already done, same result: ";
const REPEAT_SUFFIX: &str =
    ". Don't call it again. Do the next part of the request now, or answer if every part is done.";

pub(super) fn handle_tool_call(
    ctx: &TurnCtx<'_>,
    state: &mut TurnState,
    call: ToolCall,
    shown: bool,
) -> bool {
    // Only the round right after a successful search_tools call restricts the grammar.
    if state.call_only_callable {
        state.call_only_callable = false;
        if let Some(normal) = ctx.config.specs.iter().find(|s| s.name == "skill_read") {
            if let Some(slot) = state.callable.iter_mut().find(|s| s.name == "skill_read") {
                *slot = normal.clone();
            }
        }
    }
    let max_rounds = if state
        .active_skills
        .iter()
        .any(|s| !s.pickable || !s.tools.is_empty())
    {
        MAX_SKILL_ROUNDS
    } else {
        MAX_TOOL_ROUNDS
    };
    if state.rounds == max_rounds {
        if ctx.cancel.load(Ordering::Acquire) {
            return false;
        }
        if picked_skill(&state.active_skills).is_some()
            && !state.completed.is_empty()
            && !state.final_answer_round
        {
            state.final_answer_round = true;
            state.repair_retry = false;
            state.retried_empty = false;
            ctx.host
                .trace(format!("turn={} final_answer_round", ctx.turn_id));
            return true;
        }
        if !shown {
            state.say(ctx, TOO_MANY_STEPS);
        }
        state.final_event = Some(TurnEvent::Done);
        return false;
    }
    if call.tool == "search_tools" {
        state.searches += 1;
        if state.searches > MAX_FREE_SEARCHES {
            state.rounds += 1;
        }
    } else if call.tool != "skill_read" {
        state.rounds += 1;
    } else {
        state.skill_reads += 1;
        if state.skill_reads > MAX_SKILL_READS {
            state.rounds += 1;
        }
    }

    let call = tool_registry::normalize(&ctx.config.specs, &call);
    let skill_refusal = picked_skill(&state.active_skills).and_then(|picked| {
        let action = call.args.get("action").map(String::as_str);
        (decide_skill_action(&picked.actions, &call.tool, action) == Decision::Refuse).then(|| {
            ctx.host.trace(format!(
                "turn={} skill_refused={}.{}",
                ctx.turn_id,
                call.tool,
                action.unwrap_or("")
            ));
            let allowed = allowed_actions_for_tool(picked, &ctx.config.specs, &call.tool);
            format!(
                "{} can only {} with {} here. Answer without it.",
                picked.name,
                allowed.join(", "),
                call.tool
            )
        })
    });
    // What policy and the host see: the older tool behind a merged call.
    let exec = if skill_refusal.is_some() {
        call.clone()
    } else {
        tool_registry::normalize(ctx.host_specs, &merged_tools::to_exec(&call))
    };
    // How to call the tools a skill_read made callable; added after the capped result, never cut.
    let mut call_lines: Vec<String> = Vec::new();
    let result = if let Some(msg) = skill_refusal {
        msg
    } else if let Some(msg) = state
        .completed
        .last()
        .filter(|(prev, _)| prev == &exec)
        .map(|(_, prev_text)| {
            let cap_len = result_limit(&exec.tool, ctx.opts.context_tokens)
                .saturating_sub(REPEAT_PREFIX.len() + REPEAT_SUFFIX.len() + 1);
            let prev = if exec.tool == "read_screen" {
                cap_lines(prev_text, cap_len)
            } else {
                cap(prev_text, cap_len)
            };
            format!("{REPEAT_PREFIX}{prev}{REPEAT_SUFFIX}")
        })
    {
        // The first repeat in a turn gives its round back, so a 3-step request still fits;
        // later repeats count, so a model stuck repeating still stops at the round limit.
        let took_round = match call.tool.as_str() {
            "skill_read" => false,
            "search_tools" => state.searches > MAX_FREE_SEARCHES,
            _ => true,
        };
        if state.repeats == 0 && took_round {
            state.rounds = state.rounds.saturating_sub(1);
        }
        state.repeats += 1;
        msg
    } else {
        let rejection = if let Some(inv) = tool_registry::validate(&ctx.config.specs, &call) {
            Some(format!("Error: {inv}"))
        } else if let Some(inv) = merged_tools::unused_key_error(&call) {
            Some(format!("Error: {inv}"))
        } else if let Some(inv) = (exec.tool != call.tool)
            .then(|| tool_registry::validate(ctx.host_specs, &exec))
            .flatten()
        {
            Some(format!(
                "Error: {}",
                merged_tools::explain_error(&call, &inv)
            ))
        } else if !state.active_skills.is_empty()
            && call.tool != "skill_read"
            && call.tool != "use_app"
            && call.tool != "open_app"
            && !state.offered.iter().any(|s| s.name == call.tool)
            && !state.callable.iter().any(|s| s.name == call.tool)
            && !state
                .active_skills
                .iter()
                .any(|s| s.tools.iter().any(|t| t == &call.tool))
        {
            if state.active_skills.len() == 1 {
                Some(format!(
                    "Error: {} is not part of skill {}",
                    call.tool, state.active_skills[0].id
                ))
            } else {
                Some(format!(
                    "Error: {} is not part of the active skills",
                    call.tool
                ))
            }
        } else {
            None
        };

        if let Some(err_msg) = rejection {
            if state.refused {
                if ctx.cancel.load(Ordering::Acquire) {
                    return false;
                }
                if !state.emitted {
                    state.say(ctx, COULDNT);
                }
                state.final_event = Some(TurnEvent::Done);
                return false;
            }
            state.refused = true;
            state.fallback_text = Some(COULDNT.to_string());
            err_msg
        } else {
            let Some(out) = execute_validated_call(ctx, state, &call, &exec, &mut call_lines)
            else {
                return false;
            };
            out
        }
    };

    if ctx.cancel.load(Ordering::Acquire) {
        return false;
    }

    let preview: String = result.chars().take(160).collect();
    ctx.host.trace(format!(
        "turn={} result={}",
        ctx.turn_id,
        preview.replace('\n', "\\n")
    ));
    if exec.tool == "read_screen" {
        for item in &mut state.exchange {
            if item.tool.as_deref() == Some("read_screen") {
                item.text = OLD_SCREEN.to_string();
            }
        }
    }
    state.exchange.push(LlmTurn {
        role: LlmRole::Model,
        text: replay_call(&call),
        tool: None,
    });
    let mut limit = result_limit(&exec.tool, ctx.opts.context_tokens);
    let sanitized_tool = sanitize_markup(&call.tool);
    let fed = |lim: usize| LlmTurn {
        role: LlmRole::User,
        text: if exec.tool == "read_screen" {
            cap_lines(&result, lim)
        } else {
            cap(&result, lim)
        },
        tool: Some(sanitized_tool.clone()),
    };
    state.exchange.push(fed(limit));
    let too_big = |state: &TurnState| {
        estimated_prompt_tokens(&build_request(ctx, state, &[])) + ctx.config.max_tokens
            > ctx.window
    };
    if call_lines.is_empty() {
        while limit > MAX_RESULT_CHARS && too_big(state) {
            limit = (limit * 3 / 4).max(MAX_RESULT_CHARS);
            if let Some(last) = state.exchange.last_mut() {
                *last = fed(limit);
            }
        }
    } else {
        fit_call_lines(ctx, state, &result, limit, call_lines, too_big);
    }
    refit_turns(ctx, state);
    state.retried_empty = false;
    state.repair_retry = false;
    true
}

/// Sets the last exchange turn to the capped `body` followed by whole `lines`. Shrinks the body
/// first (to nothing if need be), then drops whole lines from the end, with their tools.
fn fit_call_lines(
    ctx: &TurnCtx<'_>,
    state: &mut TurnState,
    body: &str,
    mut limit: usize,
    mut lines: Vec<String>,
    too_big: impl Fn(&TurnState) -> bool,
) {
    let tool = state.exchange.last().and_then(|t| t.tool.clone());
    let fed = |lim: usize, lines: &[String]| {
        let body = if lim == 0 {
            String::new()
        } else {
            cap(body, lim)
        };
        let lines = lines
            .iter()
            .map(|l| sanitize_markup(l))
            .collect::<Vec<_>>()
            .join("\n");
        LlmTurn {
            role: LlmRole::User,
            text: if body.is_empty() {
                lines
            } else if lines.is_empty() {
                body
            } else {
                format!("{body}\n{lines}")
            },
            tool: tool.clone(),
        }
    };
    let set = |state: &mut TurnState, lim: usize, lines: &[String]| {
        if let Some(last) = state.exchange.last_mut() {
            *last = fed(lim, lines);
        }
    };
    set(state, limit, &lines);
    while limit > 0 && too_big(state) {
        limit = if limit <= MAX_RESULT_CHARS / 4 {
            0
        } else {
            limit * 3 / 4
        };
        set(state, limit, &lines);
    }
    let described = lines.len();
    while !lines.is_empty() && too_big(state) {
        lines.pop();
        set(state, limit, &lines);
    }
    if lines.len() < described {
        // A tool whose call line was dropped is not callable either; the lines follow
        // `state.callable` (the skill's tools) in order.
        state.callable.truncate(lines.len());
        ctx.host.trace(format!(
            "turn={} skill_call_lines_dropped={}",
            ctx.turn_id,
            described - lines.len()
        ));
    }
}

/// Runs a validated call. `call` is what the model wrote (its words go back into the exchange);
/// `exec` is the older tool behind it, which policy, the host and the turn's records see.
/// For a `skill_read` in callable mode, `call_lines` gets the skill tools' call lines.
fn execute_validated_call(
    ctx: &TurnCtx<'_>,
    state: &mut TurnState,
    call: &ToolCall,
    exec: &ToolCall,
    call_lines: &mut Vec<String>,
) -> Option<String> {
    if ctx.cancel.load(Ordering::Acquire) {
        return None;
    }
    if call.tool == "search_tools" {
        check_permission(ctx, state, call)?;
        let query = call.args.get("query").map(String::as_str).unwrap_or("");
        let apps = ctx.host.apps();
        let narrowed_specs = narrow_specs_for_skill(&ctx.config.specs, &state.active_skills);
        let mut res = search_tools::search(query, &narrowed_specs, &ctx.config.skills, &apps);
        put_recalled_first(ctx, &narrowed_specs, &mut res);
        state.ran_tool = true;
        let callable_only = found_tools_callable_only();
        let mut found_names: Vec<&str> = Vec::new();
        let mut found_skill_ids: Vec<&str> = Vec::new();
        for h in &res.hits {
            if h.is_skill {
                found_skill_ids.push(h.name.as_str());
            } else {
                found_names.extend(
                    h.tools
                        .iter()
                        .map(String::as_str)
                        .filter(|t| *t != "skill_read"),
                );
            }
        }
        add_offered_tools(ctx, state, &found_names);
        state.searched_tools = found_names.iter().map(|s| (*s).to_string()).collect();
        // skill_read is callable next round only when the search found skills and no tool,
        // and then only for the skills it found (the grammar refuses other ids).
        state.offered.retain(|s| s.name != "skill_read");
        state.callable.retain(|s| s.name != "skill_read");
        if found_names.is_empty() && !found_skill_ids.is_empty() {
            if let Some(base) = ctx.config.specs.iter().find(|s| s.name == "skill_read") {
                let limited = crate::tool_specs::skill_read_for_ids(base, &found_skill_ids);
                let (mut offered, mut callable) = (state.offered.clone(), state.callable.clone());
                if callable_only {
                    callable.push(limited);
                } else {
                    offered.push(limited);
                }
                if fits_with(
                    ctx.now,
                    &offered,
                    &callable,
                    &state.active_skills,
                    ctx.window,
                    ctx.known,
                    ctx.config,
                ) {
                    state.offered = offered;
                    state.callable = callable;
                    state.searched_tools.push("skill_read".to_string());
                }
            }
        }
        state.call_only_callable = (!found_names.is_empty() || !found_skill_ids.is_empty())
            && callable_only
            && !state.callable.is_empty();
        ctx.host.trace(format!(
            "turn={} search_tools={:?} tools={} callable={} {}",
            ctx.turn_id,
            query,
            join_tool_names(&state.offered),
            join_tool_names(&state.callable),
            res.why.format_trace(),
        ));
        let text = with_front_app_hint(res.text, &ctx.known.front_app);
        state.fallback_text = Some(text.clone());
        state.completed.push((call.clone(), text.clone()));
        return Some(text);
    }
    if call.tool == "get_time" {
        check_permission(ctx, state, call)?;
        state.ran_tool = true;
        let text = format!("It is {}.", prompts::format_time(ctx.now));
        state.completed.push((call.clone(), text.clone()));
        return Some(text);
    }

    if call.tool == "skill_read" {
        let id = call.args.get("id").map(|s| s.trim()).unwrap_or("");
        if ctx.config.skills.iter().any(|s| s.id == id && s.pickable) {
            let ids: Vec<&str> = skills::found(&ctx.config.skills)
                .map(|s| s.id.as_str())
                .collect();
            return Some(format!("No skill '{id}'. Skills: {}", ids.join(", ")));
        }
    }

    if let Some((_, msg)) = state.declined_tools.iter().find(|(t, _)| t == &exec.tool) {
        return Some(msg.clone());
    }

    let confirm = check_permission(ctx, state, exec)?;
    let r = ctx.host.run_step(ctx.turn_id, exec.clone(), confirm);
    if ctx.cancel.load(Ordering::Acquire) {
        return None;
    }
    state.ran_tool = true;
    if r.outcome != ToolOutcome::Completed {
        let outcome_label = match r.outcome {
            ToolOutcome::Declined => Some("declined"),
            ToolOutcome::TimedOut => Some("timed_out"),
            _ => None,
        };
        if picked_skill(&state.active_skills).is_some() {
            if let Some(outcome) = outcome_label {
                let what = r
                    .description
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .unwrap_or(&exec.tool);
                let msg = format!(
                    "The user did not allow this ({what}). Do not try it again. Answer from what you already have."
                );
                ctx.host.trace(format!(
                    "turn={} skill_declined={} outcome={outcome}",
                    ctx.turn_id, exec.tool
                ));
                state.declined_tools.push((exec.tool.clone(), msg.clone()));
                return Some(msg);
            }
        }
        let reply = cancelled_tool_reply(r.outcome, r.description.as_deref(), Some(&exec.tool));
        state.say(ctx, &reply);
        state.final_event = Some(TurnEvent::Done);
        return None;
    }
    state.completed.push((exec.clone(), r.text.clone()));

    if call.tool == "use_app" && !r.is_error {
        if let (Some(app), Some(goal)) = (call.args.get("app"), call.args.get("task")) {
            if let Some(screen_reply) =
                ctx.host
                    .run_screen_task(ctx.turn_id, app.clone(), goal.clone())
            {
                if ctx.cancel.load(Ordering::Acquire) {
                    return None;
                }
                state.mark_tainted(ctx);
                state.say(ctx, &screen_reply.text);
                state.final_event = Some(TurnEvent::Done);
                return None;
            }
        }
    }

    let key = policy_key(&exec.tool, exec.args.get("action").map(String::as_str));
    if taints_turn(&key) {
        state.mark_tainted(ctx);
    }
    if call.tool == "whatsapp" && !r.is_error {
        let action = call
            .args
            .get("action")
            .map(|a| a.trim().to_ascii_lowercase())
            .unwrap_or_default();
        if matches!(action.as_str(), "send" | "read" | "reply" | "summarize") {
            let reply = if action == "summarize" {
                summarize_whatsapp(ctx, state, &r.text)?
            } else {
                r.text
            };
            return Some(show_result(ctx, state, reply));
        }
    }
    if call.tool == "notifications" {
        let action = call
            .args
            .get("action")
            .map(|a| a.trim().to_ascii_lowercase())
            .unwrap_or_default();
        if matches!(action.as_str(), "summary" | "read" | "reply") {
            return Some(show_result(ctx, state, r.text));
        }
    }
    if call.tool == "youtube" {
        state.exchange.push(LlmTurn {
            role: LlmRole::Model,
            text: replay_call(call),
            tool: None,
        });
        state.exchange.push(LlmTurn {
            role: LlmRole::User,
            text: cap(&r.text, result_limit(&call.tool, ctx.opts.context_tokens)),
            tool: Some(sanitize_markup(&call.tool)),
        });
        state.say(ctx, &r.text);
        state.final_event = Some(TurnEvent::Done);
        return None;
    }
    if call.tool == "skill_read" && !r.is_error {
        let id = call.args.get("id").map(|s| s.trim()).unwrap_or("");
        if let Some(skill) = skills::found(&ctx.config.skills).find(|s| s.id == id) {
            state.active_skills.retain(|s| s.pickable);
            state.active_skills.push(skill.clone());
            let skill_tools = with_skill_tools(
                &state.active_skills,
                ctx.now,
                ctx.window,
                ctx.known,
                ctx.config,
            );
            if found_tools_callable_only() {
                *call_lines = skill_tools
                    .iter()
                    .map(search_tools::format_tool_line)
                    .collect();
                state.callable = skill_tools;
            } else {
                state.offered = skill_tools;
            }
            ctx.host.trace(format!(
                "turn={} skill={} tools={} callable={}",
                ctx.turn_id,
                skill.id,
                join_tool_names(&state.offered),
                join_tool_names(&state.callable)
            ));
        }
    }
    state.fallback_text = Some(if r.is_error {
        COULDNT.to_string()
    } else {
        cap(&r.text, MAX_RESULT_CHARS)
    });

    let spec = ctx.host_specs.iter().find(|s| s.name == exec.tool);
    let direct = if !r.is_error && spec.is_some_and(|s| s.direct_text) {
        let t = r.text.trim();
        if t.is_empty() {
            None
        } else {
            Some(t.to_string())
        }
    } else if !r.is_error && spec.is_some_and(|s| s.direct_reply) && r.text.contains('\n') {
        // Shown as the reply, and the model may still act on the full result (e.g. delete them).
        let first = r.text.lines().next().unwrap_or_default().to_string();
        state.say(ctx, &first);
        state.result_shown = true;
        return Some(r.text);
    } else {
        None
    };

    if let Some(d) = direct {
        state.say(ctx, &d);
        state.final_event = Some(TurnEvent::Done);
        return None;
    }

    Some(if r.is_error {
        format!("Error: {}", r.text)
    } else {
        r.text
    })
}

/// In a follow-up to a recalled exchange ("send 2", "play the second one") the recalled tool
/// leads the search results, with its description, even when the words alone miss it.
fn put_recalled_first(ctx: &TurnCtx<'_>, specs: &[ToolSpec], res: &mut search_tools::SearchResult) {
    let Some(name) = ctx.recall_tool else {
        return;
    };
    if let Some(pos) = res
        .hits
        .iter()
        .position(|h| !h.is_skill && h.tools.iter().any(|t| t == name))
    {
        if pos == 0 {
            return;
        }
        res.hits.remove(pos);
        let prefixes = [format!("Call {name}("), format!("Call {name}:")];
        res.text = res
            .text
            .lines()
            .map(|l| l.strip_prefix("Best match: ").unwrap_or(l))
            .filter(|l| !prefixes.iter().any(|p| l.starts_with(p.as_str())))
            .collect::<Vec<_>>()
            .join("\n");
    }
    let Some(spec) = specs.iter().find(|s| s.name == name) else {
        return;
    };
    let description = spec
        .description
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    let line = if found_tools_callable_only() {
        search_tools::format_tool_line(spec)
    } else {
        format!("Call {name}: {description}")
    };
    // Stay within MAX_HITS: the last hit and its result line go.
    if res.hits.len() >= search_tools::MAX_HITS {
        if let Some(gone) = res.hits.pop() {
            let prefixes = if gone.is_skill {
                vec![format!("Skill {} ", gone.name)]
            } else {
                vec![
                    format!("Call {}(", gone.name),
                    format!("Call {}:", gone.name),
                ]
            };
            res.text = res
                .text
                .lines()
                .filter(|l| !prefixes.iter().any(|p| l.starts_with(p.as_str())))
                .collect::<Vec<_>>()
                .join("\n");
        }
    }
    // Skill lines are not shown next to a tool hit (see search_tools::search).
    res.text = if res.hits.iter().all(|h| h.is_skill) {
        line
    } else {
        format!("{line}\n{}", res.text)
    };
    res.hits.insert(
        0,
        search_tools::SearchHit {
            name: name.to_string(),
            description,
            tools: vec![name.to_string()],
            is_skill: false,
        },
    );
    res.why.recalled = true;
}

const SUMMARIZE_WHATSAPP_SYSTEM: &str =
    "Summarize this WhatsApp chat for the user in two or three short sentences. \"You\" is the user. Use only these messages.";
const SUMMARIZE_MAX_TOKENS: i32 = 160;
const SUMMARIZE_TEMPERATURE: f64 = 0.3;

fn summarize_whatsapp(ctx: &TurnCtx<'_>, state: &TurnState, messages: &str) -> Option<String> {
    let sink = std::sync::Arc::new(super::CollectSink::with_stats(std::sync::Arc::clone(
        &state.stats,
    )));
    let req = LlmRequest {
        system: Some(SUMMARIZE_WHATSAPP_SYSTEM.to_string()),
        history: Vec::new(),
        user: sanitize_markup(messages),
        max_tokens: SUMMARIZE_MAX_TOKENS,
        stop: Vec::new(),
        temperature: SUMMARIZE_TEMPERATURE,
        tools: Vec::new(),
        callable_tools: Vec::new(),
        call_only_callable: false,
        require_callable_tool: false,
        keep_prompt: false,
        user_tool: None,
        images: Vec::new(),
        thinking_tokens: 0,
    };
    let res = ctx.llm.generate(req, sink.clone());
    if ctx.cancel.load(Ordering::Acquire) {
        return None;
    }
    let fallback = || messages.lines().next().unwrap_or(messages).to_string();
    if res.is_err() {
        return Some(fallback());
    }
    let raw = sink.take();
    let mut filter = crate::think_filter::ThinkFilter::new("<think>", "</think>", true);
    let cleaned = format!("{}{}", filter.feed(&raw), filter.flush());
    let trimmed = cleaned.trim();
    if trimmed.is_empty() {
        Some(fallback())
    } else {
        Some(trimmed.to_string())
    }
}

fn normalize_model_call(mut call: ToolCall, input: &str, config: &TurnConfig) -> ToolCall {
    let known_tool = config.specs.iter().any(|s| s.name == call.tool);
    // Some merged tools share a skill's id (`calendar`, `files`): a bare call with no
    // arguments still means the skill, as it did before the merge.
    let bare_merged =
        merged_tools::MERGED_TOOLS.contains(&call.tool.as_str()) && call.args.is_empty();
    if (!known_tool || bare_merged) && skills::found(&config.skills).any(|s| s.id == call.tool) {
        let mut args = HashMap::new();
        args.insert("id".to_string(), call.tool);
        return ToolCall {
            tool: "skill_read".to_string(),
            args,
        };
    }
    if call.tool == "whatsapp" {
        if let Some(contact) = call.args.get("contact") {
            if !contact.trim().is_empty() && !contact_in_input(contact, input) {
                call.args.remove("contact");
            }
        }
        return call;
    }
    if call.tool == "use_app" {
        if let Some(app) = call.args.get("app") {
            if !app.trim().is_empty() && input.to_lowercase().contains(&app.to_lowercase()) {
                call.args.insert("task".to_string(), input.to_string());
                return call;
            }
        }
    }
    if call.tool == "schedule_task" {
        // A contact the user never said (taken from memory or made up) is dropped, so the rule asks.
        if let Some(contact) = call.args.get("contact") {
            if !contact.trim().is_empty() && !contact_in_input(contact, input) {
                call.args.remove("contact");
            }
        }
        let timed_request = call
            .args
            .get("request")
            .is_some_and(|r| !r.trim().is_empty())
            && call.args.get("trigger").is_none_or(|t| t == "time");
        if timed_request {
            if let Some(req) = schedule_without_when(input) {
                call.args.insert("request".to_string(), req);
            }
        }
        return call;
    }
    call
}

fn contact_in_input(contact: &str, input: &str) -> bool {
    let lower_input = input.to_lowercase();
    if contact
        .split_whitespace()
        .filter(|w| w.chars().count() >= 3)
        .any(|w| lower_input.contains(&w.to_lowercase()))
    {
        return true;
    }
    let contact_digits: String = contact.chars().filter(char::is_ascii_digit).collect();
    if contact_digits.len() >= 8 {
        let input_digits: String = input.chars().filter(char::is_ascii_digit).collect();
        return input_digits.contains(&contact_digits[contact_digits.len() - 8..]);
    }
    false
}

fn schedule_trigger_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(
            r"(?i)\b((every|each)\s+(single\s+)?(day|morning|afternoon|evening|night|week|mon|tue|wed|thu|fri|sat|sun)\w*|daily\b|(on|at)\s+week(day|end)s)",
        )
        .expect("valid schedule_task")
    })
}

pub fn schedule_without_when(text: &str) -> Option<String> {
    let trigger_re = schedule_trigger_re();
    if !trigger_re.is_match(text) {
        return None;
    }
    static WS: OnceLock<Regex> = OnceLock::new();
    let ws = WS.get_or_init(|| Regex::new(r"\s+").expect("valid whitespace regex"));
    let s1 = trigger_re.replace(text, "");
    let s2 = schedule_clock().replace(&s1, "");
    let collapsed = ws.replace_all(&s2, " ");
    let trimmed = collapsed.trim_matches(|c| c == ' ' || c == ',' || c == '.');
    if trimmed.is_empty() {
        None
    } else {
        Some(trimmed.to_string())
    }
}

fn schedule_clock() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(
            r"(?i)\bat\s+\d{1,2}([:.]\d{2})?(\s*([ap]\.?m\b\.?|o'clock))?(\s+in\s+the\s+\w+)?",
        )
        .expect("valid schedule clock regex")
    })
}

fn has_bubble_front_app(config: &TurnConfig) -> bool {
    config.source == TurnSource::Bubble
        && config
            .front_app
            .as_deref()
            .is_some_and(|s| !s.trim().is_empty())
}

pub(super) fn fallback_tools(
    now: &str,
    window: i32,
    known: &Known,
    config: &TurnConfig,
) -> Vec<ToolSpec> {
    let mut specs: Vec<ToolSpec> = ["search_tools", "get_time"]
        .into_iter()
        .filter_map(|name| config.specs.iter().find(|s| s.name == name).cloned())
        .collect();
    while !specs.is_empty() && !fits_with(now, &specs, &[], &[], window, known, config) {
        specs.pop();
    }
    specs
}

pub(super) fn fits_with(
    now: &str,
    offered: &[ToolSpec],
    callable: &[ToolSpec],
    active: &[Skill],
    window: i32,
    known: &Known,
    config: &TurnConfig,
) -> bool {
    let result_lines = if callable.is_empty() {
        String::new()
    } else {
        callable
            .iter()
            .map(search_tools::format_tool_line)
            .collect::<Vec<_>>()
            .join("\n")
    };
    let req = LlmRequest {
        system: Some(prompts::system(
            now,
            offered,
            &config.skills,
            prompt_skills(active),
            active.iter().find(|s| s.pickable),
            &known.facts,
            &known.summary,
            matches!(config.source, TurnSource::Voice | TurnSource::Bubble),
        )),
        history: Vec::new(),
        user: result_lines,
        max_tokens: config.max_tokens,
        stop: Vec::new(),
        temperature: 0.7,
        tools: offered.to_vec(),
        callable_tools: Vec::new(),
        call_only_callable: false,
        require_callable_tool: false,
        keep_prompt: false,
        user_tool: None,
        images: Vec::new(),
        thinking_tokens: 0,
    };
    estimated_prompt_tokens(&req) + config.max_tokens + config.min_free_tokens <= window
}

fn picked_skill(active: &[Skill]) -> Option<&Skill> {
    active.first().filter(|s| s.pickable)
}

fn allowed_actions_for_tool(picked: &Skill, specs: &[ToolSpec], tool: &str) -> Vec<String> {
    if let Some(spec) = specs.iter().find(|s| s.name == tool) {
        if let Some(param) = spec.params.iter().find(|p| p.name == "action") {
            if !param.enum_values.is_empty() {
                return param
                    .enum_values
                    .iter()
                    .filter(|v| {
                        decide_skill_action(&picked.actions, tool, Some(v)) == Decision::Run
                    })
                    .cloned()
                    .collect();
            }
        }
    }
    let prefix = format!("{tool}.");
    picked
        .actions
        .iter()
        .filter_map(|a| a.strip_prefix(&prefix).map(str::to_string))
        .collect()
}

/// Narrows a tool's `action` enum and description to the actions allowed by the active picked
/// skill, preserving the original enum order.
pub(super) fn narrow_spec_for_skill(mut spec: ToolSpec, active: &[Skill]) -> ToolSpec {
    let Some(picked) = picked_skill(active) else {
        return spec;
    };
    let prefix = format!("{}.", spec.name);
    if !picked.actions.iter().any(|a| a.starts_with(&prefix)) {
        return spec;
    }
    let mut kept = Vec::new();
    for param in &mut spec.params {
        if param.name == "action" {
            param.enum_values.retain(|v| {
                decide_skill_action(&picked.actions, &spec.name, Some(v)) == Decision::Run
            });
            kept = param.enum_values.clone();
        }
    }
    if !kept.is_empty() {
        let suffix = format!(" Only: {}.", kept.join(", "));
        if !spec.description.ends_with(&suffix) {
            spec.description.push_str(&suffix);
        }
    }
    spec
}

fn narrow_specs_for_skill<'a>(
    specs: &'a [ToolSpec],
    active: &[Skill],
) -> std::borrow::Cow<'a, [ToolSpec]> {
    if picked_skill(active).is_none_or(|p| p.actions.is_empty()) {
        return std::borrow::Cow::Borrowed(specs);
    }
    std::borrow::Cow::Owned(
        specs
            .iter()
            .cloned()
            .map(|s| narrow_spec_for_skill(s, active))
            .collect(),
    )
}

pub(super) fn with_skill_tools(
    skills: &[Skill],
    now: &str,
    window: i32,
    known: &Known,
    config: &TurnConfig,
) -> Vec<ToolSpec> {
    let callable_only = found_tools_callable_only();
    let mut specs = Vec::new();
    for name in std::iter::once("use_app")
        .filter(|_| has_bubble_front_app(config))
        .chain(
            skills
                .iter()
                .flat_map(|s| s.tools.iter().map(String::as_str)),
        )
        .chain(["use_app", "open_app"])
    {
        if specs.iter().any(|s: &ToolSpec| s.name == name) {
            continue;
        }
        let Some(spec) = config.specs.iter().find(|s| s.name == name) else {
            continue;
        };
        let mut candidate = specs.clone();
        candidate.push(narrow_spec_for_skill(spec.clone(), skills));
        let fits = if callable_only {
            fits_with(now, &[], &candidate, skills, window, known, config)
        } else {
            fits_with(now, &candidate, &[], skills, window, known, config)
        };
        if !fits {
            continue;
        }
        specs = candidate;
    }
    specs
}

pub(super) fn add_offered_tools(ctx: &TurnCtx<'_>, state: &mut TurnState, names: &[&str]) {
    let callable_only = found_tools_callable_only();
    for name in names {
        if state.offered.iter().any(|s| s.name == *name)
            || state.callable.iter().any(|s| s.name == *name)
        {
            continue;
        }
        let Some(spec) = ctx.config.specs.iter().find(|s| s.name == *name) else {
            continue;
        };
        let narrowed = narrow_spec_for_skill(spec.clone(), &state.active_skills);
        if callable_only {
            let mut candidate = state.callable.clone();
            candidate.push(narrowed);
            if fits_with(
                ctx.now,
                &state.offered,
                &candidate,
                &state.active_skills,
                ctx.window,
                ctx.known,
                ctx.config,
            ) {
                state.callable = candidate;
            }
        } else {
            let mut candidate = state.offered.clone();
            candidate.push(narrowed);
            if fits_with(
                ctx.now,
                &candidate,
                &[],
                &state.active_skills,
                ctx.window,
                ctx.known,
                ctx.config,
            ) {
                state.offered = candidate;
            }
        }
    }
}

pub(super) fn result_limit(tool: &str, context_tokens: i32) -> usize {
    let scale = (context_tokens / SMALL_CONTEXT).clamp(1, MAX_RESULT_SCALE) as usize;
    if tool == "skill_read" {
        skills::MAX_BODY_CHARS
    } else if matches!(tool, "read_file" | "read_screen" | "fetch_page") {
        MAX_READ_CHARS * scale
    } else {
        MAX_RESULT_CHARS * scale
    }
}

pub(super) fn join_tool_names(specs: &[ToolSpec]) -> String {
    specs
        .iter()
        .map(|s| s.name.as_str())
        .collect::<Vec<_>>()
        .join(",")
}

pub(super) fn with_front_app_hint(text: String, front_app: &str) -> String {
    if front_app.is_empty() {
        text
    } else {
        format!(
            "{text}\nThe app in front is {front_app}. To tap, type, scroll or search in it, call use_app with app={front_app} and task=<what the user asked>."
        )
    }
}

/// Shows a read or send result word for word, then hands it to the model so a request with more
/// to do can go on (later actions ask first by `nova-policy`: the turn is tainted). If the model
/// starts plain text instead, the loop stops it and ends the turn (`finish_no_call`).
fn show_result(ctx: &TurnCtx<'_>, state: &mut TurnState, text: String) -> String {
    state.say(ctx, &text);
    state.result_shown = true;
    text
}

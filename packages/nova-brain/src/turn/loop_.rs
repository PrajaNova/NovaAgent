use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use nova_policy::{classify_tool, policy_key, taints_turn, ToolClass};
use nova_ports::{LlmEngine, PhoneHost, TokenSink, TurnListener};
use nova_types::{
    ChatTurn, GenStats, LlmError, LlmRequest, LlmRole, LlmTurn, ReplyStats, ToolCall, ToolSpec,
    TurnAction, TurnEvent, TurnSource,
};

use crate::prompts;
use crate::think_filter::ThinkFilter;
use crate::tool_call_parser::ToolCallFilter;

use super::claims::{
    asks_for_action, asks_to_remember, asks_to_send, claims_done, claims_sent, is_refusal,
    NOT_DONE, NOT_SENT,
};
use super::history::{
    cap, drop_oldest, estimated_prompt_tokens, fit, recent, refit_turns, replay_call,
    splice_exchanges,
};
use super::recall::{
    has_pair, is_fresh, is_notifications_call, is_recall_follow_up, is_whatsapp_call,
    is_youtube_call, pair_in_scan, recall_tools, trim_whatsapp_results, Remembered, Suggested,
    MAX_LOGGED_EXCHANGES,
};
use super::taint::{is_history_tainted, sanitize_markup};
use super::tools::{
    add_offered_tools, fallback_tools, fits_with, found_tools_callable_only, handle_tool_call,
    join_tool_names, parse_and_trace_call, result_limit, with_front_app_hint,
};
use super::{
    found_tool_retry_hint, refusal_retry_hint, GenOutput, Known, TurnBrain, TurnConfig, TurnCtx,
    TurnState, COULDNT, CUT_SHORT, DOWNLOAD_MESSAGE, GENERATION_FAILED, HISTORY_TURNS, LOADING,
    LOAD_FAILED, MAX_FACTS_CHARS, NOT_MODEL_OUTPUT, NO_ANSWER, OUT_OF_MEMORY, QWEN_MODEL_ID,
    SMALL_CONTEXT, TOOL_CALL_MAX_TEMPERATURE, TOOL_PARSE_REPAIR_HINT, TOO_LONG, TOO_LONG_CHAT,
};

impl TurnBrain {
    pub fn new() -> Self {
        Self {
            recall: Mutex::new(None),
            exchanges: Mutex::new(Vec::new()),
            suggested: Mutex::new(None),
        }
    }

    /// Clears per-chat recall, exchange log, and reply suggestions.
    pub fn clear_state(&self) {
        *self.recall.lock().unwrap_or_else(|e| e.into_inner()) = None;
        self.exchanges
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
        *self.suggested.lock().unwrap_or_else(|e| e.into_inner()) = None;
    }

    pub fn should_skip_summary(&self, turn: &ChatTurn) -> bool {
        turn.tainted || turn.from_file || NOT_MODEL_OUTPUT.contains(&turn.text.trim())
    }

    #[allow(clippy::too_many_arguments)]
    pub fn run_turn(
        &self,
        turn_id: i64,
        input: String,
        history: Vec<ChatTurn>,
        config: TurnConfig,
        host: &dyn PhoneHost,
        llm: &dyn LlmEngine,
        listener: Arc<dyn TurnListener>,
        cancel: Arc<AtomicBool>,
    ) {
        let now = host.now_local();
        // The model sees merged tools; calls go back to the host's own tools via `to_exec`.
        let mut config = config;
        let host_specs = std::mem::take(&mut config.specs);
        config.specs = crate::merged_tools::model_specs(&host_specs);

        llm.await_switch();
        if cancel.load(Ordering::Acquire) {
            return;
        }
        let available = llm.is_available();
        if cancel.load(Ordering::Acquire) {
            return;
        }
        if !available {
            let model_id = host.model_id();
            if cancel.load(Ordering::Acquire) {
                return;
            }
            listener.on_event(unavailable(LlmError::NotDownloaded, &model_id));
            return;
        }

        let opts = host.options();
        if cancel.load(Ordering::Acquire) {
            return;
        }
        let window = opts.context_tokens - opts.thinking_tokens;
        let max_turns = if opts.context_tokens > SMALL_CONTEXT {
            2 * HISTORY_TURNS
        } else {
            HISTORY_TURNS
        };
        let max_facts_chars = if opts.context_tokens > SMALL_CONTEXT {
            MAX_FACTS_CHARS
        } else {
            MAX_FACTS_CHARS / 3
        };
        let raw_known = host.known_context(input.clone(), history.clone(), max_facts_chars);
        if cancel.load(Ordering::Acquire) {
            return;
        }
        let known = Known {
            facts: sanitize_markup(&raw_known.facts),
            summary: sanitize_markup(&raw_known.summary),
            front_app: sanitize_markup(&raw_known.front_app),
        };
        let unsummarised = raw_known.unsummarised;
        // Past turns keep plain user and assistant text, with up to the last 3 fresh logged tool
        // exchanges (excluding search_tools, skill_read and get_time) spliced between user and
        // reply. Freshness uses the same `is_fresh` rule that makes a turn tainted.
        let plain_turns = recent(&unsummarised, max_turns);
        let logged = {
            let all_turns = recent(&unsummarised, unsummarised.len());
            let mut log = self.exchanges.lock().unwrap_or_else(|e| e.into_inner());
            log.retain(|r| has_pair(&all_turns, r));
            log.clone()
        };
        let stored_recall = self.recall.lock().unwrap_or_else(|e| e.into_inner()).take();
        let kept_recall = stored_recall
            .filter(|r| !history.is_empty() && is_fresh(r, &now) && pair_in_scan(&plain_turns, r));
        let used_recall = kept_recall
            .as_ref()
            .is_some_and(|r| is_recall_follow_up(recall_tools(&r.exchange) == ["youtube"], &input));
        let recall_tool = kept_recall
            .as_ref()
            .filter(|_| used_recall)
            .and_then(|r| recall_tools(&r.exchange).first().copied());
        let suggested = self
            .suggested
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
            .filter(|s| !history.is_empty() && s.is_fresh(&now));
        // A turn within the recall window after one that read untrusted content starts tainted.
        // A fresh suggestion came from reading a chat, so it keeps the turn tainted even after
        // its exchange has left the log or the history.
        let recall_tainted = suggested.is_some()
            || kept_recall
                .iter()
                .chain(logged.iter().filter(|r| is_fresh(r, &now)))
                .any(|r| is_exchange_tainted(&r.exchange));
        let tainted = config.initial_tainted || is_history_tainted(&unsummarised) || recall_tainted;

        if cancel.load(Ordering::Acquire) {
            return;
        }
        let input_only_tokens = estimated_prompt_tokens(&LlmRequest {
            system: None,
            history: Vec::new(),
            user: input.clone(),
            max_tokens: config.max_tokens,
            stop: Vec::new(),
            temperature: 0.0,
            tools: Vec::new(),
            callable_tools: Vec::new(),
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: None,
            images: Vec::new(),
            thinking_tokens: 0,
        });
        if input_only_tokens + config.max_tokens > window {
            listener.on_event(TurnEvent::Failed {
                message: TOO_LONG.to_string(),
                retryable: false,
                action: None,
            });
            return;
        }

        let active_skills = Vec::new();
        let offered = fallback_tools(&now, window, &known, &config);

        let model_id = host.model_id();
        if cancel.load(Ordering::Acquire) {
            return;
        }
        host.trace(format!(
            "turn={turn_id} model={model_id} tools={}",
            join_tool_names(&offered)
        ));

        let holds_attachment = history.iter().any(|t| !t.from_user && t.from_file);
        let prev_user = history
            .iter()
            .rev()
            .find(|t| t.from_user)
            .map(|t| t.text.as_str());
        let mut state = TurnState {
            trimmed: false,
            reloading: false,
            retried_empty: false,
            retried_refusal: false,
            repair_retry: false,
            emitted: false,
            rounds: 0,
            gen_rounds: 0,
            refused: false,
            ran_tool: false,
            tainted,
            tainted_sent: false,
            fallback_text: None,
            active_skills,
            skill_reads: 0,
            searches: 0,
            result_shown: false,
            repeats: 0,
            embed_failed: false,
            offered,
            callable: Vec::new(),
            searched_tools: Vec::new(),
            call_only_callable: false,
            exchange: Vec::new(),
            turns: Vec::new(),
            reply: String::new(),
            completed: Vec::new(),
            stats: Arc::new(Mutex::new(ReplyStats::default())),
            final_event: None,
        };
        let ctx = TurnCtx {
            turn_id,
            input: &input,
            prev_user,
            now: &now,
            opts: &opts,
            window,
            known: &known,
            config: &config,
            host_specs: &host_specs,
            holds_attachment,
            recall_used: used_recall,
            recall_tool,
            suggested: suggested.as_ref(),
            host,
            llm,
            listener: &listener,
            cancel: &cancel,
        };
        if state.tainted {
            state.mark_tainted(&ctx);
        }
        let router_snapshot = (
            state.offered.clone(),
            state.callable.clone(),
            state.exchange.clone(),
        );
        let used_router = apply_router(&ctx, &mut state);
        let history_turns = splice_exchanges(plain_turns.clone(), &logged, &now);
        let Some(turns) = fit(history_turns.clone(), window, config.max_tokens, |h| {
            build_request(&ctx, &state, h)
        })
        .or_else(|| {
            if !used_router {
                return None;
            }
            (state.offered, state.callable, state.exchange) = router_snapshot;
            fit(history_turns, window, config.max_tokens, |h| {
                build_request(&ctx, &state, h)
            })
        }) else {
            if cancel.load(Ordering::Acquire) {
                return;
            }
            listener.on_event(TurnEvent::Failed {
                message: TOO_LONG.to_string(),
                retryable: false,
                action: None,
            });
            return;
        };
        state.turns = turns;

        while state.final_event.is_none() {
            let Some(mut gen) = run_generation(&ctx, &mut state) else {
                break;
            };
            if let Some(err) = gen.error {
                flush_held(&ctx, &mut state, &mut gen.held);
                if !handle_generation_error(&ctx, &mut state, err) {
                    break;
                }
                continue;
            }
            if let Some(call) =
                parse_and_trace_call(&ctx, gen.parsed_call, gen.call_body.as_deref())
            {
                let after_shown = state.result_shown;
                if after_shown {
                    gen.held.clear();
                } else {
                    flush_held(&ctx, &mut state, &mut gen.held);
                }
                if !handle_tool_call(&ctx, &mut state, call, gen.shown && !after_shown) {
                    break;
                }
            } else {
                let malformed_call = gen.tool_parse_failed || gen.call_body.is_some();
                if !finish_no_call(
                    &ctx,
                    &mut state,
                    gen.shown,
                    &gen.reply,
                    &mut gen.held,
                    malformed_call,
                ) {
                    break;
                }
            }
        }

        if !cancel.load(Ordering::Acquire) {
            if matches!(state.final_event, Some(TurnEvent::Done)) {
                let sent_something = state.completed.iter().any(|(c, _)| {
                    classify_tool(&policy_key(
                        &c.tool,
                        c.args.get("action").map(String::as_str),
                    )) == Some(ToolClass::Outward)
                });
                let fake_claim =
                    !sent_something && asks_to_send(&input) && claims_sent(&state.reply);
                if fake_claim {
                    state.say(&ctx, NOT_SENT);
                }
                let acted = state
                    .completed
                    .iter()
                    .any(|(c, _)| c.tool != "search_tools");
                let fake_done = !fake_claim
                    && !acted
                    && asks_for_action(&input)
                    && !asks_to_remember(&input)
                    && claims_done(&state.reply);
                if fake_done {
                    state.say(&ctx, NOT_DONE);
                }
                if !state.emitted || state.reply.trim().is_empty() {
                    let msg = state
                        .fallback_text
                        .as_deref()
                        .filter(|s| !s.trim().is_empty())
                        .unwrap_or(COULDNT)
                        .to_string();
                    state.emit_text(&ctx, msg);
                    state.emitted = true;
                }
                let has_whatsapp = state.completed.iter().any(|(c, r)| is_whatsapp_call(c, r));
                let has_youtube = state.completed.iter().any(|(c, _)| is_youtube_call(c));
                let has_notifications = state
                    .completed
                    .iter()
                    .any(|(c, _)| is_notifications_call(c));
                let has_other = state.completed.iter().any(|(c, r)| {
                    !is_whatsapp_call(c, r)
                        && !is_youtube_call(c)
                        && !is_notifications_call(c)
                        && !is_helper(&c.tool)
                });
                let next_recall = if fake_claim {
                    kept_recall
                } else if (has_whatsapp || has_youtube || has_notifications) && !has_other {
                    Some(Remembered {
                        user_text: input.clone(),
                        reply_text: state.reply.clone(),
                        exchange: trim_whatsapp_results(state.exchange.clone()),
                        at: now.clone(),
                    })
                } else if has_other {
                    None
                } else {
                    kept_recall
                };
                *self.recall.lock().unwrap_or_else(|e| e.into_inner()) = next_recall;
                if !fake_claim {
                    let mut slot = self.suggested.lock().unwrap_or_else(|e| e.into_inner());
                    let action = |c: &ToolCall| {
                        c.args
                            .get("action")
                            .map(|a| a.trim().to_ascii_lowercase())
                            .unwrap_or_default()
                    };
                    // The last notifications call decides: a suggest is kept; a reply, read
                    // or summary ends the old suggestion.
                    match state
                        .completed
                        .iter()
                        .rev()
                        .find(|(c, _)| is_notifications_call(c))
                    {
                        Some((c, result)) if action(c) == "suggest" => {
                            *slot = Suggested::from_turn(result, &state.reply, &now);
                        }
                        Some((c, _))
                            if matches!(action(c).as_str(), "reply" | "read" | "summary") =>
                        {
                            *slot = None;
                        }
                        _ => {}
                    }
                }
                if !fake_claim && !state.completed.is_empty() && !state.exchange.is_empty() {
                    let mut log = self.exchanges.lock().unwrap_or_else(|e| e.into_inner());
                    log.push(Remembered {
                        user_text: input.clone(),
                        reply_text: state.reply.clone(),
                        exchange: trim_whatsapp_results(state.exchange.clone()),
                        at: now.clone(),
                    });
                    let over = log.len().saturating_sub(MAX_LOGGED_EXCHANGES);
                    log.drain(..over);
                }
            }
            if let Some(ev) = state.final_event {
                if matches!(ev, TurnEvent::Done) {
                    let stats = *state.stats.lock().unwrap_or_else(|e| e.into_inner());
                    if stats.rounds > 0 {
                        listener.on_event(TurnEvent::Stats { stats });
                    }
                }
                listener.on_event(ev);
            }
        }
        if config.learns {
            host.after_turn(input, history, max_turns as i32);
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum RouterMode {
    Exchange,
    Prompt,
    Off,
}

#[cfg(test)]
thread_local! {
    static ROUTER_MODE_OVERRIDE: std::cell::Cell<Option<RouterMode>> =
        const { std::cell::Cell::new(None) };
}

#[cfg(test)]
pub(super) fn set_router_mode_for_test(mode: Option<RouterMode>) {
    ROUTER_MODE_OVERRIDE.with(|c| c.set(mode));
}

fn router_mode() -> RouterMode {
    #[cfg(test)]
    if let Some(m) = ROUTER_MODE_OVERRIDE.with(std::cell::Cell::get) {
        return m;
    }
    match std::env::var("NOVA_ROUTER").as_deref() {
        Ok("0") => RouterMode::Off,
        Ok("found") => RouterMode::Exchange,
        _ => RouterMode::Prompt,
    }
}

/// Runs the tool router before round 1 when `search_tools` is offered. In the default `Prompt`
/// mode the picked tools join the offered tools in the system prompt. `Exchange` mode (an eval
/// switch) instead injects a synthetic `search_tools` call and result, leaving the prompt as it is.
/// Neither counts as a round, search, `ran_tool` or completed tool.
fn apply_router(ctx: &TurnCtx<'_>, state: &mut TurnState) -> bool {
    let mode = router_mode();
    if mode == RouterMode::Off || !state.offered.iter().any(|s| s.name == "search_tools") {
        return false;
    }
    let (raw_picked, used_context): (Vec<String>, Option<bool>) = match &ctx.config.retriever {
        Some(retriever) => match retriever.retrieve(ctx.input, ctx.prev_user, 3) {
            Ok(res) => {
                let gapped = crate::retrieval::pick_by_gap(
                    &res.picked,
                    &res.ranked,
                    retriever.config.pick_gap,
                    3,
                );
                (
                    crate::retrieval::tool_picks(&gapped, &res.ranked, 3),
                    Some(res.used_context),
                )
            }
            Err(err) => {
                state.embed_failed = true;
                ctx.host.trace(format!(
                    "turn={} embed_fallback=router err={err:?}",
                    ctx.turn_id
                ));
                (
                    crate::router::predict(ctx.input)
                        .into_iter()
                        .map(str::to_string)
                        .collect(),
                    None,
                )
            }
        },
        None => (
            crate::router::predict(ctx.input)
                .into_iter()
                .map(str::to_string)
                .collect(),
            None,
        ),
    };
    let picked: Vec<&str> = raw_picked
        .iter()
        .map(String::as_str)
        .filter(|name| {
            *name != "search_tools"
                && *name != "skill_read"
                && ctx.config.specs.iter().any(|s| s.name == *name)
                && !state.offered.iter().any(|s| s.name == *name)
        })
        .take(3)
        .collect();
    if picked.is_empty() {
        if let Some(used) = used_context {
            ctx.host.trace(format!(
                "turn={} router= ctx={}",
                ctx.turn_id,
                u8::from(used)
            ));
        }
        return false;
    }
    if let Some(used) = used_context {
        ctx.host.trace(format!(
            "turn={} router={} ctx={}",
            ctx.turn_id,
            picked.join(","),
            u8::from(used)
        ));
    } else {
        ctx.host
            .trace(format!("turn={} router={}", ctx.turn_id, picked.join(",")));
    }
    match mode {
        RouterMode::Off => false,
        RouterMode::Prompt => {
            let mut added = false;
            for name in &picked {
                let Some(spec) = ctx.config.specs.iter().find(|s| s.name == *name) else {
                    continue;
                };
                let mut candidate = state.offered.clone();
                candidate.push(spec.clone());
                if fits_with(
                    ctx.now,
                    &candidate,
                    &state.callable,
                    &state.active_skills,
                    ctx.window,
                    ctx.known,
                    ctx.config,
                ) {
                    state.offered = candidate;
                    added = true;
                }
            }
            added
        }
        RouterMode::Exchange => {
            let before_offered = state.offered.len();
            let before_callable = state.callable.len();
            add_offered_tools(ctx, state, &picked);
            let added_specs: Vec<&ToolSpec> = picked
                .iter()
                .filter_map(|name| {
                    state.callable[before_callable..]
                        .iter()
                        .chain(state.offered[before_offered..].iter())
                        .find(|s| s.name == *name)
                })
                .collect();
            if added_specs.is_empty() {
                return false;
            }
            let text = with_front_app_hint(
                crate::search_tools::format_tool_lines(&added_specs, found_tools_callable_only()),
                &ctx.known.front_app,
            );
            let call = ToolCall {
                tool: "search_tools".to_string(),
                args: [("query".to_string(), ctx.input.to_string())]
                    .into_iter()
                    .collect(),
            };
            state.exchange.push(LlmTurn {
                role: LlmRole::Model,
                text: replay_call(&call),
                tool: None,
            });
            state.exchange.push(LlmTurn {
                role: LlmRole::User,
                text: cap(&text, result_limit("search_tools", ctx.opts.context_tokens)),
                tool: Some("search_tools".to_string()),
            });
            true
        }
    }
}

fn is_exchange_tainted(exchange: &[LlmTurn]) -> bool {
    exchange.iter().enumerate().any(|(i, t)| {
        let Some(tool) = t.tool.as_deref() else {
            return false;
        };
        let call = (i > 0)
            .then(|| crate::tool_wire::parse_call_turn(&exchange[i - 1].text))
            .flatten()
            .filter(|c| c.tool == tool)
            .unwrap_or_else(|| ToolCall {
                tool: tool.to_string(),
                args: Default::default(),
            });
        let exec = crate::merged_tools::to_exec(&call);
        taints_turn(&policy_key(
            &exec.tool,
            exec.args.get("action").map(String::as_str),
        ))
    })
}

pub(super) fn build_request(
    ctx: &TurnCtx<'_>,
    state: &TurnState,
    history: &[LlmTurn],
) -> LlmRequest {
    let system = prompts::system(
        ctx.now,
        &state.offered,
        &ctx.config.skills,
        super::tools::prompt_skills(&state.active_skills),
        &ctx.known.facts,
        &ctx.known.summary,
        matches!(ctx.config.source, TurnSource::Voice | TurnSource::Bubble),
    );
    let temperature = if state.repair_retry {
        ctx.opts.temperature.min(TOOL_CALL_MAX_TEMPERATURE)
    } else {
        ctx.opts.temperature
    };
    let mode = super::tools::found_tools_call_mode();
    let call_only_callable = mode != super::tools::FoundToolsMode::Shown
        && state.call_only_callable
        && !state.callable.is_empty();
    let require_callable_tool =
        call_only_callable && mode == super::tools::FoundToolsMode::CallableRequired;
    let user_msg = ctx.input.to_string();
    if state.exchange.is_empty() {
        LlmRequest {
            system: Some(system),
            history: history.to_vec(),
            user: user_msg,
            max_tokens: ctx.config.max_tokens,
            stop: Vec::new(),
            temperature,
            tools: state.offered.clone(),
            callable_tools: state.callable.clone(),
            call_only_callable,
            require_callable_tool,
            keep_prompt: true,
            user_tool: None,
            images: Vec::new(),
            thinking_tokens: ctx.opts.thinking_tokens,
        }
    } else {
        let mut full_history = Vec::with_capacity(history.len() + state.exchange.len());
        full_history.extend_from_slice(history);
        full_history.push(LlmTurn {
            role: LlmRole::User,
            text: user_msg,
            tool: None,
        });
        full_history.extend_from_slice(&state.exchange[..state.exchange.len() - 1]);
        let last = &state.exchange[state.exchange.len() - 1];
        LlmRequest {
            system: Some(system),
            history: full_history,
            user: last.text.clone(),
            max_tokens: ctx.config.max_tokens,
            stop: Vec::new(),
            temperature,
            tools: state.offered.clone(),
            callable_tools: state.callable.clone(),
            call_only_callable,
            require_callable_tool,
            keep_prompt: false,
            user_tool: last.tool.clone(),
            images: Vec::new(),
            thinking_tokens: ctx.opts.thinking_tokens,
        }
    }
}

fn is_helper(tool: &str) -> bool {
    matches!(
        tool,
        "search_tools" | "get_time" | "skill_read" | "read_screen" | "open_app"
    )
}

fn only_helpers_ran(state: &TurnState) -> bool {
    state.ran_tool
        && !state.completed.is_empty()
        && state.completed.iter().all(|(c, _)| is_helper(&c.tool))
}

/// Picks the tool to name in the retry hint after `search_tools`: prefers one whose name appears
/// in `input` (case-insensitive), else the first non-helper tool.
pub(super) fn pick_retry_tool<'a>(found: &[&'a str], input: &str) -> Option<&'a str> {
    let lower = input.to_ascii_lowercase();
    let mut first = None;
    for &name in found {
        if matches!(name, "search_tools" | "get_time" | "skill_read") {
            continue;
        }
        if first.is_none() {
            first = Some(name);
        }
        if lower.contains(&name.to_ascii_lowercase()) {
            return Some(name);
        }
    }
    first
}

fn search_retry_tool<'a>(ctx: &TurnCtx<'_>, state: &'a TurnState) -> Option<&'a str> {
    if !only_helpers_ran(state) {
        return None;
    }
    let names: Vec<&str> = state
        .searched_tools
        .iter()
        .map(String::as_str)
        .filter(|name| {
            state.offered.iter().any(|s| s.name == *name)
                || state.callable.iter().any(|s| s.name == *name)
        })
        .collect();
    pick_retry_tool(&names, ctx.input)
}

fn wants_tool_reply(ctx: &TurnCtx<'_>) -> bool {
    asks_for_action(ctx.input) || ctx.recall_used
}

fn can_retry_reply(ctx: &TurnCtx<'_>, state: &TurnState) -> bool {
    !state.retried_refusal
        && !state.repair_retry
        && if !state.ran_tool {
            state.offered.iter().any(|t| t.name == "search_tools") && wants_tool_reply(ctx)
        } else {
            search_retry_tool(ctx, state).is_some()
        }
}

fn flush_held(ctx: &TurnCtx<'_>, state: &mut TurnState, held: &mut String) {
    if !held.is_empty() {
        let text = std::mem::take(held);
        state.emit_text(ctx, text);
        state.emitted = true;
    }
}

fn run_generation(ctx: &TurnCtx<'_>, state: &mut TurnState) -> Option<GenOutput> {
    if ctx.cancel.load(Ordering::Acquire) {
        return None;
    }
    if state.reloading || !ctx.llm.is_ready() {
        ctx.listener.on_event(TurnEvent::Status {
            text: LOADING.to_string(),
        });
    }

    let hold = can_retry_reply(ctx, state) || state.result_shown;
    let stream_state = Arc::new(Mutex::new(StreamState {
        think: ThinkFilter::new("<think>", "</think>", true),
        fake_results: ThinkFilter::tool_responses(),
        calls: ToolCallFilter::new("<tool_call>", "</tool_call>", true),
        shown: false,
        emitted: state.emitted,
        hold,
        stop_on_text: state.result_shown,
        text_started: false,
        raw: String::new(),
        reply: String::new(),
        listener: Arc::clone(ctx.listener),
    }));

    let round_prompt = Arc::new(Mutex::new(None));
    let sink = Arc::new(StreamSink {
        state: Arc::clone(&stream_state),
        stats: Arc::clone(&state.stats),
        round_prompt: Arc::clone(&round_prompt),
        cancel: Arc::clone(ctx.cancel),
    });
    let is_round1 = state.gen_rounds == 0;
    state.gen_rounds += 1;
    let req = build_request(ctx, state, &state.turns);
    let round1_tools = req.tools.len();
    let round1_tool_names = is_round1.then(|| join_tool_names(&req.tools));
    let gen_result = ctx.llm.generate(req, sink);
    if is_round1 {
        let names = round1_tool_names.as_deref().unwrap_or("");
        let pt = *round_prompt.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(tokens) = pt {
            ctx.host.trace(format!(
                "turn={} round1_tools={round1_tools} round1_prompt_tokens={tokens} round1_tool_names={names}",
                ctx.turn_id
            ));
        } else {
            ctx.host.trace(format!(
                "turn={} round1_tools={round1_tools} round1_tool_names={names}",
                ctx.turn_id
            ));
        }
    }

    if ctx.cancel.load(Ordering::Acquire) {
        return None;
    }

    let (error, tool_parse_failed): (Option<LlmError>, bool) = match gen_result {
        Ok(()) => (None, false),
        Err(LlmError::ToolCallParse { raw }) => {
            let preview: String = raw.chars().take(200).collect();
            ctx.host
                .trace(format!("turn={} toolCallParse={preview}", ctx.turn_id));
            (None, true)
        }
        Err(e) => (Some(e), false),
    };

    let (shown, reply, held, parsed_call, call_body) = {
        let mut st = match stream_state.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        let parsed_call = if error.is_none() {
            ctx.host.trace(format!(
                "turn={} raw={}",
                ctx.turn_id,
                st.raw.replace('\n', "\\n")
            ));
            let t = st.think.flush();
            let f = st.fake_results.feed(&t);
            let c = st.calls.feed(&f);
            st.show(&c);
            let f = st.fake_results.flush();
            let c = st.calls.feed(&f);
            st.show(&c);
            let c = st.calls.flush();
            st.show(&c);
            st.calls.call().and_then(crate::tool_wire::parse_call)
        } else {
            None
        };
        let held = if hold {
            st.reply.clone()
        } else {
            state.emitted = st.emitted;
            state.reply.push_str(&st.reply);
            String::new()
        };
        (
            st.shown,
            st.reply.clone(),
            held,
            parsed_call,
            st.calls.call().map(str::to_string),
        )
    };

    Some(GenOutput {
        shown,
        reply,
        held,
        parsed_call,
        call_body,
        tool_parse_failed,
        error,
    })
}

fn finish_no_call(
    ctx: &TurnCtx<'_>,
    state: &mut TurnState,
    shown: bool,
    reply: &str,
    held: &mut String,
    malformed_call: bool,
) -> bool {
    if ctx.cancel.load(Ordering::Acquire) {
        return false;
    }
    // A read result is already on screen and the model chose not to act: that is the answer.
    if state.result_shown && !malformed_call {
        held.clear();
        state.final_event = Some(TurnEvent::Done);
        return false;
    }
    if shown {
        let recall_wants_tool = ctx.recall_used;
        // Options written after `notifications suggest` ("Can't today") are not refusals.
        let suggested = state.completed.iter().any(|(c, _)| {
            c.tool == "notifications"
                && c.args
                    .get("action")
                    .is_some_and(|a| a.trim().eq_ignore_ascii_case("suggest"))
        });
        let refusal = is_refusal(reply) && !suggested;
        let should_retry_text = if state.ran_tool {
            refusal || (recall_wants_tool && !reply.trim_end().ends_with('?'))
        } else {
            refusal || !reply.trim_end().ends_with('?')
        };
        if can_retry_reply(ctx, state) && should_retry_text {
            state.retried_refusal = true;
            state.repair_retry = true;
            // Only a tool found this turn is named; otherwise the model searches first.
            let hint = if let Some(tool) = search_retry_tool(ctx, state) {
                found_tool_retry_hint(tool, ctx.input)
            } else {
                refusal_retry_hint(ctx.input)
            };
            state.exchange.push(LlmTurn {
                role: LlmRole::Model,
                text: sanitize_markup(reply),
                tool: None,
            });
            state.exchange.push(LlmTurn {
                role: LlmRole::User,
                text: hint,
                tool: None,
            });
            refit_turns(ctx, state);
            return true;
        }
        flush_held(ctx, state, held);
        state.final_event = Some(TurnEvent::Done);
        return false;
    }
    if !state.retried_empty {
        state.retried_empty = true;
        if malformed_call {
            state.repair_retry = true;
            state.exchange.push(LlmTurn {
                role: LlmRole::Model,
                text: "(malformed tool call)".to_string(),
                tool: None,
            });
            state.exchange.push(LlmTurn {
                role: LlmRole::User,
                text: TOOL_PARSE_REPAIR_HINT.to_string(),
                tool: None,
            });
            refit_turns(ctx, state);
        }
        return true;
    }
    if !state.emitted {
        let msg = state
            .fallback_text
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or(NO_ANSWER)
            .to_string();
        state.say(ctx, &msg);
    }
    state.final_event = Some(TurnEvent::Done);
    false
}

fn handle_generation_error(ctx: &TurnCtx<'_>, state: &mut TurnState, err: LlmError) -> bool {
    if ctx.cancel.load(Ordering::Acquire) {
        return false;
    }
    if state.emitted {
        if matches!(err, LlmError::ContextOverflow) {
            state.emit_text(ctx, CUT_SHORT.to_string());
            state.final_event = Some(TurnEvent::Done);
            return false;
        }
        state.final_event = Some(TurnEvent::Failed {
            message: GENERATION_FAILED.to_string(),
            retryable: !state.ran_tool,
            action: None,
        });
        return false;
    }

    if let LlmError::GenerationFailed {
        evicted_switch: true,
        ..
    } = &err
    {
        state.final_event = Some(TurnEvent::Failed {
            message: GENERATION_FAILED.to_string(),
            retryable: !state.ran_tool,
            action: None,
        });
        return false;
    }

    let effective = match &err {
        LlmError::GenerationFailed {
            evicted_delete: true,
            ..
        } => LlmError::NotDownloaded,
        _ => err,
    };

    match effective {
        LlmError::ContextOverflow => {
            if state.trimmed || state.turns.is_empty() {
                state.final_event = Some(TurnEvent::Failed {
                    message: if state.turns.is_empty() {
                        TOO_LONG
                    } else {
                        TOO_LONG_CHAT
                    }
                    .to_string(),
                    retryable: false,
                    action: None,
                });
                return false;
            }
            state.trimmed = true;
            let mut turns = std::mem::take(&mut state.turns);
            let keep = turns.len() / 2;
            while turns.len() > keep {
                turns = drop_oldest(turns);
            }
            state.turns = turns;
            true
        }
        LlmError::ToolCallParse { .. } | LlmError::NoVision => {
            state.final_event = Some(TurnEvent::Failed {
                message: GENERATION_FAILED.to_string(),
                retryable: !state.ran_tool,
                action: None,
            });
            false
        }
        LlmError::GenerationFailed { .. } => {
            if state.reloading {
                state.final_event = Some(TurnEvent::Failed {
                    message: GENERATION_FAILED.to_string(),
                    retryable: !state.ran_tool,
                    action: None,
                });
                return false;
            }
            state.reloading = true;
            ctx.llm.request_reload();
            true
        }
        LlmError::NotDownloaded
        | LlmError::LoadFailed { .. }
        | LlmError::OutOfMemory
        | LlmError::NotEnoughMemory { .. } => {
            let ev = if !state.exchange.is_empty() {
                TurnEvent::Failed {
                    message: GENERATION_FAILED.to_string(),
                    retryable: !state.ran_tool,
                    action: None,
                }
            } else {
                let model_id = ctx.host.model_id();
                if ctx.cancel.load(Ordering::Acquire) {
                    return false;
                }
                unavailable(effective, &model_id)
            };
            state.final_event = Some(ev);
            false
        }
    }
}

struct StreamState {
    think: ThinkFilter,
    fake_results: ThinkFilter,
    calls: ToolCallFilter,
    shown: bool,
    emitted: bool,
    hold: bool,
    /// Set after a read result was shown word for word: the model may still call a tool, but
    /// any plain text it starts writing would repeat that result, so generation stops there.
    stop_on_text: bool,
    text_started: bool,
    raw: String,
    reply: String,
    listener: Arc<dyn TurnListener>,
}

impl StreamState {
    fn show(&mut self, text: &str) {
        if text.is_empty() || (text.trim().is_empty() && !self.shown) {
            return;
        }
        let delta = if !self.shown && self.emitted {
            format!("\n{}", text.trim_start())
        } else {
            text.to_string()
        };
        if self.stop_on_text && !text.trim().is_empty() {
            self.text_started = true;
        }
        self.reply.push_str(&delta);
        if !self.hold {
            self.listener.on_event(TurnEvent::TextDelta { text: delta });
            self.emitted = true;
        }
        self.shown = true;
    }
}

struct StreamSink {
    state: Arc<Mutex<StreamState>>,
    stats: Arc<Mutex<ReplyStats>>,
    round_prompt: Arc<Mutex<Option<u32>>>,
    cancel: Arc<AtomicBool>,
}

impl TokenSink for StreamSink {
    fn on_chunk(&self, chunk: String) {
        if self.cancel.load(Ordering::Acquire) {
            return;
        }
        let mut st = match self.state.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        st.raw.push_str(&chunk);
        let t = st.think.feed(&chunk);
        let f = st.fake_results.feed(&t);
        let c = st.calls.feed(&f);
        st.show(&c);
    }

    fn wants_stop(&self) -> bool {
        match self.state.lock() {
            Ok(g) => g.text_started,
            Err(e) => e.into_inner().text_started,
        }
    }

    fn on_stats(&self, stats: GenStats) {
        if self.cancel.load(Ordering::Acquire) {
            return;
        }
        *self.round_prompt.lock().unwrap_or_else(|e| e.into_inner()) = Some(stats.prompt_tokens);
        let mut guard = match self.stats.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        guard.add(stats);
    }
}

pub(super) fn unavailable(error: LlmError, model_id: &str) -> TurnEvent {
    match error {
        LlmError::NotDownloaded => TurnEvent::Failed {
            message: DOWNLOAD_MESSAGE.to_string(),
            retryable: false,
            action: Some(TurnAction::OpenPhoneBrainSettings),
        },
        LlmError::NotEnoughMemory { message } => TurnEvent::Failed {
            message: message.unwrap_or_else(|| OUT_OF_MEMORY.to_string()),
            retryable: true,
            action: if model_id != QWEN_MODEL_ID {
                Some(TurnAction::UseDefaultModel)
            } else {
                None
            },
        },
        LlmError::OutOfMemory => TurnEvent::Failed {
            message: OUT_OF_MEMORY.to_string(),
            retryable: true,
            action: None,
        },
        LlmError::LoadFailed { .. } => TurnEvent::Failed {
            message: LOAD_FAILED.to_string(),
            retryable: true,
            action: None,
        },
        LlmError::ContextOverflow
        | LlmError::GenerationFailed { .. }
        | LlmError::ToolCallParse { .. }
        | LlmError::NoVision => TurnEvent::Failed {
            message: GENERATION_FAILED.to_string(),
            retryable: true,
            action: None,
        },
    }
}

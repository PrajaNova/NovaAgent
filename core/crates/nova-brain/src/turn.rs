use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use nova_policy::{decide, taints_turn};
use nova_types::{
    AppSearchItem, ChatTurn, Decision, LlmError, LlmOptions, LlmRequest, LlmRole, LlmTurn, Skill,
    ToolCall, ToolResult, ToolSpec, TurnAction, TurnContext, TurnEvent, TurnSource,
};
use regex::Regex;

use crate::local_parser;
use crate::native_tools::to_open_api_json;
use crate::prompts;
use crate::skills;
use crate::task_list;
use crate::think_filter::ThinkFilter;
use crate::tool_call_parser::ToolCallFilter;
use crate::tool_registry;
use crate::tool_wire;

pub const HISTORY_TURNS: usize = 6;
pub const MAX_REPLY_TOKENS: i32 = 256;
pub const LOADING: &str = "Loading the phone brain…";
pub const DOWNLOAD_MESSAGE: &str = "Download the phone brain";
pub const LOAD_FAILED: &str = "The phone brain couldn't start. Try again.";
pub const OUT_OF_MEMORY: &str =
    "Not enough memory for the phone brain. Close some apps and try again.";
pub const GENERATION_FAILED: &str = "The phone brain stopped unexpectedly. Try again.";
pub const TOO_LONG: &str = "That message is too long for the phone brain. Try a shorter one.";
pub const TOO_LONG_CHAT: &str = "This chat is too long for the phone brain. Start a new chat.";
pub const CUT_SHORT: &str = "…";
pub const NO_ANSWER: &str = "I don't have an answer for that.";
pub const COULDNT: &str = "I couldn't do that.";
pub const TOO_MANY_STEPS: &str = "That needs more steps than I can take. Try a simpler request.";
pub const MAX_TOOL_ROUNDS: usize = 3;
pub const MAX_SKILL_ROUNDS: usize = 6;
pub const MAX_SKILL_READS: usize = 2;
pub const MAX_RESULT_CHARS: usize = 600;
pub const MAX_READ_CHARS: usize = 2_000;
const SMALL_CONTEXT: i32 = 2_048;
const MAX_FACTS_CHARS: i32 = 1_500;
const MAX_RESULT_SCALE: i32 = 4;
pub const OLD_SCREEN: &str = "(old screen, replaced by a newer read_screen)";
pub const MAX_CALL_REPLAY_CHARS: usize = 600;
pub const MIN_FREE_TOKENS: i32 = 400;
const SCREEN_CUT: &str = "(more items not shown)";
const QWEN_MODEL_ID: &str = "qwen3_1_7b";
const LATIN_MAX_CODE_POINT: u32 = 0x024F;
const TEMPLATE_TOKENS_PER_MESSAGE: i32 = 4;
const TOKENS_PER_IMAGE: i32 = 280;

pub(crate) const NOT_MODEL_OUTPUT: &[&str] = &[
    LOADING,
    DOWNLOAD_MESSAGE,
    LOAD_FAILED,
    OUT_OF_MEMORY,
    GENERATION_FAILED,
    TOO_LONG,
    TOO_LONG_CHAT,
    COULDNT,
    TOO_MANY_STEPS,
    "The phone brain failed.",
    "Stopped",
];

pub trait TokenSink: Send + Sync {
    fn on_chunk(&self, chunk: String);
}

pub trait LlmEngine: Send + Sync {
    fn await_switch(&self);
    fn is_available(&self) -> bool;
    fn is_ready(&self) -> bool;
    fn request_reload(&self);
    fn generate(&self, req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError>;
    fn cancel(&self);
}

pub trait TurnListener: Send + Sync {
    fn on_event(&self, event: TurnEvent);
}

#[derive(Debug, Clone, Default)]
pub struct KnownContext {
    pub facts: String,
    pub summary: String,
    pub unsummarised: Vec<ChatTurn>,
}

pub trait PhoneHost: Send + Sync {
    fn now_local(&self) -> String;
    fn apps(&self) -> Vec<AppSearchItem>;
    fn options(&self) -> LlmOptions;
    fn model_id(&self) -> String;
    fn known_context(
        &self,
        input: String,
        history: Vec<ChatTurn>,
        max_facts_chars: i32,
    ) -> KnownContext;
    fn run_step(&self, turn_id: i64, call: ToolCall, require_confirm: bool) -> ToolResult;
    /// `is_error` is true when the screen task did not finish its goal.
    fn run_screen_task(&self, turn_id: i64, app: String, goal: String) -> Option<ToolResult>;
    fn after_turn(&self, input: String, history: Vec<ChatTurn>, max_turns: i32);
    fn trace(&self, msg: String);
}

#[derive(Debug, Clone)]
pub struct TurnConfig {
    pub max_tokens: i32,
    pub min_free_tokens: i32,
    pub specs: Vec<ToolSpec>,
    pub skills: Vec<Skill>,
    pub learns: bool,
    pub parse: bool,
    pub in_task_list: bool,
    pub initial_tainted: bool,
    pub list_approved: bool,
    pub lists_preapproved: bool,
}

impl Default for TurnConfig {
    fn default() -> Self {
        Self {
            max_tokens: MAX_REPLY_TOKENS,
            min_free_tokens: MIN_FREE_TOKENS,
            specs: Vec::new(),
            skills: Vec::new(),
            learns: true,
            parse: true,
            in_task_list: false,
            initial_tainted: false,
            list_approved: false,
            lists_preapproved: false,
        }
    }
}

/// Stateless per-brain turn runner.
#[derive(Default)]
pub struct TurnBrain;

impl TurnBrain {
    pub fn new() -> Self {
        Self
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
        let apps = host.apps();
        if config.parse && !config.in_task_list {
            if let Some(calls) = local_parser::parse(&input, &now, &apps, &config.specs) {
                listener.on_event(TurnEvent::LocalOutcome { calls });
                listener.on_event(TurnEvent::Done);
                return;
            }
        }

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
            summary: if config.in_task_list {
                String::new()
            } else {
                sanitize_markup(&raw_known.summary)
            },
        };
        let unsummarised = if config.in_task_list {
            history.clone()
        } else {
            raw_known.unsummarised
        };
        let tainted = config.initial_tainted
            || unsummarised
                .iter()
                .any(|t| !t.from_user && (t.tainted || t.from_file));

        if !config.in_task_list {
            let parts = prompts::split_parts(&input);
            if (2..=task_list::MAX_TASKS).contains(&parts.len())
                && parts
                    .iter()
                    .all(|p| p.chars().count() <= task_list::MAX_TASK_CHARS)
            {
                task_list::run_task_list(
                    self,
                    turn_id,
                    &parts,
                    &config,
                    host,
                    llm,
                    Arc::clone(&listener),
                    Arc::clone(&cancel),
                    tainted,
                );
                if !cancel.load(Ordering::Acquire) {
                    listener.on_event(TurnEvent::Done);
                }
                if config.learns {
                    host.after_turn(input, history, max_turns as i32);
                }
                return;
            }
        }

        let mut offered = offered_tools(&now, &input, &history, window, &known, &config);
        let model_id = host.model_id();
        if cancel.load(Ordering::Acquire) {
            return;
        }
        host.trace(format!(
            "turn={turn_id} model={model_id} tools={}",
            join_tool_names(&offered)
        ));

        let mut active_skill: Option<Skill> = None;

        let has_schedule_task = offered.iter().any(|s| s.name == "schedule_task")
            && prompts::schedule_trigger_re().is_match(&input);
        if !has_schedule_task {
            if let Some(auto) = skills::for_app(&config.skills, &input) {
                active_skill = Some(auto.clone());
                offered = with_skill_tools(auto, &now, window, &known, &config);
                host.trace(format!(
                    "turn={turn_id} auto-skill={} tools={}",
                    auto.id,
                    join_tool_names(&offered)
                ));
            }
        }

        let holds_attachment = history.iter().any(|t| !t.from_user && t.from_file);
        let mut state = TurnState {
            trimmed: false,
            reloading: false,
            retried_empty: false,
            emitted: false,
            rounds: 0,
            refused: false,
            ran_tool: false,
            tainted,
            tainted_sent: false,
            fallback_text: None,
            active_skill,
            skill_reads: 0,
            offered,
            exchange: Vec::new(),
            turns: Vec::new(),
            final_event: None,
        };
        let ctx = TurnCtx {
            turn_id,
            input: &input,
            now: &now,
            opts: &opts,
            window,
            known: &known,
            config: &config,
            holds_attachment,
            host,
            llm,
            listener: &listener,
            cancel: &cancel,
        };
        if state.tainted {
            state.mark_tainted(&ctx);
        }

        let Some(turns) = fit(
            recent(&unsummarised, max_turns),
            window,
            config.max_tokens,
            |h| build_request(&ctx, &state, h),
        ) else {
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

        while let Some(gen) = run_generation(&ctx, &mut state) {
            if let Some(err) = gen.error {
                if !handle_generation_error(&ctx, &mut state, err) {
                    break;
                }
                continue;
            }
            if let Some(call) = parse_and_trace_call(&ctx, gen.call_body.as_deref()) {
                if !handle_tool_call(&ctx, &mut state, call, gen.shown) {
                    break;
                }
            } else if !finish_no_call(&ctx, &mut state, gen.shown) {
                break;
            }
        }

        if !cancel.load(Ordering::Acquire) {
            if let Some(ev) = state.final_event {
                listener.on_event(ev);
            }
        }
        if config.learns {
            host.after_turn(input, history, max_turns as i32);
        }
    }
}

struct TurnState {
    trimmed: bool,
    reloading: bool,
    retried_empty: bool,
    emitted: bool,
    rounds: usize,
    refused: bool,
    ran_tool: bool,
    tainted: bool,
    tainted_sent: bool,
    fallback_text: Option<String>,
    active_skill: Option<Skill>,
    skill_reads: usize,
    offered: Vec<ToolSpec>,
    exchange: Vec<LlmTurn>,
    turns: Vec<LlmTurn>,
    final_event: Option<TurnEvent>,
}

impl TurnState {
    fn mark_tainted(&mut self, ctx: &TurnCtx<'_>) {
        self.tainted = true;
        if !self.tainted_sent {
            self.tainted_sent = true;
            ctx.listener.on_event(TurnEvent::ReplyTainted);
        }
    }

    fn emit_text(&mut self, ctx: &TurnCtx<'_>, delta: String) {
        ctx.listener.on_event(TurnEvent::TextDelta { text: delta });
    }

    fn say(&mut self, ctx: &TurnCtx<'_>, text: &str) {
        let delta = if self.emitted {
            format!("\n{text}")
        } else {
            text.to_string()
        };
        self.emit_text(ctx, delta);
        self.emitted = true;
    }
}

struct TurnCtx<'a> {
    turn_id: i64,
    input: &'a str,
    now: &'a str,
    opts: &'a LlmOptions,
    window: i32,
    known: &'a Known,
    config: &'a TurnConfig,
    holds_attachment: bool,
    host: &'a dyn PhoneHost,
    llm: &'a dyn LlmEngine,
    listener: &'a Arc<dyn TurnListener>,
    cancel: &'a Arc<AtomicBool>,
}

struct GenOutput {
    shown: bool,
    call_body: Option<String>,
    error: Option<LlmError>,
}

fn build_request(ctx: &TurnCtx<'_>, state: &TurnState, history: &[LlmTurn]) -> LlmRequest {
    let system = prompts::system(
        ctx.now,
        &state.offered,
        &ctx.config.skills,
        state.active_skill.as_ref(),
        &ctx.known.facts,
        &ctx.known.summary,
    );
    if state.exchange.is_empty() {
        LlmRequest {
            system: Some(system),
            history: history.to_vec(),
            user: ctx.input.to_string(),
            max_tokens: ctx.config.max_tokens,
            stop: Vec::new(),
            temperature: ctx.opts.temperature,
            tools: state.offered.clone(),
            user_tool: None,
            images: Vec::new(),
            thinking_tokens: ctx.opts.thinking_tokens,
        }
    } else {
        let mut full_history = Vec::with_capacity(history.len() + state.exchange.len());
        full_history.extend_from_slice(history);
        full_history.push(LlmTurn {
            role: LlmRole::User,
            text: ctx.input.to_string(),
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
            temperature: ctx.opts.temperature,
            tools: state.offered.clone(),
            user_tool: last.tool.clone(),
            images: Vec::new(),
            thinking_tokens: ctx.opts.thinking_tokens,
        }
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

    let stream_state = Arc::new(Mutex::new(StreamState {
        think: ThinkFilter::new("<think>", "</think>", true),
        fake_results: ThinkFilter::tool_responses(),
        calls: ToolCallFilter::new("<tool_call>", "</tool_call>", true),
        shown: false,
        emitted: state.emitted,
        raw: String::new(),
        listener: Arc::clone(ctx.listener),
    }));

    let sink = Arc::new(StreamSink {
        state: Arc::clone(&stream_state),
        cancel: Arc::clone(ctx.cancel),
    });
    let req = build_request(ctx, state, &state.turns);
    let gen_result = ctx.llm.generate(req, sink);

    if ctx.cancel.load(Ordering::Acquire) {
        return None;
    }

    let error: Option<LlmError> = match gen_result {
        Ok(()) => None,
        Err(LlmError::ToolCallParse { raw }) => {
            let preview: String = raw.chars().take(200).collect();
            ctx.host
                .trace(format!("turn={} toolCallParse={preview}", ctx.turn_id));
            None
        }
        Err(e) => Some(e),
    };

    let (shown, call_body) = {
        let mut st = match stream_state.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        if error.is_none() {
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
        }
        state.emitted = st.emitted;
        (st.shown, st.calls.call().map(str::to_string))
    };

    Some(GenOutput {
        shown,
        call_body,
        error,
    })
}

fn parse_and_trace_call(ctx: &TurnCtx<'_>, call_body: Option<&str>) -> Option<ToolCall> {
    let parsed_call = call_body
        .and_then(tool_wire::parse_call)
        .map(|c| normalize_model_call(c, ctx.input, ctx.config))
        .map(|c| local_parser::normalize_when(&c, &ctx.config.specs, ctx.now));

    if let Some(body) = call_body {
        let preview: String = body.chars().take(200).collect();
        let (tool_name, args_dbg) = match &parsed_call {
            Some(c) => (c.tool.as_str(), format!("{:?}", c.args)),
            None => ("null", "null".to_string()),
        };
        ctx.host.trace(format!(
            "turn={} call={tool_name} args={args_dbg} body={preview}",
            ctx.turn_id
        ));
    }

    parsed_call
}

fn handle_tool_call(ctx: &TurnCtx<'_>, state: &mut TurnState, call: ToolCall, shown: bool) -> bool {
    let max_rounds = if state.active_skill.is_some() {
        MAX_SKILL_ROUNDS
    } else {
        MAX_TOOL_ROUNDS
    };
    if state.rounds == max_rounds {
        if ctx.cancel.load(Ordering::Acquire) {
            return false;
        }
        if !shown {
            state.say(ctx, TOO_MANY_STEPS);
        }
        state.final_event = Some(TurnEvent::Done);
        return false;
    }
    if call.tool != "skill_read" {
        state.rounds += 1;
    } else {
        state.skill_reads += 1;
        if state.skill_reads > MAX_SKILL_READS {
            state.rounds += 1;
        }
    }

    let rejection = if let Some(inv) = tool_registry::validate(&ctx.config.specs, &call) {
        Some(format!("Error: {inv}"))
    } else {
        state
            .active_skill
            .as_ref()
            .filter(|skill| {
                call.tool != "skill_read"
                    && call.tool != "use_app"
                    && !skill.tools.iter().any(|t| t == &call.tool)
            })
            .map(|skill| format!("Error: {} is not part of skill {}", call.tool, skill.id))
    };

    let result = if let Some(err_msg) = rejection {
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
        let Some(out) = execute_validated_call(ctx, state, &call) else {
            return false;
        };
        out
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
    if call.tool == "read_screen" {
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
    let mut limit = result_limit(&call.tool, ctx.opts.context_tokens);
    let sanitized_tool = sanitize_markup(&call.tool);
    let fed = |lim: usize| LlmTurn {
        role: LlmRole::User,
        text: if call.tool == "read_screen" {
            cap_lines(&result, lim)
        } else {
            cap(&result, lim)
        },
        tool: Some(sanitized_tool.clone()),
    };
    state.exchange.push(fed(limit));
    while limit > MAX_RESULT_CHARS
        && estimated_prompt_tokens(&build_request(ctx, state, &[])) + ctx.config.max_tokens
            > ctx.window
    {
        limit = (limit * 3 / 4).max(MAX_RESULT_CHARS);
        if let Some(last) = state.exchange.last_mut() {
            *last = fed(limit);
        }
    }
    let prev_turns = std::mem::take(&mut state.turns);
    state.turns = fit(prev_turns, ctx.window, ctx.config.max_tokens, |h| {
        build_request(ctx, state, h)
    })
    .unwrap_or_default();
    state.retried_empty = false;
    true
}

fn finish_no_call(ctx: &TurnCtx<'_>, state: &mut TurnState, shown: bool) -> bool {
    if ctx.cancel.load(Ordering::Acquire) {
        return false;
    }
    if shown {
        state.final_event = Some(TurnEvent::Done);
        return false;
    }
    if !state.retried_empty {
        state.retried_empty = true;
        return true;
    }
    if !state.emitted {
        let msg = state
            .fallback_text
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or(NO_ANSWER)
            .to_string();
        state.emit_text(ctx, msg);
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
            let prev = std::mem::take(&mut state.turns);
            let keep = prev.len() / 2;
            let drop_count = prev.len() - keep;
            state.turns = clean(prev.into_iter().skip(drop_count).collect());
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

fn execute_validated_call(
    ctx: &TurnCtx<'_>,
    state: &mut TurnState,
    call: &ToolCall,
) -> Option<String> {
    if ctx.cancel.load(Ordering::Acquire) {
        return None;
    }
    let decision = decide(
        &call.tool,
        TurnContext {
            tainted: state.tainted,
            holds_attachment: ctx.holds_attachment,
            source: TurnSource::Brain,
            list_approved: ctx.config.list_approved,
        },
    );
    let confirm = decision != Decision::Run;
    let normalized = tool_registry::normalize(&ctx.config.specs, call);
    let r = ctx.host.run_step(ctx.turn_id, normalized, confirm);
    if ctx.cancel.load(Ordering::Acquire) {
        return None;
    }
    state.ran_tool = true;

    if ctx.config.in_task_list
        && r.is_error
        && (r.text == "User cancelled" || r.text == "Timed out waiting for the user")
    {
        state.final_event = Some(TurnEvent::Failed {
            message: r.text,
            retryable: false,
            action: None,
        });
        return None;
    }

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

    if taints_turn(&call.tool) {
        state.mark_tainted(ctx);
    }
    if call.tool == "skill_read" && !r.is_error {
        let id = call.args.get("id").map(|s| s.trim()).unwrap_or("");
        if let Some(skill) = ctx.config.skills.iter().find(|s| s.id == id) {
            state.active_skill = Some(skill.clone());
            state.offered = with_skill_tools(skill, ctx.now, ctx.window, ctx.known, ctx.config);
            ctx.host.trace(format!(
                "turn={} skill={} tools={}",
                ctx.turn_id,
                skill.id,
                join_tool_names(&state.offered)
            ));
        }
    }
    state.fallback_text = Some(if r.is_error {
        COULDNT.to_string()
    } else {
        cap(&r.text, MAX_RESULT_CHARS)
    });

    let spec = ctx.config.specs.iter().find(|s| s.name == call.tool);
    let direct = if !r.is_error && spec.is_some_and(|s| s.direct_text) {
        let t = r.text.trim();
        if t.is_empty() {
            None
        } else {
            Some(t.to_string())
        }
    } else if !r.is_error && spec.is_some_and(|s| s.direct_reply) && r.text.contains('\n') {
        r.text.lines().next().map(str::to_string)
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

struct StreamState {
    think: ThinkFilter,
    fake_results: ThinkFilter,
    calls: ToolCallFilter,
    shown: bool,
    emitted: bool,
    raw: String,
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
        self.listener.on_event(TurnEvent::TextDelta { text: delta });
        self.shown = true;
        self.emitted = true;
    }
}

struct StreamSink {
    state: Arc<Mutex<StreamState>>,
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
}

struct Known {
    facts: String,
    summary: String,
}

fn normalize_model_call(mut call: ToolCall, input: &str, config: &TurnConfig) -> ToolCall {
    let known_tool = config.specs.iter().any(|s| s.name == call.tool);
    if !known_tool && config.skills.iter().any(|s| s.id == call.tool) {
        let mut args = HashMap::new();
        args.insert("id".to_string(), call.tool);
        return ToolCall {
            tool: "skill_read".to_string(),
            args,
        };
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
        if let Some(req) = schedule_without_when(input) {
            call.args.insert("request".to_string(), req);
            return call;
        }
    }
    call
}

pub fn schedule_without_when(text: &str) -> Option<String> {
    let trigger_re = prompts::schedule_trigger_re();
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

fn recent(history: &[ChatTurn], max: usize) -> Vec<LlmTurn> {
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

fn clean(turns: Vec<LlmTurn>) -> Vec<LlmTurn> {
    let mut merged: Vec<LlmTurn> = Vec::with_capacity(turns.len());
    for t in turns {
        if let Some(last) = merged.last_mut() {
            if last.role == t.role {
                last.text.push('\n');
                last.text.push_str(&t.text);
                continue;
            }
        }
        merged.push(t);
    }
    while merged.first().is_some_and(|t| t.role == LlmRole::Model) {
        merged.remove(0);
    }
    merged
}

fn offered_tools(
    now: &str,
    input: &str,
    history: &[ChatTurn],
    window: i32,
    known: &Known,
    config: &TurnConfig,
) -> Vec<ToolSpec> {
    let previous = (!prompts::any_trigger(input))
        .then(|| {
            history
                .iter()
                .rev()
                .find(|t| t.from_user)
                .map(|t| t.text.as_str())
        })
        .flatten();
    let query = match previous {
        Some(prev) => format!("{prev}\n{input}"),
        None => input.to_string(),
    };
    let mut specs = prompts::tools_for(&config.specs, &query, &config.skills);
    while !specs.is_empty() && !fits_with(now, &specs, None, window, known, config) {
        specs.pop();
    }
    specs
}

fn fits_with(
    now: &str,
    specs: &[ToolSpec],
    active: Option<&Skill>,
    window: i32,
    known: &Known,
    config: &TurnConfig,
) -> bool {
    let req = LlmRequest {
        system: Some(prompts::system(
            now,
            specs,
            &config.skills,
            active,
            &known.facts,
            &known.summary,
        )),
        history: Vec::new(),
        user: String::new(),
        max_tokens: config.max_tokens,
        stop: Vec::new(),
        temperature: 0.7,
        tools: specs.to_vec(),
        user_tool: None,
        images: Vec::new(),
        thinking_tokens: 0,
    };
    estimated_prompt_tokens(&req) + config.max_tokens + config.min_free_tokens <= window
}

fn with_skill_tools(
    skill: &Skill,
    now: &str,
    window: i32,
    known: &Known,
    config: &TurnConfig,
) -> Vec<ToolSpec> {
    let mut specs = Vec::new();
    for name in skill
        .tools
        .iter()
        .map(String::as_str)
        .chain(std::iter::once("use_app"))
    {
        if specs.iter().any(|s: &ToolSpec| s.name == name) {
            continue;
        }
        let Some(spec) = config.specs.iter().find(|s| s.name == name) else {
            continue;
        };
        let mut candidate = specs.clone();
        candidate.push(spec.clone());
        if !fits_with(now, &candidate, Some(skill), window, known, config) {
            break;
        }
        specs = candidate;
    }
    specs
}

fn fit<F>(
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

fn replay_call(call: &ToolCall) -> String {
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

pub fn sanitize_markup(text: &str) -> String {
    static RE: OnceLock<Regex> = OnceLock::new();
    let re = RE.get_or_init(|| {
        Regex::new(r"<(\||/?tool_call|/?tool_response|/?untrusted|(?:turn|channel|tool)\|)")
            .expect("valid markup regex")
    });
    re.replace_all(text, |caps: &regex::Captures| format!("‹{}", &caps[0][1..]))
        .into_owned()
}

fn cap(text: &str, max: usize) -> String {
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

fn result_limit(tool: &str, context_tokens: i32) -> usize {
    let scale = (context_tokens / SMALL_CONTEXT).clamp(1, MAX_RESULT_SCALE) as usize;
    if tool == "skill_read" {
        skills::MAX_BODY_CHARS
    } else if matches!(tool, "read_file" | "read_screen" | "fetch_page") {
        MAX_READ_CHARS * scale
    } else {
        MAX_RESULT_CHARS * scale
    }
}

fn unavailable(error: LlmError, model_id: &str) -> TurnEvent {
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

fn join_tool_names(specs: &[ToolSpec]) -> String {
    specs
        .iter()
        .map(|s| s.name.as_str())
        .collect::<Vec<_>>()
        .join(",")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tool_specs;
    use std::collections::VecDeque;

    struct ScriptedLlm {
        replies: Mutex<VecDeque<Result<Vec<String>, LlmError>>>,
        requests: Mutex<Vec<LlmRequest>>,
        available: bool,
        ready: AtomicBool,
        cancelled: AtomicBool,
        cancel_after_chunks: Option<usize>,
    }

    impl ScriptedLlm {
        fn new(replies: Vec<Result<Vec<String>, LlmError>>) -> Self {
            Self {
                replies: Mutex::new(replies.into()),
                requests: Mutex::new(Vec::new()),
                available: true,
                ready: AtomicBool::new(true),
                cancelled: AtomicBool::new(false),
                cancel_after_chunks: None,
            }
        }
    }

    impl LlmEngine for ScriptedLlm {
        fn await_switch(&self) {}
        fn is_available(&self) -> bool {
            self.available
        }
        fn is_ready(&self) -> bool {
            self.ready.load(Ordering::Acquire)
        }
        fn request_reload(&self) {
            self.ready.store(false, Ordering::Release);
        }
        fn generate(&self, req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError> {
            self.requests.lock().unwrap().push(req);
            let next = self
                .replies
                .lock()
                .unwrap()
                .pop_front()
                .unwrap_or_else(|| Ok(vec!["fallback".to_string()]));
            match next {
                Ok(chunks) => {
                    for (i, ch) in chunks.into_iter().enumerate() {
                        if self.cancelled.load(Ordering::Acquire) {
                            break;
                        }
                        sink.on_chunk(ch);
                        if self.cancel_after_chunks == Some(i + 1) {
                            self.cancelled.store(true, Ordering::Release);
                        }
                    }
                    Ok(())
                }
                Err(e) => Err(e),
            }
        }
        fn cancel(&self) {
            self.cancelled.store(true, Ordering::Release);
        }
    }

    struct FakeHost {
        step_results: Mutex<VecDeque<ToolResult>>,
        step_calls: Mutex<Vec<(ToolCall, bool)>>,
        after_turns: Mutex<Vec<String>>,
    }

    impl FakeHost {
        fn new(results: Vec<ToolResult>) -> Self {
            Self {
                step_results: Mutex::new(results.into()),
                step_calls: Mutex::new(Vec::new()),
                after_turns: Mutex::new(Vec::new()),
            }
        }
    }

    impl PhoneHost for FakeHost {
        fn now_local(&self) -> String {
            "2026-12-15T09:30".to_string()
        }
        fn apps(&self) -> Vec<AppSearchItem> {
            Vec::new()
        }
        fn options(&self) -> LlmOptions {
            LlmOptions::default()
        }
        fn model_id(&self) -> String {
            QWEN_MODEL_ID.to_string()
        }
        fn known_context(
            &self,
            _input: String,
            history: Vec<ChatTurn>,
            _max_facts_chars: i32,
        ) -> KnownContext {
            KnownContext {
                facts: String::new(),
                summary: String::new(),
                unsummarised: history,
            }
        }
        fn run_step(&self, _turn_id: i64, call: ToolCall, require_confirm: bool) -> ToolResult {
            self.step_calls
                .lock()
                .unwrap()
                .push((call, require_confirm));
            self.step_results
                .lock()
                .unwrap()
                .pop_front()
                .unwrap_or_else(|| ToolResult {
                    text: "ok".to_string(),
                    is_error: false,
                })
        }
        fn run_screen_task(
            &self,
            _turn_id: i64,
            _app: String,
            _goal: String,
        ) -> Option<ToolResult> {
            None
        }
        fn after_turn(&self, input: String, _history: Vec<ChatTurn>, _max_turns: i32) {
            self.after_turns.lock().unwrap().push(input);
        }
        fn trace(&self, _msg: String) {}
    }

    #[derive(Default)]
    struct CollectListener {
        events: Mutex<Vec<TurnEvent>>,
    }

    impl TurnListener for CollectListener {
        fn on_event(&self, event: TurnEvent) {
            self.events.lock().unwrap().push(event);
        }
    }

    fn test_config() -> TurnConfig {
        TurnConfig {
            specs: tool_specs::all_specs(),
            ..Default::default()
        }
    }

    fn text_of(events: &[TurnEvent]) -> String {
        events
            .iter()
            .filter_map(|e| match e {
                TurnEvent::TextDelta { text } => Some(text.as_str()),
                _ => None,
            })
            .collect()
    }

    #[test]
    fn plain_reply() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec!["Hello ".into(), "world!".into()])]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "hi".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "Hello world!");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn one_tool_round() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![
                "<tool_call>\n{\"name\":\"device_info\",\"arguments\":{}}\n</tool_call>".into(),
            ]),
            Ok(vec!["Battery is 80%.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Battery 80%".into(),
            is_error: false,
        }]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "battery?".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "Battery is 80%.");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
        let calls = host.step_calls.lock().unwrap();
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].0.tool, "device_info");
        assert!(!calls[0].1); // read-only: no confirm
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        assert_eq!(reqs[1].user, "Battery 80%");
        assert_eq!(reqs[1].user_tool.as_deref(), Some("device_info"));
    }

    #[test]
    fn ask_first_card_approve_and_cancel() {
        let brain = TurnBrain::new();
        let call_chunk =
            "<tool_call>\n{\"name\":\"send_email\",\"arguments\":{\"to\":\"Mom\",\"body\":\"hi\"}}\n</tool_call>";

        // Approve
        let llm = ScriptedLlm::new(vec![Ok(vec![call_chunk.into()]), Ok(vec!["Sent.".into()])]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Sent".into(),
            is_error: false,
        }]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));
        brain.run_turn(
            1,
            "please send an email to Mom saying hi".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );
        assert!(host.step_calls.lock().unwrap()[0].1); // require_confirm = true
        assert_eq!(text_of(&listener.events.lock().unwrap()), "Sent.");

        // Cancel
        let llm2 = ScriptedLlm::new(vec![
            Ok(vec![call_chunk.into()]),
            Ok(vec!["Okay, cancelled.".into()]),
        ]);
        let host2 = FakeHost::new(vec![ToolResult {
            text: "User cancelled".into(),
            is_error: true,
        }]);
        let listener2 = Arc::new(CollectListener::default());
        brain.run_turn(
            2,
            "please send an email to Mom saying hi".into(),
            vec![],
            test_config(),
            &host2,
            &llm2,
            Arc::clone(&listener2) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );
        assert!(host2.step_calls.lock().unwrap()[0].1);
        assert_eq!(
            llm2.requests.lock().unwrap()[1].user,
            "Error: User cancelled"
        );
    }

    #[test]
    fn taint_after_read_makes_harmless_action_ask() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![
                "<tool_call>\n{\"name\":\"read_file\",\"arguments\":{\"path\":\"a.txt\"}}\n</tool_call>".into(),
            ]),
            Ok(vec![
                "<tool_call>\n{\"name\":\"set_alarm\",\"arguments\":{\"time\":\"07:00\"}}\n</tool_call>".into(),
            ]),
            Ok(vec!["Alarm set.".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "file contents".into(),
                is_error: false,
            },
            ToolResult {
                text: "Alarm set".into(),
                is_error: false,
            },
        ]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "read a.txt for my 7am alarm".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let calls = host.step_calls.lock().unwrap();
        assert_eq!(calls.len(), 2);
        assert_eq!(calls[0].0.tool, "read_file");
        assert!(!calls[0].1);
        assert_eq!(calls[1].0.tool, "set_alarm");
        assert!(calls[1].1); // tainted -> must ask!
    }

    #[test]
    fn unknown_tool_is_refused_and_recovers_once() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![
                "<tool_call>\n{\"name\":\"bogus_tool\",\"arguments\":{}}\n</tool_call>".into(),
            ]),
            Ok(vec![
                "<tool_call>\n{\"name\":\"bogus_tool\",\"arguments\":{}}\n</tool_call>".into(),
            ]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "do bogus".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        assert!(host.step_calls.lock().unwrap().is_empty());
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), COULDNT);
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn stop_mid_generation_ends_without_done_or_failed() {
        struct CancelSinkLlm {
            cancel: Arc<AtomicBool>,
        }
        impl LlmEngine for CancelSinkLlm {
            fn await_switch(&self) {}
            fn is_available(&self) -> bool {
                true
            }
            fn is_ready(&self) -> bool {
                true
            }
            fn request_reload(&self) {}
            fn generate(&self, _req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError> {
                sink.on_chunk("first ".into());
                self.cancel.store(true, Ordering::Release);
                sink.on_chunk("second".into());
                Ok(())
            }
            fn cancel(&self) {}
        }

        let brain = TurnBrain::new();
        let cancel = Arc::new(AtomicBool::new(false));
        let llm = CancelSinkLlm {
            cancel: Arc::clone(&cancel),
        };
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "story".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "first ");
        assert!(!events
            .iter()
            .any(|e| matches!(e, TurnEvent::Done | TurnEvent::Failed { .. })));
    }

    #[test]
    fn cancel_with_no_visible_output_does_not_retry_or_emit_no_answer() {
        struct CancelEmptyLlm {
            cancel: Arc<AtomicBool>,
            calls: std::sync::atomic::AtomicUsize,
        }
        impl LlmEngine for CancelEmptyLlm {
            fn await_switch(&self) {}
            fn is_available(&self) -> bool {
                true
            }
            fn is_ready(&self) -> bool {
                true
            }
            fn request_reload(&self) {}
            fn generate(&self, _req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError> {
                self.calls.fetch_add(1, Ordering::AcqRel);
                self.cancel.store(true, Ordering::Release);
                sink.on_chunk("dropped".into());
                Ok(())
            }
            fn cancel(&self) {}
        }

        let brain = TurnBrain::new();
        let cancel = Arc::new(AtomicBool::new(false));
        let llm = CancelEmptyLlm {
            cancel: Arc::clone(&cancel),
            calls: std::sync::atomic::AtomicUsize::new(0),
        };
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "story".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        assert_eq!(llm.calls.load(Ordering::Acquire), 1);
        assert!(listener.events.lock().unwrap().is_empty());
    }

    #[test]
    fn round_limit_stops_at_max_tool_rounds() {
        let brain = TurnBrain::new();
        let call = "<tool_call>\n{\"name\":\"device_info\",\"arguments\":{}}\n</tool_call>";
        let llm = ScriptedLlm::new(vec![
            Ok(vec![call.into()]),
            Ok(vec![call.into()]),
            Ok(vec![call.into()]),
            Ok(vec![call.into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "loop".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        assert_eq!(host.step_calls.lock().unwrap().len(), MAX_TOOL_ROUNDS);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), TOO_MANY_STEPS);
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    fn tc(tool: &str, args_json: &str) -> String {
        format!("<tool_call>\n{{\"name\":\"{tool}\",\"arguments\":{args_json}}}\n</tool_call>")
    }

    #[test]
    fn task_list_runs_every_task() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("flashlight", r#"{"state":"on"}"#)]),
            Ok(vec!["Flashlight on.".into()]),
            Ok(vec![tc("set_timer", r#"{"seconds":300}"#)]),
            Ok(vec!["Timer set.".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Approved".into(),
                is_error: false,
            },
            ToolResult {
                text: "Flashlight turned on".into(),
                is_error: false,
            },
            ToolResult {
                text: "Timer set for 5 minutes".into(),
                is_error: false,
            },
        ]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "please turn on the torch and then start a 5 minute timer".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs[0].user, "please turn on the torch");
        assert!(!reqs[0].tools.iter().any(|t| t.name == "make_tasks"));

        let steps = host.step_calls.lock().unwrap();
        assert_eq!(steps.len(), 3);
        assert_eq!(steps[0].0.tool, "make_tasks");
        assert!(steps[0].1);
        assert_eq!(steps[1].0.tool, "flashlight");
        assert_eq!(steps[2].0.tool, "set_timer");

        let events = listener.events.lock().unwrap();
        let statuses: Vec<&str> = events
            .iter()
            .filter_map(|e| match e {
                TurnEvent::Status { text } => Some(text.as_str()),
                _ => None,
            })
            .collect();
        assert!(statuses.contains(&"Task 1 of 2: please turn on the torch"));
        assert!(statuses.contains(&"Task 2 of 2: start a 5 minute timer"));
        let started: Vec<&str> = events
            .iter()
            .filter_map(|e| match e {
                TurnEvent::TaskStarted { task } => Some(task.as_str()),
                _ => None,
            })
            .collect();
        assert_eq!(
            started,
            ["please turn on the torch", "start a 5 minute timer"]
        );

        let reply = text_of(&events);
        assert!(
            reply.contains("✓ please turn on the torch"),
            "reply: {reply}"
        );
        assert!(reply.contains("✓ start a 5 minute timer"), "reply: {reply}");
        assert_eq!(
            events
                .iter()
                .filter(|e| matches!(e, TurnEvent::Done))
                .count(),
            1
        );
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn task_list_stops_on_deny() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("flashlight", r#"{"state":"on"}"#)]),
            Ok(vec!["Flashlight on.".into()]),
            Ok(vec![tc("message", r#"{"who":"Mom","text":"hi"}"#)]),
            Ok(vec!["Should not run".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Approved".into(),
                is_error: false,
            },
            ToolResult {
                text: "Flashlight turned on".into(),
                is_error: false,
            },
            ToolResult {
                text: "User cancelled".into(),
                is_error: true,
            },
        ]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "please turn on the torch and text Mom and then start a 5 minute timer".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let steps = host.step_calls.lock().unwrap();
        assert_eq!(steps.len(), 3);

        let events = listener.events.lock().unwrap();
        let reply = text_of(&events);
        assert!(
            reply.contains("✓ please turn on the torch"),
            "reply: {reply}"
        );
        assert!(reply.contains("✗ text Mom"), "reply: {reply}");
        assert!(
            reply.contains("– start a 5 minute timer (not done)"),
            "reply: {reply}"
        );
        assert_eq!(events.last(), Some(&TurnEvent::Done));
        assert!(!events.iter().any(|e| matches!(e, TurnEvent::Failed { .. })));
    }

    #[test]
    fn task_counts_done_only_after_a_tool_succeeded() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec!["Sure, searching now.".into()]),
            Ok(vec![tc(
                "display_sound",
                r#"{"action":"volume_set","level":"30"}"#,
            )]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "search lo-fi music and then set volume to 30%".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let events = listener.events.lock().unwrap();
        let reply = text_of(&events);
        assert!(reply.contains("✗ search lo-fi music"), "reply: {reply}");
        assert!(
            reply.contains("– set volume to 30% (not done)"),
            "reply: {reply}"
        );
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn task_fails_when_its_last_step_failed_after_an_earlier_success() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "display_sound",
                r#"{"action":"volume_set","level":"30"}"#,
            )]),
            Ok(vec![tc(
                "display_sound",
                r#"{"action":"volume_set","level":"40"}"#,
            )]),
            Ok(vec!["All done.".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Approved".into(),
                is_error: false,
            },
            ToolResult {
                text: "Media volume at 30%".into(),
                is_error: false,
            },
            ToolResult {
                text: "Error: not allowed".into(),
                is_error: true,
            },
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "set volume to 30% and then turn on the torch".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reply = text_of(&listener.events.lock().unwrap());
        assert!(reply.contains("✗ set volume to 30%"), "reply: {reply}");
    }

    #[test]
    fn youtube_skill_scopes_tools_and_omits_skills_index() {
        let yt = Skill {
            id: "youtube".into(),
            name: "YouTube".into(),
            description: "Play on YouTube.".into(),
            tools: vec!["open_link".into(), "open_app".into(), "media".into()],
            body: "SKILL BODY lofi".into(),
            apps: vec!["youtube".into()],
        };
        let other = Skill {
            id: "notes".into(),
            name: "Notes".into(),
            description: "Save a note.".into(),
            tools: vec!["note".into()],
            body: "Other".into(),
            apps: vec![],
        };
        let mut config = test_config();
        config.skills = vec![yt, other];
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec!["Ok.".into()])]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "play lofi on YouTube".to_string(),
            Vec::new(),
            config,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        let tool_names: Vec<&str> = reqs[0].tools.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(
            tool_names,
            vec!["open_link", "open_app", "media", "use_app"]
        );
        let sys = reqs[0].system.as_deref().unwrap_or("");
        assert!(!sys.contains("Skills:"), "{sys}");
        assert!(sys.contains("SKILL BODY lofi"), "{sys}");
    }

    #[test]
    fn skill_read_scopes_tools_and_omits_skills_index() {
        let s1 = Skill {
            id: "find_my_file".into(),
            name: "Find my file".into(),
            description: "Find a file.".into(),
            tools: vec!["find_files".into(), "open_file".into()],
            body: "1. Find it.".into(),
            apps: vec![],
        };
        let mut config = test_config();
        config.skills = vec![s1];
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("skill_read", r#"{"id":"find_my_file"}"#)]),
            Ok(vec!["Found it.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "1. Find it.".into(),
            is_error: false,
        }]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "help me find a document".to_string(),
            Vec::new(),
            config,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert!(reqs[0].tools.iter().any(|t| t.name == "skill_read"));
        let second_tools: Vec<&str> = reqs[1].tools.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(second_tools, vec!["find_files", "open_file", "use_app"]);
        let sys = reqs[1].system.as_deref().unwrap_or("");
        assert!(!sys.contains("Skills:"), "{sys}");
        assert!(sys.contains("1. Find it."), "{sys}");
    }

    #[test]
    fn multi_part_request_splits_before_auto_skill() {
        let yt = Skill {
            id: "youtube".into(),
            name: "YouTube".into(),
            description: "Play on YouTube.".into(),
            tools: vec!["open_link".into()],
            body: "SKILL BODY lofi".into(),
            apps: vec!["youtube".into()],
        };
        let mut config = test_config();
        config.skills = vec![yt];
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "open_link",
                r#"{"url":"https://www.youtube.com/results?search_query=bollywood"}"#,
            )]),
            Ok(vec!["Opened.".into()]),
            Ok(vec![tc(
                "display_sound",
                r#"{"action":"volume_set","level":"100"}"#,
            )]),
            Ok(vec!["Done.".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Approved".into(),
                is_error: false,
            },
            ToolResult {
                text: "Opened YouTube".into(),
                is_error: false,
            },
            ToolResult {
                text: "Volume set".into(),
                is_error: false,
            },
        ]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            "open youtube search bollywood songs and then set media volume to 100 percent"
                .to_string(),
            Vec::new(),
            config,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm.requests.lock().unwrap();
        assert!(reqs[0]
            .system
            .as_deref()
            .unwrap_or("")
            .contains("SKILL BODY"));
        assert!(!reqs[2]
            .system
            .as_deref()
            .unwrap_or("")
            .contains("SKILL BODY"));
    }

    #[test]
    fn over_limit_multi_part_runs_as_single_request_without_make_tasks() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec!["Ok.".into()])]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let seven = [
            "please turn on the torch",
            "set an alarm",
            "check battery",
            "read my notes",
            "check weather",
            "turn on wifi",
            "set a timer",
        ];
        let too_many = seven
            .iter()
            .cycle()
            .take(task_list::MAX_TASKS + 1)
            .copied()
            .collect::<Vec<_>>()
            .join(" and then ");

        brain.run_turn(
            1,
            too_many,
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        assert!(host.step_calls.lock().unwrap().is_empty());
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 1);
        assert!(!reqs[0].tools.iter().any(|t| t.name == "make_tasks"));
    }

    #[test]
    fn taint_carries_across_tasks() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("list_notes", r#"{}"#)]),
            Ok(vec!["You have a note.".into()]),
            Ok(vec![tc("flashlight", r#"{"state":"on"}"#)]),
            Ok(vec!["Flashlight on.".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Approved".into(),
                is_error: false,
            },
            ToolResult {
                text: "Note 1".into(),
                is_error: false,
            },
            ToolResult {
                text: "Flashlight on".into(),
                is_error: false,
            },
        ]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "please read my notes after that turn on the torch".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let steps = host.step_calls.lock().unwrap();
        assert_eq!(steps.len(), 3);
        assert_eq!(steps[2].0.tool, "flashlight");
        assert!(
            !steps[2].1,
            "flashlight in task 2 runs without asking on an approved list"
        );

        let events = listener.events.lock().unwrap();
        let reply = text_of(&events);
        assert!(!reply.trim().is_empty());
        assert_eq!(
            events
                .iter()
                .filter(|e| matches!(e, TurnEvent::ReplyTainted))
                .count(),
            1
        );
        let tainted_idx = events
            .iter()
            .position(|e| matches!(e, TurnEvent::ReplyTainted))
            .expect("ReplyTainted emitted");
        let done_idx = events
            .iter()
            .position(|e| matches!(e, TurnEvent::Done))
            .expect("Done emitted");
        assert!(tainted_idx < done_idx);
    }

    #[test]
    fn task_context_is_small() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("flashlight", r#"{"state":"on"}"#)]),
            Ok(vec!["Flashlight on.".into()]),
            Ok(vec![tc("set_timer", r#"{"seconds":300}"#)]),
            Ok(vec!["Timer set.".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Approved".into(),
                is_error: false,
            },
            ToolResult {
                text: "RAW_TOOL_OUTPUT_SECRET".into(),
                is_error: false,
            },
            ToolResult {
                text: "Timer set".into(),
                is_error: false,
            },
        ]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));
        let orig = "please turn on the torch TASK1_MARKER and then start a 5 minute timer";

        brain.run_turn(
            1,
            orig.into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let reqs = llm.requests.lock().unwrap();
        // reqs[0..=1]: task 1, reqs[2]: task 2
        let task2_req = &reqs[2];
        let joined_history: String = task2_req
            .history
            .iter()
            .map(|h| h.text.as_str())
            .collect::<Vec<_>>()
            .join("\n");
        assert!(
            joined_history.contains("Done: please turn on the torch TASK1_MARKER → Flashlight on."),
            "history: {joined_history}"
        );
        assert!(!joined_history.contains("RAW_TOOL_OUTPUT_SECRET"));
        assert!(!task2_req.user.contains("TASK1_MARKER"));
        assert!(!task2_req.tools.iter().any(|t| t.name == "make_tasks"));
    }

    #[test]
    fn stop_during_task_list() {
        struct CancellingHost {
            cancel: Arc<AtomicBool>,
            steps: Mutex<Vec<String>>,
        }
        impl PhoneHost for CancellingHost {
            fn now_local(&self) -> String {
                "2026-12-15T09:30".into()
            }
            fn apps(&self) -> Vec<AppSearchItem> {
                vec![]
            }
            fn options(&self) -> LlmOptions {
                LlmOptions::default()
            }
            fn model_id(&self) -> String {
                QWEN_MODEL_ID.into()
            }
            fn known_context(&self, _: String, h: Vec<ChatTurn>, _: i32) -> KnownContext {
                KnownContext {
                    unsummarised: h,
                    ..Default::default()
                }
            }
            fn run_step(&self, _: i64, call: ToolCall, _: bool) -> ToolResult {
                self.steps.lock().unwrap().push(call.tool);
                self.cancel.store(true, Ordering::Release);
                ToolResult {
                    text: "User cancelled".into(),
                    is_error: true,
                }
            }
            fn run_screen_task(&self, _: i64, _: String, _: String) -> Option<ToolResult> {
                None
            }
            fn after_turn(&self, _: String, _: Vec<ChatTurn>, _: i32) {}
            fn trace(&self, _: String) {}
        }

        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec![tc("flashlight", r#"{"state":"on"}"#)])]);
        let cancel = Arc::new(AtomicBool::new(false));
        let host = CancellingHost {
            cancel: Arc::clone(&cancel),
            steps: Mutex::new(Vec::new()),
        };
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "please turn on the torch and then start a 5 minute timer".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        assert_eq!(host.steps.lock().unwrap().len(), 1);
        assert!(llm.requests.lock().unwrap().is_empty());
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "");
        assert!(!events
            .iter()
            .any(|e| matches!(e, TurnEvent::Done | TurnEvent::Failed { .. })));
    }

    #[test]
    fn task_list_approval_deny_stops_before_any_task_runs() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec![tc("flashlight", r#"{"state":"on"}"#)])]);
        let host = FakeHost::new(vec![ToolResult {
            text: "User cancelled".into(),
            is_error: true,
        }]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "please turn on the torch and then start a 5 minute timer".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let steps = host.step_calls.lock().unwrap();
        assert_eq!(steps.len(), 1);
        assert_eq!(steps[0].0.tool, "make_tasks");
        assert!(steps[0].1);
        assert!(llm.requests.lock().unwrap().is_empty());

        let events = listener.events.lock().unwrap();
        let reply = text_of(&events);
        assert!(
            reply.contains("– please turn on the torch (not done)"),
            "reply: {reply}"
        );
        assert!(
            reply.contains("– start a 5 minute timer (not done)"),
            "reply: {reply}"
        );
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn approved_list_runs_tainted_use_app_without_confirm() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("list_notes", r#"{}"#)]),
            Ok(vec!["Notes read.".into()]),
            Ok(vec![tc(
                "use_app",
                r#"{"app":"YouTube","task":"search lo-fi"}"#,
            )]),
            Ok(vec!["Done.".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Approved".into(),
                is_error: false,
            },
            ToolResult {
                text: "Note 1".into(),
                is_error: false,
            },
            ToolResult {
                text: "Opened YouTube".into(),
                is_error: false,
            },
        ]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "please read my notes and then use YouTube to search lo-fi".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let steps = host.step_calls.lock().unwrap();
        assert_eq!(steps.len(), 3);
        assert_eq!(steps[2].0.tool, "use_app");
        assert!(!steps[2].1, "use_app must run with require_confirm=false");
    }

    #[test]
    fn approved_list_still_asks_for_message() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("flashlight", r#"{"state":"on"}"#)]),
            Ok(vec!["Flashlight on.".into()]),
            Ok(vec![tc("message", r#"{"who":"Mom","text":"hi"}"#)]),
            Ok(vec!["Sent.".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Approved".into(),
                is_error: false,
            },
            ToolResult {
                text: "Flashlight on".into(),
                is_error: false,
            },
            ToolResult {
                text: "Sent".into(),
                is_error: false,
            },
        ]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "please turn on the torch and then text Mom".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let steps = host.step_calls.lock().unwrap();
        assert_eq!(steps.len(), 3);
        assert_eq!(steps[2].0.tool, "message");
        assert!(
            steps[2].1,
            "message must still ask with require_confirm=true"
        );
    }

    #[test]
    fn preapproved_list_skips_make_tasks_confirm() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("flashlight", r#"{"state":"on"}"#)]),
            Ok(vec!["Flashlight on.".into()]),
            Ok(vec![tc("set_timer", r#"{"seconds":300}"#)]),
            Ok(vec!["Timer set.".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Flashlight on".into(),
                is_error: false,
            },
            ToolResult {
                text: "Timer set".into(),
                is_error: false,
            },
        ]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));
        let mut config = test_config();
        config.lists_preapproved = true;

        brain.run_turn(
            1,
            "please turn on the torch and then start a 5 minute timer".into(),
            vec![],
            config,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let steps = host.step_calls.lock().unwrap();
        assert_eq!(steps.len(), 2);
        assert_eq!(steps[0].0.tool, "flashlight");
        assert_eq!(steps[1].0.tool, "set_timer");
    }

    #[test]
    fn previous_user_message_used_for_routing_only_when_current_has_no_trigger() {
        let history = vec![
            ChatTurn {
                from_user: true,
                text: "set an alarm".into(),
                tainted: false,
                from_file: false,
            },
            ChatTurn {
                from_user: false,
                text: "For what time?".into(),
                tainted: false,
                from_file: false,
            },
        ];

        let run_and_get_tools = |input: &str| -> Vec<String> {
            let brain = TurnBrain::new();
            let llm = ScriptedLlm::new(vec![Ok(vec!["Ok.".into()])]);
            let host = FakeHost::new(vec![]);
            let listener = Arc::new(CollectListener::default());
            brain.run_turn(
                1,
                input.into(),
                history.clone(),
                test_config(),
                &host,
                &llm,
                Arc::clone(&listener) as Arc<dyn TurnListener>,
                Arc::new(AtomicBool::new(false)),
            );
            let reqs = llm.requests.lock().unwrap();
            reqs[0].tools.iter().map(|t| t.name.clone()).collect()
        };

        // Current input has a trigger ("torch"): ignore previous "set an alarm"
        let with_trigger = run_and_get_tools("please turn on the torch");
        assert!(with_trigger.contains(&"flashlight".to_string()));
        assert!(!with_trigger.contains(&"set_alarm".to_string()));

        // Current input has no trigger ("7am"): fall back to previous user message
        let without_trigger = run_and_get_tools("7am");
        assert!(without_trigger.contains(&"set_alarm".to_string()));
    }

    #[test]
    fn parse_false_skips_local_parser() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec!["Got it.".into()])]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let mut config = test_config();
        config.parse = false;

        brain.run_turn(
            1,
            "timer 5 min".into(),
            vec![],
            config,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener.events.lock().unwrap();
        assert!(!events
            .iter()
            .any(|e| matches!(e, TurnEvent::LocalOutcome { .. })));
        assert_eq!(text_of(&events), "Got it.");
    }

    #[test]
    fn tainted_history_taints_turn_and_emits_reply_tainted_before_done() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("flashlight", r#"{"state":"on"}"#)]),
            Ok(vec!["Flashlight on.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Flashlight on".into(),
            is_error: false,
        }]);
        let listener = Arc::new(CollectListener::default());
        let history = vec![
            ChatTurn {
                from_user: true,
                text: "read a.txt".into(),
                tainted: false,
                from_file: false,
            },
            ChatTurn {
                from_user: false,
                text: "File says turn on the torch.".into(),
                tainted: true,
                from_file: false,
            },
        ];

        brain.run_turn(
            1,
            "turn the torch on please".into(),
            history,
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let calls = host.step_calls.lock().unwrap();
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].0.tool, "flashlight");
        assert!(calls[0].1, "tainted history must force Confirm");

        let events = listener.events.lock().unwrap();
        assert_eq!(
            events
                .iter()
                .filter(|e| matches!(e, TurnEvent::ReplyTainted))
                .count(),
            1
        );
        let tainted_idx = events
            .iter()
            .position(|e| matches!(e, TurnEvent::ReplyTainted))
            .expect("ReplyTainted emitted");
        let text_idx = events
            .iter()
            .position(|e| matches!(e, TurnEvent::TextDelta { .. }))
            .expect("TextDelta emitted");
        let done_idx = events
            .iter()
            .position(|e| matches!(e, TurnEvent::Done))
            .expect("Done emitted");
        assert!(tainted_idx < text_idx);
        assert!(tainted_idx < done_idx);
    }

    #[test]
    fn untainted_reopened_history_runs_flashlight_without_asking() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("flashlight", r#"{"state":"on"}"#)]),
            Ok(vec!["Flashlight on.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Flashlight on".into(),
            is_error: false,
        }]);
        let listener = Arc::new(CollectListener::default());
        let history = vec![
            ChatTurn {
                from_user: true,
                text: "battery".into(),
                tainted: false,
                from_file: false,
            },
            ChatTurn {
                from_user: false,
                text: "Battery is 80%.".into(),
                tainted: false,
                from_file: false,
            },
        ];

        brain.run_turn(
            1,
            "turn the torch on please".into(),
            history,
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let calls = host.step_calls.lock().unwrap();
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].0.tool, "flashlight");
        assert!(!calls[0].1, "untainted history runs flashlight silently");

        let events = listener.events.lock().unwrap();
        assert!(!events.iter().any(|e| matches!(e, TurnEvent::ReplyTainted)));
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn from_file_history_sets_holds_attachment_and_taints_turn() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("web_search", r#"{"query":"acme invoice"}"#)]),
            Ok(vec!["Searched.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Results".into(),
            is_error: false,
        }]);
        let listener = Arc::new(CollectListener::default());
        let history = vec![
            ChatTurn {
                from_user: true,
                text: "Summarise this".into(),
                tainted: false,
                from_file: false,
            },
            ChatTurn {
                from_user: false,
                text: "Invoice 4821 from Acme.".into(),
                tainted: false,
                from_file: true,
            },
        ];

        brain.run_turn(
            1,
            "is that a known company?".into(),
            history,
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let calls = host.step_calls.lock().unwrap();
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].0.tool, "web_search");
        assert!(calls[0].1, "from_file history must ask before web_search");
        let events = listener.events.lock().unwrap();
        assert!(events.iter().any(|e| matches!(e, TurnEvent::ReplyTainted)));
    }

    #[test]
    fn should_skip_summary_checks_tainted_from_file_and_status() {
        let brain = TurnBrain::new();
        assert!(!brain.should_skip_summary(&ChatTurn {
            from_user: false,
            text: "Battery is 80%.".into(),
            tainted: false,
            from_file: false,
        }));
        assert!(brain.should_skip_summary(&ChatTurn {
            from_user: false,
            text: "Secret note".into(),
            tainted: true,
            from_file: false,
        }));
        assert!(brain.should_skip_summary(&ChatTurn {
            from_user: false,
            text: "Doc summary".into(),
            tainted: false,
            from_file: true,
        }));
        assert!(brain.should_skip_summary(&ChatTurn {
            from_user: false,
            text: GENERATION_FAILED.into(),
            tainted: false,
            from_file: false,
        }));
    }

    #[test]
    fn cancel_after_read_still_emits_reply_tainted_once() {
        struct CancelDuringSummaryLlm {
            cancel: Arc<AtomicBool>,
            step: std::sync::atomic::AtomicUsize,
        }
        impl LlmEngine for CancelDuringSummaryLlm {
            fn is_available(&self) -> bool {
                true
            }
            fn is_ready(&self) -> bool {
                true
            }
            fn await_switch(&self) {}
            fn request_reload(&self) {}
            fn generate(&self, _req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError> {
                let n = self.step.fetch_add(1, Ordering::AcqRel);
                if n == 0 {
                    sink.on_chunk(tc("read_file", r#"{"path":"a.txt"}"#));
                } else {
                    sink.on_chunk("Your file says ".into());
                    self.cancel.store(true, Ordering::Release);
                    sink.on_chunk("more".into());
                }
                Ok(())
            }
            fn cancel(&self) {}
        }

        let brain = TurnBrain::new();
        let cancel = Arc::new(AtomicBool::new(false));
        let llm = CancelDuringSummaryLlm {
            cancel: Arc::clone(&cancel),
            step: std::sync::atomic::AtomicUsize::new(0),
        };
        let host = FakeHost::new(vec![ToolResult {
            text: "secret note".into(),
            is_error: false,
        }]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "read a.txt".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let events = listener.events.lock().unwrap();
        assert_eq!(
            events
                .iter()
                .filter(|e| matches!(e, TurnEvent::ReplyTainted))
                .count(),
            1
        );
        let tainted_idx = events
            .iter()
            .position(|e| matches!(e, TurnEvent::ReplyTainted))
            .unwrap();
        let text_idx = events
            .iter()
            .position(|e| matches!(e, TurnEvent::TextDelta { .. }))
            .unwrap();
        assert!(tainted_idx < text_idx);
        assert_eq!(text_of(&events), "Your file says ");
        assert!(!events.iter().any(|e| matches!(e, TurnEvent::Done)));
    }

    #[test]
    fn task_list_forwards_reply_tainted_when_cancelled_after_read() {
        struct CancelAfterReadTaskLlm {
            cancel: Arc<AtomicBool>,
            step: std::sync::atomic::AtomicUsize,
        }
        impl LlmEngine for CancelAfterReadTaskLlm {
            fn is_available(&self) -> bool {
                true
            }
            fn is_ready(&self) -> bool {
                true
            }
            fn await_switch(&self) {}
            fn request_reload(&self) {}
            fn generate(&self, _req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError> {
                let n = self.step.fetch_add(1, Ordering::AcqRel);
                if n == 0 {
                    sink.on_chunk(tc("list_notes", r#"{}"#));
                } else {
                    sink.on_chunk("Notes: secret".into());
                    self.cancel.store(true, Ordering::Release);
                }
                Ok(())
            }
            fn cancel(&self) {}
        }

        let brain = TurnBrain::new();
        let cancel = Arc::new(AtomicBool::new(false));
        let llm = CancelAfterReadTaskLlm {
            cancel: Arc::clone(&cancel),
            step: std::sync::atomic::AtomicUsize::new(0),
        };
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Approved".into(),
                is_error: false,
            },
            ToolResult {
                text: "Secret note".into(),
                is_error: false,
            },
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "please read my notes after that turn on the torch".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let events = listener.events.lock().unwrap();
        assert_eq!(
            events
                .iter()
                .filter(|e| matches!(e, TurnEvent::ReplyTainted))
                .count(),
            1
        );
        assert!(!events.iter().any(|e| matches!(e, TurnEvent::Done)));
    }

    #[test]
    fn clean_task_list_never_emits_reply_tainted() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("flashlight", r#"{"state":"on"}"#)]),
            Ok(vec!["Flashlight on.".into()]),
            Ok(vec![tc("set_timer", r#"{"seconds":300}"#)]),
            Ok(vec!["Timer set.".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Approved".into(),
                is_error: false,
            },
            ToolResult {
                text: "Flashlight on".into(),
                is_error: false,
            },
            ToolResult {
                text: "Timer set".into(),
                is_error: false,
            },
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "please turn on the torch and then start a 5 minute timer".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener.events.lock().unwrap();
        assert!(!events.iter().any(|e| matches!(e, TurnEvent::ReplyTainted)));
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }
}

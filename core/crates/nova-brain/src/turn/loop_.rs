use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Instant;

use nova_ports::{LlmEngine, PhoneHost, TokenSink, TurnListener};
use nova_types::{
    ChatTurn, LlmError, LlmRequest, LlmRole, LlmTurn, TurnAction, TurnEvent, TurnSource,
};

use crate::prompts;
use crate::router;
use crate::think_filter::ThinkFilter;
use crate::tool_call_parser::ToolCallFilter;

use super::history::{clean, estimated_prompt_tokens, fit, recent, refit_turns};
use super::taint::{is_history_tainted, sanitize_markup};
use super::tools::{
    fallback_tools, handle_tool_call, join_tool_names, parse_and_trace_call, route_tools,
};
use super::{
    CollectSink, GenOutput, Known, TurnBrain, TurnConfig, TurnCtx, TurnState, CUT_SHORT,
    DOWNLOAD_MESSAGE, GENERATION_FAILED, HISTORY_TURNS, LOADING, LOAD_FAILED, MAX_FACTS_CHARS,
    NOT_MODEL_OUTPUT, NO_ANSWER, OUT_OF_MEMORY, QWEN_MODEL_ID, SMALL_CONTEXT,
    TOOL_CALL_MAX_TEMPERATURE, TOOL_PARSE_REPAIR_HINT, TOO_LONG, TOO_LONG_CHAT,
};

impl TurnBrain {
    pub fn new() -> Self {
        Self {
            format: Arc::new(crate::llm::PassThroughFormat),
        }
    }

    pub fn with_format(format: Arc<dyn nova_ports::ChatFormat>) -> Self {
        Self { format }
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
        };
        let unsummarised = raw_known.unsummarised;
        let tainted = config.initial_tainted || is_history_tainted(&unsummarised);

        if cancel.load(Ordering::Acquire) {
            return;
        }
        let router_req = router::request(
            &config.skills,
            config.front_app.as_deref(),
            &history,
            &input,
        );
        let input_only_tokens = estimated_prompt_tokens(&LlmRequest {
            system: None,
            history: Vec::new(),
            user: input.clone(),
            max_tokens: config.max_tokens,
            stop: Vec::new(),
            temperature: 0.0,
            tools: Vec::new(),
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
        if !llm.is_ready() {
            listener.on_event(TurnEvent::Status {
                text: LOADING.to_string(),
            });
        }
        let router_start = Instant::now();
        let router_sink = Arc::new(CollectSink::default());
        let router_res = llm.generate(router_req, Arc::clone(&router_sink) as Arc<dyn TokenSink>);
        let router_ms = router_start.elapsed().as_millis();
        if cancel.load(Ordering::Acquire) {
            return;
        }
        let raw_route = router_sink.take();
        let raw_trimmed = raw_route.trim().to_string();
        let route = match &router_res {
            Ok(()) => {
                let apps = host.apps();
                router::parse(&raw_route, &config.skills, &apps)
                    .map(|r| router::apply_named_app(r, &input, &config.skills, &apps))
            }
            Err(err) => {
                host.trace(format!("turn={turn_id} router_err={err:?}"));
                None
            }
        };
        let route_label = match &route {
            Some(r) => r
                .targets
                .iter()
                .map(router::Target::to_wire)
                .collect::<Vec<_>>()
                .join(","),
            None => "fallback".to_string(),
        };
        host.trace(format!(
            "turn={turn_id} route={route_label} router_ms={router_ms}"
        ));
        if router_res.is_ok() && !raw_trimmed.is_empty() {
            listener.on_event(TurnEvent::Routed {
                thinking: raw_trimmed,
            });
        }

        let (active_skills, offered) = match &route {
            Some(r) => route_tools(r, &now, window, &known, &config),
            None => (
                Vec::new(),
                fallback_tools(&now, window, &known, &config, false),
            ),
        };

        let model_id = host.model_id();
        if cancel.load(Ordering::Acquire) {
            return;
        }
        if active_skills.is_empty() {
            host.trace(format!(
                "turn={turn_id} model={model_id} tools={}",
                join_tool_names(&offered)
            ));
        } else {
            let ids: Vec<&str> = active_skills.iter().map(|s| s.id.as_str()).collect();
            host.trace(format!(
                "turn={turn_id} model={model_id} auto-skill={} tools={}",
                ids.join(","),
                join_tool_names(&offered)
            ));
        }

        let holds_attachment = history.iter().any(|t| !t.from_user && t.from_file);
        let mut state = TurnState {
            trimmed: false,
            reloading: false,
            retried_empty: false,
            repair_retry: false,
            emitted: false,
            rounds: 0,
            refused: false,
            ran_tool: false,
            tainted,
            tainted_sent: false,
            fallback_text: None,
            active_skills,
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
            format: self.format.as_ref(),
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
            if let Some(call) =
                parse_and_trace_call(&ctx, gen.parsed_call, gen.call_body.as_deref())
            {
                if !handle_tool_call(&ctx, &mut state, call, gen.shown) {
                    break;
                }
            } else {
                let malformed_call = gen.tool_parse_failed || gen.call_body.is_some();
                if !finish_no_call(&ctx, &mut state, gen.shown, malformed_call) {
                    break;
                }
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

pub(super) fn build_request(
    ctx: &TurnCtx<'_>,
    state: &TurnState,
    history: &[LlmTurn],
) -> LlmRequest {
    let system = prompts::system(
        ctx.now,
        &state.offered,
        &ctx.config.skills,
        &state.active_skills,
        &ctx.known.facts,
        &ctx.known.summary,
        matches!(ctx.config.source, TurnSource::Voice | TurnSource::Bubble),
    );
    let temperature = if state.repair_retry {
        ctx.opts.temperature.min(TOOL_CALL_MAX_TEMPERATURE)
    } else {
        ctx.opts.temperature
    };
    if state.exchange.is_empty() {
        LlmRequest {
            system: Some(system),
            history: history.to_vec(),
            user: ctx.input.to_string(),
            max_tokens: ctx.config.max_tokens,
            stop: Vec::new(),
            temperature,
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
            temperature,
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

    let (shown, parsed_call, call_body) = {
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
            ctx.format.parse(&st.raw).tool_calls.into_iter().next()
        } else {
            None
        };
        state.emitted = st.emitted;
        (st.shown, parsed_call, st.calls.call().map(str::to_string))
    };

    Some(GenOutput {
        shown,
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
    malformed_call: bool,
) -> bool {
    if ctx.cancel.load(Ordering::Acquire) {
        return false;
    }
    if shown {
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

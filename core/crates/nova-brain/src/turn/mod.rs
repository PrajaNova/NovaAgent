use std::sync::atomic::AtomicBool;
use std::sync::{Arc, Mutex};

pub use nova_ports::{ChatFormat, LlmEngine, PhoneHost, TokenSink, TurnListener};
pub use nova_types::KnownContext;
use nova_types::{LlmError, LlmOptions, LlmTurn, Skill, ToolCall, ToolSpec, TurnEvent, TurnSource};

mod confirm;
mod history;
mod loop_;
mod taint;
mod tools;

pub use history::{cap_lines, estimated_prompt_tokens};
pub use taint::sanitize_markup;
pub use tools::schedule_without_when;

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
pub(super) const SMALL_CONTEXT: i32 = 2_048;
pub(super) const MAX_FACTS_CHARS: i32 = 1_500;
pub(super) const MAX_RESULT_SCALE: i32 = 4;
pub const OLD_SCREEN: &str = "(old screen, replaced by a newer read_screen)";
pub const MAX_CALL_REPLAY_CHARS: usize = 600;
pub const MIN_FREE_TOKENS: i32 = 400;
pub(super) const TOOL_CALL_MAX_TEMPERATURE: f64 = 0.2;
pub(super) const TOOL_PARSE_REPAIR_HINT: &str =
    "Your previous tool call was malformed. Emit one valid tool call with exact parameter names, or reply in plain text.";
pub(super) const SCREEN_CUT: &str = "(more items not shown)";
pub(super) const QWEN_MODEL_ID: &str = "qwen3_1_7b";
pub(super) const LATIN_MAX_CODE_POINT: u32 = 0x024F;
pub(super) const TEMPLATE_TOKENS_PER_MESSAGE: i32 = 4;
pub(super) const TOKENS_PER_IMAGE: i32 = 280;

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

#[derive(Default)]
pub struct CollectSink(Mutex<String>);

impl CollectSink {
    pub fn take(&self) -> String {
        let mut guard = match self.0.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        std::mem::take(&mut *guard)
    }

    pub fn contents(&self) -> String {
        match self.0.lock() {
            Ok(g) => g.clone(),
            Err(e) => e.into_inner().clone(),
        }
    }
}

impl TokenSink for CollectSink {
    fn on_chunk(&self, chunk: String) {
        let mut guard = match self.0.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        guard.push_str(&chunk);
    }
}

#[derive(Debug, Clone)]
pub struct TurnConfig {
    pub max_tokens: i32,
    pub min_free_tokens: i32,
    pub specs: Vec<ToolSpec>,
    pub skills: Vec<Skill>,
    pub learns: bool,
    pub initial_tainted: bool,
    pub source: TurnSource,
    pub front_app: Option<String>,
}

impl Default for TurnConfig {
    fn default() -> Self {
        Self {
            max_tokens: MAX_REPLY_TOKENS,
            min_free_tokens: MIN_FREE_TOKENS,
            specs: Vec::new(),
            skills: Vec::new(),
            learns: true,
            initial_tainted: false,
            source: TurnSource::Brain,
            front_app: None,
        }
    }
}

/// Stateless per-brain turn runner parameterized by a [`ChatFormat`].
pub struct TurnBrain {
    pub(super) format: Arc<dyn ChatFormat>,
}

impl Default for TurnBrain {
    fn default() -> Self {
        Self::new()
    }
}

pub(super) struct TurnState {
    pub(super) trimmed: bool,
    pub(super) reloading: bool,
    pub(super) retried_empty: bool,
    pub(super) repair_retry: bool,
    pub(super) emitted: bool,
    pub(super) rounds: usize,
    pub(super) refused: bool,
    pub(super) ran_tool: bool,
    pub(super) tainted: bool,
    pub(super) tainted_sent: bool,
    pub(super) fallback_text: Option<String>,
    pub(super) active_skills: Vec<Skill>,
    pub(super) skill_reads: usize,
    pub(super) offered: Vec<ToolSpec>,
    pub(super) exchange: Vec<LlmTurn>,
    pub(super) turns: Vec<LlmTurn>,
    pub(super) final_event: Option<TurnEvent>,
}

impl TurnState {
    pub(super) fn emit_text(&mut self, ctx: &TurnCtx<'_>, delta: String) {
        ctx.listener.on_event(TurnEvent::TextDelta { text: delta });
    }

    pub(super) fn say(&mut self, ctx: &TurnCtx<'_>, text: &str) {
        let delta = if self.emitted {
            format!("\n{text}")
        } else {
            text.to_string()
        };
        self.emit_text(ctx, delta);
        self.emitted = true;
    }
}

pub(super) struct TurnCtx<'a> {
    pub(super) turn_id: i64,
    pub(super) input: &'a str,
    pub(super) now: &'a str,
    pub(super) opts: &'a LlmOptions,
    pub(super) window: i32,
    pub(super) known: &'a Known,
    pub(super) config: &'a TurnConfig,
    pub(super) holds_attachment: bool,
    pub(super) host: &'a dyn PhoneHost,
    pub(super) llm: &'a dyn LlmEngine,
    pub(super) format: &'a dyn ChatFormat,
    pub(super) listener: &'a Arc<dyn TurnListener>,
    pub(super) cancel: &'a Arc<AtomicBool>,
}

pub(super) struct GenOutput {
    pub(super) shown: bool,
    pub(super) parsed_call: Option<ToolCall>,
    pub(super) call_body: Option<String>,
    pub(super) tool_parse_failed: bool,
    pub(super) error: Option<LlmError>,
}

pub(super) struct Known {
    pub(super) facts: String,
    pub(super) summary: String,
}

#[cfg(test)]
mod tests {
    use super::loop_::unavailable;
    use super::tools::with_skill_tools;
    use super::*;
    use crate::prompts;
    use crate::tool_specs;
    use nova_types::{AppSearchItem, ToolResult};
    use nova_types::{ChatTurn, LlmRequest, ToolCall, ToolOutcome};
    use std::collections::VecDeque;
    use std::sync::atomic::Ordering;

    struct ScriptedLlm {
        replies: Mutex<VecDeque<Result<Vec<String>, LlmError>>>,
        router_replies: Mutex<VecDeque<Result<Vec<String>, LlmError>>>,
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
                router_replies: Mutex::new(VecDeque::new()),
                requests: Mutex::new(Vec::new()),
                available: true,
                ready: AtomicBool::new(true),
                cancelled: AtomicBool::new(false),
                cancel_after_chunks: None,
            }
        }

        fn with_router(
            router_replies: Vec<Result<Vec<String>, LlmError>>,
            replies: Vec<Result<Vec<String>, LlmError>>,
        ) -> Self {
            Self {
                router_replies: Mutex::new(router_replies.into()),
                ..Self::new(replies)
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
            let is_router = req
                .system
                .as_deref()
                .is_some_and(|s| s.starts_with(crate::router::ROUTER_MARKER));
            self.requests.lock().unwrap().push(req);
            let next = if is_router {
                self.router_replies
                    .lock()
                    .unwrap()
                    .pop_front()
                    .unwrap_or_else(|| Ok(Vec::new()))
            } else {
                self.replies
                    .lock()
                    .unwrap()
                    .pop_front()
                    .unwrap_or_else(|| Ok(vec!["fallback".to_string()]))
            };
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
                    ..Default::default()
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
            ..Default::default()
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
        assert_eq!(reqs.len(), 3);
        assert_eq!(reqs[2].user, "Battery 80%");
        assert_eq!(reqs[2].user_tool.as_deref(), Some("device_info"));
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
            ..Default::default()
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
        let llm2 = ScriptedLlm::new(vec![Ok(vec![call_chunk.into()]), Ok(vec!["Sent!".into()])]);
        let host2 = FakeHost::new(vec![ToolResult {
            text: "User cancelled".into(),
            is_error: true,
            outcome: ToolOutcome::Declined,
            description: Some("Email Mom: hi".into()),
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
        assert_eq!(llm2.requests.lock().unwrap().len(), 2);
        let events2 = listener2.events.lock().unwrap();
        assert_eq!(
            text_of(&events2),
            "I didn't email Mom: hi: you didn't approve it."
        );
        assert_eq!(events2.last(), Some(&TurnEvent::Done));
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
                ..Default::default()
            },
            ToolResult {
                text: "Alarm set".into(),
                is_error: false,
                ..Default::default()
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
            fn generate(&self, req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError> {
                if req
                    .system
                    .as_deref()
                    .is_some_and(|s| s.starts_with(crate::router::ROUTER_MARKER))
                {
                    return Ok(());
                }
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
            fn generate(&self, req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError> {
                if req
                    .system
                    .as_deref()
                    .is_some_and(|s| s.starts_with(crate::router::ROUTER_MARKER))
                {
                    return Ok(());
                }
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
    fn youtube_skill_scopes_tools_and_omits_skills_index() {
        let yt = Skill {
            id: "youtube".into(),
            name: "YouTube".into(),
            description: "Play on YouTube.".into(),
            tools: vec!["open_link".into(), "open_app".into(), "media".into()],
            body: "SKILL BODY lofi".into(),
        };
        let other = Skill {
            id: "notes".into(),
            name: "Notes".into(),
            description: "Save a note.".into(),
            tools: vec!["note".into()],
            body: "Other".into(),
        };
        let mut config = test_config();
        config.skills = vec![yt, other];
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::with_router(
            vec![Ok(vec!["route: youtube".into()])],
            vec![Ok(vec!["Ok.".into()])],
        );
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
        let tool_names: Vec<&str> = reqs[1].tools.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(
            tool_names,
            vec!["open_link", "open_app", "media", "use_app"]
        );
        let sys = reqs[1].system.as_deref().unwrap_or("");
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
            ..Default::default()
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
        assert!(reqs[1].tools.iter().any(|t| t.name == "skill_read"));
        let second_tools: Vec<&str> = reqs[2].tools.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(
            second_tools,
            vec!["find_files", "open_file", "use_app", "open_app"]
        );
        let sys = reqs[2].system.as_deref().unwrap_or("");
        assert!(!sys.contains("Skills:"), "{sys}");
        assert!(sys.contains("1. Find it."), "{sys}");
    }

    #[test]
    fn turn_offered_tools_for_one_two_and_no_skills() {
        let skills = vec![
            Skill {
                id: "phone_settings".into(),
                name: "Phone settings".into(),
                description: "Settings.".into(),
                tools: vec!["flashlight".into(), "toggle".into()],
                body: "BODY_SETTINGS".into(),
            },
            Skill {
                id: "alarms_timers".into(),
                name: "Alarms".into(),
                description: "Timers.".into(),
                tools: vec!["set_timer".into(), "toggle".into()],
                body: "BODY_TIMERS".into(),
            },
        ];

        let run = |input: &str, router_reply: &str| -> (Vec<String>, String) {
            let brain = TurnBrain::new();
            let llm = ScriptedLlm::with_router(
                vec![Ok(vec![router_reply.into()])],
                vec![Ok(vec!["Ok.".into()])],
            );
            let host = FakeHost::new(vec![]);
            let listener = Arc::new(CollectListener::default());
            let mut config = test_config();
            config.skills = skills.clone();
            brain.run_turn(
                1,
                input.into(),
                Vec::new(),
                config,
                &host,
                &llm,
                Arc::clone(&listener) as Arc<dyn TurnListener>,
                Arc::new(AtomicBool::new(false)),
            );
            let reqs = llm.requests.lock().unwrap();
            let tools = reqs[1].tools.iter().map(|t| t.name.clone()).collect();
            let sys = reqs[1].system.clone().unwrap_or_default();
            (tools, sys)
        };

        let (one_tools, one_sys) = run("please turn on the torch", "route: phone_settings");
        assert_eq!(
            one_tools,
            vec!["flashlight", "toggle", "use_app", "open_app"]
        );
        assert!(one_sys.contains("BODY_SETTINGS"));
        assert!(!one_sys.contains("Skills:"));

        let (two_tools, two_sys) = run(
            "turn on the torch and set a timer",
            "route: phone_settings, alarms_timers",
        );
        assert_eq!(
            two_tools,
            vec!["flashlight", "toggle", "set_timer", "use_app", "open_app"]
        );
        assert!(two_sys.contains("BODY_SETTINGS"));
        assert!(two_sys.contains("BODY_TIMERS"));
        assert!(!two_sys.contains("Skills:"));

        let (none_tools, none_sys) = run("hello there", "");
        assert_eq!(none_tools, vec!["open_app", "web_search", "skill_read"]);
        assert!(none_sys.contains("Skills:"));
    }

    #[test]
    fn no_model_reports_unavailable_for_alarm() {
        let brain = TurnBrain::new();
        let mut llm = ScriptedLlm::new(vec![]);
        llm.available = false;
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "set an alarm at 7".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener.events.lock().unwrap();
        assert_eq!(
            events.as_slice(),
            &[unavailable(LlmError::NotDownloaded, QWEN_MODEL_ID)]
        );
        assert!(host.step_calls.lock().unwrap().is_empty());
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
            ..Default::default()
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
            ..Default::default()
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
            ..Default::default()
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
            fn generate(&self, req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError> {
                if req
                    .system
                    .as_deref()
                    .is_some_and(|s| s.starts_with(crate::router::ROUTER_MARKER))
                {
                    return Ok(());
                }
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
            ..Default::default()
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
    fn timed_out_tool_ends_turn_with_code_reply_and_blocks_model_reply() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("toggle", r#"{"setting":"wifi","on":"false"}"#)]),
            Ok(vec!["I have turned off Wi-Fi.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Timed out waiting for the user".into(),
            is_error: true,
            outcome: ToolOutcome::TimedOut,
            description: Some("Turn Wi-Fi off".into()),
        }]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "turn off wifi".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        assert_eq!(llm.requests.lock().unwrap().len(), 2);
        let events = listener.events.lock().unwrap();
        assert_eq!(
            text_of(&events),
            "I didn't turn Wi-Fi off: you didn't approve it."
        );
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn search_youtube_returns_tool_result_directly_and_taints_turn() {
        let brain = TurnBrain::new();
        let reply =
            "Top two: Song A, and Song B. Which one should I play?\n1. Song A | Ch\n2. Song B | Ch";
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_youtube", r#"{"query":"lofi"}"#)]),
            Ok(vec!["I found a few videos for you.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: reply.into(),
            is_error: false,
            outcome: ToolOutcome::Completed,
            description: Some("Search YouTube for lofi".into()),
        }]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "search youtube for lofi".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        assert_eq!(llm.requests.lock().unwrap().len(), 2);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), reply);
        assert!(events.contains(&TurnEvent::ReplyTainted));
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn play_youtube_error_returns_tool_result_directly_without_taint() {
        let brain = TurnBrain::new();
        let err_text = "I couldn't start Song A.";
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("play_youtube", r#"{"index":1}"#)]),
            Ok(vec!["I'm playing Song A.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: err_text.into(),
            is_error: true,
            outcome: ToolOutcome::Completed,
            description: Some("Play Song A".into()),
        }]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "play the first one".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        assert_eq!(llm.requests.lock().unwrap().len(), 2);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), err_text);
        assert!(!events.contains(&TurnEvent::ReplyTainted));
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn refused_tool_ends_turn_with_code_reply_and_blocks_model_reply() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("toggle", r#"{"setting":"wifi","on":"false"}"#)]),
            Ok(vec!["I have turned off Wi-Fi.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Refused".into(),
            is_error: true,
            outcome: ToolOutcome::Refused,
            description: Some("Turn Wi-Fi off".into()),
        }]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "turn off wifi".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        assert_eq!(llm.requests.lock().unwrap().len(), 2);
        let events = listener.events.lock().unwrap();
        assert_eq!(
            text_of(&events),
            "I didn't turn Wi-Fi off: it's not allowed."
        );
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn bubble_turn_with_front_app_offers_use_app_when_no_skill_matches() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec!["Scrolling down.".into()])]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));
        let mut cfg = test_config();
        cfg.source = TurnSource::Bubble;
        cfg.front_app = Some("YouTube".into());
        cfg.skills = vec![Skill {
            id: "notes".into(),
            name: "Notes".into(),
            description: "Save a note".into(),
            tools: vec!["save_note".into()],
            body: "Use save_note.".into(),
        }];

        brain.run_turn(
            1,
            "scroll down".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        let offered_names: Vec<&str> = reqs[1].tools.iter().map(|t| t.name.as_str()).collect();
        assert!(
            offered_names.contains(&"use_app"),
            "expected use_app in {offered_names:?}"
        );
    }

    fn whatsapp_skill() -> Skill {
        Skill {
            id: "whatsapp".into(),
            name: "WhatsApp".into(),
            description: "Read and send WhatsApp messages".into(),
            tools: vec!["read_whatsapp_chat".into(), "send_whatsapp".into()],
            body: "Use read_whatsapp_chat or send_whatsapp.".into(),
        }
    }

    #[test]
    fn bubble_turn_with_front_app_activates_matching_skill() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::with_router(
            vec![Ok(vec!["route: whatsapp".into()])],
            vec![Ok(vec!["Checking the chat.".into()])],
        );
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));
        let mut cfg = test_config();
        cfg.source = TurnSource::Bubble;
        cfg.front_app = Some("WhatsApp Business".into());
        cfg.skills = vec![whatsapp_skill()];

        brain.run_turn(
            1,
            "What we have discussed in this chat".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        let offered_names: Vec<&str> = reqs[1].tools.iter().map(|t| t.name.as_str()).collect();
        assert!(
            offered_names.contains(&"read_whatsapp_chat"),
            "expected read_whatsapp_chat in {offered_names:?}"
        );
        assert!(
            offered_names.contains(&"send_whatsapp"),
            "expected send_whatsapp in {offered_names:?}"
        );
    }

    #[test]
    fn brain_turn_does_not_use_front_app_for_skill() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec!["Not sure.".into()])]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));
        let mut cfg = test_config();
        cfg.source = TurnSource::Brain;
        cfg.front_app = Some("WhatsApp Business".into());
        cfg.skills = vec![whatsapp_skill()];

        brain.run_turn(
            1,
            "What we have discussed in this chat".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        let offered_names: Vec<&str> = reqs[1].tools.iter().map(|t| t.name.as_str()).collect();
        assert!(
            !offered_names.contains(&"read_whatsapp_chat"),
            "did not expect read_whatsapp_chat in {offered_names:?}"
        );
        assert!(
            !offered_names.contains(&"send_whatsapp"),
            "did not expect send_whatsapp in {offered_names:?}"
        );
    }

    #[test]
    fn repair_retry_caps_temperature_while_normal_turn_keeps_setting() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Err(LlmError::ToolCallParse {
                raw: "{bad_json".into(),
            }),
            Ok(vec!["Recovered.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "check battery".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3);
        assert!(!reqs[1].tools.is_empty());
        assert!((reqs[1].temperature - LlmOptions::default().temperature).abs() < 1e-6);
        assert!(reqs[2].temperature <= TOOL_CALL_MAX_TEMPERATURE);
    }

    #[test]
    fn tool_call_parse_error_retries_once_with_repair_hint() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Err(LlmError::ToolCallParse {
                raw: "{bad_json".into(),
            }),
            Ok(vec!["Here is the answer.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "check weather".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3);
        assert_eq!(reqs[2].user, TOOL_PARSE_REPAIR_HINT);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "Here is the answer.");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn malformed_tool_call_body_retries_once_with_repair_hint() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec!["<tool_call>{not valid json}</tool_call>".into()]),
            Ok(vec!["Recovered.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "check battery".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3);
        assert_eq!(reqs[2].user, TOOL_PARSE_REPAIR_HINT);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "Recovered.");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn with_skill_tools_skips_oversized_tool_and_keeps_smaller_ones() {
        let big = ToolSpec {
            name: "big_tool".into(),
            description: "A very large tool description ".repeat(40),
            params: Vec::new(),
            direct_reply: false,
            direct_text: false,
        };
        let small = ToolSpec {
            name: "small_tool".into(),
            description: "Small.".into(),
            params: Vec::new(),
            direct_reply: false,
            direct_text: false,
        };
        let skill = Skill {
            id: "demo".into(),
            name: "Demo".into(),
            description: "Demo skill.".into(),
            tools: vec!["big_tool".into(), "small_tool".into()],
            body: "Use a tool.".into(),
        };
        let cfg = TurnConfig {
            specs: vec![big, small.clone()],
            skills: vec![skill.clone()],
            max_tokens: 64,
            min_free_tokens: 64,
            ..Default::default()
        };
        let known = Known {
            facts: String::new(),
            summary: String::new(),
        };
        let now = "2026-12-15T09:30";
        let active = vec![skill];
        let small_only_tokens = estimated_prompt_tokens(&LlmRequest {
            system: Some(prompts::system(
                now,
                std::slice::from_ref(&small),
                &cfg.skills,
                &active,
                &known.facts,
                &known.summary,
                matches!(cfg.source, TurnSource::Voice | TurnSource::Bubble),
            )),
            history: Vec::new(),
            user: String::new(),
            max_tokens: cfg.max_tokens,
            stop: Vec::new(),
            temperature: 0.7,
            tools: vec![small],
            user_tool: None,
            images: Vec::new(),
            thinking_tokens: 0,
        });
        let tight_window = small_only_tokens + cfg.max_tokens + cfg.min_free_tokens + 10;
        let offered = with_skill_tools(&active, now, tight_window, &known, &cfg);
        let names: Vec<&str> = offered.iter().map(|s| s.name.as_str()).collect();
        assert_eq!(names, vec!["small_tool"]);
    }

    fn yt_skill() -> Skill {
        Skill {
            id: "youtube".into(),
            name: "YouTube".into(),
            description: "Search YouTube or play a video.".into(),
            tools: vec!["search_youtube".into(), "media".into()],
            body: "Use search_youtube or media.".into(),
        }
    }

    #[test]
    fn router_skill_route_offers_skill_tools() {
        let router_text = "route: youtube";
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::with_router(
            vec![Ok(vec![router_text.into()])],
            vec![Ok(vec!["Playing.".into()])],
        );
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let mut cfg = test_config();
        cfg.skills = vec![yt_skill()];

        brain.run_turn(
            1,
            "play arjit".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        let tool_names: Vec<&str> = reqs[1].tools.iter().map(|t| t.name.as_str()).collect();
        assert!(tool_names.contains(&"search_youtube"), "{tool_names:?}");
        assert!(!tool_names.contains(&"web_search"), "{tool_names:?}");
        let events = listener.events.lock().unwrap();
        assert!(events.contains(&TurnEvent::Routed {
            thinking: router_text.to_string()
        }));
    }

    #[test]
    fn app_route_offers_open_app() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::with_router(
            vec![Ok(vec!["route: app:Spotify".into()])],
            vec![Ok(vec!["Opening Spotify.".into()])],
        );
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "search Arijit Singh on Spotify".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        let tool_names: Vec<&str> = reqs[1].tools.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(tool_names, vec!["open_app"]);

        let brain2 = TurnBrain::new();
        let llm2 = ScriptedLlm::with_router(
            vec![Ok(vec!["route: app:Spotify".into()])],
            vec![Ok(vec!["Opening.".into()])],
        );
        let mut cfg2 = test_config();
        cfg2.source = TurnSource::Bubble;
        cfg2.front_app = Some("Spotify".into());
        brain2.run_turn(
            2,
            "search Arijit Singh".into(),
            vec![],
            cfg2,
            &host,
            &llm2,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let reqs2 = llm2.requests.lock().unwrap();
        let tool_names2: Vec<&str> = reqs2[1].tools.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(tool_names2, vec!["use_app", "open_app"]);
    }

    #[test]
    fn chat_route_offers_no_tools() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::with_router(
            vec![Ok(vec!["route: chat".into()])],
            vec![Ok(vec!["4.".into()])],
        );
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "what is 2+2".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        assert!(reqs[1].tools.is_empty());
    }

    #[test]
    fn garbage_route_uses_fallback_tools() {
        let brain = TurnBrain::new();
        let llm =
            ScriptedLlm::with_router(vec![Ok(vec!["hello".into()])], vec![Ok(vec!["Hi.".into()])]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let mut cfg = test_config();
        cfg.skills = vec![yt_skill()];

        brain.run_turn(
            1,
            "something vague".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        let tool_names: Vec<&str> = reqs[1].tools.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(tool_names, vec!["open_app", "web_search", "skill_read"]);
    }

    #[test]
    fn main_loop_gets_exact_words() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::with_router(
            vec![Ok(vec!["route: youtube".into()])],
            vec![Ok(vec!["Playing.".into()])],
        );
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let mut cfg = test_config();
        cfg.skills = vec![yt_skill()];

        brain.run_turn(
            1,
            "play arjit".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs[1].user, "play arjit");
    }

    #[test]
    fn router_request_is_first_and_has_no_tools() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::with_router(
            vec![Ok(vec!["route: chat".into()])],
            vec![Ok(vec!["4.".into()])],
        );
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "what is 2+2".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        assert!(reqs[0]
            .system
            .as_deref()
            .is_some_and(|s| s.starts_with(crate::router::ROUTER_MARKER)));
        assert!(reqs[0].tools.is_empty());
        assert_eq!(reqs[0].temperature, 0.0);
        assert_eq!(reqs[0].max_tokens, crate::router::MAX_ROUTER_TOKENS);
        assert_eq!(reqs[0].thinking_tokens, 0);
    }

    #[test]
    fn turn_parses_through_chat_format() {
        struct FakeFormat {
            parsed: Mutex<Vec<String>>,
        }
        impl ChatFormat for FakeFormat {
            fn id(&self) -> &'static str {
                "fake"
            }
            fn render(&self, req: &LlmRequest) -> nova_ports::Prompt {
                nova_ports::Prompt {
                    text: req.user.clone(),
                    stop: req.stop.clone(),
                }
            }
            fn parse(&self, raw: &str) -> nova_ports::Reply {
                self.parsed.lock().unwrap().push(raw.to_string());
                nova_ports::Reply {
                    text: raw.to_string(),
                    thinking: String::new(),
                    tool_calls: if raw.contains("CUSTOM_CALL") {
                        vec![ToolCall {
                            tool: "open_app".into(),
                            args: [("name".into(), "Clock".into())].into_iter().collect(),
                        }]
                    } else {
                        vec![]
                    },
                }
            }
        }

        let fmt = Arc::new(FakeFormat {
            parsed: Mutex::new(Vec::new()),
        });
        let brain = TurnBrain::with_format(Arc::clone(&fmt) as Arc<dyn ChatFormat>);
        let llm = ScriptedLlm::new(vec![
            Ok(vec!["CUSTOM_CALL".into()]),
            Ok(vec!["Opened.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "ok".into(),
            is_error: false,
            ..Default::default()
        }]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "open clock".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        assert_eq!(
            *fmt.parsed.lock().unwrap(),
            vec!["CUSTOM_CALL".to_string(), "Opened.".to_string()]
        );
        assert_eq!(host.step_calls.lock().unwrap().len(), 1);
        assert_eq!(host.step_calls.lock().unwrap()[0].0.tool, "open_app");
    }
}

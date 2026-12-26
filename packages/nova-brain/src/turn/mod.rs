use std::sync::atomic::AtomicBool;
use std::sync::{Arc, Mutex};

pub use nova_ports::{LlmEngine, PhoneHost, TokenSink, TurnListener};
pub use nova_types::KnownContext;
use nova_types::{
    GenStats, LlmError, LlmOptions, LlmTurn, ReplyStats, Skill, ToolCall, ToolSpec, TurnEvent,
    TurnSource,
};

mod claims;
mod confirm;
mod history;
mod loop_;
mod recall;
mod taint;
pub(crate) mod tools;

pub use history::{cap_lines, estimated_prompt_tokens};
pub(crate) use recall::RECALL_TOOLS;
pub use taint::sanitize_markup;
pub use tools::schedule_without_when;
#[doc(hidden)]
pub use tools::{set_found_tools_call_mode_for_test, FoundToolsMode};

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
/// `search_tools` calls a turn may make before they count against the round limit, so a
/// request with several actions can look up each tool and still take MAX_TOOL_ROUNDS actions.
pub const MAX_FREE_SEARCHES: usize = 3;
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
pub(super) const REFUSAL_RETRY_HINT: &str =
    "You can do this with your tools. Call search_tools with 1 to 3 keywords now.";
const RETRY_REQUEST_MAX_CHARS: usize = 200;

/// The current request, quoted for a retry hint. Without it the model picks an older request
/// from history and runs it again (S22, 2026-12-24: "open the calculator" re-set a timer and an alarm).
fn quoted_request(input: &str) -> String {
    let flat = input.split_whitespace().collect::<Vec<_>>().join(" ");
    let cut: String = flat.chars().take(RETRY_REQUEST_MAX_CHARS).collect();
    format!("\"{}\"", cut.replace('"', "'"))
}

pub(super) fn refusal_retry_hint(input: &str) -> String {
    format!(
        "{REFUSAL_RETRY_HINT} Only for this request: {}",
        quoted_request(input)
    )
}

pub(super) fn found_tool_retry_hint(tool: &str, input: &str) -> String {
    format!(
        "Use your tools. Call {tool} now, only for this request: {}",
        quoted_request(input)
    )
}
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
pub struct CollectSink {
    text: Mutex<String>,
    stats: Option<Arc<Mutex<ReplyStats>>>,
}

impl CollectSink {
    pub fn with_stats(stats: Arc<Mutex<ReplyStats>>) -> Self {
        Self {
            text: Mutex::new(String::new()),
            stats: Some(stats),
        }
    }

    pub fn take(&self) -> String {
        let mut guard = match self.text.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        std::mem::take(&mut *guard)
    }

    pub fn contents(&self) -> String {
        match self.text.lock() {
            Ok(g) => g.clone(),
            Err(e) => e.into_inner().clone(),
        }
    }
}

impl TokenSink for CollectSink {
    fn on_chunk(&self, chunk: String) {
        let mut guard = match self.text.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        guard.push_str(&chunk);
    }

    fn on_stats(&self, stats: GenStats) {
        if let Some(acc) = &self.stats {
            let mut guard = match acc.lock() {
                Ok(g) => g,
                Err(e) => e.into_inner(),
            };
            guard.add(stats);
        }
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
    /// Saved ✓✓ "always allow" keys (`nova_policy::allow_key`); they skip the confirm card only in an
    /// untainted turn.
    pub allow_list: Vec<String>,
    /// Picked skill id chosen by the user for this chat (typed chat turns only).
    pub picked_skill: Option<String>,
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
            allow_list: Vec::new(),
            picked_skill: None,
        }
    }
}

/// Per-brain turn runner. Past turns reach the model as plain user and assistant text only;
/// what earlier tool turns leave behind is core state: the most recent WhatsApp, YouTube or
/// notifications exchange (`recall`), a log of recent tool turns' exchanges (`exchanges`, for
/// taint) and the last reply suggestion (`suggested`, for "send 2").
pub struct TurnBrain {
    recall: Mutex<Option<recall::Remembered>>,
    exchanges: Mutex<Vec<recall::Remembered>>,
    suggested: Mutex<Option<recall::Suggested>>,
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
    pub(super) retried_refusal: bool,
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
    pub(super) searches: usize,
    /// A read result (notifications, WhatsApp, found files) was shown word for word this turn.
    pub(super) result_shown: bool,
    /// Repeated identical calls skipped this turn; the first one gives its round back.
    pub(super) repeats: usize,
    pub(super) offered: Vec<ToolSpec>,
    pub(super) callable: Vec<ToolSpec>,
    pub(super) searched_tools: Vec<String>,
    pub(super) call_only_callable: bool,
    pub(super) final_answer_round: bool,
    pub(super) declined_tools: Vec<(String, String)>,
    pub(super) exchange: Vec<LlmTurn>,
    pub(super) turns: Vec<LlmTurn>,
    pub(super) reply: String,
    pub(super) completed: Vec<(ToolCall, String)>,
    pub(super) stats: Arc<Mutex<ReplyStats>>,
    pub(super) final_event: Option<TurnEvent>,
}

impl TurnState {
    pub(super) fn emit_text(&mut self, ctx: &TurnCtx<'_>, delta: String) {
        self.reply.push_str(&delta);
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
    /// The host's tools (`config.specs` holds the model's view, see `merged_tools`).
    pub(super) host_specs: &'a [ToolSpec],
    pub(super) holds_attachment: bool,
    /// A follow-up ("reply to him", "play the second one") to a fresh recalled exchange.
    pub(super) recall_used: bool,
    /// The recalled tool when `recall_used`: `search_tools` lists it first this turn.
    pub(super) recall_tool: Option<&'static str>,
    /// The last fresh `notifications suggest`, to resolve "send 2".
    pub(super) suggested: Option<&'a recall::Suggested>,
    pub(super) host: &'a dyn PhoneHost,
    pub(super) llm: &'a dyn LlmEngine,
    pub(super) listener: &'a Arc<dyn TurnListener>,
    pub(super) cancel: &'a Arc<AtomicBool>,
}

pub(super) struct GenOutput {
    pub(super) shown: bool,
    pub(super) reply: String,
    pub(super) held: String,
    pub(super) parsed_call: Option<ToolCall>,
    pub(super) call_body: Option<String>,
    pub(super) tool_parse_failed: bool,
    pub(super) error: Option<LlmError>,
}

pub(super) struct Known {
    pub(super) facts: String,
    pub(super) summary: String,
    pub(super) front_app: String,
}

#[cfg(test)]
mod tests {
    use super::loop_::unavailable;
    use super::tools::with_skill_tools;
    use super::*;
    use crate::prompts;
    use crate::tool_specs;
    use nova_types::{AppSearchItem, ToolResult};
    use nova_types::{ChatTurn, LlmRequest, LlmRole, ToolCall, ToolOutcome};
    use std::collections::VecDeque;
    use std::sync::atomic::Ordering;

    #[test]
    fn retry_hints_quote_the_current_request() {
        let hint = refusal_retry_hint("  open the   calculator\napp ");
        assert!(hint.starts_with(REFUSAL_RETRY_HINT));
        assert!(hint.ends_with("\"open the calculator app\""), "{hint}");
        assert_eq!(
            found_tool_retry_hint("open_app", "say \"hi\""),
            "Use your tools. Call open_app now, only for this request: \"say 'hi'\""
        );
        let long = "a".repeat(500);
        assert_eq!(
            refusal_retry_hint(&long).matches('a').count(),
            RETRY_REQUEST_MAX_CHARS + REFUSAL_RETRY_HINT.matches('a').count()
        );
    }

    struct ScriptedLlm {
        replies: Mutex<VecDeque<Result<Vec<String>, LlmError>>>,
        round_stats: Mutex<VecDeque<Option<nova_types::GenStats>>>,
        requests: Mutex<Vec<LlmRequest>>,
        available: bool,
        ready: AtomicBool,
        cancelled: AtomicBool,
        cancel_after_chunks: Option<usize>,
        /// Chunks left unsent because the sink asked to stop (as the real runtime does).
        unsent: std::sync::atomic::AtomicUsize,
    }

    impl ScriptedLlm {
        fn new(replies: Vec<Result<Vec<String>, LlmError>>) -> Self {
            Self {
                replies: Mutex::new(replies.into()),
                round_stats: Mutex::new(VecDeque::new()),
                requests: Mutex::new(Vec::new()),
                available: true,
                ready: AtomicBool::new(true),
                cancelled: AtomicBool::new(false),
                cancel_after_chunks: None,
                unsent: std::sync::atomic::AtomicUsize::new(0),
            }
        }

        fn with_stats(self, stats: Vec<Option<nova_types::GenStats>>) -> Self {
            *self.round_stats.lock().unwrap() = stats.into();
            self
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
            let stats = self.round_stats.lock().unwrap().pop_front().flatten();
            match next {
                Ok(chunks) => {
                    let n = chunks.len();
                    for (i, ch) in chunks.into_iter().enumerate() {
                        if self.cancelled.load(Ordering::Acquire) {
                            break;
                        }
                        if sink.wants_stop() {
                            self.unsent.store(n - i, Ordering::Release);
                            break;
                        }
                        sink.on_chunk(ch);
                        if self.cancel_after_chunks == Some(i + 1) {
                            self.cancelled.store(true, Ordering::Release);
                        }
                    }
                    if let Some(s) = stats {
                        sink.on_stats(s);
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
        traces: Mutex<Vec<String>>,
        facts: String,
        now: Mutex<String>,
        front_app: Mutex<String>,
    }

    impl FakeHost {
        fn new(results: Vec<ToolResult>) -> Self {
            Self {
                step_results: Mutex::new(results.into()),
                step_calls: Mutex::new(Vec::new()),
                after_turns: Mutex::new(Vec::new()),
                traces: Mutex::new(Vec::new()),
                facts: String::new(),
                now: Mutex::new("2026-12-15T09:30".to_string()),
                front_app: Mutex::new(String::new()),
            }
        }

        fn set_now(&self, now: &str) {
            *self.now.lock().unwrap() = now.to_string();
        }

        fn set_front_app(&self, app: &str) {
            *self.front_app.lock().unwrap() = app.to_string();
        }
    }

    impl PhoneHost for FakeHost {
        fn now_local(&self) -> String {
            self.now.lock().unwrap().clone()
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
                facts: self.facts.clone(),
                summary: String::new(),
                unsummarised: history,
                front_app: self.front_app.lock().unwrap().clone(),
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
        fn trace(&self, msg: String) {
            self.traces.lock().unwrap().push(msg);
        }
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
        assert_eq!(reqs.len(), 2);
        assert_eq!(reqs[1].user, "Battery 80%");
        assert_eq!(reqs[1].user_tool.as_deref(), Some("device_info"));
    }

    #[test]
    fn always_allowed_call_skips_card_only_in_untainted_turn() {
        let call_chunk =
            "<tool_call>\n{\"name\":\"send_email\",\"arguments\":{\"to\":\"Mom\",\"body\":\"hi\"}}\n</tool_call>";
        let saved = nova_policy::allow_key(&ToolCall {
            tool: "send_email".into(),
            args: [("to".to_string(), "mom".to_string())]
                .into_iter()
                .collect(),
        })
        .expect("send_email to Mom is savable");
        // (saved list, tainted turn, expected require_confirm)
        for (allow_list, tainted, asks) in [
            (vec![], false, true),
            (vec![saved.clone()], false, false),
            (vec![saved.clone()], true, true),
            (vec!["send_email|dad".to_string()], false, true),
        ] {
            let brain = TurnBrain::new();
            let llm = ScriptedLlm::new(vec![Ok(vec![call_chunk.into()]), Ok(vec!["Sent.".into()])]);
            let host = FakeHost::new(vec![ToolResult {
                text: "Sent".into(),
                is_error: false,
                ..Default::default()
            }]);
            let listener = Arc::new(CollectListener::default());
            brain.run_turn(
                1,
                "please send an email to Mom saying hi".into(),
                vec![],
                TurnConfig {
                    allow_list: allow_list.clone(),
                    initial_tainted: tainted,
                    ..test_config()
                },
                &host,
                &llm,
                Arc::clone(&listener) as Arc<dyn TurnListener>,
                Arc::new(AtomicBool::new(false)),
            );
            let calls = host.step_calls.lock().unwrap();
            assert_eq!(calls[0].0.tool, "send_email");
            assert_eq!(
                calls[0].1, asks,
                "allow_list={allow_list:?} tainted={tainted}"
            );
        }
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
        assert_eq!(llm2.requests.lock().unwrap().len(), 1);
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
                "<tool_call>\n{\"name\":\"files\",\"arguments\":{\"action\":\"read\",\"path\":\"a.txt\"}}\n</tool_call>".into(),
            ]),
            Ok(vec![
                "<tool_call>\n{\"name\":\"clock\",\"arguments\":{\"action\":\"alarm\",\"time\":\"07:00\"}}\n</tool_call>".into(),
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

        assert_eq!(host.step_calls.lock().unwrap().len(), 1);
        // The first skipped repeat gives its round back, so one more request before the limit.
        assert_eq!(llm.requests.lock().unwrap().len(), MAX_TOOL_ROUNDS + 2);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), TOO_MANY_STEPS);
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn searches_between_actions_do_not_use_up_rounds() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"battery"}"#)]),
            Ok(vec![tc("device_info", r#"{}"#)]),
            Ok(vec![tc("search_tools", r#"{"query":"flashlight"}"#)]),
            Ok(vec![tc("flashlight", r#"{"state":"on"}"#)]),
            Ok(vec![tc("search_tools", r#"{"query":"brightness"}"#)]),
            Ok(vec![tc("display_sound", r#"{"action":"brightness_down"}"#)]),
            Ok(vec!["All done.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            "battery, torch on, dim the screen".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        assert_eq!(host.step_calls.lock().unwrap().len(), MAX_TOOL_ROUNDS);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "All done.");
    }

    #[test]
    fn endless_searching_still_stops() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(
            (0..20)
                .map(|i| {
                    Ok(vec![tc(
                        "search_tools",
                        &format!(r#"{{"query":"thing {i}"}}"#),
                    )])
                })
                .collect(),
        );
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            "loop".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        assert!(llm.requests.lock().unwrap().len() <= MAX_FREE_SEARCHES + MAX_TOOL_ROUNDS + 1);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), TOO_MANY_STEPS);
    }

    #[test]
    fn final_whatsapp_result_on_last_round_has_no_step_limit_text() {
        let brain = TurnBrain::new();
        let messages =
            "Test Friend's last message (19:45): Okay\nNewest first:\n1. Test Friend (19:45): Okay";
        let host = FakeHost::new(vec![
            ToolResult {
                text: "ok".into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: messages.into(),
                is_error: false,
                ..Default::default()
            },
        ]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"whatsapp"}"#)]),
            Ok(vec![tc("device_info", r#"{}"#)]),
            Ok(vec![tc("whatsapp", r#"{"action":"summarize"}"#)]),
            Ok(vec!["Test Friend replied okay.".into()]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "summarize that chat".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        assert_eq!(llm.requests.lock().unwrap().len(), 5);
        assert_eq!(host.step_calls.lock().unwrap().len(), 2);
        let events = listener.events.lock().unwrap();
        let text = text_of(&events);
        assert_eq!(text, "Test Friend replied okay.");
        assert!(!text.contains(TOO_MANY_STEPS), "got: {text:?}");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    fn tc(tool: &str, args_json: &str) -> String {
        format!("<tool_call>\n{{\"name\":\"{tool}\",\"arguments\":{args_json}}}\n</tool_call>")
    }

    fn call_of(tool: &str, pairs: &[(&str, &str)]) -> ToolCall {
        ToolCall {
            tool: tool.to_string(),
            args: pairs
                .iter()
                .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
                .collect(),
        }
    }

    /// Runs one turn where the model makes `calls` in order, then replies "Done.".
    fn run_merged(
        input: &str,
        calls: &[String],
    ) -> (Vec<(ToolCall, bool)>, Vec<LlmRequest>, Vec<TurnEvent>) {
        let brain = TurnBrain::new();
        let mut script: Vec<Result<Vec<String>, LlmError>> =
            calls.iter().map(|c| Ok(vec![c.clone()])).collect();
        script.push(Ok(vec!["Done.".into()]));
        let llm = ScriptedLlm::new(script);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            input.into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let steps = host.step_calls.lock().unwrap().clone();
        let reqs = llm.requests.lock().unwrap().clone();
        let events = listener.events.lock().unwrap().clone();
        (steps, reqs, events)
    }

    #[test]
    fn merged_calls_reach_the_host_as_old_calls_with_old_decisions() {
        let cases: Vec<(&str, String, ToolCall, bool)> = vec![
            (
                "set a timer for 5 minutes",
                tc("clock", r#"{"action":"timer","seconds":300}"#),
                call_of("set_timer", &[("seconds", "300")]),
                false,
            ),
            (
                "wake me at 7am",
                tc("clock", r#"{"action":"alarm","time":"7am","text":"gym"}"#),
                call_of("set_alarm", &[("time", "07:00"), ("label", "gym")]),
                false,
            ),
            (
                "remind me tomorrow 9am to pay rent",
                tc(
                    "clock",
                    r#"{"action":"reminder","text":"pay rent","time":"tomorrow 9am"}"#,
                ),
                call_of(
                    "remind",
                    &[("text", "pay rent"), ("at", "2026-12-16T09:00")],
                ),
                false,
            ),
            (
                "delete note 3",
                tc("notes", r#"{"action":"delete","id":3}"#),
                call_of("delete_note", &[("id", "3")]),
                true,
            ),
            (
                "find my resume pdf",
                tc(
                    "files",
                    r#"{"action":"find","query":"resume","kind":"pdf"}"#,
                ),
                call_of("find_files", &[("query", "resume"), ("kind", "pdf")]),
                false,
            ),
            (
                "navigate to the airport",
                tc("maps", r#"{"action":"show","destination":"airport"}"#),
                call_of("navigate", &[("destination", "airport")]),
                true,
            ),
            (
                "weather in Pune",
                tc("web", r#"{"action":"search","query":"weather Pune"}"#),
                call_of("web_search", &[("query", "weather Pune")]),
                false,
            ),
        ];
        for (input, merged, old, asks) in cases {
            let (steps, reqs, _) = run_merged(input, std::slice::from_ref(&merged));
            assert_eq!(steps, vec![(old.clone(), asks)], "{input}");
            let old_key = nova_policy::policy_key(&old.tool, None);
            assert_eq!(
                nova_policy::decide(
                    &old_key,
                    nova_types::TurnContext {
                        tainted: false,
                        holds_attachment: false,
                        source: TurnSource::Brain,
                        front_app: None,
                        target_app: None,
                    },
                ) != nova_types::Decision::Run,
                asks,
                "{input}: decision differs from the old tool's"
            );
            let merged_name = merged.split('"').nth(3).unwrap().to_string();
            assert_eq!(
                reqs[1].user_tool.as_deref(),
                Some(merged_name.as_str()),
                "{input}: the model must see the merged name"
            );
            assert!(
                reqs[1]
                    .history
                    .iter()
                    .all(|t| !t.text.contains(&format!("\"{}\"", old.tool))),
                "{input}: old name leaked into history"
            );
        }
    }

    #[test]
    fn small_model_call_shapes_reach_the_host_as_their_old_calls() {
        let cases: Vec<(&str, String, ToolCall, bool)> = vec![
            (
                "set a timer for 10 minutes",
                tc("clock", r#"{"action":"timer","time":"10"}"#),
                call_of("set_timer", &[("seconds", "600")]),
                false,
            ),
            (
                "set a timer for 30 seconds",
                tc("clock", r#"{"action":"timer","time":"30"}"#),
                call_of("set_timer", &[("seconds", "30")]),
                false,
            ),
            (
                "find my resume",
                tc("files", r#"{"action":"find","name":"resume"}"#),
                call_of("find_files", &[("query", "resume")]),
                false,
            ),
        ];
        for (input, merged, old, asks) in cases {
            let (steps, _, _) = run_merged(input, std::slice::from_ref(&merged));
            assert_eq!(steps, vec![(old.clone(), asks)], "{input}");
        }
    }

    #[test]
    fn files_delete_with_a_key_it_does_not_use_never_reaches_the_host() {
        for merged in [
            tc(
                "files",
                r#"{"action":"delete","query":"report","extension":"pdf"}"#,
            ),
            tc(
                "files",
                r#"{"action":"delete","query":"report","name":"q3"}"#,
            ),
        ] {
            let (steps, _, _) = run_merged("delete the report", std::slice::from_ref(&merged));
            assert!(steps.is_empty(), "{merged}: {steps:?}");
        }
    }

    #[test]
    fn merged_read_taints_turn_so_later_harmless_action_asks() {
        let (steps, _, events) = run_merged(
            "find my resume and turn on the torch",
            &[
                tc("files", r#"{"action":"find","query":"resume"}"#),
                tc("flashlight", r#"{"state":"on"}"#),
            ],
        );
        assert_eq!(
            steps,
            vec![
                (call_of("find_files", &[("query", "resume")]), false),
                (call_of("flashlight", &[("state", "on")]), true),
            ]
        );
        assert!(events.contains(&TurnEvent::ReplyTainted));
    }

    #[test]
    fn read_screen_stays_a_model_tool_that_runs_and_taints() {
        let (steps, reqs, events) = run_merged("what's on my screen", &[tc("read_screen", "{}")]);
        assert_eq!(steps, vec![(call_of("read_screen", &[]), false)]);
        assert_eq!(reqs[1].user_tool.as_deref(), Some("read_screen"));
        assert!(events.contains(&TurnEvent::ReplyTainted));
    }

    #[test]
    fn merged_call_missing_a_required_arg_names_merged_params() {
        let (steps, reqs, _) = run_merged(
            "remind me",
            &[tc("clock", r#"{"action":"reminder","text":"x"}"#)],
        );
        assert!(steps.is_empty());
        assert_eq!(
            reqs[1].user,
            "Error: Missing required parameter 'time' for clock reminder"
        );
    }

    #[test]
    fn merged_call_without_action_is_rejected() {
        let (steps, reqs, _) = run_merged("set a timer", &[tc("clock", r#"{"seconds":60}"#)]);
        assert!(steps.is_empty());
        assert!(
            reqs[1]
                .user
                .contains("Missing required parameter 'action' for clock"),
            "{}",
            reqs[1].user
        );
    }

    #[test]
    fn bare_merged_call_with_a_skill_id_reads_the_skill() {
        let skill = Skill {
            id: "calendar".into(),
            name: "Calendar".into(),
            description: "Read or add events.".into(),
            tools: vec!["calendar".into()],
            body: "1. Call calendar with action read.".into(),
            pickable: false,
            hint: None,
            actions: Vec::new(),
        };
        let mut config = test_config();
        config.skills = vec![skill];
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("calendar", "{}")]),
            Ok(vec!["Done.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        brain.run_turn(
            1,
            "my calendar".into(),
            vec![],
            config,
            &host,
            &llm,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let steps = host.step_calls.lock().unwrap();
        assert_eq!(steps.len(), 1);
        assert_eq!(steps[0].0, call_of("skill_read", &[("id", "calendar")]));
    }

    #[test]
    fn old_tool_names_are_not_callable_by_the_model() {
        let old = format!(
            "<tool_call>\n{{\"name\":\"set_timer\",\"arguments\":{}}}\n</tool_call>",
            r#"{"seconds":60}"#
        );
        let (steps, reqs, _) = run_merged("set a timer", &[old]);
        assert!(steps.is_empty());
        assert!(
            reqs[1].user.contains("Unknown tool: set_timer"),
            "{}",
            reqs[1].user
        );
    }

    #[test]
    fn offered_tools_are_merged_names_only() {
        let (_, reqs, _) = run_merged(
            "set an alarm",
            &[tc("search_tools", r#"{"query":"alarm"}"#)],
        );
        let names: Vec<&str> = usable(&reqs[1]);
        assert!(names.contains(&"clock"), "{names:?}");
        assert!(!names.contains(&"set_alarm"), "{names:?}");
    }
    #[test]
    fn skill_read_scopes_tools_and_omits_skills_index() {
        let s1 = Skill {
            id: "find_my_file".into(),
            name: "Find my file".into(),
            description: "Find a zebra.".into(),
            tools: vec!["files".into()],
            body: "1. Find it.".into(),
            pickable: false,
            hint: None,
            actions: Vec::new(),
        };
        let mut config = test_config();
        config.skills = vec![s1];
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"zebra"}"#)]),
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
        let first_tools: Vec<&str> = reqs[0].tools.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(first_tools, vec!["search_tools", "get_time"]);
        assert!(
            usable(&reqs[1]).contains(&"skill_read"),
            "search returning a skill must offer skill_read"
        );
        assert!(
            reqs[1]
                .user
                .contains("Skill find_my_file (read with skill_read, only for tasks with several steps): Find a zebra."),
            "{}",
            reqs[1].user
        );
        assert_eq!(tool_names(&reqs[2]), vec!["search_tools", "get_time"]);
        assert_eq!(
            callable_names(&reqs[2]),
            vec!["files", "use_app", "open_app"]
        );
        let sys = reqs[2].system.as_deref().unwrap_or("");
        assert!(!sys.contains("Skills:"), "{sys}");
        // The steps stay in the skill_read result, with how to call the skill's tools.
        assert!(!sys.contains("1. Find it."), "{sys}");
        assert_eq!(reqs[2].system, reqs[0].system);
        assert!(reqs[2].user.contains("1. Find it."), "{}", reqs[2].user);
        assert!(reqs[2].user.contains("Call files("), "{}", reqs[2].user);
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
            Ok(vec![tc(
                "web",
                r#"{"action":"search","query":"acme invoice"}"#,
            )]),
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
            fn generate(&self, _req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError> {
                let n = self.step.fetch_add(1, Ordering::AcqRel);
                if n == 0 {
                    sink.on_chunk(tc("files", r#"{"action":"read","path":"a.txt"}"#));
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

        assert_eq!(llm.requests.lock().unwrap().len(), 1);
        let events = listener.events.lock().unwrap();
        assert_eq!(
            text_of(&events),
            "I didn't turn Wi-Fi off: you didn't answer in time."
        );
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn youtube_search_returns_tool_result_directly_and_taints_turn() {
        let brain = TurnBrain::new();
        let reply =
            "Top two: Song A, and Song B. Which one should I play?\n1. Song A | Ch\n2. Song B | Ch";
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "youtube",
                r#"{"action":"search","query":"lofi","index":0}"#,
            )]),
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

        assert_eq!(llm.requests.lock().unwrap().len(), 1);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), reply);
        assert!(events.contains(&TurnEvent::ReplyTainted));
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn youtube_play_error_returns_tool_result_directly_without_taint() {
        let brain = TurnBrain::new();
        let err_text = "I couldn't start Song A.";
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "youtube",
                r#"{"action":"play","query":"","index":1}"#,
            )]),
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

        assert_eq!(llm.requests.lock().unwrap().len(), 1);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), err_text);
        assert!(!events.contains(&TurnEvent::ReplyTainted));
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn youtube_list_returns_tool_result_directly_and_taints_turn() {
        let brain = TurnBrain::new();
        let reply =
            "Top two: Song A, and Song B. Which one should I play?\n1. Song A | Ch\n2. Song B | Ch";
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "youtube",
                r#"{"action":"list","query":"","index":0}"#,
            )]),
            Ok(vec!["Here are some videos.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: reply.into(),
            is_error: false,
            outcome: ToolOutcome::Completed,
            description: Some("Read the YouTube screen".into()),
        }]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            1,
            "what videos are on screen".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        assert_eq!(llm.requests.lock().unwrap().len(), 1);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), reply);
        assert!(events.contains(&TurnEvent::ReplyTainted));
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn youtube_follow_up_searches_with_youtube_first() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let brain = TurnBrain::new();
        let list =
            "Top two: Rain 1, and Rain 2. Which one should I play?\n1. Rain 1 | Ch\n2. Rain 2 | Ch";
        let host = FakeHost::new(vec![ToolResult {
            text: list.into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm_1 = ScriptedLlm::new(vec![Ok(vec![tc(
            "youtube",
            r#"{"action":"search","query":"rain sounds","index":1}"#,
        )])]);
        brain.run_turn(
            1,
            "search for rain sounds on youtube".into(),
            vec![],
            test_config(),
            &host,
            &llm_1,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        host.set_now("2026-12-15T09:35");
        let llm_2 = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"pause"}"#)]),
            Ok(vec![tc(
                "youtube",
                r#"{"action":"pause","query":"","index":1}"#,
            )]),
        ]);
        let history = vec![
            chat_turn(true, "search for rain sounds on youtube"),
            chat_turn(false, list),
        ];
        brain.run_turn(
            2,
            "pause".into(),
            history,
            test_config(),
            &host,
            &llm_2,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm_2.requests.lock().unwrap();
        assert_eq!(usable(&reqs[0]), vec!["search_tools", "get_time"]);
        assert_eq!(reqs[0].history.len(), 4, "{:#?}", reqs[0].history);
        assert!(reqs[0].history[1].text.contains("\"youtube\""));
        assert_eq!(reqs[0].history[2].tool.as_deref(), Some("youtube"));
        // The numbered list reaches the model as the assistant's own reply text.
        assert_eq!(reqs[0].history[3].text, list);
        assert!(
            reqs[1].user.starts_with("Call youtube("),
            "{}",
            reqs[1].user
        );
        assert!(callable_names(&reqs[1]).contains(&"youtube"));
    }

    #[test]
    fn youtube_follow_up_expires_after_recall_minutes() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let brain = TurnBrain::new();
        let list =
            "Top two: Rain 1, and Rain 2. Which one should I play?\n1. Rain 1 | Ch\n2. Rain 2 | Ch";
        let host = FakeHost::new(vec![ToolResult {
            text: list.into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm_1 = ScriptedLlm::new(vec![Ok(vec![tc(
            "youtube",
            r#"{"action":"search","query":"rain sounds","index":1}"#,
        )])]);
        brain.run_turn(
            1,
            "search for rain sounds on youtube".into(),
            vec![],
            test_config(),
            &host,
            &llm_1,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        host.set_now("2026-12-15T09:41");
        let llm_2 = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"zebra"}"#)]),
            Ok(vec!["Paused.".into()]),
        ]);
        let history = vec![
            chat_turn(true, "search for rain sounds on youtube"),
            chat_turn(false, list),
        ];
        brain.run_turn(
            2,
            "pause".into(),
            history,
            test_config(),
            &host,
            &llm_2,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        // Recall has expired: the search no longer puts youtube first.
        let reqs = llm_2.requests.lock().unwrap();
        assert_eq!(usable(&reqs[0]), vec!["search_tools", "get_time"]);
        // The user said "youtube"; no tool turn or call markup is there.
        assert_plain_history(&reqs[0], &[]);
        assert!(!reqs[1].user.contains("Call youtube("), "{}", reqs[1].user);
    }

    #[test]
    fn youtube_follow_up_no_tool_retries_with_hint() {
        let brain = TurnBrain::new();
        let list =
            "Top two: Rain 1, and Rain 2. Which one should I play?\n1. Rain 1 | Ch\n2. Rain 2 | Ch";
        let host = FakeHost::new(vec![
            ToolResult {
                text: list.into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: "Went back.".into(),
                is_error: false,
                ..Default::default()
            },
        ]);
        let llm_1 = ScriptedLlm::new(vec![Ok(vec![tc(
            "youtube",
            r#"{"action":"search","query":"rain sounds","index":1}"#,
        )])]);
        brain.run_turn(
            1,
            "search for rain sounds on youtube".into(),
            vec![],
            test_config(),
            &host,
            &llm_1,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        host.set_now("2026-12-15T09:32");
        let llm_2 = ScriptedLlm::new(vec![
            Ok(vec!["Okay, going back.".into()]),
            Ok(vec![tc("search_tools", r#"{"query":"go back"}"#)]),
            Ok(vec![tc(
                "youtube",
                r#"{"action":"back","query":"","index":1}"#,
            )]),
        ]);
        let listener_2 = Arc::new(CollectListener::default());
        let history = vec![
            chat_turn(true, "search for rain sounds on youtube"),
            chat_turn(false, list),
        ];
        brain.run_turn(
            2,
            "go back".into(),
            history,
            test_config(),
            &host,
            &llm_2,
            Arc::clone(&listener_2) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm_2.requests.lock().unwrap();
        assert_eq!(
            reqs.len(),
            3,
            "no-tool reply -> retry(search) -> youtube back -> done"
        );
        assert_eq!(reqs[1].user, refusal_retry_hint("go back"));
        assert!(
            reqs[2].user.starts_with("Call youtube("),
            "the recalled tool leads the search results: {}",
            reqs[2].user
        );
        assert_eq!(reqs[1].user_tool, None);
        assert!(reqs[1].temperature <= TOOL_CALL_MAX_TEMPERATURE);
        let events = listener_2.events.lock().unwrap();
        assert_eq!(text_of(&events), "Went back.");
        assert!(matches!(events.last(), Some(TurnEvent::Done)));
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

        assert_eq!(llm.requests.lock().unwrap().len(), 1);
        let events = listener.events.lock().unwrap();
        assert_eq!(
            text_of(&events),
            "I didn't turn Wi-Fi off: it's not allowed."
        );
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn bubble_turn_starts_with_search_tools_only_and_prioritizes_use_app_for_skills() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"notes"}"#)]),
            Ok(vec![tc("skill_read", r#"{"id":"notes"}"#)]),
            Ok(vec!["Scrolling down.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Use note.".into(),
            is_error: false,
            ..Default::default()
        }]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));
        let mut cfg = test_config();
        cfg.source = TurnSource::Bubble;
        cfg.front_app = Some("YouTube".into());
        cfg.skills = vec![Skill {
            id: "notes".into(),
            name: "Notes".into(),
            description: "Save a note".into(),
            tools: vec!["note".into()],
            body: "Use note.".into(),
            pickable: false,
            hint: None,
            actions: Vec::new(),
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
        assert_eq!(reqs.len(), 3);
        let first_names: Vec<&str> = reqs[0].tools.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(first_names, vec!["search_tools", "get_time"]);
        let skill_names = callable_names(&reqs[2]);
        assert_eq!(skill_names.first().copied(), Some("use_app"));
    }

    fn whatsapp_skill() -> Skill {
        Skill {
            id: "whatsapp".into(),
            name: "WhatsApp".into(),
            description: "Read and send WhatsApp messages".into(),
            tools: vec!["whatsapp".into()],
            body: "Use whatsapp.".into(),
            pickable: false,
            hint: None,
            actions: Vec::new(),
        }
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
        assert_eq!(reqs.len(), 1);
        let offered_names: Vec<&str> = reqs[0].tools.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(offered_names, vec!["search_tools", "get_time"]);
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
        assert_eq!(reqs.len(), 2);
        assert!(!reqs[0].tools.is_empty());
        assert!((reqs[0].temperature - LlmOptions::default().temperature).abs() < 1e-6);
        assert!(reqs[1].temperature <= TOOL_CALL_MAX_TEMPERATURE);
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
        assert_eq!(reqs.len(), 2);
        assert_eq!(reqs[1].user, TOOL_PARSE_REPAIR_HINT);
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
        assert_eq!(reqs.len(), 2);
        assert_eq!(reqs[1].user, TOOL_PARSE_REPAIR_HINT);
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
            pickable: false,
            hint: None,
            actions: Vec::new(),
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
            front_app: String::new(),
        };
        let now = "2026-12-15T09:30";
        let active = vec![skill];
        let small_only_tokens = estimated_prompt_tokens(&LlmRequest {
            system: Some(prompts::system(
                now,
                std::slice::from_ref(&small),
                &cfg.skills,
                &active,
                None,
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
            callable_tools: Vec::new(),
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: None,
            images: Vec::new(),
            thinking_tokens: 0,
        });
        let tight_window = small_only_tokens + cfg.max_tokens + cfg.min_free_tokens + 10;
        let offered = with_skill_tools(&active, now, tight_window, &known, &cfg);
        let names: Vec<&str> = offered.iter().map(|s| s.name.as_str()).collect();
        assert_eq!(names, vec!["small_tool"]);
    }

    fn alarms_timers_skill() -> Skill {
        Skill {
            id: "alarms_timers".into(),
            name: "Alarms and timers".into(),
            description: "Set an alarm, start a countdown timer, or set a reminder.".into(),
            tools: vec!["clock".into()],
            body: "Call clock with action timer for a countdown.".into(),
            pickable: false,
            hint: None,
            actions: Vec::new(),
        }
    }

    fn all_shipped_skills() -> Vec<Skill> {
        let root = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../skills");
        let mut folders: Vec<std::path::PathBuf> = std::fs::read_dir(&root)
            .expect("packages/skills exists")
            .filter_map(|e| e.ok().map(|e| e.path()))
            .filter(|p| p.is_dir())
            .collect();
        folders.sort();
        let names: std::collections::HashSet<String> = tool_specs::all_specs()
            .into_iter()
            .map(|s| s.name)
            .collect();
        folders
            .into_iter()
            .filter_map(|dir| {
                let id = dir.file_name()?.to_str()?;
                let text = std::fs::read_to_string(dir.join("SKILL.md")).ok()?;
                crate::skills::parse_skill(id, &text, &names)
            })
            .collect()
    }

    #[test]
    fn first_round_offers_search_and_get_time() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec!["Should I set it?".into()])]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let mut cfg = test_config();
        cfg.skills = all_shipped_skills();
        assert_eq!(cfg.skills.len(), 29);

        brain.run_turn(
            1,
            "Set a timer for 1 minute.".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 1);
        let tool_names: Vec<&str> = reqs[0].tools.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(tool_names, vec!["search_tools", "get_time"]);
        let sys = reqs[0].system.as_deref().unwrap_or("");
        assert!(!sys.contains("Skills:"), "{sys}");
        assert!(!sys.contains("call it right away"), "{sys}");
        assert!(sys.contains("call search_tools first"), "{sys}");
        let est = estimated_prompt_tokens(&reqs[0]);
        println!("ESTIMATED_FIRST_ROUND_TOKENS={est}");
        assert!(est < 900, "first round prompt too large: {est} tokens");
    }

    #[test]
    fn get_time_answers_from_now() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("get_time", "{}")]),
            Ok(vec!["It is 9:30.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "what time is it".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        assert_eq!(reqs[1].user, "It is 09:30 on Tuesday 15 December 2026.");
        assert_eq!(reqs[1].user_tool.as_deref(), Some("get_time"));
        assert!(host.step_calls.lock().unwrap().is_empty());
        let events = listener.events.lock().unwrap();
        assert!(!events.contains(&TurnEvent::ReplyTainted));
        assert_eq!(text_of(&events), "It is 9:30.");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn get_time_includes_zone_when_present() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("get_time", "{}")]),
            Ok(vec!["It is 18:00 (UTC+08:00).".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        host.set_now("2026-12-24T18:00:00+08:00");
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "what is the time".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        assert_eq!(
            reqs[1].user,
            "It is 18:00 on Thursday 24 December 2026 (UTC+08:00)."
        );
        assert_eq!(reqs[1].user_tool.as_deref(), Some("get_time"));
    }

    #[test]
    fn request_user_message_carries_context() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"timer"}"#)]),
            Ok(vec!["Done.".into()]),
        ]);
        let mut host = FakeHost::new(vec![]);
        host.facts = "- likes tea".into();
        let listener = Arc::new(CollectListener::default());
        let mut cfg = test_config();
        cfg.skills = vec![alarms_timers_skill()];

        brain.run_turn(
            1,
            "set a timer".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        assert_eq!(
            reqs[0].user, "set a timer",
            "first req user={:?}",
            reqs[0].user
        );
        let sys0 = reqs[0].system.as_deref().unwrap_or("");
        assert!(
            sys0.contains("likes tea") && !sys0.contains("Now:"),
            "first req system={sys0:?}"
        );
        let user_turn = reqs[1]
            .history
            .iter()
            .find(|t| t.role == nova_types::LlmRole::User && t.tool.is_none())
            .expect("user turn in tool round history");
        assert_eq!(
            user_turn.text, "set a timer",
            "tool round user turn={:?}",
            user_turn.text
        );
        let sys1 = reqs[1].system.as_deref().unwrap_or("");
        assert!(
            sys1.contains("likes tea") && !sys1.contains("Now:"),
            "tool round system={sys1:?}"
        );
    }

    #[test]
    fn plain_chat_makes_one_model_call() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec!["4.".into()])]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let mut cfg = test_config();
        cfg.skills = vec![alarms_timers_skill()];

        brain.run_turn(
            1,
            "what is 2+2".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 1);
        assert_eq!(reqs[0].user, "what is 2+2", "{}", reqs[0].user);
        let tool_names: Vec<&str> = reqs[0].tools.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(tool_names, vec!["search_tools", "get_time"]);
        let sys = reqs[0].system.as_deref().unwrap_or("");
        assert!(sys.contains("search_tools"), "{sys}");
        assert!(!sys.contains("Skills:"), "{sys}");
        assert!(!sys.contains("can't change settings"), "{sys}");
    }

    #[test]
    fn tool_turn_searches_then_calls() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"timer"}"#)]),
            Ok(vec![tc("clock", r#"{"action":"timer","seconds":"60"}"#)]),
            Ok(vec!["Timer set for 1 minute.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Timer set".into(),
            is_error: false,
            ..Default::default()
        }]);
        let listener = Arc::new(CollectListener::default());
        let mut cfg = test_config();
        cfg.skills = vec![alarms_timers_skill()];

        brain.run_turn(
            1,
            "set a timer for 1 minute".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3);
        let first_tools: Vec<&str> = reqs[0].tools.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(first_tools, vec!["search_tools", "get_time"]);
        let second_tools: Vec<&str> = usable(&reqs[1]);
        assert!(
            second_tools.contains(&"clock"),
            "expected clock in {second_tools:?}"
        );
        assert!(
            reqs[1]
                .user
                .contains("Call clock(action: one of alarm|timer|reminder"),
            "expected search result to name Call clock: {}",
            reqs[1].user
        );
        let calls = host.step_calls.lock().unwrap();
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].0.tool, "set_timer");
        assert!(!calls[0].1);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "Timer set for 1 minute.");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    struct CallableFlagGuard;
    impl CallableFlagGuard {
        fn set(on: bool) -> Self {
            super::tools::set_found_tools_call_mode_for_test(Some(if on {
                super::tools::FoundToolsMode::CallableLazy
            } else {
                super::tools::FoundToolsMode::Shown
            }));
            Self
        }
    }
    impl Drop for CallableFlagGuard {
        fn drop(&mut self) {
            super::tools::set_found_tools_call_mode_for_test(None);
        }
    }

    #[test]
    fn rounds_share_prompt_start() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let _flag = CallableFlagGuard::set(true);
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"timer"}"#)]),
            Ok(vec![tc("clock", r#"{"action":"timer","seconds":"60"}"#)]),
            Ok(vec!["Timer set for 1 minute.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Timer set".into(),
            is_error: false,
            ..Default::default()
        }]);
        let listener = Arc::new(CollectListener::default());
        let mut cfg = test_config();
        cfg.skills = vec![alarms_timers_skill()];

        brain.run_turn(
            1,
            "set a timer for 1 minute".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3);
        let names =
            |r: &LlmRequest| -> Vec<String> { r.tools.iter().map(|t| t.name.clone()).collect() };
        assert_eq!(names(&reqs[0]), vec!["search_tools", "get_time"]);
        assert_eq!(names(&reqs[1]), vec!["search_tools", "get_time"]);
        assert_eq!(names(&reqs[2]), vec!["search_tools", "get_time"]);
        assert_eq!(reqs[0].system, reqs[1].system);
        assert_eq!(reqs[0].system, reqs[2].system);
        assert!(
            reqs[1].callable_tools.iter().any(|t| t.name == "clock"),
            "expected clock in callable_tools: {:?}",
            reqs[1].callable_tools
        );
        assert!(reqs[1].call_only_callable);
        assert!(!reqs[2].call_only_callable);
    }

    #[test]
    fn callable_tool_call_runs() {
        let _flag = CallableFlagGuard::set(true);
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"timer"}"#)]),
            Ok(vec![tc("clock", r#"{"action":"timer","seconds":"60"}"#)]),
            Ok(vec!["Done.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Timer set".into(),
            is_error: false,
            ..Default::default()
        }]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "set a timer".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let calls = host.step_calls.lock().unwrap();
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].0.tool, "set_timer");
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "Done.");
    }

    #[test]
    fn skill_read_id_limited_to_found_skills() {
        struct Reset;
        impl Drop for Reset {
            fn drop(&mut self) {
                super::tools::set_found_tools_call_mode_for_test(None);
            }
        }
        let _reset = Reset;
        super::tools::set_found_tools_call_mode_for_test(Some(
            super::tools::FoundToolsMode::CallableRequired,
        ));
        let s1 = Skill {
            id: "alpha_guide".into(),
            name: "Alpha guide".into(),
            description: "Handle zebra tasks.".into(),
            tools: vec!["clock".into()],
            body: "1. Do alpha.".into(),
            pickable: false,
            hint: None,
            actions: Vec::new(),
        };
        let s2 = Skill {
            id: "beta_guide".into(),
            name: "Beta guide".into(),
            description: "Handle zebra labels.".into(),
            tools: vec!["clock".into()],
            body: "1. Do beta.".into(),
            pickable: false,
            hint: None,
            actions: Vec::new(),
        };
        let mut cfg = test_config();
        cfg.skills = vec![s1, s2];
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"zebra"}"#)]),
            Ok(vec![tc("skill_read", r#"{"id":"alpha_guide"}"#)]),
            Ok(vec!["Done.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "1. Do alpha.".into(),
            is_error: false,
            ..Default::default()
        }]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "do the zebra".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3);
        let r2_sr = reqs[1]
            .callable_tools
            .iter()
            .find(|t| t.name == "skill_read")
            .expect("round 2 must include skill_read when skills are found");
        let r2_id = r2_sr
            .params
            .iter()
            .find(|p| p.name == "id")
            .expect("skill_read id param");
        assert_eq!(r2_id.param_type, nova_types::ParamType::Enum);
        assert_eq!(r2_id.enum_values, vec!["alpha_guide", "beta_guide"]);

        if let Some(r3_sr) = reqs[2]
            .callable_tools
            .iter()
            .find(|t| t.name == "skill_read")
        {
            let r3_id = r3_sr.params.iter().find(|p| p.name == "id").unwrap();
            assert_eq!(r3_id.param_type, nova_types::ParamType::String);
            assert!(r3_id.enum_values.is_empty());
        }
    }

    /// Runs one search with `query` in `mode` and returns round 2's request.
    fn round_two_after_search(
        mode: super::tools::FoundToolsMode,
        skills: Vec<Skill>,
        query: &str,
    ) -> LlmRequest {
        struct Reset;
        impl Drop for Reset {
            fn drop(&mut self) {
                super::tools::set_found_tools_call_mode_for_test(None);
            }
        }
        let _reset = Reset;
        super::tools::set_found_tools_call_mode_for_test(Some(mode));
        let mut cfg = test_config();
        cfg.skills = skills;
        let brain = TurnBrain::new();
        let args = format!(r#"{{"query":"{query}"}}"#);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", &args)]),
            Ok(vec!["Done.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            format!("help with {query}"),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2, "mode={mode:?} query={query}");
        reqs[1].clone()
    }

    /// The tools the grammar lets the model call in `req`.
    fn grammar_tools(req: &LlmRequest) -> Vec<ToolSpec> {
        if req.call_only_callable {
            req.callable_tools.clone()
        } else {
            req.tools
                .iter()
                .chain(req.callable_tools.iter())
                .cloned()
                .collect()
        }
    }

    const ALL_FOUND_TOOLS_MODES: [super::tools::FoundToolsMode; 3] = [
        super::tools::FoundToolsMode::Shown,
        super::tools::FoundToolsMode::CallableLazy,
        super::tools::FoundToolsMode::CallableRequired,
    ];

    #[test]
    fn search_with_tool_hit_drops_skill_read() {
        for mode in ALL_FOUND_TOOLS_MODES {
            let req = round_two_after_search(mode, vec![alarms_timers_skill()], "timer");
            assert!(
                !req.user.contains("skill_read") && !req.user.contains("Skill "),
                "mode={mode:?}: no skill hint after a tool hit:\n{}",
                req.user
            );
            let names: Vec<String> = grammar_tools(&req).into_iter().map(|t| t.name).collect();
            assert!(
                names.iter().any(|n| n == "clock"),
                "mode={mode:?}: tool hit clock must be callable: {names:?}"
            );
            assert!(
                !names.iter().any(|n| n == "skill_read"),
                "mode={mode:?}: a tool hit must drop skill_read: {names:?}"
            );
        }
    }

    #[test]
    fn search_with_only_skill_hit_offers_skill_read_with_found_ids() {
        let zebra = |id: &str| Skill {
            id: id.into(),
            name: "Zebra guide".into(),
            description: "Handle zebra steps.".into(),
            tools: vec!["clock".into()],
            body: "1. Do zebra.".into(),
            pickable: false,
            hint: None,
            actions: Vec::new(),
        };
        for mode in ALL_FOUND_TOOLS_MODES {
            let req = round_two_after_search(
                mode,
                vec![
                    zebra("zebra_one"),
                    zebra("zebra_two"),
                    alarms_timers_skill(),
                ],
                "zebra",
            );
            let tools = grammar_tools(&req);
            let names: Vec<&str> = tools.iter().map(|t| t.name.as_str()).collect();
            assert!(
                !names.contains(&"clock"),
                "mode={mode:?}: no tool hit expected: {names:?}\n{}",
                req.user
            );
            let sr = tools
                .iter()
                .find(|t| t.name == "skill_read")
                .unwrap_or_else(|| panic!("mode={mode:?}: skill_read must be callable: {names:?}"));
            let id = sr.params.iter().find(|p| p.name == "id").expect("id param");
            assert_eq!(id.param_type, nova_types::ParamType::Enum, "mode={mode:?}");
            let mut ids = id.enum_values.clone();
            ids.sort();
            assert_eq!(ids, vec!["zebra_one", "zebra_two"], "mode={mode:?}");
        }
    }

    #[test]
    fn no_skills_no_skill_read() {
        struct Reset;
        impl Drop for Reset {
            fn drop(&mut self) {
                super::tools::set_found_tools_call_mode_for_test(None);
            }
        }
        let _reset = Reset;
        super::tools::set_found_tools_call_mode_for_test(Some(
            super::tools::FoundToolsMode::CallableRequired,
        ));
        let mut cfg = test_config();
        cfg.skills = Vec::new();
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"skill steps"}"#)]),
            Ok(vec!["Done.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "show skill steps".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        assert!(
            !reqs[1]
                .callable_tools
                .iter()
                .any(|t| t.name == "skill_read"),
            "no skills found means skill_read must not be in callable_tools: {:?}",
            reqs[1].callable_tools
        );
    }

    #[test]
    fn shown_skill_and_tool_hit_offers_the_tool_not_skill_read() {
        struct Reset;
        impl Drop for Reset {
            fn drop(&mut self) {
                super::tools::set_found_tools_call_mode_for_test(None);
            }
        }
        let _reset = Reset;
        super::tools::set_found_tools_call_mode_for_test(Some(super::tools::FoundToolsMode::Shown));
        let flashlight_skill = Skill {
            id: "flashlight_skill".into(),
            name: "Flashlight helper".into(),
            description: "Flashlight, torch, lamp helper.".into(),
            tools: vec!["flashlight".into(), "clock".into(), "notes".into()],
            body: "1. Call flashlight.".into(),
            pickable: false,
            hint: None,
            actions: Vec::new(),
        };
        let mut cfg = test_config();
        cfg.skills = vec![flashlight_skill];
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"flashlight"}"#)]),
            Ok(vec!["Done.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "turn on the torch".into(),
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
        assert!(
            tool_names.contains(&"flashlight"),
            "tool hit flashlight must be offered: {tool_names:?}"
        );
        assert!(
            !tool_names.contains(&"skill_read"),
            "a tool hit must drop skill_read: {tool_names:?}"
        );
        for leaked in ["clock", "notes"] {
            assert!(
                !tool_names.contains(&leaked),
                "skill tool {leaked} must not be offered before skill_read: {tool_names:?}"
            );
        }
    }

    #[test]
    fn skill_tools_added_after_skill_read() {
        struct Reset;
        impl Drop for Reset {
            fn drop(&mut self) {
                super::tools::set_found_tools_call_mode_for_test(None);
            }
        }
        let _reset = Reset;
        super::tools::set_found_tools_call_mode_for_test(Some(super::tools::FoundToolsMode::Shown));
        let zebra_skill = Skill {
            id: "zebra_guide".into(),
            name: "Zebra guide".into(),
            description: "Zebra steps.".into(),
            tools: vec!["device_info".into(), "clock".into(), "notes".into()],
            body: "1. Call device_info or clock.".into(),
            pickable: false,
            hint: None,
            actions: Vec::new(),
        };
        let mut cfg = test_config();
        cfg.skills = vec![zebra_skill];
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"zebra"}"#)]),
            Ok(vec![tc("skill_read", r#"{"id":"zebra_guide"}"#)]),
            Ok(vec!["Done.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "1. Call device_info or clock.".into(),
            is_error: false,
            ..Default::default()
        }]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "do the zebra".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3);
        let r2_tools: Vec<&str> = reqs[1].tools.iter().map(|t| t.name.as_str()).collect();
        assert!(!r2_tools.contains(&"clock"), "r2={r2_tools:?}");
        assert!(r2_tools.contains(&"skill_read"), "r2={r2_tools:?}");
        let r3_tools: Vec<&str> = reqs[2].tools.iter().map(|t| t.name.as_str()).collect();
        for expected in ["device_info", "clock", "notes"] {
            assert!(
                r3_tools.contains(&expected),
                "skill tool {expected} must be offered after skill_read: {r3_tools:?}"
            );
        }
    }

    #[test]
    fn skill_hit_does_not_leak_its_tools() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        struct Reset;
        impl Drop for Reset {
            fn drop(&mut self) {
                super::tools::set_found_tools_call_mode_for_test(None);
            }
        }
        let _reset = Reset;
        super::tools::set_found_tools_call_mode_for_test(Some(
            super::tools::FoundToolsMode::CallableLazy,
        ));
        let skill = Skill {
            id: "sound_guide".into(),
            name: "Volume guide".into(),
            description: "Handle volume steps.".into(),
            tools: vec!["clock".into(), "display_sound".into()],
            body: "1. Use clock or display_sound.".into(),
            pickable: false,
            hint: None,
            actions: Vec::new(),
        };
        let mut cfg = test_config();
        cfg.skills = vec![skill];
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"volume"}"#)]),
            Ok(vec!["Done.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "mute the phone".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        let callable_names: Vec<&str> = reqs[1]
            .callable_tools
            .iter()
            .map(|t| t.name.as_str())
            .collect();
        assert!(
            !callable_names.contains(&"clock"),
            "skill tool clock must not leak into callable_tools: {callable_names:?}"
        );
        assert!(
            !callable_names.contains(&"skill_read"),
            "a tool hit must drop skill_read: {callable_names:?}"
        );
        assert_eq!(
            callable_names,
            vec!["display_sound"],
            "expected only display_sound: {callable_names:?}"
        );
    }

    #[test]
    fn callable_tools_match_result_lines() {
        struct Reset;
        impl Drop for Reset {
            fn drop(&mut self) {
                super::tools::set_found_tools_call_mode_for_test(None);
            }
        }
        let _reset = Reset;
        super::tools::set_found_tools_call_mode_for_test(Some(
            super::tools::FoundToolsMode::CallableLazy,
        ));
        let queries = [
            "timer",
            "alarm",
            "flashlight",
            "remind",
            "volume",
            "brightness",
            "note",
            "open app",
            "calendar",
            "message",
            "call",
            "weather",
            "web search",
        ];
        for query in queries {
            let mut cfg = test_config();
            cfg.skills = all_shipped_skills();
            let brain = TurnBrain::new();
            let args = format!(r#"{{"query":"{query}"}}"#);
            let llm = ScriptedLlm::new(vec![
                Ok(vec![tc("search_tools", &args)]),
                Ok(vec!["Done.".into()]),
            ]);
            let host = FakeHost::new(vec![]);
            let listener = Arc::new(CollectListener::default());

            brain.run_turn(
                1,
                format!("help with {query}"),
                vec![],
                cfg,
                &host,
                &llm,
                Arc::clone(&listener) as Arc<dyn TurnListener>,
                Arc::new(AtomicBool::new(false)),
            );

            let reqs = llm.requests.lock().unwrap();
            assert_eq!(reqs.len(), 2, "query={query}");
            assert_eq!(reqs[1].user_tool.as_deref(), Some("search_tools"));
            let result_text = &reqs[1].user;
            let mut shown_tools = std::collections::HashSet::new();
            let mut has_skill = false;
            for line in result_text.lines() {
                let line = line.strip_prefix("Best match: ").unwrap_or(line);
                if let Some(rest) = line.strip_prefix("Call ") {
                    let name = rest.split(['(', ':']).next().unwrap_or("");
                    if !name.is_empty() {
                        shown_tools.insert(name);
                    }
                } else if line.starts_with("Skill ") {
                    has_skill = true;
                }
            }
            for spec in &reqs[1].callable_tools {
                let ok = if spec.name == "skill_read" {
                    has_skill
                } else {
                    shown_tools.contains(spec.name.as_str())
                };
                assert!(
                    ok,
                    "query={query}: callable tool {} not shown in search result:\n{result_text}",
                    spec.name
                );
            }
        }
    }

    #[test]
    fn offered_tools_match_result_lines() {
        struct Reset;
        impl Drop for Reset {
            fn drop(&mut self) {
                super::tools::set_found_tools_call_mode_for_test(None);
                crate::search_tools::set_max_tool_hits_for_test(None);
            }
        }
        let _reset = Reset;
        super::tools::set_found_tools_call_mode_for_test(Some(super::tools::FoundToolsMode::Shown));
        let queries = [
            "timer",
            "alarm",
            "flashlight",
            "remind",
            "volume",
            "brightness",
            "note",
            "open app",
            "calendar",
            "message",
            "call",
            "weather",
            "web search",
        ];
        for cap in [2usize, 3, 5] {
            crate::search_tools::set_max_tool_hits_for_test(Some(cap));
            for query in queries {
                let mut cfg = test_config();
                cfg.skills = all_shipped_skills();
                let brain = TurnBrain::new();
                let args = format!(r#"{{"query":"{query}"}}"#);
                let llm = ScriptedLlm::new(vec![
                    Ok(vec![tc("search_tools", &args)]),
                    Ok(vec!["Done.".into()]),
                ]);
                let host = FakeHost::new(vec![]);
                let listener = Arc::new(CollectListener::default());

                brain.run_turn(
                    1,
                    format!("help with {query}"),
                    vec![],
                    cfg,
                    &host,
                    &llm,
                    Arc::clone(&listener) as Arc<dyn TurnListener>,
                    Arc::new(AtomicBool::new(false)),
                );

                let reqs = llm.requests.lock().unwrap();
                assert_eq!(reqs.len(), 2, "cap={cap} query={query}");
                assert_eq!(reqs[1].user_tool.as_deref(), Some("search_tools"));
                let base: std::collections::HashSet<&str> =
                    reqs[0].tools.iter().map(|t| t.name.as_str()).collect();
                let added: std::collections::HashSet<&str> = reqs[1]
                    .tools
                    .iter()
                    .map(|t| t.name.as_str())
                    .filter(|n| !base.contains(n))
                    .collect();
                let mut expected: std::collections::HashSet<&str> =
                    std::collections::HashSet::new();
                let mut has_skill = false;
                let mut has_tool = false;
                for line in reqs[1].user.lines() {
                    let line = line.strip_prefix("Best match: ").unwrap_or(line);
                    if let Some(rest) = line.strip_prefix("Call ") {
                        let name = rest.split(['(', ':']).next().unwrap_or("");
                        if name == "skill_read" {
                            continue;
                        }
                        has_tool |= !name.is_empty();
                        if !name.is_empty() && !base.contains(name) {
                            expected.insert(name);
                        }
                    } else if line.starts_with("Skill ") {
                        has_skill = true;
                    }
                }
                // skill_read only when the search found skills and no tool.
                if has_skill && !has_tool && !base.contains("skill_read") {
                    expected.insert("skill_read");
                }
                assert_eq!(
                    added, expected,
                    "cap={cap} query={query}: offered tools mismatch result lines:\n{}",
                    reqs[1].user
                );
            }
        }
    }

    #[test]
    fn first_request_only_sets_keep_prompt() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"timer"}"#)]),
            Ok(vec![tc("clock", r#"{"action":"timer","seconds":"60"}"#)]),
            Ok(vec!["Timer set for 1 minute.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Timer set".into(),
            is_error: false,
            ..Default::default()
        }]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "set a timer for 1 minute".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3);
        assert!(reqs[0].keep_prompt, "round 1 must set keep_prompt");
        assert!(!reqs[1].keep_prompt, "round 2 must not set keep_prompt");
        assert!(!reqs[2].keep_prompt, "round 3 must not set keep_prompt");
    }

    #[test]
    fn uncalled_unknown_tool_still_refused() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"timer"}"#)]),
            Ok(vec![tc("teleport_mars", r#"{}"#)]),
            Ok(vec!["Sorry, I can't do that.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "teleport to mars".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        assert!(host.step_calls.lock().unwrap().is_empty());
        let reqs = llm.requests.lock().unwrap();
        assert!(reqs[2].user.starts_with("Error:"), "{}", reqs[2].user);
    }

    #[test]
    fn search_does_not_taint_the_turn() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"timer"}"#)]),
            Ok(vec![tc("clock", r#"{"action":"timer","seconds":"30"}"#)]),
            Ok(vec!["Done.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Timer started".into(),
            is_error: false,
            ..Default::default()
        }]);
        let listener = Arc::new(CollectListener::default());
        let mut cfg = test_config();
        cfg.skills = vec![alarms_timers_skill()];

        brain.run_turn(
            1,
            "30 second timer".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener.events.lock().unwrap();
        assert!(!events.contains(&TurnEvent::ReplyTainted));
        let calls = host.step_calls.lock().unwrap();
        assert_eq!(calls.len(), 1);
        assert!(!calls[0].1, "harmless tool must not ask after search_tools");
    }

    #[test]
    fn search_hits_are_trimmed_to_the_window() {
        let small = ToolSpec {
            name: "small_widget".into(),
            description: "Widget.".into(),
            params: Vec::new(),
            direct_reply: false,
            direct_text: false,
        };
        let huge = ToolSpec {
            name: "huge_widget".into(),
            description: "Widget ".repeat(120),
            params: Vec::new(),
            direct_reply: false,
            direct_text: false,
        };
        let search_spec = tool_specs::all_specs()
            .into_iter()
            .find(|s| s.name == "search_tools")
            .unwrap();
        let now = "2026-12-15T10:00";
        let cfg = TurnConfig {
            specs: vec![search_spec.clone(), small.clone(), huge.clone()],
            ..test_config()
        };
        let known = Known {
            facts: String::new(),
            summary: String::new(),
            front_app: String::new(),
        };
        let with_small = vec![search_spec.clone(), small.clone()];
        let base_tokens = estimated_prompt_tokens(&LlmRequest {
            system: Some(prompts::system(
                now,
                &with_small,
                &cfg.skills,
                &[],
                None,
                &known.facts,
                &known.summary,
                false,
            )),
            history: Vec::new(),
            user: String::new(),
            max_tokens: cfg.max_tokens,
            stop: Vec::new(),
            temperature: 0.7,
            tools: with_small,
            callable_tools: Vec::new(),
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: None,
            images: Vec::new(),
            thinking_tokens: 0,
        });
        let tight_window = base_tokens + cfg.max_tokens + cfg.min_free_tokens + 40;
        let opts = LlmOptions {
            context_tokens: tight_window,
            thinking_tokens: 0,
            ..LlmOptions::default()
        };
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![]);
        let listener: Arc<dyn TurnListener> = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));
        let ctx = TurnCtx {
            turn_id: 1,
            input: "widget",
            now,
            opts: &opts,
            window: tight_window,
            known: &known,
            config: &cfg,
            host_specs: &cfg.specs,
            holds_attachment: false,
            recall_used: false,
            recall_tool: None,
            suggested: None,
            host: &host,
            llm: &llm,
            listener: &listener,
            cancel: &cancel,
        };
        let mut state = TurnState {
            trimmed: false,
            reloading: false,
            retried_empty: false,
            retried_refusal: false,
            repair_retry: false,
            emitted: false,
            rounds: 0,
            refused: false,
            ran_tool: false,
            tainted: false,
            tainted_sent: false,
            fallback_text: None,
            active_skills: Vec::new(),
            skill_reads: 0,
            searches: 0,
            result_shown: false,
            repeats: 0,
            offered: vec![search_spec],
            callable: Vec::new(),
            searched_tools: Vec::new(),
            call_only_callable: false,
            final_answer_round: false,
            declined_tools: Vec::new(),
            exchange: Vec::new(),
            turns: Vec::new(),
            reply: String::new(),
            completed: Vec::new(),
            stats: Arc::new(Mutex::new(ReplyStats::default())),
            final_event: None,
        };

        super::tools::add_offered_tools(&ctx, &mut state, &["small_widget", "huge_widget"]);
        let names: Vec<&str> = state.offered.iter().map(|s| s.name.as_str()).collect();
        assert_eq!(names, vec!["search_tools"]);
        let callable: Vec<&str> = state.callable.iter().map(|s| s.name.as_str()).collect();
        assert_eq!(callable, vec!["small_widget"]);
    }

    #[test]
    fn user_message_is_raw_input() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec!["Hi there.".into()])]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "hello".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        assert_eq!(llm.requests.lock().unwrap()[0].user, "hello");

        let llm2 = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"timer"}"#)]),
            Ok(vec!["Done.".into()]),
        ]);
        let host2 = FakeHost::new(vec![]);
        let listener2 = Arc::new(CollectListener::default());
        let mut cfg = test_config();
        cfg.skills = vec![alarms_timers_skill()];

        brain.run_turn(
            2,
            "set a timer for 1 minute".into(),
            vec![],
            cfg,
            &host2,
            &llm2,
            Arc::clone(&listener2) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm2.requests.lock().unwrap();
        let user_turn = reqs[1]
            .history
            .iter()
            .find(|t| t.role == nova_types::LlmRole::User && t.tool.is_none())
            .expect("user turn in tool round history");
        assert_eq!(user_turn.text, "set a timer for 1 minute");
    }

    fn chat_turn(from_user: bool, text: &str) -> ChatTurn {
        ChatTurn {
            from_user,
            text: text.to_string(),
            tainted: false,
            from_file: false,
        }
    }

    fn run_send_whatsapp_turn(brain: &TurnBrain, host: &FakeHost) -> (LlmRequest, String) {
        let llm = ScriptedLlm::new(vec![Ok(vec![tc(
            "whatsapp",
            r#"{"action":"send","contact":"Mahendra","text":"test 1"}"#,
        )])]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            "send a WhatsApp to Mahendra saying test 1".into(),
            vec![],
            test_config(),
            host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm.requests.lock().unwrap();
        let req0 = reqs[0].clone();
        let reply = text_of(&listener.events.lock().unwrap());
        (req0, reply)
    }

    /// Past turns are plain user and assistant text: no tool turns, calls or tool names.
    fn assert_plain_history(req: &LlmRequest, tool_names: &[&str]) {
        for t in &req.history {
            assert_eq!(t.tool, None, "tool turn in history: {:?}", req.history);
            for word in ["tool_call", "tool_response", "\"name\""]
                .iter()
                .chain(tool_names)
            {
                assert!(!t.text.contains(word), "{word:?} in history: {t:?}");
            }
        }
    }

    #[test]
    fn follow_up_sees_plain_history_and_searches_first() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Sent to MAHENDRA".into(),
            is_error: false,
            ..Default::default()
        }]);
        run_send_whatsapp_turn(&brain, &host);

        let llm_b = ScriptedLlm::new(vec![Ok(vec!["Which message?".into()])]);
        let listener_b = Arc::new(CollectListener::default());
        let history = vec![
            chat_turn(true, "send a WhatsApp to Mahendra saying test 1"),
            chat_turn(false, "Sent to MAHENDRA"),
        ];
        brain.run_turn(
            2,
            "send another one saying test 2".into(),
            history,
            test_config(),
            &host,
            &llm_b,
            Arc::clone(&listener_b) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs_b = llm_b.requests.lock().unwrap();
        assert_eq!(reqs_b[0].history.len(), 4, "{:#?}", reqs_b[0].history);
        assert_eq!(
            reqs_b[0].history[0],
            lt(
                nova_types::LlmRole::User,
                "send a WhatsApp to Mahendra saying test 1",
                None
            )
        );
        assert_eq!(reqs_b[0].history[1].role, nova_types::LlmRole::Model);
        assert!(reqs_b[0].history[1].text.contains("whatsapp"));
        assert_eq!(
            reqs_b[0].history[2],
            lt(
                nova_types::LlmRole::User,
                "Sent to MAHENDRA",
                Some("whatsapp")
            )
        );
        assert_eq!(
            reqs_b[0].history[3],
            lt(nova_types::LlmRole::Model, "Sent to MAHENDRA", None)
        );
        assert_eq!(usable(&reqs_b[0]), vec!["search_tools", "get_time"]);
    }

    #[test]
    fn recall_follow_up_search_lists_recalled_tool_first() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        // 1. After a WhatsApp turn, a follow-up's search puts whatsapp first, described.
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Sent to MAHENDRA".into(),
            is_error: false,
            ..Default::default()
        }]);
        run_send_whatsapp_turn(&brain, &host);

        let llm_b = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"he say"}"#)]),
            Ok(vec!["Which chat?".into()]),
        ]);
        let history = vec![
            chat_turn(true, "send a WhatsApp to Mahendra saying test 1"),
            chat_turn(false, "Sent to MAHENDRA"),
        ];
        brain.run_turn(
            2,
            "what did he say".into(),
            history,
            test_config(),
            &host,
            &llm_b,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let reqs_b = llm_b.requests.lock().unwrap();
        assert_eq!(usable(&reqs_b[0]), vec!["search_tools", "get_time"]);
        assert!(
            reqs_b[1].user.starts_with("Call whatsapp("),
            "{}",
            reqs_b[1].user
        );
        assert!(callable_names(&reqs_b[1]).contains(&"whatsapp"));

        // 2. After a notifications read, "reply to that" finds notifications first.
        let notif_brain = TurnBrain::new();
        let notif_host = FakeHost::new(vec![ToolResult {
            text: "#1 WhatsApp · Mahendra: Hi".into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm_n1 = ScriptedLlm::new(vec![Ok(vec![tc(
            "notifications",
            r#"{"action":"read","who":"WhatsApp"}"#,
        )])]);
        notif_brain.run_turn(
            1,
            "check notifications".into(),
            vec![],
            test_config(),
            &notif_host,
            &llm_n1,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let llm_n2 = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"zebra"}"#)]),
            Ok(vec!["What should I say?".into()]),
        ]);
        let notif_history = vec![
            chat_turn(true, "check notifications"),
            chat_turn(false, "#1 WhatsApp · Mahendra: Hi"),
        ];
        notif_brain.run_turn(
            2,
            "reply to that".into(),
            notif_history,
            test_config(),
            &notif_host,
            &llm_n2,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let reqs_n2 = llm_n2.requests.lock().unwrap();
        assert_eq!(usable(&reqs_n2[0]), vec!["search_tools", "get_time"]);
        assert!(
            reqs_n2[1].user.starts_with("Call notifications("),
            "a search that misses still lists the recalled tool: {}",
            reqs_n2[1].user
        );
    }

    #[test]
    fn suggest_on_messages_chat_resolves_send_n_from_core_state() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Chat: Mom (Messages), reply id 3\n- lunch?".into(),
            is_error: false,
            ..Default::default()
        }]);
        let options = "1. Can't today, sorry 2. Call you later 3. On my way";
        let llm1 = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "notifications",
                r#"{"action":"suggest","who":"Mom"}"#,
            )]),
            Ok(vec![options.into()]),
        ]);
        brain.run_turn(
            1,
            "suggest something for Mom".into(),
            vec![],
            test_config(),
            &host,
            &llm1,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        // The model sees only the chat text and writes the pick as it heard it, with no id.
        let llm2 = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"send"}"#)]),
            Ok(vec![tc(
                "notifications",
                r#"{"action":"reply","text":"send 2"}"#,
            )]),
        ]);
        brain.run_turn(
            2,
            "send 2".into(),
            vec![
                chat_turn(true, "suggest something for Mom"),
                chat_turn(false, options),
            ],
            test_config(),
            &host,
            &llm2,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm2.requests.lock().unwrap();
        assert_eq!(reqs[0].history.len(), 4, "{:#?}", reqs[0].history);
        assert_eq!(reqs[0].history[2].tool.as_deref(), Some("notifications"));
        assert_eq!(usable(&reqs[0]), vec!["search_tools", "get_time"]);
        assert!(
            reqs[1].user.starts_with("Call notifications("),
            "{}",
            reqs[1].user
        );
        let calls = host.step_calls.lock().unwrap();
        let (reply, confirm) = calls.last().expect("reply ran");
        assert_eq!(reply.tool, "notifications");
        assert_eq!(reply.args["action"], "reply");
        assert_eq!(reply.args["text"], "Call you later");
        assert_eq!(reply.args["id"], "3");
        assert!(*confirm, "a reply after reading the chat asks first");
        assert!(brain.suggested.lock().unwrap().is_none(), "used up");
    }

    /// Runs a `notifications suggest` turn for Mom that lists three numbered options.
    fn suggest_for_mom(brain: &TurnBrain, host: &FakeHost) -> &'static str {
        let options = "1. Can't today, sorry 2. Call you later 3. On my way";
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "notifications",
                r#"{"action":"suggest","who":"Mom"}"#,
            )]),
            Ok(vec![options.into()]),
        ]);
        brain.run_turn(
            1,
            "suggest something for Mom".into(),
            vec![],
            test_config(),
            host,
            &llm,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        assert!(brain.suggested.lock().unwrap().is_some());
        options
    }

    #[test]
    fn read_after_suggest_ends_send_n() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Chat: Mom (Messages), reply id 3\n- lunch?".into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: "#7 Gmail · Bob: hi".into(),
                is_error: false,
                ..Default::default()
            },
        ]);
        let options = suggest_for_mom(&brain, &host);
        let llm_r = ScriptedLlm::new(vec![Ok(vec![tc("notifications", r#"{"action":"read"}"#)])]);
        let mut history = vec![
            chat_turn(true, "suggest something for Mom"),
            chat_turn(false, options),
        ];
        brain.run_turn(
            2,
            "read them".into(),
            history.clone(),
            test_config(),
            &host,
            &llm_r,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        assert!(brain.suggested.lock().unwrap().is_none());
        history.push(chat_turn(true, "read them"));
        history.push(chat_turn(false, "#7 Gmail · Bob: hi"));
        let llm_s = ScriptedLlm::new(vec![Ok(vec![tc(
            "notifications",
            r#"{"action":"reply","text":"send 2"}"#,
        )])]);
        brain.run_turn(
            3,
            "send 2".into(),
            history,
            test_config(),
            &host,
            &llm_s,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let calls = host.step_calls.lock().unwrap();
        let (reply, _) = calls.last().expect("reply ran");
        assert_eq!(reply.args["action"], "reply");
        assert_eq!(reply.args["text"], "send 2", "not the old option 2");
        assert!(!reply.args.contains_key("id"));
    }

    #[test]
    fn fresh_suggestion_keeps_the_turn_tainted() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Chat: Mom (Messages), reply id 3\n- lunch?".into(),
            is_error: false,
            ..Default::default()
        }]);
        suggest_for_mom(&brain, &host);
        // The suggest pair is gone from the history (summarised), so no exchange is left.
        let llm = ScriptedLlm::new(vec![Ok(vec!["Fine.".into()])]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            2,
            "how are you".into(),
            vec![chat_turn(true, "hi"), chat_turn(false, "Hello!")],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        assert!(brain.exchanges.lock().unwrap().is_empty());
        assert!(listener
            .events
            .lock()
            .unwrap()
            .contains(&TurnEvent::ReplyTainted));
    }

    #[test]
    fn suggest_without_numbered_options_keeps_no_suggestion() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Chat: Mom (Messages), reply id 3\n- lunch?".into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "notifications",
                r#"{"action":"suggest","who":"Mom"}"#,
            )]),
            Ok(vec!["Say you'll call later.".into()]),
        ]);
        brain.run_turn(
            1,
            "suggest something for Mom".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        assert!(brain.suggested.lock().unwrap().is_none());
    }

    #[test]
    fn suggest_options_with_cant_are_not_a_refusal() {
        let (events, model_calls) = run_notifications(
            vec![
                Ok(vec![tc(
                    "notifications",
                    r#"{"action":"suggest","who":"Mom"}"#,
                )]),
                Ok(vec![
                    "1. Can't today, sorry 2. Call you later 3. On my way".into()
                ]),
            ],
            ToolResult {
                text: "Chat: Mom (Messages), reply id 3\nMom: dinner?".into(),
                is_error: false,
                ..Default::default()
            },
        );
        assert_eq!(model_calls, 2, "no refusal retry");
        assert_eq!(
            text_of(&events),
            "1. Can't today, sorry 2. Call you later 3. On my way"
        );
    }

    fn run_notifications(
        script: Vec<Result<Vec<String>, LlmError>>,
        result: ToolResult,
    ) -> (Vec<TurnEvent>, usize) {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![result]);
        let llm = ScriptedLlm::new(script);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            "notifications please".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let n = llm.requests.lock().unwrap().len();
        let events = listener.events.lock().unwrap().clone();
        (events, n)
    }

    #[test]
    fn notifications_summary_is_said_directly() {
        for (action, is_error, text) in [
            ("summary", false, "You have 2 on WhatsApp, 3 on Gmail."),
            ("read", false, "#1 WhatsApp · Mom: lunch?"),
            ("reply", false, "Replied to Mom on WhatsApp."),
            ("reply", true, "What should I say to Mom?"),
        ] {
            let call = format!(r#"{{"action":"{action}"}}"#);
            let (events, model_calls) = run_notifications(
                vec![Ok(vec![tc("notifications", &call)])],
                ToolResult {
                    text: text.into(),
                    is_error,
                    ..Default::default()
                },
            );
            assert_eq!(events.last(), Some(&TurnEvent::Done));
            assert_eq!(text_of(&events), text, "{action} error={is_error}");
            assert_eq!(model_calls, 2, "{action}: one more look, cut at its text");
        }
    }

    #[test]
    fn read_then_whatsapp_reply_asks_first() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("notifications", r#"{"action":"read"}"#)]),
            Ok(vec![tc(
                "whatsapp",
                r#"{"action":"reply","contact":"Rahul","text":"I'll be there at 8"}"#,
            )]),
            Ok(vec!["Replied to Rahul.".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "#1 WhatsApp · Rahul: are you coming tonight?".into(),
                ..Default::default()
            },
            ToolResult {
                text: "Replied to Rahul.".into(),
                ..Default::default()
            },
        ]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            "Read my notifications and reply to Rahul on WhatsApp that I'll be there at 8".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let steps = host.step_calls.lock().unwrap();
        assert_eq!(steps.len(), 2);
        assert_eq!(steps[0].0.tool, "notifications");
        assert!(!steps[0].1, "reading runs without asking");
        assert_eq!(steps[1].0.tool, "whatsapp");
        assert!(steps[1].1, "a send after reading asks first");
        let events = listener.events.lock().unwrap();
        let text = text_of(&events);
        assert!(text.starts_with("#1 WhatsApp · Rahul"), "{text}");
        assert!(text.contains("Replied to Rahul."), "{text}");
    }

    #[test]
    fn text_after_shown_result_is_stopped_and_hidden() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("notifications", r#"{"action":"read"}"#)]),
            Ok(vec![
                "You have a message".into(),
                " from Mom asking".into(),
                " about lunch.".into(),
            ]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "#1 WhatsApp · Mom: lunch?".into(),
            ..Default::default()
        }]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            "read my notifications".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "#1 WhatsApp · Mom: lunch?");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
        assert_eq!(
            llm.unsent.load(Ordering::Acquire),
            2,
            "generation stops at the first text"
        );
    }

    #[test]
    fn notifications_suggest_goes_back_to_model() {
        let (events, model_calls) = run_notifications(
            vec![
                Ok(vec![tc(
                    "notifications",
                    r#"{"action":"suggest","who":"Mom"}"#,
                )]),
                Ok(vec!["1. Sure! 2. Maybe later.".into()]),
            ],
            ToolResult {
                text: "Mom: lunch?".into(),
                is_error: false,
                ..Default::default()
            },
        );
        assert_eq!(model_calls, 2);
        assert_eq!(text_of(&events), "1. Sure! 2. Maybe later.");
    }

    #[test]
    fn hello_after_whatsapp_keeps_raw_input() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Sent to MAHENDRA".into(),
            is_error: false,
            ..Default::default()
        }]);
        run_send_whatsapp_turn(&brain, &host);

        let llm_b = ScriptedLlm::new(vec![Ok(vec!["Hello!".into()])]);
        let listener_b = Arc::new(CollectListener::default());
        let history = vec![
            chat_turn(true, "send a WhatsApp to Mahendra saying test 1"),
            chat_turn(false, "Sent to MAHENDRA"),
        ];
        brain.run_turn(
            2,
            "hello".into(),
            history,
            test_config(),
            &host,
            &llm_b,
            Arc::clone(&listener_b) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs_b = llm_b.requests.lock().unwrap();
        assert_eq!(reqs_b[0].user, "hello");
        let sys_b = reqs_b[0].system.as_deref().unwrap_or("");
        assert!(!sys_b.contains("hello"), "{sys_b}");
        assert_eq!(reqs_b[0].history.len(), 4, "{:#?}", reqs_b[0].history);
        assert_eq!(reqs_b[0].history[2].tool.as_deref(), Some("whatsapp"));
        assert_eq!(usable(&reqs_b[0]), vec!["search_tools", "get_time"]);
    }

    #[test]
    fn recall_expires_after_ten_minutes() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Sent to MAHENDRA".into(),
            is_error: false,
            ..Default::default()
        }]);
        run_send_whatsapp_turn(&brain, &host);

        host.set_now("2026-12-15T09:40");
        let llm_b = ScriptedLlm::new(vec![Ok(vec!["Hi".into()])]);
        let listener_b = Arc::new(CollectListener::default());
        let history = vec![
            chat_turn(true, "send a WhatsApp to Mahendra saying test 1"),
            chat_turn(false, "Sent to MAHENDRA"),
        ];
        brain.run_turn(
            2,
            "send another one".into(),
            history,
            test_config(),
            &host,
            &llm_b,
            Arc::clone(&listener_b) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        // Recall has expired: plain history, nothing recalled.
        let reqs_b = llm_b.requests.lock().unwrap();
        assert_eq!(reqs_b[0].history.len(), 2);
        assert_plain_history(&reqs_b[0], &["whatsapp"]);
        assert_eq!(usable(&reqs_b[0]), vec!["search_tools", "get_time"]);
        assert!(brain.recall.lock().unwrap().is_none());
    }

    #[test]
    fn other_tool_clears_recall() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Sent to MAHENDRA".into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: "Timer set".into(),
                is_error: false,
                ..Default::default()
            },
        ]);
        run_send_whatsapp_turn(&brain, &host);

        let llm_b = ScriptedLlm::new(vec![
            Ok(vec![tc("clock", r#"{"action":"timer","seconds":"60"}"#)]),
            Ok(vec!["Timer set.".into()]),
        ]);
        let history_b = vec![
            chat_turn(true, "send a WhatsApp to Mahendra saying test 1"),
            chat_turn(false, "Sent to MAHENDRA"),
        ];
        brain.run_turn(
            2,
            "timer".into(),
            history_b.clone(),
            test_config(),
            &host,
            &llm_b,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        let llm_c = ScriptedLlm::new(vec![Ok(vec!["Ok.".into()])]);
        let mut history_c = history_b;
        history_c.push(chat_turn(true, "timer"));
        history_c.push(chat_turn(false, "Timer set."));
        brain.run_turn(
            3,
            "send another one".into(),
            history_c,
            test_config(),
            &host,
            &llm_c,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        // Recall is cleared; both fresh tool turns keep their call/result pairs.
        let reqs_c = llm_c.requests.lock().unwrap();
        assert_eq!(reqs_c[0].history.len(), 8, "{:#?}", reqs_c[0].history);
        assert_eq!(reqs_c[0].history[2].tool.as_deref(), Some("whatsapp"));
        assert_eq!(reqs_c[0].history[6].tool.as_deref(), Some("clock"));
        assert_eq!(usable(&reqs_c[0]), vec!["search_tools", "get_time"]);
        assert!(brain.recall.lock().unwrap().is_none());
    }

    #[test]
    fn empty_history_clears_recall() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Sent to MAHENDRA".into(),
            is_error: false,
            ..Default::default()
        }]);
        run_send_whatsapp_turn(&brain, &host);

        let llm_b = ScriptedLlm::new(vec![Ok(vec!["Hi".into()])]);
        brain.run_turn(
            2,
            "new chat".into(),
            vec![],
            test_config(),
            &host,
            &llm_b,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        assert!(llm_b.requests.lock().unwrap()[0].history.is_empty());

        let llm_c = ScriptedLlm::new(vec![Ok(vec!["Hi".into()])]);
        let history_c = vec![
            chat_turn(true, "send a WhatsApp to Mahendra saying test 1"),
            chat_turn(false, "Sent to MAHENDRA"),
        ];
        brain.run_turn(
            3,
            "send another one".into(),
            history_c,
            test_config(),
            &host,
            &llm_c,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let reqs_c = llm_c.requests.lock().unwrap();
        assert_eq!(reqs_c[0].history.len(), 2);
        let tool_names: Vec<&str> = reqs_c[0].tools.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(tool_names, vec!["search_tools", "get_time"]);
    }

    #[test]
    fn plain_history_after_phone_settings_turn() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Wi-Fi on".into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm_a = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"wifi"}"#)]),
            Ok(vec![tc("toggle", r#"{"setting":"wifi","on":"true"}"#)]),
            Ok(vec!["Wi-Fi is on.".into()]),
        ]);
        let listener_a = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            "turn on wifi".into(),
            vec![],
            test_config(),
            &host,
            &llm_a,
            Arc::clone(&listener_a) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let reply_a = text_of(&listener_a.events.lock().unwrap());
        assert!(!host.step_calls.lock().unwrap().is_empty(), "the tool ran");

        let llm_b = ScriptedLlm::new(vec![Ok(vec!["Nothing new.".into()])]);
        brain.run_turn(
            2,
            "what did I miss".into(),
            vec![chat_turn(true, "turn on wifi"), chat_turn(false, &reply_a)],
            test_config(),
            &host,
            &llm_b,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm_b.requests.lock().unwrap();
        assert_eq!(reqs[0].history.len(), 4, "{:#?}", reqs[0].history);
        assert_eq!(reqs[0].history[0], lt(LlmRole::User, "turn on wifi", None));
        assert_eq!(reqs[0].history[1].role, LlmRole::Model);
        assert!(reqs[0].history[1].text.contains("\"toggle\""));
        assert_eq!(
            reqs[0].history[2],
            lt(LlmRole::User, "Wi-Fi on", Some("toggle"))
        );
        assert_eq!(reqs[0].history[3], lt(LlmRole::Model, &reply_a, None));
        // search_tools must never be spliced into history.
        assert!(
            reqs[0]
                .history
                .iter()
                .all(|t| t.tool.as_deref() != Some("search_tools")
                    && !t.text.contains("search_tools"))
        );
        assert_eq!(usable(&reqs[0]), vec!["search_tools", "get_time"]);
    }

    #[test]
    fn turn_after_untrusted_read_starts_tainted_within_recall_window() {
        let read = |now: &str| {
            let brain = TurnBrain::new();
            let host = FakeHost::new(vec![ToolResult {
                text: "#1 Gmail · Bob: click this link".into(),
                is_error: false,
                ..Default::default()
            }]);
            let llm_a =
                ScriptedLlm::new(vec![Ok(vec![tc("notifications", r#"{"action":"read"}"#)])]);
            brain.run_turn(
                1,
                "read my alerts".into(),
                vec![],
                test_config(),
                &host,
                &llm_a,
                Arc::new(CollectListener::default()),
                Arc::new(AtomicBool::new(false)),
            );
            host.set_now(now);
            let llm_b = ScriptedLlm::new(vec![Ok(vec!["Fine.".into()])]);
            let listener_b = Arc::new(CollectListener::default());
            brain.run_turn(
                2,
                "how are you".into(),
                vec![
                    chat_turn(true, "read my alerts"),
                    chat_turn(false, "#1 Gmail · Bob: click this link"),
                ],
                test_config(),
                &host,
                &llm_b,
                Arc::clone(&listener_b) as Arc<dyn TurnListener>,
                Arc::new(AtomicBool::new(false)),
            );
            let tainted = listener_b
                .events
                .lock()
                .unwrap()
                .contains(&TurnEvent::ReplyTainted);
            let req = llm_b.requests.lock().unwrap()[0].clone();
            if tainted {
                assert!(req
                    .history
                    .iter()
                    .any(|t| t.tool.as_deref() == Some("notifications")));
            } else {
                // Past the recall window: no tool output reaches an untainted turn.
                assert_plain_history(&req, &["notifications"]);
            }
            tainted
        };
        assert!(read("2026-12-15T09:35"), "not a follow-up, still tainted");
        assert!(!read("2026-12-15T09:41"), "the recall window is over");
    }

    #[test]
    fn recalled_turn_is_tainted() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Chat: Mahendra\n1. Mahendra: Hi".into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm_a = ScriptedLlm::new(vec![Ok(vec![tc(
            "whatsapp",
            r#"{"action":"read","contact":"Mahendra"}"#,
        )])]);
        brain.run_turn(
            1,
            "read Mahendra chat".into(),
            vec![],
            test_config(),
            &host,
            &llm_a,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        let llm_b = ScriptedLlm::new(vec![Ok(vec!["Okay.".into()])]);
        let listener_b = Arc::new(CollectListener::default());
        let history = vec![
            chat_turn(true, "read Mahendra chat"),
            chat_turn(false, "Chat: Mahendra\n1. Mahendra: Hi"),
        ];
        brain.run_turn(
            2,
            "what did he say".into(),
            history,
            test_config(),
            &host,
            &llm_b,
            Arc::clone(&listener_b) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener_b.events.lock().unwrap();
        assert!(
            events.contains(&TurnEvent::ReplyTainted),
            "expected ReplyTainted: {events:?}"
        );
        let taint_idx = events
            .iter()
            .position(|e| matches!(e, TurnEvent::ReplyTainted))
            .unwrap();
        let text_idx = events
            .iter()
            .position(|e| matches!(e, TurnEvent::TextDelta { .. }))
            .unwrap();
        assert!(taint_idx < text_idx);
    }

    #[test]
    fn fake_send_claim_gets_correction() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![
                r#"I sent the WhatsApp message to Mahendra saying "test 2"."#.into(),
            ]),
            Ok(vec![
                r#"I sent the WhatsApp message to Mahendra saying "test 2"."#.into(),
            ]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "send another one saying test 2".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener.events.lock().unwrap();
        let text = text_of(&events);
        assert!(
            text.ends_with(claims::NOT_SENT),
            "expected correction line, got: {text:?}"
        );
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn fake_done_claim_gets_correction() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let claim = "No problem \u{2014} I've forgotten your favourite colour too.";
        let llm = ScriptedLlm::new(vec![Ok(vec![claim.into()]), Ok(vec![claim.into()])]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "forget my favourite colour".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(
            reqs[1].user,
            refusal_retry_hint("forget my favourite colour"),
            "the claim is retried first"
        );
        let events = listener.events.lock().unwrap();
        let text = text_of(&events);
        assert!(
            text.ends_with(claims::NOT_DONE),
            "expected correction line, got: {text:?}"
        );
    }

    #[test]
    fn remember_reply_gets_no_done_correction() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![Ok(vec![
            "I've saved that your favourite colour is teal.".into(),
        ])]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "remember that my favourite colour is teal".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let text = text_of(&listener.events.lock().unwrap());
        assert!(!text.contains(claims::NOT_DONE), "{text:?}");
    }

    #[test]
    fn real_send_gets_no_correction() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Sent to Mahendra: \"hi\".".into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm = ScriptedLlm::new(vec![Ok(vec![tc(
            "whatsapp",
            r#"{"action":"send","contact":"Mahendra","text":"hi"}"#,
        )])]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "send hi to Mahendra".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener.events.lock().unwrap();
        let text = text_of(&events);
        assert_eq!(text, "Sent to Mahendra: \"hi\".");
        assert!(!text.contains(claims::NOT_SENT));
    }

    #[test]
    fn declined_send_gets_no_correction() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "User cancelled".into(),
            is_error: true,
            outcome: ToolOutcome::Declined,
            description: Some("WhatsApp Mahendra: \"hi\"".into()),
        }]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "whatsapp",
                r#"{"action":"send","contact":"Mahendra","text":"hi"}"#,
            )]),
            Ok(vec!["I sent it.".into()]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "send hi to Mahendra".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener.events.lock().unwrap();
        let text = text_of(&events);
        assert!(
            !text.contains(claims::NOT_SENT),
            "unexpected NOT_SENT: {text:?}"
        );
    }

    #[test]
    fn memory_survives_hello() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Sent to MAHENDRA".into(),
            is_error: false,
            ..Default::default()
        }]);
        run_send_whatsapp_turn(&brain, &host);

        let llm_b = ScriptedLlm::new(vec![Ok(vec!["Hello!".into()])]);
        let history_b = vec![
            chat_turn(true, "send a WhatsApp to Mahendra saying test 1"),
            chat_turn(false, "Sent to MAHENDRA"),
        ];
        brain.run_turn(
            2,
            "hello".into(),
            history_b.clone(),
            test_config(),
            &host,
            &llm_b,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        let llm_c = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"zebra"}"#)]),
            Ok(vec!["Which chat?".into()]),
        ]);
        let mut history_c = history_b;
        history_c.push(chat_turn(true, "hello"));
        history_c.push(chat_turn(false, "Hello!"));
        brain.run_turn(
            3,
            "what did he say".into(),
            history_c,
            test_config(),
            &host,
            &llm_c,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        // The recalled WhatsApp exchange is core state: the follow-up's search lists it first.
        let reqs_c = llm_c.requests.lock().unwrap();
        assert!(reqs_c[0]
            .history
            .iter()
            .any(|t| t.tool.as_deref() == Some("whatsapp")));
        assert_eq!(usable(&reqs_c[0]), vec!["search_tools", "get_time"]);
        assert!(
            reqs_c[1].user.starts_with("Call whatsapp("),
            "{}",
            reqs_c[1].user
        );
    }

    #[test]
    fn read_screen_keeps_memory() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Sent to MAHENDRA".into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: "1. Text: Hello".into(),
                is_error: false,
                ..Default::default()
            },
        ]);
        run_send_whatsapp_turn(&brain, &host);

        let llm_b = ScriptedLlm::new(vec![
            Ok(vec![tc("read_screen", "{}")]),
            Ok(vec!["It shows Hello.".into()]),
        ]);
        let history_b = vec![
            chat_turn(true, "send a WhatsApp to Mahendra saying test 1"),
            chat_turn(false, "Sent to MAHENDRA"),
        ];
        brain.run_turn(
            2,
            "look".into(),
            history_b.clone(),
            test_config(),
            &host,
            &llm_b,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        let llm_c = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"zebra"}"#)]),
            Ok(vec!["Which chat?".into()]),
        ]);
        let mut history_c = history_b;
        history_c.push(chat_turn(true, "look"));
        history_c.push(chat_turn(false, "It shows Hello."));
        let listener_c = Arc::new(CollectListener::default());
        brain.run_turn(
            3,
            "what did he say".into(),
            history_c,
            test_config(),
            &host,
            &llm_c,
            Arc::clone(&listener_c) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs_c = llm_c.requests.lock().unwrap();
        let tools: Vec<&str> = reqs_c[0]
            .history
            .iter()
            .filter_map(|t| t.tool.as_deref())
            .collect();
        assert_eq!(tools, vec!["whatsapp", "read_screen"]);
        assert!(
            reqs_c[1].user.starts_with("Call whatsapp("),
            "{}",
            reqs_c[1].user
        );
        // The screen read two turns back still taints this turn.
        assert!(listener_c
            .events
            .lock()
            .unwrap()
            .iter()
            .any(|e| matches!(e, TurnEvent::ReplyTainted)));
    }

    #[test]
    fn summary_mentioning_sent_gets_no_correction() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec!["I confirmed the message was sent.".into()]),
            Ok(vec!["I confirmed the message was sent.".into()]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "summarize that chat".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener.events.lock().unwrap();
        let text = text_of(&events);
        assert!(text.contains("I confirmed the message was sent."), "{text}");
        assert!(!text.contains(claims::NOT_SENT));
    }

    #[test]
    fn front_app_is_not_in_system_prompt() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        host.set_front_app("WA Business");
        let llm = ScriptedLlm::new(vec![Ok(vec!["Hi".into()])]);

        brain.run_turn(
            1,
            "hello".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        let sys = reqs[0].system.as_deref().unwrap();
        assert!(!sys.contains("The app in front"), "{sys}");
    }

    #[test]
    fn front_app_line_follows_search_results() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        host.set_front_app("WA Business");
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"whatsapp"}"#)]),
            Ok(vec!["Done.".into()]),
        ]);

        brain.run_turn(
            1,
            "send a message".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        let expected_line = "The app in front is WA Business. To tap, type, scroll or search in it, call use_app with app=WA Business and task=<what the user asked>.";
        assert_eq!(reqs[1].user_tool.as_deref(), Some("search_tools"));
        assert!(
            reqs[1].user.ends_with(expected_line),
            "got: {:?}",
            reqs[1].user
        );
    }

    #[test]
    fn system_prompt_same_when_front_app_changes() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);

        host.set_front_app("WA Business");
        let llm_a = ScriptedLlm::new(vec![Ok(vec!["Hi".into()])]);
        brain.run_turn(
            1,
            "hello".into(),
            vec![],
            test_config(),
            &host,
            &llm_a,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        host.set_front_app("NovaAgent");
        let llm_b = ScriptedLlm::new(vec![Ok(vec!["Hi".into()])]);
        brain.run_turn(
            2,
            "hello".into(),
            vec![],
            test_config(),
            &host,
            &llm_b,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        assert_eq!(
            llm_a.requests.lock().unwrap()[0].system,
            llm_b.requests.lock().unwrap()[0].system
        );
    }

    #[test]
    fn a_tool_call_after_a_stray_close_tag_runs() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![
                "I don't have access to your WhatsApp.</think>".into(),
                tc("search_tools", r#"{"query":"whatsapp"}"#),
            ]),
            Ok(vec!["Found WhatsApp tools.".into()]),
        ]);

        brain.run_turn(
            1,
            "send a WhatsApp message to Mahendra".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2, "the search ran: no refusal retry");
        assert!(
            reqs[1].user.starts_with("Call whatsapp("),
            "search results follow the call: {}",
            reqs[1].user
        );
    }

    #[test]
    fn refusal_is_retried_once_with_low_temperature() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec!["I can't send WhatsApp messages.".into()]),
            Ok(vec![tc("search_tools", r#"{"query":"whatsapp"}"#)]),
            Ok(vec!["Found WhatsApp tools.".into()]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "send a WhatsApp message to Mahendra".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3, "refusal -> retry(search_tools) -> final");
        assert_eq!(
            reqs[0].temperature,
            nova_types::LlmOptions::default().temperature,
            "first request should use default temperature"
        );
        assert!(reqs[1].temperature <= TOOL_CALL_MAX_TEMPERATURE);
        assert_eq!(
            reqs[1].user,
            refusal_retry_hint("send a WhatsApp message to Mahendra")
        );
        assert_eq!(reqs[1].user_tool, None);
        assert_eq!(
            reqs[1].history.last().map(|t| (t.role, t.text.as_str())),
            Some((
                nova_types::LlmRole::Model,
                "I can't send WhatsApp messages."
            ))
        );
        assert!(
            reqs[1].temperature <= TOOL_CALL_MAX_TEMPERATURE,
            "got temperature {}",
            reqs[1].temperature
        );
        assert_eq!(reqs[2].user_tool.as_deref(), Some("search_tools"));
        let events = listener.events.lock().unwrap();
        assert!(matches!(events.last(), Some(TurnEvent::Done)));
    }

    #[test]
    fn second_refusal_is_final() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec!["I can't send WhatsApp messages.".into()]),
            Ok(vec!["I cannot send WhatsApp messages.".into()]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "send a message to Mahendra".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        let events = listener.events.lock().unwrap();
        assert!(matches!(events.last(), Some(TurnEvent::Done)));
    }

    #[test]
    fn small_talk_refusal_not_retried() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![Ok(vec!["I can't fly.".into()])]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "can you fly?".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 1);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "I can't fly.");
        assert!(matches!(events.last(), Some(TurnEvent::Done)));
    }

    #[test]
    fn promise_without_call_is_retried() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Found whatsapp".into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![
                "I'll send a WhatsApp message to X saying test 3.".into()
            ]),
            Ok(vec![tc("search_tools", r#"{"query":"whatsapp"}"#)]),
            Ok(vec!["Done.".into()]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "send another one saying test 3".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3, "promise -> retry(search_tools) -> final");
        assert_eq!(
            reqs[1].user,
            refusal_retry_hint("send another one saying test 3")
        );
        assert_eq!(reqs[1].user_tool, None);
        assert_eq!(
            reqs[1].history.last().map(|t| (t.role, t.text.as_str())),
            Some((
                nova_types::LlmRole::Model,
                "I'll send a WhatsApp message to X saying test 3."
            ))
        );
        assert!(
            reqs[1].temperature <= TOOL_CALL_MAX_TEMPERATURE,
            "got temperature {}",
            reqs[1].temperature
        );
        assert_eq!(reqs[2].user_tool.as_deref(), Some("search_tools"));
        let events = listener.events.lock().unwrap();
        assert!(matches!(events.last(), Some(TurnEvent::Done)));
    }

    #[test]
    fn question_back_is_not_retried() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![Ok(vec!["Who should I send it to?".into()])]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "send another one saying test 3".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 1);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "Who should I send it to?");
        assert!(matches!(events.last(), Some(TurnEvent::Done)));
    }

    #[test]
    fn follow_up_question_refusal_is_retried() {
        let brain = TurnBrain::new();
        let read_result = "MAHENDRA's last message (19:45): Okay";
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Sent to MAHENDRA".into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: read_result.into(),
                is_error: false,
                ..Default::default()
            },
        ]);
        run_send_whatsapp_turn(&brain, &host);

        let llm_b = ScriptedLlm::new(vec![
            Ok(vec![
                "I don't have access to the conversation history.".into()
            ]),
            Ok(vec![tc("search_tools", r#"{"query":"what did he say"}"#)]),
            Ok(vec![tc("whatsapp", r#"{"action":"read"}"#)]),
        ]);
        let listener_b = Arc::new(CollectListener::default());
        let history = vec![
            chat_turn(true, "send a WhatsApp to Mahendra saying test 1"),
            chat_turn(false, "Sent to MAHENDRA"),
        ];

        brain.run_turn(
            2,
            "what did he say".into(),
            history,
            test_config(),
            &host,
            &llm_b,
            Arc::clone(&listener_b) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm_b.requests.lock().unwrap();
        assert_eq!(
            reqs.len(),
            4,
            "refusal -> retry(search) -> whatsapp read -> one more look, cut at its text"
        );
        assert_eq!(reqs[1].user, refusal_retry_hint("what did he say"));
        assert!(
            reqs[2].user.starts_with("Call whatsapp("),
            "{}",
            reqs[2].user
        );
        assert_eq!(reqs[1].user_tool, None);
        assert!(
            reqs[1].temperature <= TOOL_CALL_MAX_TEMPERATURE,
            "got temperature {}",
            reqs[1].temperature
        );
        let events = listener_b.events.lock().unwrap();
        let text = text_of(&events);
        assert!(
            text.ends_with(read_result),
            "expected read result at end of reply, got: {text:?}"
        );
        assert!(matches!(events.last(), Some(TurnEvent::Done)));
    }

    #[test]
    fn follow_up_without_recall_not_retried() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![Ok(vec![
            "I don't have access to the conversation history.".into(),
        ])]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "what did he say".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 1);
        let events = listener.events.lock().unwrap();
        assert_eq!(
            text_of(&events),
            "I don't have access to the conversation history."
        );
        assert!(matches!(events.last(), Some(TurnEvent::Done)));
    }

    #[test]
    fn retried_refusal_is_not_in_the_reply() {
        let brain = TurnBrain::new();
        let read_result = "MAHENDRA's last message (19:45): Okay";
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Sent to MAHENDRA".into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: read_result.into(),
                is_error: false,
                ..Default::default()
            },
        ]);
        run_send_whatsapp_turn(&brain, &host);

        let llm_b = ScriptedLlm::new(vec![
            Ok(vec![
                "I don't have access ".into(),
                "to the conversation history.".into(),
            ]),
            Ok(vec![tc("whatsapp", r#"{"action":"read"}"#)]),
        ]);
        let listener_b = Arc::new(CollectListener::default());
        let history = vec![
            chat_turn(true, "send a WhatsApp to Mahendra saying test 1"),
            chat_turn(false, "Sent to MAHENDRA"),
        ];

        brain.run_turn(
            2,
            "what did he say".into(),
            history,
            test_config(),
            &host,
            &llm_b,
            Arc::clone(&listener_b) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener_b.events.lock().unwrap();
        assert_eq!(text_of(&events), read_result);
        assert!(matches!(events.last(), Some(TurnEvent::Done)));
    }

    #[test]
    fn unretried_text_is_still_shown() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![Ok(vec!["Hel".into(), "lo!".into()])]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "hello".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener.events.lock().unwrap();
        let deltas: Vec<&str> = events
            .iter()
            .filter_map(|e| match e {
                TurnEvent::TextDelta { text } => Some(text.as_str()),
                _ => None,
            })
            .collect();
        assert_eq!(deltas, vec!["Hel", "lo!"]);
        assert!(matches!(events.last(), Some(TurnEvent::Done)));
    }

    #[test]
    fn recall_survives_a_retried_turn() {
        let brain = TurnBrain::new();
        let read_result = "MAHENDRA's last message (19:45): Okay";
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Sent to MAHENDRA".into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: read_result.into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: read_result.into(),
                is_error: false,
                ..Default::default()
            },
        ]);
        run_send_whatsapp_turn(&brain, &host);

        let llm_b = ScriptedLlm::new(vec![
            Ok(vec![
                "I don't know what Mahendra said, as I don't have access to his messages.".into(),
            ]),
            Ok(vec![tc("search_tools", r#"{"query":"he say"}"#)]),
            Ok(vec![tc("whatsapp", r#"{"action":"read"}"#)]),
        ]);
        let listener_b = Arc::new(CollectListener::default());
        let mut history = vec![
            chat_turn(true, "send a WhatsApp to Mahendra saying test 1"),
            chat_turn(false, "Sent to MAHENDRA"),
        ];

        brain.run_turn(
            2,
            "what did he say".into(),
            history.clone(),
            test_config(),
            &host,
            &llm_b,
            Arc::clone(&listener_b) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reply_b = text_of(&listener_b.events.lock().unwrap());
        history.push(chat_turn(true, "what did he say"));
        history.push(chat_turn(false, &reply_b));

        let llm_c = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"summarize chat"}"#)]),
            Ok(vec![tc("whatsapp", r#"{"action":"summarize"}"#)]),
            Ok(vec!["Mahendra replied okay.".into()]),
        ]);
        let listener_c = Arc::new(CollectListener::default());

        brain.run_turn(
            3,
            "summarize that chat".into(),
            history,
            test_config(),
            &host,
            &llm_c,
            Arc::clone(&listener_c) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs_c = llm_c.requests.lock().unwrap();
        assert!(reqs_c[0]
            .history
            .iter()
            .any(|t| t.tool.as_deref() == Some("whatsapp")));
        assert!(
            reqs_c[1].user.starts_with("Call whatsapp("),
            "{}",
            reqs_c[1].user
        );
        assert_eq!(
            text_of(&listener_c.events.lock().unwrap()),
            "Mahendra replied okay."
        );
    }

    #[test]
    fn summarize_follow_up_retry_searches_with_whatsapp_first() {
        let brain = TurnBrain::new();
        let full =
            "MAHENDRA's last message (19:45): Okay\nNewest first:\n1. MAHENDRA (19:45): Okay";
        let host = FakeHost::new(vec![
            ToolResult {
                text: full.into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: full.into(),
                is_error: false,
                ..Default::default()
            },
        ]);
        let llm_a = ScriptedLlm::new(vec![Ok(vec![tc(
            "whatsapp",
            r#"{"action":"read","contact":"Mahendra"}"#,
        )])]);
        brain.run_turn(
            1,
            "read Mahendra's chat".into(),
            vec![],
            test_config(),
            &host,
            &llm_a,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );

        let llm_b = ScriptedLlm::new(vec![
            Ok(vec!["He asked you to call back.".into()]),
            Ok(vec![tc("search_tools", r#"{"query":"summarize chat"}"#)]),
            Ok(vec![tc("whatsapp", r#"{"action":"summarize"}"#)]),
            Ok(vec!["Mahendra replied okay.".into()]),
        ]);
        let listener_b = Arc::new(CollectListener::default());
        let history = vec![
            chat_turn(true, "read Mahendra's chat"),
            chat_turn(false, full),
        ];

        brain.run_turn(
            2,
            "summarize that chat".into(),
            history,
            test_config(),
            &host,
            &llm_b,
            Arc::clone(&listener_b) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm_b.requests.lock().unwrap();
        assert_eq!(
            reqs.len(),
            5,
            "plain summary -> retry -> search -> clean summarize"
        );
        assert_eq!(reqs[1].user, refusal_retry_hint("summarize that chat"));
        assert!(
            reqs[2].user.starts_with("Call whatsapp("),
            "{}",
            reqs[2].user
        );
        assert_eq!(reqs[1].user_tool, None);
        assert!(
            reqs[1].temperature <= TOOL_CALL_MAX_TEMPERATURE,
            "got temperature {}",
            reqs[1].temperature
        );
        let events = listener_b.events.lock().unwrap();
        assert!(matches!(events.last(), Some(TurnEvent::Done)));
    }

    #[test]
    fn whatsapp_send_result_is_final() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Sent to Test Friend: \"hi\".".into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "whatsapp",
                r#"{"action":"send","contact":"Test Friend","text":"hi"}"#,
            )]),
            Ok(vec!["Should not be called.".into()]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "send hi to Test Friend on WhatsApp".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "Sent to Test Friend: \"hi\".");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn whatsapp_blank_contact_is_dropped_before_validation() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Sent to Test Friend: \"hi\".".into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "whatsapp",
                r#"{"action":"send","contact":"  ","text":"hi"}"#,
            )]),
            Ok(vec!["Should not be called.".into()]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "send another one".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let calls = host.step_calls.lock().unwrap();
        assert_eq!(calls.len(), 1);
        assert!(!calls[0].0.args.contains_key("contact"));
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "Sent to Test Friend: \"hi\".");
    }

    #[test]
    fn whatsapp_read_result_is_final() {
        let brain = TurnBrain::new();
        let result = "Test Friend's last message (10:00): Hey there\nNewest first:\n1. Test Friend (10:00): Hey there";
        let host = FakeHost::new(vec![ToolResult {
            text: result.into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "whatsapp",
                r#"{"action":"read","contact":"Test Friend"}"#,
            )]),
            Ok(vec!["Should not be called.".into()]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "what did Test Friend say".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), result);
        assert!(events.contains(&TurnEvent::ReplyTainted));
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn whatsapp_summarize_uses_a_clean_call() {
        let brain = TurnBrain::new();
        let messages = "Test Friend's last message (10:05): See you at 5\nNewest first:\n1. Test Friend (10:05): See you at 5";
        let host = FakeHost::new(vec![ToolResult {
            text: messages.into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "whatsapp",
                r#"{"action":"summarize","contact":"Test Friend"}"#,
            )]),
            Ok(vec!["Test Friend confirmed meeting at 5.".into()]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "summarize Test Friend's chat".into(),
            vec![chat_turn(true, "old turn"), chat_turn(false, "old reply")],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3);
        let clean = &reqs[1];
        assert!(clean.tools.is_empty(), "summarize call must have no tools");
        assert!(
            clean.history.is_empty(),
            "summarize call must have no history"
        );
        assert_eq!(clean.user, messages);
        assert!((clean.temperature - 0.3).abs() < 1e-6);
        assert_eq!(clean.max_tokens, 160);
        assert_eq!(
            clean.system.as_deref(),
            Some("Summarize this WhatsApp chat for the user in two or three short sentences. \"You\" is the user. Use only these messages.")
        );
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "Test Friend confirmed meeting at 5.");
        assert!(events.contains(&TurnEvent::ReplyTainted));
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn whatsapp_error_goes_back_to_model() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "WhatsApp isn't installed.".into(),
            is_error: true,
            ..Default::default()
        }]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "whatsapp",
                r#"{"action":"read","contact":"Test Friend"}"#,
            )]),
            Ok(vec!["WhatsApp isn't installed on this phone.".into()]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "read Test Friend's WhatsApp".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        assert!(reqs[1].user.contains("Error: WhatsApp isn't installed."));
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "WhatsApp isn't installed on this phone.");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    fn run_whatsapp_send(input: &str, contact: &str) -> (Option<String>, Vec<String>) {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Sent.".into(),
            is_error: false,
            ..Default::default()
        }]);
        let args = format!(r#"{{"action":"send","contact":"{contact}","text":"hi"}}"#);
        let llm = ScriptedLlm::new(vec![Ok(vec![tc("whatsapp", &args)])]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            input.into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let calls = host.step_calls.lock().unwrap();
        assert_eq!(calls.len(), 1);
        let got_contact = calls[0].0.args.get("contact").cloned();
        let traces = host.traces.lock().unwrap().clone();
        (got_contact, traces)
    }

    #[test]
    fn contact_not_in_input_is_dropped() {
        let (contact, traces) = run_whatsapp_send("send another one saying test 2", "Mahi");
        assert_eq!(contact, None);
        assert!(
            traces.iter().any(|t| t == "turn=1 contact_dropped=Mahi"),
            "expected contact_dropped trace, got: {traces:?}"
        );
    }

    #[test]
    fn contact_in_input_is_kept() {
        let (contact, traces) = run_whatsapp_send(
            "send a WhatsApp to Mahendra Baghel saying hi",
            "Mahendra Baghel",
        );
        assert_eq!(contact.as_deref(), Some("Mahendra Baghel"));
        assert!(!traces.iter().any(|t| t.contains("contact_dropped")));
    }

    #[test]
    fn partial_name_is_kept() {
        let (contact, traces) = run_whatsapp_send("message mahendra saying hi", "Mahendra Baghel");
        assert_eq!(contact.as_deref(), Some("Mahendra Baghel"));
        assert!(!traces.iter().any(|t| t.contains("contact_dropped")));
    }

    #[test]
    fn number_in_input_is_kept() {
        let (contact, traces) = run_whatsapp_send("send hi to 9424786497", "+91 94247 86497");
        assert_eq!(contact.as_deref(), Some("+91 94247 86497"));
        assert!(!traces.iter().any(|t| t.contains("contact_dropped")));
    }

    #[test]
    fn turn_after_search_with_no_answer_says_something() {
        // Case 1: "Hi" held on an action request, dropped on retry, then search_tools, then empty replies.
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec!["Hi".into()]),
            Ok(vec![tc("search_tools", r#"{"query":"search tools"}"#)]),
            Ok(vec!["".into()]),
            Ok(vec!["".into()]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "send a message".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener.events.lock().unwrap();
        assert_eq!(events.last(), Some(&TurnEvent::Done));
        assert!(
            !text_of(&events).trim().is_empty(),
            "held Hi -> search_tools -> empty must still say something, got: {:?}",
            *events
        );

        // Case 2: "Hi" shown with search_tools in the same round, then empty replies.
        let llm2 = ScriptedLlm::new(vec![
            Ok(vec![
                "Hi".into(),
                tc("search_tools", r#"{"query":"search tools"}"#),
            ]),
            Ok(vec!["".into()]),
            Ok(vec!["".into()]),
        ]);
        let listener2 = Arc::new(CollectListener::default());

        brain.run_turn(
            2,
            "hi".into(),
            vec![],
            test_config(),
            &host,
            &llm2,
            Arc::clone(&listener2) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events2 = listener2.events.lock().unwrap();
        assert_eq!(events2.last(), Some(&TurnEvent::Done));
        assert!(
            !text_of(&events2).trim().is_empty(),
            "shown Hi + search_tools -> empty must still say something, got: {:?}",
            *events2
        );

        // Case 3: direct empty Done (e.g. a final tool returns empty text) still says COULDNT.
        let host3 = FakeHost::new(vec![ToolResult {
            text: "".into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm3 = ScriptedLlm::new(vec![Ok(vec![tc("whatsapp", r#"{"action":"read"}"#)])]);
        let listener3 = Arc::new(CollectListener::default());

        brain.run_turn(
            3,
            "read my WhatsApp".into(),
            vec![],
            test_config(),
            &host3,
            &llm3,
            Arc::clone(&listener3) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events3 = listener3.events.lock().unwrap();
        assert_eq!(events3.last(), Some(&TurnEvent::Done));
        assert_eq!(text_of(&events3), COULDNT);
    }

    #[test]
    fn stats_sum_all_rounds() {
        use nova_types::GenStats;
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"timer"}"#)]),
            Ok(vec![tc("clock", r#"{"action":"timer","seconds":60}"#)]),
            Ok(vec!["Timer set for 1 minute.".into()]),
        ])
        .with_stats(vec![
            Some(GenStats {
                prompt_tokens: 100,
                reused_tokens: 40,
                prefill_ms: 300,
                out_tokens: 10,
                decode_ms: 500,
            }),
            Some(GenStats {
                prompt_tokens: 120,
                reused_tokens: 100,
                prefill_ms: 150,
                out_tokens: 20,
                decode_ms: 1_000,
            }),
            Some(GenStats {
                prompt_tokens: 150,
                reused_tokens: 120,
                prefill_ms: 200,
                out_tokens: 30,
                decode_ms: 1_500,
            }),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Timer started".into(),
            is_error: false,
            ..Default::default()
        }]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "set a timer for 1 minute".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener.events.lock().unwrap();
        assert_eq!(events.last(), Some(&TurnEvent::Done));
        let stats_events: Vec<_> = events
            .iter()
            .filter_map(|e| match e {
                TurnEvent::Stats { stats } => Some(*stats),
                _ => None,
            })
            .collect();
        assert_eq!(stats_events.len(), 1);
        let s = stats_events[0];
        assert_eq!(s.rounds, 3);
        assert_eq!(s.prompt_tokens, 370);
        assert_eq!(s.reused_tokens, 260);
        assert_eq!(s.prefill_ms, 650);
        assert_eq!(s.out_tokens, 60);
        assert_eq!(s.decode_ms, 3_000);
        assert_eq!(s.total_ms(), 3_650);
        assert!(matches!(
            events.get(events.len() - 2),
            Some(TurnEvent::Stats { .. })
        ));
    }

    #[test]
    fn hosted_turn_has_no_stats() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec!["Hello from hosted.".into()])]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "hi".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener.events.lock().unwrap();
        assert_eq!(events.last(), Some(&TurnEvent::Done));
        assert!(!events.iter().any(|e| matches!(e, TurnEvent::Stats { .. })));
    }

    #[test]
    fn failed_turn_has_no_stats() {
        use nova_types::GenStats;
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("device_info", r#"{}"#)]),
            Err(LlmError::OutOfMemory),
        ])
        .with_stats(vec![
            Some(GenStats {
                prompt_tokens: 50,
                reused_tokens: 0,
                prefill_ms: 100,
                out_tokens: 12,
                decode_ms: 400,
            }),
            None,
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Battery 80%".into(),
            is_error: false,
            ..Default::default()
        }]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "battery".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let events = listener.events.lock().unwrap();
        assert!(matches!(events.last(), Some(TurnEvent::Failed { .. })));
        assert!(!events.iter().any(|e| matches!(e, TurnEvent::Stats { .. })));
    }

    #[test]
    fn pick_retry_tool_prefers_named_tool_else_first_non_helper() {
        assert_eq!(
            super::loop_::pick_retry_tool(
                &[
                    "search_tools",
                    "get_time",
                    "display_sound",
                    "youtube",
                    "skill_read"
                ],
                "search for rain sounds on YouTube",
            ),
            Some("youtube")
        );
        assert_eq!(
            super::loop_::pick_retry_tool(
                &[
                    "search_tools",
                    "get_time",
                    "display_sound",
                    "youtube",
                    "skill_read"
                ],
                "turn it up",
            ),
            Some("display_sound")
        );
        assert_eq!(
            super::loop_::pick_retry_tool(&["search_tools", "get_time", "skill_read"], "hi"),
            None
        );
    }

    #[test]
    fn refusal_after_search_tools_retries_once_naming_the_found_tool() {
        let brain = TurnBrain::new();
        let search_result = "1. Rain Sounds 10 Hours";
        let host = FakeHost::new(vec![ToolResult {
            text: search_result.into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "search_tools",
                r#"{"query":"rain sounds youtube"}"#,
            )]),
            Ok(vec![
                "I cannot search YouTube directly from this phone.".into()
            ]),
            Ok(vec![tc(
                "youtube",
                r#"{"action":"search","query":"rain sounds","index":"1"}"#,
            )]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "search for rain sounds on youtube".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(
            reqs.len(),
            3,
            "search_tools -> refusal -> retry(youtube call)"
        );
        assert_eq!(
            reqs[2].user,
            found_tool_retry_hint("youtube", "search for rain sounds on youtube")
        );
        assert_eq!(reqs[2].user_tool, None);
        assert!(reqs[2].temperature <= TOOL_CALL_MAX_TEMPERATURE);
        let calls = host.step_calls.lock().unwrap();
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].0.tool, "youtube");
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), search_result);
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn refusal_after_search_tools_retries_only_once() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "search_tools",
                r#"{"query":"rain sounds youtube"}"#,
            )]),
            Ok(vec![
                "I cannot search YouTube directly from this phone.".into()
            ]),
            Ok(vec!["I still cannot search YouTube.".into()]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "search for rain sounds on youtube".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3, "search_tools -> refusal -> single retry");
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "I still cannot search YouTube.");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn question_after_search_tools_is_not_retried() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "search_tools",
                r#"{"query":"rain sounds youtube"}"#,
            )]),
            Ok(vec!["Which rain video should I play?".into()]),
        ]);
        let listener = Arc::new(CollectListener::default());

        brain.run_turn(
            1,
            "search for rain sounds on youtube".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2, "search_tools -> question (no retry)");
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "Which rain video should I play?");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    const MISSED: &str = "WhatsApp: 2 from Mom\nGmail: 1 from Bob";

    fn lt(role: LlmRole, text: &str, tool: Option<&str>) -> LlmTurn {
        LlmTurn {
            role,
            text: text.to_string(),
            tool: tool.map(str::to_string),
        }
    }

    /// Runs turn 1 (notifications summary), turn 2 (search_tools + set_timer) and turn 3 ("hi")
    /// on one brain, returning each turn's recorded requests.
    fn three_tool_turns() -> (Vec<LlmRequest>, Vec<LlmRequest>, Vec<LlmRequest>) {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![
            ToolResult {
                text: MISSED.into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: "Timer set".into(),
                is_error: false,
                ..Default::default()
            },
        ]);
        let mut cfg = test_config();
        cfg.skills = vec![alarms_timers_skill()];
        let run = |id: i64, input: &str, history: Vec<ChatTurn>, llm: &ScriptedLlm| {
            brain.run_turn(
                id,
                input.into(),
                history,
                cfg.clone(),
                &host,
                llm,
                Arc::new(CollectListener::default()),
                Arc::new(AtomicBool::new(false)),
            );
        };
        let llm1 = ScriptedLlm::new(vec![Ok(vec![tc(
            "notifications",
            r#"{"action":"summary"}"#,
        )])]);
        run(1, "what did I miss", vec![], &llm1);
        let llm2 = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"timer"}"#)]),
            Ok(vec![tc("clock", r#"{"action":"timer","seconds":"300"}"#)]),
            Ok(vec!["Timer set for 5 minutes.".into()]),
        ]);
        let h2 = vec![chat_turn(true, "what did I miss"), chat_turn(false, MISSED)];
        run(2, "set a timer for 5 minutes", h2.clone(), &llm2);
        let llm3 = ScriptedLlm::new(vec![Ok(vec!["Hello!".into()])]);
        let mut h3 = h2;
        h3.push(chat_turn(true, "set a timer for 5 minutes"));
        h3.push(chat_turn(false, "Timer set for 5 minutes."));
        run(3, "hi", h3, &llm3);
        let take = |l: &ScriptedLlm| l.requests.lock().unwrap().clone();
        (take(&llm1), take(&llm2), take(&llm3))
    }

    #[test]
    fn past_tool_turns_reach_the_model_as_plain_chat() {
        let (_, _, r3) = three_tool_turns();
        let h = &r3[0].history;
        assert_eq!(h.len(), 8, "{h:#?}");
        assert_eq!(h[0], lt(LlmRole::User, "what did I miss", None));
        assert_eq!(h[1].role, LlmRole::Model);
        assert!(h[1].text.contains("\"notifications\""));
        assert_eq!(h[2], lt(LlmRole::User, MISSED, Some("notifications")));
        assert_eq!(h[3], lt(LlmRole::Model, MISSED, None));
        assert_eq!(h[4], lt(LlmRole::User, "set a timer for 5 minutes", None));
        assert_eq!(h[5].role, LlmRole::Model);
        assert!(h[5].text.contains("\"clock\""));
        assert_eq!(h[6], lt(LlmRole::User, "Timer set", Some("clock")));
        assert_eq!(h[7], lt(LlmRole::Model, "Timer set for 5 minutes.", None));
        assert!(
            h.iter()
                .all(|t| t.tool.as_deref() != Some("search_tools")
                    && !t.text.contains("search_tools"))
        );
    }

    #[test]
    fn prompt_keeps_its_prefix() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let (_, r2, r3) = three_tool_turns();
        // Within a turn each round only adds to the prompt.
        for pair in r2.windows(2) {
            assert!(pair[1].history.starts_with(&pair[0].history));
            assert_eq!(pair[1].system, pair[0].system);
        }
        // The next turn keeps the system prompt and the history before the last turn.
        let h3 = &r3[0].history;
        assert!(h3.starts_with(&r2[0].history), "{h3:#?}");
        let tail = &h3[r2[0].history.len()..];
        assert_eq!(tail.len(), 4, "{tail:#?}");
        assert_eq!(
            tail[0],
            lt(LlmRole::User, "set a timer for 5 minutes", None)
        );
        assert_eq!(tail[1].role, LlmRole::Model);
        assert!(tail[1].text.contains("\"clock\""));
        assert_eq!(tail[2], lt(LlmRole::User, "Timer set", Some("clock")));
        assert_eq!(
            tail[3],
            lt(LlmRole::Model, "Timer set for 5 minutes.", None)
        );
        assert_eq!(r3[0].system, r2[0].system);
    }

    #[test]
    fn earlier_tools_are_not_callable_next_turn() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let _flag = CallableFlagGuard::set(true);
        let (_, r2, _) = three_tool_turns();
        assert_eq!(tool_names(&r2[0]), vec!["search_tools", "get_time"]);
        assert!(
            callable_names(&r2[0]).is_empty(),
            "{:?}",
            callable_names(&r2[0])
        );
    }

    #[test]
    fn exchange_log_drops_summarised_turns() {
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: MISSED.into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm1 = ScriptedLlm::new(vec![Ok(vec![tc(
            "notifications",
            r#"{"action":"summary"}"#,
        )])]);
        brain.run_turn(
            1,
            "what did I miss".into(),
            vec![],
            test_config(),
            &host,
            &llm1,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        assert_eq!(brain.exchanges.lock().unwrap().len(), 1);
        let llm2 = ScriptedLlm::new(vec![Ok(vec!["Hello!".into()])]);
        brain.run_turn(
            2,
            "hi".into(),
            vec![chat_turn(true, "hello"), chat_turn(false, "Hi there.")],
            test_config(),
            &host,
            &llm2,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm2.requests.lock().unwrap();
        assert!(
            reqs[0].history.iter().all(|t| t.tool.is_none()),
            "{:#?}",
            reqs[0].history
        );
        assert!(brain.exchanges.lock().unwrap().is_empty());
    }

    #[test]
    fn fit_drops_oldest_user_message_with_its_reply() {
        let turns = vec![
            lt(LlmRole::User, "send hi to Mom", None),
            lt(LlmRole::Model, "Sent.", None),
            lt(LlmRole::User, "hello", None),
            lt(LlmRole::Model, "Hi!", None),
        ];
        let req = |h: &[LlmTurn]| LlmRequest {
            system: None,
            history: h.to_vec(),
            user: "x".into(),
            max_tokens: 10,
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
        };
        // Fits everything after the first user message: its reply must not lead the history.
        let window = history::estimated_prompt_tokens(&req(&turns[1..])) + 10;
        let fitted = history::fit(turns, window, 10, req).expect("fits");
        assert_eq!(
            fitted,
            vec![
                lt(LlmRole::User, "hello", None),
                lt(LlmRole::Model, "Hi!", None)
            ]
        );
    }

    fn tool_names(r: &LlmRequest) -> Vec<&str> {
        r.tools.iter().map(|t| t.name.as_str()).collect()
    }

    /// Tools the model may call: listed ones, then callable ones.
    fn usable(r: &LlmRequest) -> Vec<&str> {
        let mut names = tool_names(r);
        names.extend(callable_names(r));
        names
    }

    fn callable_names(r: &LlmRequest) -> Vec<&str> {
        r.callable_tools.iter().map(|t| t.name.as_str()).collect()
    }

    #[test]
    fn found_tool_is_callable_not_listed() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"timer"}"#)]),
            Ok(vec![tc("clock", r#"{"action":"timer","seconds":"60"}"#)]),
            Ok(vec!["Timer set for 1 minute.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Timer set".into(),
            is_error: false,
            ..Default::default()
        }]);
        let mut cfg = test_config();
        cfg.skills = vec![alarms_timers_skill()];
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            "set a timer for 1 minute".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3);
        assert_eq!(tool_names(&reqs[1]), vec!["search_tools", "get_time"]);
        assert!(
            callable_names(&reqs[1]).contains(&"clock"),
            "{:?}",
            callable_names(&reqs[1])
        );
        assert!(reqs[1].call_only_callable);
        assert!(reqs[1].user.contains("clock"), "{}", reqs[1].user);
        let ran: Vec<String> = host
            .step_calls
            .lock()
            .unwrap()
            .iter()
            .map(|(c, _)| c.tool.clone())
            .collect();
        assert_eq!(ran, vec!["set_timer"]);
        assert_eq!(
            text_of(&listener.events.lock().unwrap()),
            "Timer set for 1 minute."
        );
    }

    #[test]
    fn tool_list_is_the_same_every_round_and_turn() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let zebra = Skill {
            id: "zebra_guide".into(),
            name: "Zebra guide".into(),
            description: "Zebra steps.".into(),
            tools: vec!["device_info".into(), "clock".into()],
            body: "1. Call device_info.".into(),
            pickable: false,
            hint: None,
            actions: Vec::new(),
        };
        let mut cfg = test_config();
        cfg.skills = vec![alarms_timers_skill(), zebra];
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Timer set".into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: "Timer set".into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: "1. Call device_info.".into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: "Wi-Fi on".into(),
                is_error: false,
                ..Default::default()
            },
        ]);
        let run = |id: i64, input: &str, history: Vec<ChatTurn>, llm: &ScriptedLlm| {
            brain.run_turn(
                id,
                input.into(),
                history,
                cfg.clone(),
                &host,
                llm,
                Arc::new(CollectListener::default()),
                Arc::new(AtomicBool::new(false)),
            );
        };
        // Turn 1: search, then the found tool.
        let llm1 = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"timer"}"#)]),
            Ok(vec![tc("clock", r#"{"action":"timer","seconds":"60"}"#)]),
            Ok(vec!["Timer set for 1 minute.".into()]),
        ]);
        run(1, "set a timer for 1 minute", vec![], &llm1);
        // Turn 2: the same tool again, found by a new search.
        let llm2 = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"timer"}"#)]),
            Ok(vec![tc("clock", r#"{"action":"timer","seconds":"120"}"#)]),
            Ok(vec!["Timer set for 2 minutes.".into()]),
        ]);
        let mut h = vec![
            chat_turn(true, "set a timer for 1 minute"),
            chat_turn(false, "Timer set for 1 minute."),
        ];
        run(2, "another for 2 minutes", h.clone(), &llm2);
        // Turn 3: a skill read, then the skill's tool.
        let llm3 = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"zebra"}"#)]),
            Ok(vec![tc("skill_read", r#"{"id":"zebra_guide"}"#)]),
            Ok(vec![tc("device_info", r#"{}"#)]),
            Ok(vec!["Wi-Fi is on.".into()]),
        ]);
        h.push(chat_turn(true, "another for 2 minutes"));
        h.push(chat_turn(false, "Timer set for 2 minutes."));
        run(3, "do the zebra", h, &llm3);

        let ran: Vec<String> = host
            .step_calls
            .lock()
            .unwrap()
            .iter()
            .map(|(c, _)| c.tool.clone())
            .collect();
        assert_eq!(
            ran,
            vec!["set_timer", "set_timer", "skill_read", "device_info"]
        );
        let reqs: Vec<LlmRequest> = [&llm1, &llm2, &llm3]
            .iter()
            .flat_map(|l| l.requests.lock().unwrap().clone())
            .collect();
        assert_eq!(reqs.len(), 10);
        for (i, r) in reqs.iter().enumerate() {
            assert_eq!(
                tool_names(r),
                vec!["search_tools", "get_time"],
                "request {i}"
            );
            assert_eq!(
                r.system, reqs[0].system,
                "request {i}: system prompt changed"
            );
        }
        // Turn 2 starts with nothing from turn 1 callable; its search makes clock callable.
        assert!(
            callable_names(&reqs[3]).is_empty(),
            "{:?}",
            callable_names(&reqs[3])
        );
        assert!(
            callable_names(&reqs[4]).contains(&"clock"),
            "{:?}",
            callable_names(&reqs[4])
        );
        assert!(
            callable_names(&reqs[8]).contains(&"device_info"),
            "{:?}",
            callable_names(&reqs[8])
        );
    }

    #[test]
    fn skill_call_lines_are_never_cut() {
        let skills = all_shipped_skills();
        for id in ["messaging", "whatsapp"] {
            let skill = skills
                .iter()
                .find(|s| s.id == id)
                .expect("shipped skill")
                .clone();
            assert!(
                skill.body.chars().count() > 800,
                "{id}: body too short to test the cap"
            );
            let mut cfg = test_config();
            cfg.skills = skills.clone();
            let brain = TurnBrain::new();
            let llm = ScriptedLlm::new(vec![
                Ok(vec![tc("skill_read", &format!(r#"{{"id":"{id}"}}"#))]),
                Ok(vec!["Done.".into()]),
            ]);
            let host = FakeHost::new(vec![ToolResult {
                text: skill.body.clone(),
                is_error: false,
                ..Default::default()
            }]);
            brain.run_turn(
                1,
                "do it".into(),
                vec![],
                cfg,
                &host,
                &llm,
                Arc::new(CollectListener::default()),
                Arc::new(AtomicBool::new(false)),
            );
            let reqs = llm.requests.lock().unwrap();
            assert_eq!(reqs.len(), 2, "{id}");
            let fed = &reqs[1].user;
            let callable = callable_names(&reqs[1]);
            for tool in &skill.tools {
                assert!(
                    callable.contains(&tool.as_str()),
                    "{id}: {tool} not callable: {callable:?}"
                );
            }
            for spec in &reqs[1].callable_tools {
                let line = crate::search_tools::format_tool_line(spec);
                assert!(
                    fed.lines().any(|l| l == line),
                    "{id}: call line for {} missing or cut:\n{fed}",
                    spec.name
                );
            }
            let first_line = skill.body.lines().next().unwrap_or("");
            assert!(fed.starts_with(first_line), "{id}: {fed}");
        }
    }

    #[test]
    fn search_tools_trace_includes_why_after_existing_prefix() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("search_tools", r#"{"query":"screen brightness"}"#)]),
            Ok(vec!["Done.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let mut cfg = test_config();
        cfg.specs = crate::tool_specs::model_specs();
        cfg.skills = all_shipped_skills();
        brain.run_turn(
            5,
            "make it brighter".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let traces = host.traces.lock().unwrap().clone();
        let line = traces
            .iter()
            .find(|t| t.contains("search_tools="))
            .expect("search_tools trace line");
        let expected_prefix =
            "turn=5 search_tools=\"screen brightness\" tools=search_tools,get_time callable=display_sound";
        assert!(line.starts_with(expected_prefix), "{line}");
        assert_eq!(
            line,
            "turn=5 search_tools=\"screen brightness\" tools=search_tools,get_time callable=display_sound rule=best_match ranked=display_sound:6.89,read_screen:2.98,youtube:1.80,files:1.53 ratio=2.31"
        );
    }

    #[test]
    fn repeated_identical_call_runs_once_and_skips_rerun() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("device_info", r#"{}"#)]),
            Ok(vec![tc("device_info", r#"{}"#)]),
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
            cancel,
        );

        assert_eq!(host.step_calls.lock().unwrap().len(), 1);
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3);
        assert_eq!(reqs[1].user, "Battery 80%");
        assert!(reqs[2].user.starts_with("Already done"), "{}", reqs[2].user);
        assert!(reqs[2].user.contains("Battery 80%"), "{}", reqs[2].user);
        assert!(host
            .traces
            .lock()
            .unwrap()
            .iter()
            .any(|t| t.starts_with("turn=1 result=Already done")));
        assert_eq!(text_of(&listener.events.lock().unwrap()), "Battery is 80%.");
    }

    #[test]
    fn repeated_call_then_other_tool_finishes() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("get_time", r#"{}"#)]),
            Ok(vec![tc("get_time", r#"{}"#)]),
            Ok(vec![tc("search_tools", r#"{"query":"battery level"}"#)]),
            Ok(vec!["It is 09:30 and battery info is ready.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            2,
            "What time is it and what is my battery level".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            cancel,
        );

        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 4);
        assert!(reqs[1].user.starts_with("It is "), "{}", reqs[1].user);
        assert!(reqs[2].user.starts_with("Already done"), "{}", reqs[2].user);
        assert!(reqs[2].user.contains(&reqs[1].user), "{}", reqs[2].user);
        assert_eq!(reqs[3].user_tool.as_deref(), Some("search_tools"));
        assert!(
            !reqs[3].user.starts_with("Already done"),
            "{}",
            reqs[3].user
        );
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "It is 09:30 and battery info is ready.");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    /// Phone, 2026-12-24: get_time, get_time, search_tools, phone_settings must still fit in
    /// MAX_TOOL_ROUNDS, because the first skipped repeat gives its round back.
    #[test]
    fn first_repeat_gives_its_round_back() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("get_time", r#"{}"#)]),
            Ok(vec![tc("get_time", r#"{}"#)]),
            Ok(vec![tc("device_info", r#"{}"#)]),
            Ok(vec![tc("search_tools", r#"{"query":"battery level"}"#)]),
            Ok(vec!["It is 09:30 and the battery is 79%.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            2,
            "What time is it and what is my battery level".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            cancel,
        );

        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "It is 09:30 and the battery is 79%.");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn non_consecutive_identical_call_runs_twice() {
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("device_info", r#"{}"#)]),
            Ok(vec![tc("get_time", r#"{}"#)]),
            Ok(vec![tc("device_info", r#"{}"#)]),
            Ok(vec!["Battery is 79%.".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Battery 80%".into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: "Battery 79%".into(),
                is_error: false,
                ..Default::default()
            },
        ]);
        let listener = Arc::new(CollectListener::default());
        let cancel = Arc::new(AtomicBool::new(false));

        brain.run_turn(
            3,
            "check battery, time, and battery again".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            cancel,
        );

        assert_eq!(host.step_calls.lock().unwrap().len(), 2);
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 4);
        assert_eq!(reqs[1].user, "Battery 80%");
        assert!(reqs[2].user.starts_with("It is "), "{}", reqs[2].user);
        assert_eq!(reqs[3].user, "Battery 79%");
    }

    struct RouterModeGuard;
    impl RouterModeGuard {
        fn set(mode: super::loop_::RouterMode) -> Self {
            super::loop_::set_router_mode_for_test(Some(mode));
            Self
        }
    }
    impl Drop for RouterModeGuard {
        fn drop(&mut self) {
            super::loop_::set_router_mode_for_test(None);
        }
    }

    #[test]
    fn router_injects_exchange_traces_and_preserves_system_and_policy() {
        let brain = TurnBrain::new();
        let input = "turn off bluetooth";
        let host_off = FakeHost::new(vec![]);
        let llm_off = ScriptedLlm::new(vec![Ok(vec!["Done.".into()])]);
        {
            let _off = RouterModeGuard::set(super::loop_::RouterMode::Off);
            brain.run_turn(
                1,
                input.into(),
                vec![],
                test_config(),
                &host_off,
                &llm_off,
                Arc::new(CollectListener::default()),
                Arc::new(AtomicBool::new(false)),
            );
        }
        let off_req = llm_off.requests.lock().unwrap()[0].clone();
        assert!(off_req.callable_tools.is_empty());
        assert_eq!(off_req.user, input);
        assert_eq!(off_req.user_tool, None);

        // Default Exchange mode injects search_tools call/result, makes toggle callable, keeps
        // system prompt identical, traces router picks, and still asks policy confirmation.
        let host_ex = FakeHost::new(vec![]);
        let llm_ex = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "toggle",
                r#"{"setting":"bluetooth","on":"false"}"#,
            )]),
            Ok(vec!["Bluetooth is off.".into()]),
        ]);
        {
            let _ex = RouterModeGuard::set(super::loop_::RouterMode::Exchange);
            brain.run_turn(
                7,
                input.into(),
                vec![],
                test_config(),
                &host_ex,
                &llm_ex,
                Arc::new(CollectListener::default()),
                Arc::new(AtomicBool::new(false)),
            );
        }
        let ex_reqs = llm_ex.requests.lock().unwrap().clone();
        assert_eq!(ex_reqs[0].system, off_req.system);
        assert_eq!(tool_names(&ex_reqs[0]), vec!["search_tools", "get_time"]);
        assert!(callable_names(&ex_reqs[0]).contains(&"toggle"));
        assert_eq!(ex_reqs[0].user_tool.as_deref(), Some("search_tools"));
        assert!(
            ex_reqs[0].user.contains("Call toggle("),
            "{}",
            ex_reqs[0].user
        );
        assert_eq!(ex_reqs[0].history.len(), 2);
        assert_eq!(ex_reqs[0].history[0].text, input);
        assert!(ex_reqs[0].history[1].text.contains("\"search_tools\""));
        assert!(ex_reqs[0].history[1].text.contains(input));
        assert!(
            host_ex
                .traces
                .lock()
                .unwrap()
                .iter()
                .any(|t| t.starts_with("turn=7 router=") && t.contains("toggle")),
            "traces: {:?}",
            host_ex.traces.lock().unwrap()
        );
        let steps = host_ex.step_calls.lock().unwrap().clone();
        assert_eq!(steps.len(), 1);
        assert_eq!(steps[0].0.tool, "toggle");
        assert!(steps[0].1, "toggle must still require policy confirmation");
    }

    #[test]
    fn router_does_not_count_as_round_search_or_completed() {
        let _ex = RouterModeGuard::set(super::loop_::RouterMode::Exchange);
        let brain = TurnBrain::new();
        // A full MAX_TOOL_ROUNDS (3) of real actions + a real search_tools with the SAME query
        // must all run (no repeat hit, no round lost to the router).
        let input = "turn on the torch";
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "search_tools",
                &format!(r#"{{"query":"{input}"}}"#),
            )]),
            Ok(vec![tc("flashlight", r#"{"state":"on"}"#)]),
            Ok(vec![tc("notes", r#"{"action":"list"}"#)]),
            Ok(vec![tc("device_info", r#"{}"#)]),
            Ok(vec!["All three done.".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            2,
            input.into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        assert_eq!(host.step_calls.lock().unwrap().len(), MAX_TOOL_ROUNDS);
        let reqs = llm.requests.lock().unwrap();
        assert!(
            !reqs[1].user.starts_with("Already done"),
            "router search must not count as completed: {}",
            reqs[1].user
        );
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "All three done.");
    }

    #[test]
    fn router_prompt_mode_adds_tools_to_offered_without_exchange() {
        let _prompt = RouterModeGuard::set(super::loop_::RouterMode::Prompt);
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![Ok(vec!["Done.".into()])]);
        brain.run_turn(
            3,
            "turn off bluetooth".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm.requests.lock().unwrap();
        assert!(tool_names(&reqs[0]).contains(&"toggle"));
        assert!(reqs[0].callable_tools.is_empty());
        assert_eq!(reqs[0].user_tool, None);
        assert_eq!(reqs[0].user, "turn off bluetooth");
    }

    #[test]
    fn router_skips_chit_chat() {
        let _ex = RouterModeGuard::set(super::loop_::RouterMode::Exchange);
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![]);
        let llm = ScriptedLlm::new(vec![Ok(vec!["Hi!".into()])]);
        brain.run_turn(
            4,
            "hi".into(),
            vec![],
            test_config(),
            &host,
            &llm,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm.requests.lock().unwrap();
        assert!(reqs[0].callable_tools.is_empty());
        assert_eq!(reqs[0].user_tool, None);
        assert_eq!(reqs[0].user, "hi");
    }

    #[test]
    fn router_synthetic_search_not_spliced_into_next_turn_history() {
        let _ex = RouterModeGuard::set(super::loop_::RouterMode::Exchange);
        let brain = TurnBrain::new();
        let host = FakeHost::new(vec![ToolResult {
            text: "Flashlight turned on.".into(),
            is_error: false,
            ..Default::default()
        }]);
        let llm1 = ScriptedLlm::new(vec![
            Ok(vec![tc("flashlight", r#"{"state":"on"}"#)]),
            Ok(vec!["The flashlight is on.".into()]),
        ]);
        brain.run_turn(
            1,
            "turn on the torch".into(),
            vec![],
            test_config(),
            &host,
            &llm1,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let llm2 = ScriptedLlm::new(vec![
            Ok(vec![tc("flashlight", r#"{"state":"off"}"#)]),
            Ok(vec!["The flashlight is off.".into()]),
        ]);
        brain.run_turn(
            2,
            "turn off the torch".into(),
            vec![
                chat_turn(true, "turn on the torch"),
                chat_turn(false, "The flashlight is on."),
            ],
            test_config(),
            &host,
            &llm2,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let reqs2 = llm2.requests.lock().unwrap();
        // Turn 2's own input + synthetic router call sit at the tail of reqs2[0].history;
        // check only turn 1's spliced history slice.
        let past = &reqs2[0].history[..4];
        assert!(
            past.iter()
                .all(|t| t.tool.as_deref() != Some("search_tools")
                    && !t.text.contains("search_tools")),
            "turn 1 router search_tools must not appear in history: {past:#?}"
        );
        assert!(past.iter().any(|t| t.tool.as_deref() == Some("flashlight")));
        assert!(past.iter().any(|t| t.text.contains("\"flashlight\"")));
        assert_eq!(reqs2[0].history[4].text, "turn off the torch");
        assert_eq!(reqs2[0].user_tool.as_deref(), Some("search_tools"));
    }

    #[test]
    fn skill_read_refuses_pickable() {
        let mut cfg = test_config();
        cfg.skills = all_shipped_skills();
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("skill_read", r#"{"id":"rewrite"}"#)]),
            Ok(vec!["Done.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "1. Should not activate.".into(),
            is_error: false,
            ..Default::default()
        }]);
        brain.run_turn(
            1,
            "rewrite".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        assert!(
            reqs[1].user.starts_with("No skill 'rewrite'."),
            "got: {}",
            reqs[1].user
        );
        assert!(
            !reqs[1].user.contains("Should not activate."),
            "got: {}",
            reqs[1].user
        );
        assert!(host.step_calls.lock().unwrap().is_empty());
        let sys = reqs[1].system.as_deref().unwrap_or("");
        assert!(!sys.contains("Follow these steps"), "{sys}");
        assert!(!sys.contains("Skill in use:"), "{sys}");
    }

    #[test]
    fn picked_skill_in_round_one_prompt() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let mut cfg = test_config();
        cfg.skills = all_shipped_skills();
        cfg.picked_skill = Some("plan_a_trip".into());
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec!["Plan ready.".into()])]);
        let host = FakeHost::new(vec![]);
        brain.run_turn(
            7,
            "plan my day".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 1);
        let sys = reqs[0].system.as_deref().unwrap_or("");
        assert!(sys.contains("Skill in use: Plan a trip"), "{sys}");
        assert!(sys.contains("1. Use what you remember"), "{sys}");
        assert!(!sys.contains("Follow these steps"), "{sys}");
        let names: Vec<&str> = reqs[0].tools.iter().map(|t| t.name.as_str()).collect();
        for tool in ["web", "notes", "clock", "search_tools"] {
            assert!(names.contains(&tool), "missing {tool}: {names:?}");
        }
        let traces = host.traces.lock().unwrap();
        assert!(
            traces
                .iter()
                .any(|t| t.contains("picked_skill=plan_a_trip")),
            "traces: {traces:?}"
        );
    }

    #[test]
    fn picked_skill_without_tools_keeps_search() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let mut cfg = test_config();
        cfg.skills = all_shipped_skills();
        cfg.picked_skill = Some("rewrite".into());
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec!["Fixed text.".into()])]);
        let host = FakeHost::new(vec![]);
        brain.run_turn(
            1,
            "me goes".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm.requests.lock().unwrap();
        let sys = reqs[0].system.as_deref().unwrap_or("");
        assert!(sys.contains("Skill in use: Rewrite"), "{sys}");
        let names: Vec<&str> = reqs[0].tools.iter().map(|t| t.name.as_str()).collect();
        assert!(names.contains(&"search_tools"), "names: {names:?}");
    }

    #[test]
    fn unknown_picked_skill_is_ignored() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let prompt_for = |picked: Option<&str>| {
            let mut cfg = test_config();
            cfg.skills = all_shipped_skills();
            cfg.picked_skill = picked.map(str::to_string);
            let brain = TurnBrain::new();
            let llm = ScriptedLlm::new(vec![Ok(vec!["Hi.".into()])]);
            let host = FakeHost::new(vec![]);
            brain.run_turn(
                1,
                "hello".into(),
                vec![],
                cfg,
                &host,
                &llm,
                Arc::new(CollectListener::default()),
                Arc::new(AtomicBool::new(false)),
            );
            let reqs = llm.requests.lock().unwrap();
            let traces = host.traces.lock().unwrap().clone();
            (
                reqs[0].system.clone().unwrap_or_default(),
                reqs[0].tools.clone(),
                traces,
            )
        };
        let (base_sys, base_tools, _) = prompt_for(None);
        let (gone_sys, gone_tools, gone_traces) = prompt_for(Some("gone"));
        assert_eq!(gone_sys, base_sys);
        assert_eq!(gone_tools, base_tools);
        assert!(
            gone_traces
                .iter()
                .any(|t| t.contains("picked_skill_unknown=gone")),
            "traces: {gone_traces:?}"
        );
    }

    #[test]
    fn found_skill_id_cannot_be_picked() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let prompt_for = |picked: Option<&str>| {
            let mut cfg = test_config();
            cfg.skills = all_shipped_skills();
            cfg.picked_skill = picked.map(str::to_string);
            let brain = TurnBrain::new();
            let llm = ScriptedLlm::new(vec![Ok(vec!["Hi.".into()])]);
            let host = FakeHost::new(vec![]);
            brain.run_turn(
                1,
                "hello".into(),
                vec![],
                cfg,
                &host,
                &llm,
                Arc::new(CollectListener::default()),
                Arc::new(AtomicBool::new(false)),
            );
            let reqs = llm.requests.lock().unwrap();
            (
                reqs[0].system.clone().unwrap_or_default(),
                reqs[0].tools.clone(),
            )
        };
        let (base_sys, base_tools) = prompt_for(None);
        let (found_sys, found_tools) = prompt_for(Some("alarms_timers"));
        assert_eq!(found_sys, base_sys);
        assert_eq!(found_tools, base_tools);
    }

    #[test]
    fn picked_skill_does_not_skip_confirm() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let mut cfg = test_config();
        cfg.skills = all_shipped_skills();
        cfg.picked_skill = Some("draft_reply".into());
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "whatsapp",
                r#"{"action":"send","contact":"Rahul","text":"On my way"}"#,
            )]),
            Ok(vec!["Sent.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "Sent to Rahul.".into(),
            is_error: false,
            ..Default::default()
        }]);
        brain.run_turn(
            1,
            "send On my way to Rahul on WhatsApp".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let steps = host.step_calls.lock().unwrap();
        assert_eq!(steps.len(), 1);
        assert_eq!(steps[0].0.tool, "whatsapp");
        assert!(steps[0].1, "picked skill must not skip confirm card");
    }

    #[test]
    fn picked_skill_tight_window_still_runs() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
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
            pickable: true,
            hint: Some("Try it".into()),
            actions: Vec::new(),
        };
        let cfg = TurnConfig {
            specs: vec![big, small.clone()],
            skills: vec![skill.clone()],
            picked_skill: Some("demo".into()),
            max_tokens: 64,
            min_free_tokens: 64,
            ..Default::default()
        };
        let now = "2026-12-15T09:30";
        let small_only_tokens = estimated_prompt_tokens(&LlmRequest {
            system: Some(prompts::system(
                now,
                std::slice::from_ref(&small),
                &cfg.skills,
                &[],
                Some(&skill),
                "",
                "",
                false,
            )),
            history: Vec::new(),
            user: String::new(),
            max_tokens: cfg.max_tokens,
            stop: Vec::new(),
            temperature: 0.7,
            tools: vec![small],
            callable_tools: Vec::new(),
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: None,
            images: Vec::new(),
            thinking_tokens: 0,
        });
        let tight_window = small_only_tokens + cfg.max_tokens + cfg.min_free_tokens + 10;
        struct TightHost {
            inner: FakeHost,
            opts: LlmOptions,
        }
        impl PhoneHost for TightHost {
            fn now_local(&self) -> String {
                self.inner.now_local()
            }
            fn apps(&self) -> Vec<AppSearchItem> {
                self.inner.apps()
            }
            fn options(&self) -> LlmOptions {
                self.opts
            }
            fn model_id(&self) -> String {
                self.inner.model_id()
            }
            fn known_context(
                &self,
                input: String,
                history: Vec<ChatTurn>,
                max_facts_chars: i32,
            ) -> KnownContext {
                self.inner.known_context(input, history, max_facts_chars)
            }
            fn run_step(&self, turn_id: i64, call: ToolCall, require_confirm: bool) -> ToolResult {
                self.inner.run_step(turn_id, call, require_confirm)
            }
            fn run_screen_task(
                &self,
                turn_id: i64,
                app: String,
                goal: String,
            ) -> Option<ToolResult> {
                self.inner.run_screen_task(turn_id, app, goal)
            }
            fn after_turn(&self, input: String, history: Vec<ChatTurn>, max_turns: i32) {
                self.inner.after_turn(input, history, max_turns)
            }
            fn trace(&self, message: String) {
                self.inner.trace(message)
            }
        }
        let host = TightHost {
            inner: FakeHost::new(vec![]),
            opts: LlmOptions {
                context_tokens: tight_window,
                thinking_tokens: 0,
                ..LlmOptions::default()
            },
        };
        let llm = ScriptedLlm::new(vec![Ok(vec!["OK.".into()])]);
        let listener = Arc::new(CollectListener::default());
        let brain = TurnBrain::new();
        brain.run_turn(
            1,
            "hi".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 1);
        let names: Vec<&str> = reqs[0].tools.iter().map(|t| t.name.as_str()).collect();
        assert!(names.contains(&"small_tool"), "names: {names:?}");
        assert!(!names.contains(&"big_tool"), "names: {names:?}");
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "OK.");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    #[test]
    fn picked_skill_narrows_offered_action_enum_and_description() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let mut cfg = test_config();
        cfg.skills = all_shipped_skills();
        cfg.picked_skill = Some("plan_a_trip".into());
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![Ok(vec!["Plan ready.".into()])]);
        let host = FakeHost::new(vec![]);
        brain.run_turn(
            1,
            "plan my day".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::new(CollectListener::default()),
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm.requests.lock().unwrap();
        let enum_of = |name: &str| {
            let spec = reqs[0]
                .tools
                .iter()
                .find(|t| t.name == name)
                .unwrap_or_else(|| panic!("{name} offered"));
            let action = spec
                .params
                .iter()
                .find(|p| p.name == "action")
                .expect("action param");
            (action.enum_values.clone(), spec.description.clone())
        };
        let (web, web_desc) = enum_of("web");
        assert_eq!(web, vec!["search"]);
        assert!(web_desc.ends_with("Only: search."), "desc: {web_desc}");
        let (notes, notes_desc) = enum_of("notes");
        assert_eq!(notes, vec!["save"]);
        assert!(notes_desc.ends_with("Only: save."), "desc: {notes_desc}");
    }

    #[test]
    fn picked_skill_refuses_disallowed_action_and_continues_turn() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let mut cfg = test_config();
        cfg.skills = all_shipped_skills();
        cfg.picked_skill = Some("plan_a_trip".into());
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("notes", r#"{"action":"delete","id":"3"}"#)]),
            Ok(vec!["Morning: Shaniwar Wada".into()]),
        ]);
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            9,
            "Plan a trip in Pune".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        assert!(
            host.step_calls.lock().unwrap().is_empty(),
            "host must never receive delete_note"
        );
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        assert_eq!(
            reqs[1].user,
            "Plan a trip can only save with notes here. Answer without it."
        );
        assert_eq!(reqs[1].user_tool.as_deref(), Some("notes"));
        let traces = host.traces.lock().unwrap();
        assert!(
            traces
                .iter()
                .any(|t| t.contains("turn=9 skill_refused=notes.delete")),
            "traces: {traces:?}"
        );
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "Morning: Shaniwar Wada");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
    }

    fn plan_a_trip_loop_script(final_reply: String) -> Vec<Result<Vec<String>, LlmError>> {
        let search = |q: &str| tc("web", &format!(r#"{{"action":"search","query":"{q}"}}"#));
        vec![
            Ok(vec![tc("get_time", r#"{}"#)]),
            Ok(vec![search("things to do in pune")]),
            Ok(vec![search("best food in pune")]),
            Ok(vec![search("old forts pune")]),
            Ok(vec![tc("open_app", r#"{"app":"Maps"}"#)]),
            Ok(vec![search("pune evening")]),
            Ok(vec![search("pune markets")]),
            Ok(vec![final_reply]),
        ]
    }

    #[test]
    fn picked_skill_answers_without_tools_at_round_limit() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let mut cfg = test_config();
        cfg.skills = all_shipped_skills();
        cfg.picked_skill = Some("plan_a_trip".into());
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(plan_a_trip_loop_script("Here is your plan.".into()));
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            "Plan a trip in Pune".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), MAX_SKILL_ROUNDS + 2);
        assert!(reqs[..reqs.len() - 1].iter().all(|r| !r.tools.is_empty()));
        let last = reqs.last().unwrap();
        assert!(last.tools.is_empty());
        assert!(last.callable_tools.is_empty());
        assert!(!last.call_only_callable);
        assert!(!last.require_callable_tool);
        assert_eq!(last.system, reqs[reqs.len() - 2].system);
        assert!(
            last.user.ends_with(super::loop_::FINAL_ANSWER_NUDGE),
            "user: {}",
            last.user
        );
        let events = listener.events.lock().unwrap();
        let text = text_of(&events);
        assert_eq!(text, "Here is your plan.");
        assert!(!text.contains(TOO_MANY_STEPS), "got: {text:?}");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
        let traces = host.traces.lock().unwrap();
        assert!(
            traces.iter().any(|t| t == "turn=1 final_answer_round"),
            "traces: {traces:?}"
        );
    }

    #[test]
    fn no_picked_skill_returns_too_many_steps_at_round_limit() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let mut cfg = test_config();
        cfg.skills = all_shipped_skills();
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(plan_a_trip_loop_script("Here is your plan.".into()));
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            "Plan a trip in Pune".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), MAX_TOOL_ROUNDS + 1);
        assert!(reqs.iter().all(|r| !r.tools.is_empty()));
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), TOO_MANY_STEPS);
        assert_eq!(events.last(), Some(&TurnEvent::Done));
        let traces = host.traces.lock().unwrap();
        assert!(
            traces.iter().all(|t| !t.contains("final_answer_round")),
            "traces: {traces:?}"
        );
    }

    #[test]
    fn picked_skill_tool_call_in_final_answer_round_returns_too_many_steps() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let mut cfg = test_config();
        cfg.skills = all_shipped_skills();
        cfg.picked_skill = Some("plan_a_trip".into());
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(plan_a_trip_loop_script(tc(
            "web",
            r#"{"action":"search","query":"pune"}"#,
        )));
        let host = FakeHost::new(vec![]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            "Plan a trip in Pune".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), MAX_SKILL_ROUNDS + 2);
        let last = reqs.last().unwrap();
        assert!(last.tools.is_empty());
        assert!(last.callable_tools.is_empty());
        assert!(!last.require_callable_tool);
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), TOO_MANY_STEPS);
        assert_eq!(events.last(), Some(&TurnEvent::Done));
        let traces = host.traces.lock().unwrap();
        assert!(
            traces.iter().any(|t| t == "turn=1 final_answer_round"),
            "traces: {traces:?}"
        );
    }

    #[test]
    fn picked_skill_timed_out_step_continues_turn() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let mut cfg = test_config();
        cfg.skills = all_shipped_skills();
        cfg.picked_skill = Some("plan_a_trip".into());
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "web",
                r#"{"action":"search","query":"Tbilisi itinerary"}"#,
            )]),
            Ok(vec![tc("notes", r#"{"action":"save","text":"Trip"}"#)]),
            Ok(vec!["Day 1: Tbilisi".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Old town, sulfur baths".into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: "Timed out".into(),
                is_error: true,
                outcome: ToolOutcome::TimedOut,
                description: Some("Save note: Trip".into()),
            },
        ]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            1,
            "Plan a trip to Tbilisi".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let events = listener.events.lock().unwrap();
        let text = text_of(&events);
        assert_eq!(text, "Day 1: Tbilisi");
        assert!(!text.contains("didn't answer in time"), "got: {text:?}");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 3);
        assert_eq!(
            reqs[2].user,
            "The user did not allow this (Save note: Trip). Do not try it again. Answer from what you already have."
        );
        assert_eq!(reqs[2].user_tool.as_deref(), Some("notes"));
        let traces = host.traces.lock().unwrap();
        assert!(
            traces
                .iter()
                .any(|t| t == "turn=1 skill_declined=note outcome=timed_out"),
            "traces: {traces:?}"
        );
    }

    #[test]
    fn picked_skill_declined_step_not_retried_and_continues_turn() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let mut cfg = test_config();
        cfg.skills = all_shipped_skills();
        cfg.picked_skill = Some("plan_a_trip".into());
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc(
                "web",
                r#"{"action":"search","query":"Tbilisi itinerary"}"#,
            )]),
            Ok(vec![tc("notes", r#"{"action":"save","text":"Trip"}"#)]),
            Ok(vec![tc("notes", r#"{"action":"save","text":"Trip 2"}"#)]),
            Ok(vec!["Day 1: Tbilisi".into()]),
        ]);
        let host = FakeHost::new(vec![
            ToolResult {
                text: "Old town, sulfur baths".into(),
                is_error: false,
                ..Default::default()
            },
            ToolResult {
                text: "Declined".into(),
                is_error: true,
                outcome: ToolOutcome::Declined,
                description: None,
            },
        ]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            2,
            "Plan a trip to Tbilisi".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        let steps = host.step_calls.lock().unwrap();
        assert_eq!(
            steps.len(),
            2,
            "declined tool must not call host again: {steps:?}"
        );
        assert_eq!(steps[0].0.tool, "web_search");
        assert_eq!(steps[1].0.tool, "note");
        let events = listener.events.lock().unwrap();
        assert_eq!(text_of(&events), "Day 1: Tbilisi");
        assert_eq!(events.last(), Some(&TurnEvent::Done));
        let reqs = llm.requests.lock().unwrap();
        assert_eq!(reqs.len(), 4);
        let expected =
            "The user did not allow this (note). Do not try it again. Answer from what you already have.";
        assert_eq!(reqs[2].user, expected);
        assert_eq!(reqs[3].user, expected);
        let traces = host.traces.lock().unwrap();
        assert_eq!(
            traces
                .iter()
                .filter(|t| t.as_str() == "turn=2 skill_declined=note outcome=declined")
                .count(),
            1,
            "traces: {traces:?}"
        );
    }

    #[test]
    fn no_picked_skill_declined_step_ends_turn() {
        let _no_router = RouterModeGuard::set(super::loop_::RouterMode::Off);
        let mut cfg = test_config();
        cfg.skills = all_shipped_skills();
        let brain = TurnBrain::new();
        let llm = ScriptedLlm::new(vec![
            Ok(vec![tc("send_email", r#"{"to":"Mom","body":"hi"}"#)]),
            Ok(vec!["Should not run.".into()]),
        ]);
        let host = FakeHost::new(vec![ToolResult {
            text: "User cancelled".into(),
            is_error: true,
            outcome: ToolOutcome::Declined,
            description: Some("Email Mom: hi".into()),
        }]);
        let listener = Arc::new(CollectListener::default());
        brain.run_turn(
            3,
            "email Mom hi".into(),
            vec![],
            cfg,
            &host,
            &llm,
            Arc::clone(&listener) as Arc<dyn TurnListener>,
            Arc::new(AtomicBool::new(false)),
        );
        assert_eq!(llm.requests.lock().unwrap().len(), 1);
        let events = listener.events.lock().unwrap();
        assert_eq!(
            text_of(&events),
            "I didn't email Mom: hi: you didn't approve it."
        );
        assert_eq!(events.last(), Some(&TurnEvent::Done));
        let traces = host.traces.lock().unwrap();
        assert!(
            traces.iter().all(|t| !t.contains("skill_declined")),
            "traces: {traces:?}"
        );
    }
}

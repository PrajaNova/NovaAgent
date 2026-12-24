use std::sync::atomic::{AtomicBool, AtomicI64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Instant, SystemTime, UNIX_EPOCH};

use nova_ports::{LlmEngine, PhoneHost, TokenSink, TurnListener};
use nova_store::{SpanRecord, TraceRecord};
use nova_types::{LlmError, LlmRequest, ToolCall, ToolResult, TurnEvent};
use serde_json::json;

use crate::live::Live;
use crate::TurnSource;

fn cap_text(s: &str, cap: usize) -> String {
    if s.len() <= cap || s.chars().count() <= cap {
        return s.to_string();
    }
    if cap == 0 {
        return String::new();
    }
    let mut out: String = s.chars().take(cap - 1).collect();
    out.push('…');
    out
}

pub(crate) fn source_name(source: TurnSource) -> &'static str {
    match source {
        TurnSource::Brain => "brain",
        TurnSource::Local => "local",
        TurnSource::Voice => "voice",
        TurnSource::Bubble => "bubble",
        TurnSource::Task => "task",
    }
}

pub(crate) fn now_epoch_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

pub(crate) struct Recorder {
    start: Instant,
    started_at_ms: i64,
    key: String,
    text_cap: usize,
    live: Option<Live>,
    next_seq: AtomicI64,
    next_llm: AtomicUsize,
    spans: Mutex<Vec<SpanRecord>>,
    output: Mutex<String>,
    failed: Mutex<Option<String>>,
    tainted: AtomicBool,
}

impl Recorder {
    #[cfg(test)]
    pub(crate) fn new() -> Self {
        Self {
            start: Instant::now(),
            started_at_ms: now_epoch_ms(),
            key: String::new(),
            text_cap: usize::MAX,
            live: None,
            next_seq: AtomicI64::new(0),
            next_llm: AtomicUsize::new(1),
            spans: Mutex::new(Vec::new()),
            output: Mutex::new(String::new()),
            failed: Mutex::new(None),
            tainted: AtomicBool::new(false),
        }
    }

    pub(crate) fn start(
        turn_id: i64,
        source: &str,
        model: &str,
        input: &str,
        text_cap: usize,
        live: Option<Live>,
    ) -> Self {
        let started_at_ms = now_epoch_ms();
        let rec = Self {
            start: Instant::now(),
            started_at_ms,
            key: format!("{turn_id}-{started_at_ms}"),
            text_cap,
            live,
            next_seq: AtomicI64::new(0),
            next_llm: AtomicUsize::new(1),
            spans: Mutex::new(Vec::new()),
            output: Mutex::new(String::new()),
            failed: Mutex::new(None),
            tainted: AtomicBool::new(false),
        };
        rec.emit(json!({
            "type": "turn_start",
            "key": rec.key,
            "t": 0,
            "turn_id": turn_id,
            "source": cap_text(source, text_cap),
            "model": cap_text(model, text_cap),
            "input": cap_text(input, text_cap),
            "started_at_ms": started_at_ms,
        }));
        rec
    }

    fn emit(&self, event: serde_json::Value) {
        if let Some(live) = &self.live {
            live.send(event);
        }
    }

    fn emit_span_start(&self, seq: i64, kind: &str, name: &str, input: &str, t: i64) {
        self.emit(json!({
            "type": "span_start",
            "key": self.key,
            "t": t,
            "seq": seq,
            "kind": cap_text(kind, self.text_cap),
            "name": cap_text(name, self.text_cap),
            "input": cap_text(input, self.text_cap),
        }));
    }

    fn emit_tokens(&self, seq: i64, text: &str) {
        self.emit(json!({
            "type": "tokens",
            "key": self.key,
            "t": self.elapsed_ms(),
            "seq": seq,
            "text": cap_text(text, self.text_cap),
        }));
    }

    fn emit_span_end(&self, span: &SpanRecord) {
        self.emit(json!({
            "type": "span_end",
            "key": self.key,
            "t": self.elapsed_ms(),
            "seq": span.seq,
            "kind": cap_text(&span.kind, self.text_cap),
            "name": cap_text(&span.name, self.text_cap),
            "offset_ms": span.offset_ms,
            "duration_ms": span.duration_ms,
            "input": cap_text(&span.input, self.text_cap),
            "output": cap_text(&span.output, self.text_cap),
            "is_error": span.is_error,
        }));
    }

    fn emit_reply(&self, text: &str) {
        self.emit(json!({
            "type": "reply",
            "key": self.key,
            "t": self.elapsed_ms(),
            "text": cap_text(text, self.text_cap),
        }));
    }

    pub(crate) fn emit_turn_end(&self, trace: &TraceRecord, trace_id: Option<i64>) {
        self.emit(json!({
            "type": "turn_end",
            "key": self.key,
            "t": trace.duration_ms,
            "status": cap_text(&trace.status, self.text_cap),
            "error": trace.error.as_deref().map(|s| cap_text(s, self.text_cap)),
            "tainted": trace.tainted,
            "output": cap_text(&trace.output, self.text_cap),
            "duration_ms": trace.duration_ms,
            "trace_id": trace_id,
        }));
    }

    fn alloc_seq(&self) -> i64 {
        self.next_seq.fetch_add(1, Ordering::Relaxed)
    }

    fn alloc_llm_name(&self) -> String {
        let n = self.next_llm.fetch_add(1, Ordering::Relaxed);
        format!("llm#{n}")
    }

    fn elapsed_ms(&self) -> i64 {
        self.start.elapsed().as_millis() as i64
    }

    fn push_span(&self, span: SpanRecord) {
        self.emit_span_end(&span);
        let mut guard = match self.spans.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        guard.push(span);
    }

    pub(crate) fn finish(
        &self,
        turn_id: i64,
        source: &str,
        model: &str,
        input: &str,
        cancelled: bool,
    ) -> (TraceRecord, Vec<SpanRecord>) {
        let duration_ms = self.elapsed_ms();
        let output = match self.output.lock() {
            Ok(mut g) => std::mem::take(&mut *g),
            Err(e) => std::mem::take(&mut *e.into_inner()),
        };
        let failed = match self.failed.lock() {
            Ok(mut g) => g.take(),
            Err(e) => e.into_inner().take(),
        };
        let (status, error) = if cancelled {
            ("cancelled", None)
        } else if let Some(msg) = failed {
            ("failed", Some(msg))
        } else {
            ("ok", None)
        };
        let mut spans = match self.spans.lock() {
            Ok(mut g) => std::mem::take(&mut *g),
            Err(e) => std::mem::take(&mut *e.into_inner()),
        };
        spans.sort_by_key(|s| s.seq);
        let trace = TraceRecord {
            id: 0,
            turn_id,
            source: source.to_string(),
            model: model.to_string(),
            input: input.to_string(),
            output,
            status: status.to_string(),
            error,
            tainted: self.tainted.load(Ordering::Acquire),
            started_at_ms: self.started_at_ms,
            duration_ms,
        };
        (trace, spans)
    }
}

pub(crate) fn save_with<F>(
    trace: &TraceRecord,
    spans: &[SpanRecord],
    turn_id: i64,
    host: &dyn PhoneHost,
    insert: F,
) -> Option<i64>
where
    F: FnOnce(&TraceRecord, &[SpanRecord]) -> Result<i64, nova_store::StoreError>,
{
    match insert(trace, spans) {
        Ok(id) => Some(id),
        Err(e) => {
            host.trace(format!("turn={turn_id} trace_store_err={e}"));
            None
        }
    }
}

fn format_llm_input(req: &LlmRequest) -> String {
    let mut out = String::new();
    if let Some(sys) = &req.system {
        out.push_str(sys);
        out.push_str("\n---\n");
    }
    out.push_str(&req.user);
    out.push_str("\ntools: ");
    let names: Vec<&str> = req.tools.iter().map(|t| t.name.as_str()).collect();
    out.push_str(&names.join(","));
    out
}

fn format_tool_input(call: &ToolCall, require_confirm: bool) -> String {
    let mut out = format!("ask={require_confirm}");
    let mut keys: Vec<&String> = call.args.keys().collect();
    keys.sort();
    for k in keys {
        out.push('\n');
        out.push_str(k);
        out.push('=');
        out.push_str(&call.args[k]);
    }
    out
}

struct TeeSink {
    inner: Arc<dyn TokenSink>,
    rec: Arc<Recorder>,
    seq: i64,
    buf: Mutex<String>,
}

impl TeeSink {
    fn new(inner: Arc<dyn TokenSink>, rec: Arc<Recorder>, seq: i64) -> Self {
        Self {
            inner,
            rec,
            seq,
            buf: Mutex::new(String::new()),
        }
    }

    fn take(&self) -> String {
        match self.buf.lock() {
            Ok(mut g) => std::mem::take(&mut *g),
            Err(e) => std::mem::take(&mut *e.into_inner()),
        }
    }
}

impl TokenSink for TeeSink {
    fn on_chunk(&self, chunk: String) {
        {
            let mut guard = match self.buf.lock() {
                Ok(g) => g,
                Err(e) => e.into_inner(),
            };
            guard.push_str(&chunk);
        }
        self.rec.emit_tokens(self.seq, &chunk);
        self.inner.on_chunk(chunk);
    }

    fn on_stats(&self, stats: nova_types::GenStats) {
        self.inner.on_stats(stats);
    }

    fn wants_stop(&self) -> bool {
        self.inner.wants_stop()
    }
}

pub(crate) struct TracingLlm<'a> {
    pub(crate) inner: &'a dyn LlmEngine,
    pub(crate) rec: Arc<Recorder>,
}

impl LlmEngine for TracingLlm<'_> {
    fn await_switch(&self) {
        self.inner.await_switch();
    }

    fn is_available(&self) -> bool {
        self.inner.is_available()
    }

    fn is_ready(&self) -> bool {
        self.inner.is_ready()
    }

    fn request_reload(&self) {
        self.inner.request_reload();
    }

    fn generate(&self, req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError> {
        let seq = self.rec.alloc_seq();
        let name = self.rec.alloc_llm_name();
        let input = format_llm_input(&req);
        let offset_ms = self.rec.elapsed_ms();
        self.rec
            .emit_span_start(seq, "llm", &name, &input, offset_ms);
        let span_start = Instant::now();
        let tee = Arc::new(TeeSink::new(sink, Arc::clone(&self.rec), seq));
        let res = self
            .inner
            .generate(req, Arc::clone(&tee) as Arc<dyn TokenSink>);
        let duration_ms = span_start.elapsed().as_millis() as i64;
        let mut output = tee.take();
        let is_error = if let Err(ref err) = res {
            if !output.is_empty() {
                output.push('\n');
            }
            output.push_str(&format!("{err:?}"));
            true
        } else {
            false
        };
        self.rec.push_span(SpanRecord {
            seq,
            kind: "llm".to_string(),
            name,
            offset_ms,
            duration_ms,
            input,
            output,
            is_error,
            step: None,
        });
        res
    }

    fn cancel(&self) {
        self.inner.cancel();
    }
}

pub(crate) struct TracingHost<'a> {
    pub(crate) inner: &'a dyn PhoneHost,
    pub(crate) rec: &'a Recorder,
}

impl PhoneHost for TracingHost<'_> {
    fn now_local(&self) -> String {
        self.inner.now_local()
    }

    fn apps(&self) -> Vec<nova_types::AppSearchItem> {
        self.inner.apps()
    }

    fn options(&self) -> nova_types::LlmOptions {
        self.inner.options()
    }

    fn model_id(&self) -> String {
        self.inner.model_id()
    }

    fn known_context(
        &self,
        input: String,
        history: Vec<nova_types::ChatTurn>,
        max_facts_chars: i32,
    ) -> nova_types::KnownContext {
        self.inner.known_context(input, history, max_facts_chars)
    }

    fn run_step(&self, turn_id: i64, call: ToolCall, require_confirm: bool) -> ToolResult {
        let seq = self.rec.alloc_seq();
        let name = call.tool.clone();
        let input = format_tool_input(&call, require_confirm);
        let offset_ms = self.rec.elapsed_ms();
        self.rec
            .emit_span_start(seq, "tool", &name, &input, offset_ms);
        let span_start = Instant::now();
        let result = self.inner.run_step(turn_id, call, require_confirm);
        let duration_ms = span_start.elapsed().as_millis() as i64;
        self.rec.push_span(SpanRecord {
            seq,
            kind: "tool".to_string(),
            name,
            offset_ms,
            duration_ms,
            input,
            output: result.text.clone(),
            is_error: result.is_error,
            step: result.description.clone(),
        });
        result
    }

    fn run_screen_task(&self, turn_id: i64, app: String, goal: String) -> Option<ToolResult> {
        let seq = self.rec.alloc_seq();
        let name = app.clone();
        let input = goal.clone();
        let offset_ms = self.rec.elapsed_ms();
        self.rec
            .emit_span_start(seq, "screen", &name, &input, offset_ms);
        let span_start = Instant::now();
        let result = self.inner.run_screen_task(turn_id, app, goal);
        let duration_ms = span_start.elapsed().as_millis() as i64;
        let (output, is_error) = match &result {
            Some(r) => (r.text.clone(), r.is_error),
            None => ("(none)".to_string(), true),
        };
        let step = Some(format!("In {name}: {input}"));
        self.rec.push_span(SpanRecord {
            seq,
            kind: "screen".to_string(),
            name,
            offset_ms,
            duration_ms,
            input,
            output,
            is_error,
            step,
        });
        result
    }

    fn after_turn(&self, input: String, history: Vec<nova_types::ChatTurn>, max_turns: i32) {
        self.inner.after_turn(input, history, max_turns);
    }

    fn trace(&self, msg: String) {
        let seq = self.rec.alloc_seq();
        let offset_ms = self.rec.elapsed_ms();
        self.inner.trace(msg.clone());
        self.rec.push_span(SpanRecord {
            seq,
            kind: "note".to_string(),
            name: "trace".to_string(),
            offset_ms,
            duration_ms: 0,
            input: String::new(),
            output: msg,
            is_error: false,
            step: None,
        });
    }
}

pub(crate) struct TracingListener {
    pub(crate) inner: Arc<dyn TurnListener>,
    pub(crate) rec: Arc<Recorder>,
}

impl TurnListener for TracingListener {
    fn on_event(&self, event: TurnEvent) {
        match &event {
            TurnEvent::TextDelta { text } => {
                {
                    let mut guard = match self.rec.output.lock() {
                        Ok(g) => g,
                        Err(e) => e.into_inner(),
                    };
                    guard.push_str(text);
                }
                self.rec.emit_reply(text);
            }
            TurnEvent::Failed { message, .. } => {
                let mut guard = match self.rec.failed.lock() {
                    Ok(g) => g,
                    Err(e) => e.into_inner(),
                };
                *guard = Some(message.clone());
            }
            TurnEvent::ReplyTainted => {
                self.rec.tainted.store(true, Ordering::Release);
            }
            TurnEvent::Status { .. } | TurnEvent::Stats { .. } | TurnEvent::Done => {}
        }
        self.inner.on_event(event);
    }
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;
    use std::sync::Mutex;

    use nova_brain::turn::CollectSink;
    use nova_store::StoreError;
    use nova_types::{
        AppSearchItem, ChatTurn, LlmOptions, ParamSpec, ParamType, ToolOutcome, ToolSpec,
        TurnAction,
    };

    use super::*;

    struct FakeLlm {
        replies: Mutex<Vec<Result<Vec<String>, LlmError>>>,
        calls: Mutex<Vec<LlmRequest>>,
        available: bool,
        ready: bool,
        cancelled: AtomicBool,
        reloaded: AtomicBool,
    }

    impl FakeLlm {
        fn with_replies(replies: Vec<Result<Vec<String>, LlmError>>) -> Self {
            Self {
                replies: Mutex::new(replies),
                calls: Mutex::new(Vec::new()),
                available: true,
                ready: true,
                cancelled: AtomicBool::new(false),
                reloaded: AtomicBool::new(false),
            }
        }
    }

    impl LlmEngine for FakeLlm {
        fn await_switch(&self) {}
        fn is_available(&self) -> bool {
            self.available
        }
        fn is_ready(&self) -> bool {
            self.ready
        }
        fn request_reload(&self) {
            self.reloaded.store(true, Ordering::Release);
        }
        fn generate(&self, req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError> {
            self.calls.lock().unwrap().push(req);
            let next = {
                let mut r = self.replies.lock().unwrap();
                if r.is_empty() {
                    Ok(Vec::new())
                } else {
                    r.remove(0)
                }
            };
            match next {
                Ok(chunks) => {
                    for c in chunks {
                        sink.on_chunk(c);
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

    #[derive(Default)]
    struct FakeHost {
        traces: Mutex<Vec<String>>,
        steps: Mutex<Vec<(i64, ToolCall, bool)>>,
        screen_tasks: Mutex<Vec<(i64, String, String)>>,
        step_result: Mutex<Option<ToolResult>>,
        screen_result: Mutex<Option<Option<ToolResult>>>,
    }

    impl PhoneHost for FakeHost {
        fn now_local(&self) -> String {
            "2026-12-21 10:00".to_string()
        }
        fn apps(&self) -> Vec<AppSearchItem> {
            vec![AppSearchItem {
                id: "com.example.app".to_string(),
                label: "Example".to_string(),
                search_key: "example".to_string(),
                is_work: false,
            }]
        }
        fn options(&self) -> LlmOptions {
            LlmOptions {
                context_tokens: 4096,
                temperature: 0.2,
                thinking_tokens: 0,
                cpu_only: false,
            }
        }
        fn model_id(&self) -> String {
            "test-model".to_string()
        }
        fn known_context(
            &self,
            _input: String,
            _history: Vec<ChatTurn>,
            _max_facts_chars: i32,
        ) -> nova_types::KnownContext {
            nova_types::KnownContext::default()
        }
        fn run_step(&self, turn_id: i64, call: ToolCall, require_confirm: bool) -> ToolResult {
            self.steps
                .lock()
                .unwrap()
                .push((turn_id, call, require_confirm));
            self.step_result
                .lock()
                .unwrap()
                .take()
                .unwrap_or(ToolResult {
                    text: "done".to_string(),
                    is_error: false,
                    outcome: ToolOutcome::Completed,
                    description: None,
                })
        }
        fn run_screen_task(&self, turn_id: i64, app: String, goal: String) -> Option<ToolResult> {
            self.screen_tasks.lock().unwrap().push((turn_id, app, goal));
            self.screen_result.lock().unwrap().take().unwrap_or(None)
        }
        fn after_turn(&self, _input: String, _history: Vec<ChatTurn>, _max_turns: i32) {}
        fn trace(&self, msg: String) {
            self.traces.lock().unwrap().push(msg);
        }
    }

    #[derive(Default)]
    struct FakeListener {
        events: Mutex<Vec<TurnEvent>>,
    }

    impl TurnListener for FakeListener {
        fn on_event(&self, event: TurnEvent) {
            self.events.lock().unwrap().push(event);
        }
    }

    fn sample_req() -> LlmRequest {
        LlmRequest {
            system: Some("sys prompt".to_string()),
            history: Vec::new(),
            user: "hello".to_string(),
            max_tokens: 64,
            stop: Vec::new(),
            temperature: 0.1,
            tools: vec![
                ToolSpec {
                    name: "set_timer".to_string(),
                    description: "timer".to_string(),
                    params: vec![ParamSpec {
                        name: "seconds".to_string(),
                        param_type: ParamType::Int,
                        description: "secs".to_string(),
                        required: true,
                        enum_values: Vec::new(),
                    }],
                    direct_reply: false,
                    direct_text: false,
                },
                ToolSpec {
                    name: "save_note".to_string(),
                    description: "note".to_string(),
                    params: Vec::new(),
                    direct_reply: false,
                    direct_text: false,
                },
            ],
            callable_tools: Vec::new(),
            call_only_callable: false,
            require_callable_tool: false,
            keep_prompt: false,
            user_tool: None,
            images: Vec::new(),
            thinking_tokens: 0,
        }
    }

    #[test]
    fn wrappers_forward_unchanged() {
        let rec = Arc::new(Recorder::new());
        let llm_inner = FakeLlm::with_replies(vec![Ok(vec!["hi ".into(), "there".into()])]);
        let llm = TracingLlm {
            inner: &llm_inner,
            rec: Arc::clone(&rec),
        };
        assert!(llm.is_available());
        assert!(llm.is_ready());
        llm.request_reload();
        assert!(llm_inner.reloaded.load(Ordering::Acquire));
        let sink = Arc::new(CollectSink::default());
        llm.generate(sample_req(), Arc::clone(&sink) as Arc<dyn TokenSink>)
            .unwrap();
        assert_eq!(sink.contents(), "hi there");
        llm.cancel();
        assert!(llm_inner.cancelled.load(Ordering::Acquire));

        let host_inner = FakeHost::default();
        let expected_step = ToolResult {
            text: "timer set".to_string(),
            is_error: false,
            outcome: ToolOutcome::Completed,
            description: Some("desc".to_string()),
        };
        *host_inner.step_result.lock().unwrap() = Some(expected_step.clone());
        let expected_screen = ToolResult {
            text: "tapped ok".to_string(),
            is_error: false,
            outcome: ToolOutcome::Completed,
            description: None,
        };
        *host_inner.screen_result.lock().unwrap() = Some(Some(expected_screen.clone()));
        let host = TracingHost {
            inner: &host_inner,
            rec: &rec,
        };
        assert_eq!(host.now_local(), "2026-12-21 10:00");
        assert_eq!(host.apps().len(), 1);
        assert_eq!(host.options().context_tokens, 4096);
        assert_eq!(host.model_id(), "test-model");
        let mut args = HashMap::new();
        args.insert("z".to_string(), "last".to_string());
        args.insert("a".to_string(), "first".to_string());
        let call = ToolCall {
            tool: "set_timer".to_string(),
            args,
        };
        let got_step = host.run_step(7, call.clone(), true);
        assert_eq!(got_step.text, expected_step.text);
        assert_eq!(got_step.description, expected_step.description);
        let got_screen = host.run_screen_task(7, "Settings".into(), "toggle wifi".into());
        assert_eq!(got_screen.unwrap().text, expected_screen.text);
        host.trace("hello note".into());
        assert_eq!(*host_inner.traces.lock().unwrap(), vec!["hello note"]);

        let listener_inner = Arc::new(FakeListener::default());
        let listener = TracingListener {
            inner: Arc::clone(&listener_inner) as Arc<dyn TurnListener>,
            rec: Arc::clone(&rec),
        };
        let events = vec![
            TurnEvent::Status {
                text: "working".into(),
            },
            TurnEvent::TextDelta { text: "ok ".into() },
            TurnEvent::ReplyTainted,
            TurnEvent::TextDelta { text: "now".into() },
            TurnEvent::Done,
        ];
        for e in &events {
            listener.on_event(e.clone());
        }
        assert_eq!(*listener_inner.events.lock().unwrap(), events);
    }

    #[test]
    fn records_llm_tool_and_note_spans_in_order() {
        let rec = Arc::new(Recorder::new());
        let llm_inner = FakeLlm::with_replies(vec![
            Ok(vec!["route: chat".into()]),
            Err(LlmError::OutOfMemory),
        ]);
        let llm = TracingLlm {
            inner: &llm_inner,
            rec: Arc::clone(&rec),
        };
        let host_inner = FakeHost::default();
        let host = TracingHost {
            inner: &host_inner,
            rec: &rec,
        };
        let listener_inner = Arc::new(FakeListener::default());
        let listener = TracingListener {
            inner: Arc::clone(&listener_inner) as Arc<dyn TurnListener>,
            rec: Arc::clone(&rec),
        };

        let sink1 = Arc::new(CollectSink::default());
        llm.generate(sample_req(), sink1).unwrap();
        host.trace("route=chat".into());
        let mut args = HashMap::new();
        args.insert("b".into(), "2".into());
        args.insert("a".into(), "1".into());
        host.run_step(
            1,
            ToolCall {
                tool: "set_timer".into(),
                args,
            },
            true,
        );
        host.run_screen_task(1, "Maps".into(), "find coffee".into());
        let sink2 = Arc::new(CollectSink::default());
        let _ = llm.generate(sample_req(), sink2);
        listener.on_event(TurnEvent::TextDelta {
            text: "final reply".into(),
        });
        listener.on_event(TurnEvent::ReplyTainted);

        let (trace, spans) = rec.finish(1, "brain", "test-model", "set timer", false);
        assert_eq!(trace.turn_id, 1);
        assert_eq!(trace.source, "brain");
        assert_eq!(trace.model, "test-model");
        assert_eq!(trace.input, "set timer");
        assert_eq!(trace.output, "final reply");
        assert_eq!(trace.status, "ok");
        assert_eq!(trace.error, None);
        assert!(trace.tainted);
        assert_eq!(spans.len(), 5);

        assert_eq!(spans[0].seq, 0);
        assert_eq!(spans[0].kind, "llm");
        assert_eq!(spans[0].name, "llm#1");
        assert_eq!(
            spans[0].input,
            "sys prompt\n---\nhello\ntools: set_timer,save_note"
        );
        assert_eq!(spans[0].output, "route: chat");
        assert!(!spans[0].is_error);

        assert_eq!(spans[1].seq, 1);
        assert_eq!(spans[1].kind, "note");
        assert_eq!(spans[1].name, "trace");
        assert_eq!(spans[1].output, "route=chat");
        assert_eq!(spans[1].duration_ms, 0);

        assert_eq!(spans[2].seq, 2);
        assert_eq!(spans[2].kind, "tool");
        assert_eq!(spans[2].name, "set_timer");
        assert_eq!(spans[2].input, "ask=true\na=1\nb=2");
        assert_eq!(spans[2].output, "done");
        assert!(!spans[2].is_error);

        assert_eq!(spans[3].seq, 3);
        assert_eq!(spans[3].kind, "screen");
        assert_eq!(spans[3].name, "Maps");
        assert_eq!(spans[3].input, "find coffee");
        assert_eq!(spans[3].output, "(none)");
        assert!(spans[3].is_error);

        assert_eq!(spans[4].seq, 4);
        assert_eq!(spans[4].kind, "llm");
        assert_eq!(spans[4].name, "llm#2");
        assert!(spans[4].is_error);
        assert!(spans[4].output.contains("OutOfMemory"));
    }

    #[test]
    fn cancelled_status() {
        let rec = Arc::new(Recorder::new());
        let listener_inner = Arc::new(FakeListener::default());
        let listener = TracingListener {
            inner: Arc::clone(&listener_inner) as Arc<dyn TurnListener>,
            rec: Arc::clone(&rec),
        };
        listener.on_event(TurnEvent::Failed {
            message: "stopped".into(),
            retryable: false,
            action: None,
        });
        let (trace, _) = rec.finish(3, "voice", "m", "hi", true);
        assert_eq!(trace.status, "cancelled");
        assert_eq!(trace.error, None);
    }

    #[test]
    fn failed_status_keeps_message() {
        let rec = Arc::new(Recorder::new());
        let listener_inner = Arc::new(FakeListener::default());
        let listener = TracingListener {
            inner: Arc::clone(&listener_inner) as Arc<dyn TurnListener>,
            rec: Arc::clone(&rec),
        };
        listener.on_event(TurnEvent::Failed {
            message: "model crashed".into(),
            retryable: true,
            action: Some(TurnAction::UseDefaultModel),
        });
        let (trace, _) = rec.finish(4, "brain", "m", "hi", false);
        assert_eq!(trace.status, "failed");
        assert_eq!(trace.error.as_deref(), Some("model crashed"));
    }

    #[test]
    fn store_error_does_not_break_turn() {
        let rec = Arc::new(Recorder::new());
        let host = FakeHost::default();
        let listener_inner = Arc::new(FakeListener::default());
        let listener = TracingListener {
            inner: Arc::clone(&listener_inner) as Arc<dyn TurnListener>,
            rec: Arc::clone(&rec),
        };
        listener.on_event(TurnEvent::TextDelta {
            text: "still fine".into(),
        });
        listener.on_event(TurnEvent::Done);
        let (trace, spans) = rec.finish(9, "brain", "m", "hi", false);
        let saved = save_with(&trace, &spans, 9, &host, |_, _| {
            Err(StoreError::Sqlite("disk full".into()))
        });
        assert_eq!(saved, None);
        assert_eq!(listener_inner.events.lock().unwrap().len(), 2);
        let traces = host.traces.lock().unwrap();
        assert_eq!(traces.len(), 1);
        assert!(traces[0].contains("turn=9 trace_store_err="));
        assert!(traces[0].contains("disk full"));
    }

    #[test]
    fn live_events_in_order() {
        let captured = Arc::new(Mutex::new(Vec::new()));
        let rec = Arc::new(Recorder::start(
            42,
            "brain",
            "test-model",
            "set timer",
            16_000,
            Some(Live::capturing(Arc::clone(&captured))),
        ));
        let llm_inner = FakeLlm::with_replies(vec![Ok(vec!["tok1 ".into(), "tok2".into()])]);
        let llm = TracingLlm {
            inner: &llm_inner,
            rec: Arc::clone(&rec),
        };
        let host_inner = FakeHost::default();
        let host = TracingHost {
            inner: &host_inner,
            rec: &rec,
        };
        let listener_inner = Arc::new(FakeListener::default());
        let listener = TracingListener {
            inner: Arc::clone(&listener_inner) as Arc<dyn TurnListener>,
            rec: Arc::clone(&rec),
        };

        llm.generate(sample_req(), Arc::new(CollectSink::default()))
            .unwrap();
        host.trace("route=chat".into());
        host.run_step(
            42,
            ToolCall {
                tool: "set_timer".to_string(),
                args: HashMap::new(),
            },
            true,
        );
        listener.on_event(TurnEvent::TextDelta {
            text: "Done!".into(),
        });
        let (trace, _spans) = rec.finish(42, "brain", "test-model", "set timer", false);
        rec.emit_turn_end(&trace, Some(7));

        let evs = captured.lock().unwrap();
        let types: Vec<&str> = evs.iter().map(|e| e["type"].as_str().unwrap()).collect();
        assert_eq!(
            types,
            vec![
                "turn_start",
                "span_start",
                "tokens",
                "tokens",
                "span_end",
                "span_end",
                "span_start",
                "span_end",
                "reply",
                "turn_end",
            ]
        );
        let key = evs[0]["key"].as_str().unwrap();
        assert!(key.starts_with("42-"));
        assert!(evs.iter().all(|e| e["key"].as_str() == Some(key)));
        assert_eq!(evs[1]["name"], "llm#1");
        assert_eq!(evs[1]["seq"], 0);
        assert_eq!(evs[2]["seq"], 0);
        assert_eq!(evs[2]["text"], "tok1 ");
        assert_eq!(evs[3]["text"], "tok2");
        assert_eq!(evs[4]["seq"], 0);
        assert_eq!(evs[4]["output"], "tok1 tok2");
        assert_eq!(evs[5]["kind"], "note");
        assert_eq!(evs[6]["name"], "set_timer");
        assert_eq!(evs[7]["name"], "set_timer");
        assert_eq!(evs[8]["text"], "Done!");
        assert_eq!(evs[9]["trace_id"], 7);
        assert_eq!(evs[9]["status"], "ok");
    }

    #[test]
    fn no_listener_does_not_block() {
        let start = Instant::now();
        let rec = Arc::new(Recorder::start(
            1,
            "brain",
            "m",
            "hi",
            300,
            Some(Live::new(1)),
        ));
        let (trace, _) = rec.finish(1, "brain", "m", "hi", false);
        rec.emit_turn_end(&trace, None);
        assert!(start.elapsed() < std::time::Duration::from_secs(1));
    }
}

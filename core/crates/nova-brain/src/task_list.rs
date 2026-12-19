use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use nova_policy::taints_turn;
use nova_types::{AppSearchItem, ChatTurn, LlmOptions, ToolCall, ToolResult, TurnEvent};

use crate::turn::{
    KnownContext, LlmEngine, PhoneHost, TurnBrain, TurnConfig, TurnListener, NOT_MODEL_OUTPUT,
};

pub const MAX_TASKS: usize = 6;
pub const MAX_TASK_CHARS: usize = 120;
pub const MAX_TASK_RESULT_CHARS: usize = 300;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TaskState {
    Done,
    Failed,
    NotDone,
}

/// Parses and validates `make_tasks`'s `tasks` argument (2..=6 non-empty items, <=120 chars each).
pub fn parse_tasks(call: &ToolCall) -> Result<Vec<String>, String> {
    let raw = call
        .args
        .get("tasks")
        .ok_or_else(|| "Missing required parameter 'tasks' for make_tasks".to_string())?;
    // Small models often send one string instead of a JSON array: split it on new lines or ';'.
    let parsed: Vec<String> = match serde_json::from_str::<serde_json::Value>(raw) {
        Ok(serde_json::Value::Array(items)) => items.iter().filter_map(task_text).collect(),
        _ => split_plain(raw),
    };

    if !(1..=MAX_TASKS).contains(&parsed.len()) {
        return Err(format!(
            "Parameter 'tasks' must contain 1 to {MAX_TASKS} tasks"
        ));
    }
    let mut out = Vec::with_capacity(parsed.len());
    for item in parsed {
        let trimmed = item.trim();
        if trimmed.is_empty() || trimmed.chars().count() > MAX_TASK_CHARS {
            return Err(format!(
                "Each task must be non-empty and at most {MAX_TASK_CHARS} characters"
            ));
        }
        out.push(trimmed.to_string());
    }
    Ok(out)
}

fn split_plain(raw: &str) -> Vec<String> {
    raw.split(['\n', ';'])
        .map(str::to_string)
        .filter(|t| !t.trim().is_empty())
        .collect()
}

/// A task is a string, or an object like {"task": "play first item", "app": "YouTube"} small models send.
fn task_text(item: &serde_json::Value) -> Option<String> {
    match item {
        serde_json::Value::String(t) => Some(t.clone()),
        serde_json::Value::Object(o) => {
            let task = o.get("task").and_then(|v| v.as_str())?.trim().to_string();
            match o.get("app").and_then(|v| v.as_str()) {
                Some(app) if !task.to_lowercase().contains(&app.to_lowercase()) => {
                    Some(format!("{task} in {app}"))
                }
                _ => Some(task),
            }
        }
        _ => None,
    }
}

fn format_entry(task: &str, state: TaskState, text: &str) -> String {
    match state {
        TaskState::NotDone => format!("– {task} (not done)"),
        TaskState::Done | TaskState::Failed => {
            let mark = if state == TaskState::Done {
                "✓"
            } else {
                "✗"
            };
            let trimmed = text.trim();
            if trimmed.is_empty() || NOT_MODEL_OUTPUT.contains(&trimmed) {
                format!("{mark} {task}")
            } else {
                format!("{mark} {task}\n  {trimmed}")
            }
        }
    }
}

pub fn checklist(tasks: &[(String, TaskState, String)]) -> String {
    tasks
        .iter()
        .map(|(task, state, text)| format_entry(task, *state, text))
        .collect::<Vec<_>>()
        .join("\n")
}

struct TaskListener {
    parent: Arc<dyn TurnListener>,
    buf: Mutex<String>,
    ended_done: AtomicBool,
}

impl TaskListener {
    fn new(parent: Arc<dyn TurnListener>) -> Self {
        Self {
            parent,
            buf: Mutex::new(String::new()),
            ended_done: AtomicBool::new(false),
        }
    }

    fn take_text(&self) -> String {
        std::mem::take(&mut *self.buf.lock().unwrap())
    }
}

impl TurnListener for TaskListener {
    fn on_event(&self, event: TurnEvent) {
        match event {
            TurnEvent::Status { .. } => self.parent.on_event(event),
            TurnEvent::TextDelta { text } => {
                self.buf.lock().unwrap().push_str(&text);
            }
            TurnEvent::Done => {
                self.ended_done.store(true, Ordering::Release);
            }
            TurnEvent::Failed { .. } | TurnEvent::LocalOutcome { .. } => {}
        }
    }
}

struct TaskHost<'a> {
    inner: &'a dyn PhoneHost,
    cancel: &'a AtomicBool,
    denied: AtomicBool,
    tainted: AtomicBool,
    succeeded: AtomicBool,
    last_result: Mutex<String>,
}

impl<'a> TaskHost<'a> {
    fn new(inner: &'a dyn PhoneHost, cancel: &'a AtomicBool) -> Self {
        Self {
            inner,
            cancel,
            denied: AtomicBool::new(false),
            tainted: AtomicBool::new(false),
            succeeded: AtomicBool::new(false),
            last_result: Mutex::new(String::new()),
        }
    }
}

impl PhoneHost for TaskHost<'_> {
    fn now_local(&self) -> String {
        self.inner.now_local()
    }
    fn apps(&self) -> Vec<AppSearchItem> {
        self.inner.apps()
    }
    fn options(&self) -> LlmOptions {
        self.inner.options()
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
        let res = self.inner.run_step(turn_id, call.clone(), require_confirm);
        if taints_turn(&call.tool) {
            self.tainted.store(true, Ordering::Release);
        }
        if res.is_error {
            if !self.cancel.load(Ordering::Acquire)
                && (res.text == "User cancelled" || res.text == "Timed out waiting for the user")
            {
                self.denied.store(true, Ordering::Release);
            }
        } else {
            self.succeeded.store(true, Ordering::Release);
            *self.last_result.lock().unwrap() = res.text.clone();
        }
        res
    }
    fn run_screen_task(&self, turn_id: i64, app: String, goal: String) -> Option<String> {
        let out = self.inner.run_screen_task(turn_id, app, goal);
        if let Some(ref s) = out {
            self.tainted.store(true, Ordering::Release);
            self.succeeded.store(true, Ordering::Release);
            *self.last_result.lock().unwrap() = s.clone();
        }
        out
    }
    fn after_turn(&self, _input: String, _history: Vec<ChatTurn>, _max_turns: i32) {}
    fn trace(&self, msg: String) {
        self.inner.trace(msg);
    }
}

fn emit_part(part: &str, whole_reply: &mut String, listener: &dyn TurnListener) {
    let delta = if whole_reply.is_empty() {
        part.to_string()
    } else {
        format!("\n{part}")
    };
    whole_reply.push_str(&delta);
    listener.on_event(TurnEvent::TextDelta { text: delta });
}

/// Runs `tasks` sequentially as clean sub-turns, streaming checklist progress to `listener`.
#[allow(clippy::too_many_arguments)]
pub fn run_task_list(
    brain: &TurnBrain,
    turn_id: i64,
    tasks: &[String],
    config: &TurnConfig,
    host: &dyn PhoneHost,
    llm: &dyn LlmEngine,
    listener: Arc<dyn TurnListener>,
    cancel: Arc<AtomicBool>,
    initial_tainted: bool,
) {
    let mut list_tainted = initial_tainted;
    let mut finished: Vec<(String, String)> = Vec::new();
    let mut whole_reply = String::new();

    if !config.lists_preapproved {
        let approval_call = ToolCall {
            tool: "make_tasks".to_string(),
            args: [(
                "tasks".to_string(),
                serde_json::to_string(tasks).unwrap_or_default(),
            )]
            .into(),
        };
        let res = host.run_step(turn_id, approval_call, true);
        if cancel.load(Ordering::Acquire) {
            return;
        }
        if res.is_error {
            for task in tasks {
                emit_part(
                    &format_entry(task, TaskState::NotDone, ""),
                    &mut whole_reply,
                    &*listener,
                );
            }
            return;
        }
    }

    for (i, task) in tasks.iter().enumerate() {
        if cancel.load(Ordering::Acquire) {
            return;
        }
        listener.on_event(TurnEvent::Status {
            text: format!("Task {} of {}: {task}", i + 1, tasks.len()),
        });

        let mut sub_config = config.clone();
        sub_config.in_task_list = true;
        sub_config.initial_tainted = list_tainted;
        sub_config.list_approved = true;
        sub_config.learns = false;
        sub_config.specs.retain(|s| s.name != "make_tasks");

        let sub_history: Vec<ChatTurn> = finished
            .iter()
            .flat_map(|(t, res)| {
                let capped: String = res.chars().take(MAX_TASK_RESULT_CHARS).collect();
                let line = format!("Done: {t} → {capped}");
                if list_tainted {
                    brain.remember_tainted_reply(&line);
                }
                [
                    ChatTurn {
                        from_user: true,
                        text: t.clone(),
                    },
                    ChatTurn {
                        from_user: false,
                        text: line,
                    },
                ]
            })
            .collect();

        let task_listener = Arc::new(TaskListener::new(Arc::clone(&listener)));
        let task_host = TaskHost::new(host, &cancel);

        brain.run_turn(
            turn_id,
            task.clone(),
            sub_history,
            sub_config,
            &task_host,
            llm,
            Arc::clone(&task_listener) as Arc<dyn TurnListener>,
            Arc::clone(&cancel),
        );

        if cancel.load(Ordering::Acquire) {
            return;
        }

        if task_host.tainted.load(Ordering::Acquire) {
            list_tainted = true;
        }

        let collected = task_listener.take_text();
        let ok = task_host.succeeded.load(Ordering::Acquire)
            && task_listener.ended_done.load(Ordering::Acquire)
            && !task_host.denied.load(Ordering::Acquire);

        let state = if ok {
            TaskState::Done
        } else {
            TaskState::Failed
        };
        emit_part(
            &format_entry(task, state, &collected),
            &mut whole_reply,
            &*listener,
        );

        if ok {
            let result_summary =
                if !collected.trim().is_empty() && !NOT_MODEL_OUTPUT.contains(&collected.trim()) {
                    collected.trim().to_string()
                } else {
                    task_host.last_result.lock().unwrap().clone()
                };
            finished.push((task.clone(), result_summary));
        } else {
            for rem in &tasks[i + 1..] {
                emit_part(
                    &format_entry(rem, TaskState::NotDone, ""),
                    &mut whole_reply,
                    &*listener,
                );
            }
            break;
        }
    }

    if list_tainted && !whole_reply.trim().is_empty() {
        brain.remember_tainted_reply(&whole_reply);
    }
}

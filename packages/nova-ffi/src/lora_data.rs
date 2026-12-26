//! LoRA experiment: training data from the real turn loop.
//!
//! A scripted teacher plays the model: for each training request it follows a gold plan
//! (search_tools when the next tool isn't offered, then each call, then the answer). Every
//! request the loop builds is rendered with the GGUF's own template (`render_prompt_text`), so
//! the prompts are exactly what the phone feeds. Output: JSONL of {prompt, target}.
//!
//! LORA_MODEL=/path.gguf LORA_CASES=cases.json LORA_OUT=train.jsonl \
//!   cargo test -p nova-ffi --features runtime-llamacpp --release lora_data -- --ignored --nocapture
use std::collections::{HashMap, VecDeque};
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, Mutex};

use nova_ports::{LlmEngine, ModelRuntime, TokenSink};
use nova_types::{LlmError, LlmRequest};
use serde_json::{json, Map, Value};

use super::*;

#[derive(Clone, Debug)]
enum Gold {
    /// (model-facing tool, args, search_tools queries to try in order if the tool isn't offered)
    Call(String, Map<String, Value>, Vec<String>),
    Answer(String),
}

struct Teacher {
    rt: runtime_llamacpp::LlamaRuntime,
    plan: Mutex<VecDeque<Gold>>,
    /// (prompt, target) per round
    out: Mutex<Vec<(String, String)>>,
    searched: Mutex<Vec<String>>,
    errors: Mutex<Vec<String>>,
}

fn native_call(name: &str, args: &Map<String, Value>) -> String {
    let mut s = format!("<tool_call>\n<function={name}>\n");
    // Sorted by name, as the turn loop replays a call in later prompts.
    let mut keys: Vec<_> = args.iter().collect();
    keys.sort_by(|a, b| a.0.cmp(b.0));
    for (k, v) in keys {
        let val = match v {
            Value::String(x) => x.clone(),
            other => other.to_string(),
        };
        s.push_str(&format!("<parameter={k}>\n{val}\n</parameter>\n"));
    }
    s.push_str("</function>\n</tool_call>");
    s
}

fn wire_call(name: &str, args: &Map<String, Value>) -> String {
    format!(
        "<tool_call>\n{}\n</tool_call>",
        json!({"name": name, "arguments": Value::Object(args.clone())})
    )
}

fn offered(req: &LlmRequest) -> Vec<String> {
    req.tools
        .iter()
        .chain(req.callable_tools.iter())
        .map(|t| t.name.clone())
        .collect()
}

impl Teacher {
    fn emit(&self, prompt: String, native: String, wire: String, sink: &Arc<dyn TokenSink>) {
        self.out
            .lock()
            .unwrap()
            .push((prompt, native + "<|im_end|>"));
        sink.on_chunk(wire);
    }
}

impl LlmEngine for Teacher {
    fn await_switch(&self) {}
    fn is_available(&self) -> bool {
        true
    }
    fn is_ready(&self) -> bool {
        true
    }
    fn request_reload(&self) {}
    fn cancel(&self) {}
    fn generate(&self, req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError> {
        let prompt = self.rt.render_prompt_text(&req)?;
        if std::env::var("LORA_PROBE").is_ok() {
            eprintln!("===== PROMPT ({} chars)\n{prompt}\n=====", prompt.len());
        }
        // Side requests (summaries, retries without tools) are not part of the plan.
        let names = offered(&req);
        let mut plan = self.plan.lock().unwrap();
        let Some(next) = plan.front().cloned() else {
            self.errors.lock().unwrap().push("plan ran out".into());
            sink.on_chunk("Done.".into());
            return Ok(());
        };
        match next {
            Gold::Call(name, args, queries) => {
                if !names.contains(&name) {
                    let mut searched = self.searched.lock().unwrap();
                    let query = queries
                        .iter()
                        .find(|q| !q.is_empty() && !searched.contains(q))
                        .cloned()
                        .unwrap_or_default();
                    if query.is_empty() || !names.iter().any(|n| n == "search_tools") {
                        self.errors.lock().unwrap().push(format!(
                            "{name} not offered after searches {queries:?}: {names:?}"
                        ));
                        plan.clear();
                        sink.on_chunk("Done.".into());
                        return Ok(());
                    }
                    searched.push(query.clone());
                    let mut a = Map::new();
                    a.insert("query".into(), Value::String(query));
                    drop(plan);
                    self.emit(
                        prompt,
                        native_call("search_tools", &a),
                        wire_call("search_tools", &a),
                        &sink,
                    );
                    return Ok(());
                }
                plan.pop_front();
                drop(plan);
                self.emit(
                    prompt,
                    native_call(&name, &args),
                    wire_call(&name, &args),
                    &sink,
                );
            }
            Gold::Answer(text) => {
                plan.pop_front();
                drop(plan);
                self.emit(prompt, text.clone(), text, &sink);
            }
        }
        Ok(())
    }
}

/// Fake tool results, keyed by exec tool; cases may override per tool.
struct DataHost {
    results: HashMap<String, String>,
    /// Exec tools whose result is an error (e.g. no internet).
    errors: Vec<String>,
    calls: Mutex<Vec<String>>,
}

impl nova_ports::PhoneHost for DataHost {
    fn now_local(&self) -> String {
        "2026-12-24T11:00".into()
    }
    fn apps(&self) -> Vec<nova_types::AppSearchItem> {
        [
            "Camera",
            "Chrome",
            "WhatsApp",
            "YouTube",
            "Spotify",
            "Gmail",
            "Maps",
            "Settings",
            "Calculator",
            "Instagram",
            "Phone",
            "Messages",
            "Calendar",
            "Clock",
        ]
        .iter()
        .map(|a| nova_types::AppSearchItem {
            id: format!("com.example.{}", a.to_lowercase()),
            label: a.to_string(),
            search_key: a.to_lowercase(),
            is_work: false,
        })
        .collect()
    }
    fn options(&self) -> nova_types::LlmOptions {
        nova_types::LlmOptions {
            context_tokens: 4096,
            temperature: 0.1,
            thinking_tokens: 0,
            cpu_only: true,
        }
    }
    fn model_id(&self) -> String {
        "lfm3_1_7b".into()
    }
    fn known_context(
        &self,
        _i: String,
        h: Vec<nova_types::ChatTurn>,
        _m: i32,
    ) -> nova_types::KnownContext {
        nova_types::KnownContext {
            facts: String::new(),
            summary: String::new(),
            unsummarised: h,
            front_app: String::new(),
        }
    }
    fn run_step(&self, _t: i64, call: nova_types::ToolCall, _c: bool) -> nova_types::ToolResult {
        self.calls.lock().unwrap().push(call.tool.clone());
        nova_types::ToolResult {
            text: self
                .results
                .get(&call.tool)
                .cloned()
                .unwrap_or_else(|| "Done.".into()),
            is_error: self.errors.contains(&call.tool),
            outcome: nova_types::ToolOutcome::Completed,
            description: None,
        }
    }
    fn run_screen_task(&self, _t: i64, _a: String, _g: String) -> Option<nova_types::ToolResult> {
        Some(nova_types::ToolResult {
            text: "Done.".into(),
            is_error: false,
            outcome: nova_types::ToolOutcome::Completed,
            description: None,
        })
    }
    fn after_turn(&self, _i: String, _h: Vec<nova_types::ChatTurn>, _m: i32) {}
    fn trace(&self, _msg: String) {}
}

struct NoListen;
impl nova_ports::TurnListener for NoListen {
    fn on_event(&self, _e: nova_types::TurnEvent) {}
}

fn parse_plan(v: &Value) -> Vec<Gold> {
    v.as_array()
        .unwrap()
        .iter()
        .map(|s| {
            if let Some(a) = s.get("answer") {
                Gold::Answer(a.as_str().unwrap().to_string())
            } else {
                Gold::Call(
                    s["tool"].as_str().unwrap().to_string(),
                    s["args"].as_object().cloned().unwrap_or_default(),
                    ["search", "own"]
                        .iter()
                        .filter_map(|k| s.get(*k).and_then(|v| v.as_str()).map(str::to_string))
                        .collect(),
                )
            }
        })
        .collect()
}

#[test]
#[ignore]
fn lora_data() {
    let model = std::env::var("LORA_MODEL").expect("LORA_MODEL");
    let rt = runtime_llamacpp::LlamaRuntime::new();
    rt.load(
        &model,
        nova_ports::LoadOptions {
            context_tokens: 4096,
            cpu_only: true,
            threads: 4,
        },
    )
    .expect("load");

    let core = Core::new();
    let host_specs = core.all_tool_specs();
    if std::env::var("LORA_SPECS").is_ok() {
        let model_specs = nova_brain::merged_tools::model_specs(
            &host_specs
                .iter()
                .cloned()
                .map(Into::into)
                .collect::<Vec<_>>(),
        );
        for s in &model_specs {
            eprintln!("{}", serde_json::to_string(s).unwrap());
        }
    }
    let known: Vec<String> = host_specs.iter().map(|s| s.name.clone()).collect();
    let skills_dir = concat!(env!("CARGO_MANIFEST_DIR"), "/../skills");
    let mut skills = Vec::new();
    let mut ids: Vec<_> = std::fs::read_dir(skills_dir).unwrap().flatten().collect();
    ids.sort_by_key(|e| e.file_name());
    for e in ids {
        let id = e.file_name().to_string_lossy().to_string();
        if let Ok(t) = std::fs::read_to_string(e.path().join("SKILL.md")) {
            if let Some(s) = core.parse_skill(id, t, known.clone()) {
                skills.push(s);
            }
        }
    }

    let cases: Vec<Value> = serde_json::from_str(
        &std::fs::read_to_string(std::env::var("LORA_CASES").expect("LORA_CASES")).unwrap(),
    )
    .unwrap();
    let teacher = Teacher {
        rt,
        plan: Mutex::new(VecDeque::new()),
        out: Mutex::new(Vec::new()),
        searched: Mutex::new(Vec::new()),
        errors: Mutex::new(Vec::new()),
    };
    let brain = nova_brain::turn::TurnBrain::new();
    let mut lines = String::new();
    let (mut ok, mut bad) = (0, 0);
    for (i, case) in cases.iter().enumerate() {
        let req = case["request"].as_str().unwrap().to_string();
        *teacher.plan.lock().unwrap() = parse_plan(&case["plan"]).into();
        teacher.out.lock().unwrap().clear();
        teacher.searched.lock().unwrap().clear();
        teacher.errors.lock().unwrap().clear();
        let results: HashMap<String, String> = case
            .get("results")
            .and_then(|r| r.as_object())
            .map(|m| {
                m.iter()
                    .map(|(k, v)| (k.clone(), v.as_str().unwrap().to_string()))
                    .collect()
            })
            .unwrap_or_default();
        let errors: Vec<String> = case
            .get("errors")
            .and_then(|e| e.as_array())
            .map(|a| {
                a.iter()
                    .filter_map(|v| v.as_str().map(str::to_string))
                    .collect()
            })
            .unwrap_or_default();
        let host = DataHost {
            results,
            errors,
            calls: Mutex::new(Vec::new()),
        };
        let cfg = TurnConfig {
            max_tokens: 256,
            min_free_tokens: 400,
            specs: host_specs.clone(),
            skills: skills.clone(),
            learns: false,
            front_app: None,
            allow_list: vec![],
            picked_skill: None,
        };
        let mut bcfg: nova_brain::turn::TurnConfig = cfg.into();
        bcfg.source = TurnSource::Brain.into();
        brain.run_turn(
            i as i64 + 1,
            req.clone(),
            vec![],
            bcfg,
            &host,
            &teacher,
            Arc::new(NoListen),
            Arc::new(AtomicBool::new(false)),
        );
        let errs = teacher.errors.lock().unwrap().clone();
        let left = teacher.plan.lock().unwrap().len();
        if !errs.is_empty() || left > 0 {
            bad += 1;
            eprintln!(
                "SKIP {req}: errors={errs:?} plan_left={left} calls={:?}",
                host.calls.lock().unwrap()
            );
            continue;
        }
        let out = teacher.out.lock().unwrap().clone();
        // Sanity: each target (minus <|im_end|>) shows up in the next round's prompt history.
        for w in out.windows(2) {
            let t = w[0].1.trim_end_matches("<|im_end|>");
            if !w[1].0.contains(t) {
                eprintln!("WARN {req}: target not found verbatim in next prompt:\n{t}");
            }
        }
        for (p, t) in out {
            lines.push_str(&json!({"request": req, "prompt": p, "target": t}).to_string());
            lines.push('\n');
        }
        ok += 1;
    }
    eprintln!("cases ok={ok} skipped={bad}");
    if let Ok(p) = std::env::var("LORA_OUT") {
        std::fs::write(p, lines).unwrap();
    }
}

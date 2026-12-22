use std::collections::HashSet;
use std::fs;
use std::path::PathBuf;
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, Mutex};

use nova_brain::skills::parse_skill;
use nova_brain::tool_specs::all_specs;
use nova_brain::turn::{LlmEngine, PhoneHost, TokenSink, TurnBrain, TurnConfig, TurnListener};
use nova_brain::{set_found_tools_call_mode_for_test, tool_wire, FoundToolsMode};
use nova_types::{
    AppSearchItem, ChatTurn, KnownContext, LlmError, LlmOptions, LlmRequest, Skill, ToolCall,
    ToolResult, TurnEvent,
};
use serde_json::{json, Value};

struct CaptureLlm {
    query: String,
    reqs: Mutex<Vec<LlmRequest>>,
}

impl LlmEngine for CaptureLlm {
    fn await_switch(&self) {}

    fn is_available(&self) -> bool {
        true
    }

    fn is_ready(&self) -> bool {
        true
    }

    fn request_reload(&self) {}

    fn generate(&self, req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError> {
        let round = {
            let mut guard = self.reqs.lock().unwrap();
            let r = guard.len();
            guard.push(req);
            r
        };
        if round == 0 {
            let mut args = std::collections::HashMap::new();
            args.insert("query".to_string(), self.query.clone());
            let wire = tool_wire::format_call(&ToolCall {
                tool: "search_tools".to_string(),
                args,
            });
            sink.on_chunk(wire);
        } else {
            sink.on_chunk("Done.".into());
        }
        Ok(())
    }

    fn cancel(&self) {}
}

struct StubHost;

impl PhoneHost for StubHost {
    fn now_local(&self) -> String {
        "2026-12-22T23:00".into()
    }

    fn apps(&self) -> Vec<AppSearchItem> {
        Vec::new()
    }

    fn options(&self) -> LlmOptions {
        LlmOptions {
            context_tokens: 4096,
            temperature: 0.7,
            thinking_tokens: 0,
        }
    }

    fn model_id(&self) -> String {
        "qwen35-2b-q40".into()
    }

    fn known_context(&self, _: String, _: Vec<ChatTurn>, _: i32) -> KnownContext {
        KnownContext::default()
    }

    fn run_step(&self, _: i64, _: ToolCall, _: bool) -> ToolResult {
        ToolResult::default()
    }

    fn run_screen_task(&self, _: i64, _: String, _: String) -> Option<ToolResult> {
        None
    }

    fn after_turn(&self, _: String, _: Vec<ChatTurn>, _: i32) {}

    fn trace(&self, _: String) {}
}

struct NullListener;

impl TurnListener for NullListener {
    fn on_event(&self, _: TurnEvent) {}
}

fn shipped_skills() -> Vec<Skill> {
    let root = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../skills");
    let mut folders: Vec<PathBuf> = fs::read_dir(&root)
        .expect("packages/skills exists")
        .filter_map(|e| e.ok().map(|e| e.path()))
        .filter(|p| p.is_dir())
        .collect();
    folders.sort();
    let names: HashSet<String> = all_specs().into_iter().map(|s| s.name).collect();
    folders
        .into_iter()
        .filter_map(|dir| {
            let id = dir.file_name()?.to_str()?;
            let text = fs::read_to_string(dir.join("SKILL.md")).ok()?;
            parse_skill(id, &text, &names)
        })
        .collect()
}

struct Case {
    id: &'static str,
    input: &'static str,
    query: &'static str,
    expected_tool: &'static str,
}

const CASES: &[Case] = &[
    Case {
        id: "timer",
        input: "set a timer for 2 minutes",
        query: "timer",
        expected_tool: "set_timer",
    },
    Case {
        id: "alarm",
        input: "wake me up at 7 tomorrow",
        query: "alarm",
        expected_tool: "set_alarm",
    },
    Case {
        id: "flashlight",
        input: "turn on the torch",
        query: "flashlight",
        expected_tool: "flashlight",
    },
    Case {
        id: "remind",
        input: "remind me to call mom at 6pm",
        query: "remind",
        expected_tool: "remind",
    },
    Case {
        id: "volume",
        input: "turn the volume down",
        query: "volume",
        expected_tool: "display_sound",
    },
    Case {
        id: "brightness",
        input: "make the screen brighter",
        query: "brightness",
        expected_tool: "display_sound",
    },
    Case {
        id: "note",
        input: "save a note: buy milk",
        query: "note",
        expected_tool: "note",
    },
    Case {
        id: "open_app",
        input: "open spotify",
        query: "open app",
        expected_tool: "open_app",
    },
    Case {
        id: "calendar",
        input: "what's on my calendar today",
        query: "calendar",
        expected_tool: "read_calendar",
    },
    Case {
        id: "message",
        input: "text mom I'm running late",
        query: "message",
        expected_tool: "message",
    },
    Case {
        id: "phone_call",
        input: "call dad",
        query: "call",
        expected_tool: "phone_call",
    },
    Case {
        id: "weather",
        input: "what's the weather in Pune",
        query: "weather",
        expected_tool: "web_search",
    },
];

fn capture(case: &Case, mode: FoundToolsMode) -> (LlmRequest, LlmRequest) {
    set_found_tools_call_mode_for_test(Some(mode));
    let brain = TurnBrain::new();
    let llm = CaptureLlm {
        query: case.query.to_string(),
        reqs: Mutex::new(Vec::new()),
    };
    let host = StubHost;
    let listener: Arc<dyn TurnListener> = Arc::new(NullListener);
    let cfg = TurnConfig {
        specs: all_specs(),
        skills: shipped_skills(),
        ..TurnConfig::default()
    };
    brain.run_turn(
        1,
        case.input.to_string(),
        Vec::new(),
        cfg,
        &host,
        &llm,
        listener,
        Arc::new(AtomicBool::new(false)),
    );
    set_found_tools_call_mode_for_test(None);
    let mut reqs = llm.reqs.lock().unwrap();
    assert!(
        reqs.len() >= 2,
        "expected >= 2 rounds for {}, got {}",
        case.id,
        reqs.len()
    );
    let round2 = reqs.remove(1);
    let round1 = reqs.remove(0);
    (round1, round2)
}

#[test]
#[ignore = "writes target/round2/ fixtures for Task 3b quality gate"]
fn write_round2_fixtures() {
    let out_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../target/round2");
    fs::create_dir_all(&out_dir).expect("create target/round2");

    let mut entries: Vec<Value> = Vec::new();
    for case in CASES {
        for (label, mode) in [
            ("shown", FoundToolsMode::Shown),
            ("lazy", FoundToolsMode::CallableLazy),
            ("required", FoundToolsMode::CallableRequired),
        ] {
            let (round1, round2) = capture(case, mode);
            let path = out_dir.join(format!("{}-{label}.json", case.id));
            let doc = json!({
                "id": case.id,
                "mode": label,
                "input": case.input,
                "query": case.query,
                "expected_tool": case.expected_tool,
                "round1": round1,
                "round2": round2,
            });
            fs::write(&path, serde_json::to_string_pretty(&doc).unwrap()).expect("write fixture");
            entries.push(json!({
                "id": case.id,
                "mode": label,
                "file": format!("{}-{label}.json", case.id),
            }));
        }
    }
    let index_path = out_dir.join("index.json");
    fs::write(&index_path, serde_json::to_string_pretty(&entries).unwrap()).expect("write index");
    println!("Wrote {} fixtures to {}", entries.len(), out_dir.display());
}

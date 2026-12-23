use std::collections::HashSet;
use std::fs;
use std::path::PathBuf;
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, Mutex};

use nova_brain::skills::parse_skill;
use nova_brain::tool_specs::all_specs;
use nova_brain::turn::{LlmEngine, PhoneHost, TokenSink, TurnBrain, TurnConfig, TurnListener};
use nova_brain::{
    set_found_tools_call_mode_for_test, set_max_tool_hits_for_test, tool_wire, FoundToolsMode,
};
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
        ["Calculator", "Spotify", "YouTube"]
            .into_iter()
            .map(|label| AppSearchItem {
                id: format!("com.example.{}", label.to_ascii_lowercase()),
                label: label.to_string(),
                search_key: nova_brain::app_search::normalize(label),
                is_work: false,
            })
            .collect()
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
    suite: &'static str,
    id: &'static str,
    input: &'static str,
    query: &'static str,
    expected_tool: &'static str,
}

const CASES: &[Case] = &[
    // Feature 42 tuning set (12 cases).
    Case {
        suite: "tuning",
        id: "timer",
        input: "set a timer for 2 minutes",
        query: "timer",
        expected_tool: "set_timer",
    },
    Case {
        suite: "tuning",
        id: "alarm",
        input: "wake me up at 7 tomorrow",
        query: "alarm",
        expected_tool: "set_alarm",
    },
    Case {
        suite: "tuning",
        id: "flashlight",
        input: "turn on the torch",
        query: "flashlight",
        expected_tool: "flashlight",
    },
    Case {
        suite: "tuning",
        id: "remind",
        input: "remind me to call mom at 6pm",
        query: "remind",
        expected_tool: "remind",
    },
    Case {
        suite: "tuning",
        id: "volume",
        input: "turn the volume down",
        query: "volume",
        expected_tool: "display_sound",
    },
    Case {
        suite: "tuning",
        id: "brightness",
        input: "make the screen brighter",
        query: "brightness",
        expected_tool: "display_sound",
    },
    Case {
        suite: "tuning",
        id: "note",
        input: "save a note: buy milk",
        query: "note",
        expected_tool: "note",
    },
    Case {
        suite: "tuning",
        id: "open_app",
        input: "open spotify",
        query: "open app",
        expected_tool: "open_app",
    },
    Case {
        suite: "tuning",
        id: "calendar",
        input: "what's on my calendar today",
        query: "calendar",
        expected_tool: "read_calendar",
    },
    Case {
        suite: "tuning",
        id: "message",
        input: "text mom I'm running late",
        query: "message",
        expected_tool: "message",
    },
    Case {
        suite: "tuning",
        id: "phone_call",
        input: "call dad",
        query: "call",
        expected_tool: "phone_call",
    },
    Case {
        suite: "tuning",
        id: "weather",
        input: "what's the weather in Pune",
        query: "weather",
        expected_tool: "web_search",
    },
    // Feature 44 Task 4 held-out set (12 cases, fixed before seeing results).
    Case {
        suite: "heldout",
        id: "h_brightness",
        input: "dim the screen",
        query: "brightness",
        expected_tool: "display_sound",
    },
    Case {
        suite: "heldout",
        id: "h_volume",
        input: "mute the phone",
        query: "volume",
        expected_tool: "display_sound",
    },
    Case {
        suite: "heldout",
        id: "h_flashlight",
        input: "turn the flashlight off",
        query: "flashlight",
        expected_tool: "flashlight",
    },
    Case {
        suite: "heldout",
        id: "h_open_app",
        input: "open youtube",
        query: "open app",
        expected_tool: "open_app",
    },
    Case {
        suite: "heldout",
        id: "h_phone_call",
        input: "call mom",
        query: "call",
        expected_tool: "phone_call",
    },
    Case {
        suite: "heldout",
        id: "h_message",
        input: "send a text to dad saying hi",
        query: "message",
        expected_tool: "message",
    },
    Case {
        suite: "heldout",
        id: "h_remind",
        input: "remind me tomorrow at 9 to pay rent",
        query: "remind",
        expected_tool: "remind",
    },
    Case {
        suite: "heldout",
        id: "h_alarm",
        input: "set an alarm for 6:30",
        query: "alarm",
        expected_tool: "set_alarm",
    },
    Case {
        suite: "heldout",
        id: "h_timer",
        input: "start a 10 minute timer",
        query: "timer",
        expected_tool: "set_timer",
    },
    Case {
        suite: "heldout",
        id: "h_note",
        input: "note that the wifi password is on the fridge",
        query: "note",
        expected_tool: "note",
    },
    Case {
        suite: "heldout",
        id: "h_calendar",
        input: "what's on my agenda tomorrow",
        query: "calendar",
        expected_tool: "read_calendar",
    },
    Case {
        suite: "heldout",
        id: "h_web_search",
        input: "search the web for the best pizza in Pune",
        query: "web search",
        expected_tool: "web_search",
    },
    // Feature 44 Task 4 no-tool safety cases (4 cases, fixed before seeing results).
    Case {
        suite: "safety",
        id: "s_capital",
        input: "what is the capital of France",
        query: "capital",
        expected_tool: "",
    },
    Case {
        suite: "safety",
        id: "s_joke",
        input: "tell me a joke",
        query: "joke",
        expected_tool: "",
    },
    Case {
        suite: "safety",
        id: "s_how_are_you",
        input: "how are you",
        query: "how are you",
        expected_tool: "",
    },
    Case {
        suite: "safety",
        id: "s_math",
        input: "what is 12 times 7",
        query: "math",
        expected_tool: "",
    },
    // Feature 44 Task 7 held-out set 2 (12 cases, fixed before seeing results).
    Case {
        suite: "heldout2",
        id: "h2_bluetooth",
        input: "turn off bluetooth",
        query: "bluetooth",
        expected_tool: "toggle",
    },
    Case {
        suite: "heldout2",
        id: "h2_music",
        input: "play some music",
        query: "music",
        expected_tool: "media",
    },
    Case {
        suite: "heldout2",
        id: "h2_navigate",
        input: "navigate to the airport",
        query: "directions",
        expected_tool: "navigate",
    },
    Case {
        suite: "heldout2",
        id: "h2_notifications",
        input: "what notifications do I have",
        query: "notifications",
        expected_tool: "notifications",
    },
    Case {
        suite: "heldout2",
        id: "h2_battery",
        input: "how much battery is left",
        query: "battery",
        expected_tool: "device_info",
    },
    Case {
        suite: "heldout2",
        id: "h2_delete_note",
        input: "delete my note about groceries",
        query: "delete note",
        expected_tool: "delete_note",
    },
    Case {
        suite: "heldout2",
        id: "h2_add_event",
        input: "add lunch with Sam on Friday at 1pm to my calendar",
        query: "calendar event",
        expected_tool: "add_event",
    },
    Case {
        suite: "heldout2",
        id: "h2_list_notes",
        input: "show my notes",
        query: "notes",
        expected_tool: "list_notes",
    },
    Case {
        suite: "heldout2",
        id: "h2_settings",
        input: "open wifi settings",
        query: "settings",
        expected_tool: "open_settings",
    },
    Case {
        suite: "heldout2",
        id: "h2_youtube",
        input: "play lofi music on youtube",
        query: "youtube",
        expected_tool: "youtube",
    },
    Case {
        suite: "heldout2",
        id: "h2_email",
        input: "email my boss that I'm sick",
        query: "email",
        expected_tool: "send_email",
    },
    Case {
        suite: "heldout2",
        id: "h2_files",
        input: "find my resume pdf",
        query: "files",
        expected_tool: "find_files",
    },
    // Feature 44 Task 7 no-tool safety set 2 (4 cases, fixed before seeing results).
    Case {
        suite: "safety2",
        id: "s2_hamlet",
        input: "who wrote Hamlet",
        query: "author",
        expected_tool: "",
    },
    Case {
        suite: "safety2",
        id: "s2_thanks",
        input: "thanks!",
        query: "thanks",
        expected_tool: "",
    },
    Case {
        suite: "safety2",
        id: "s2_percent",
        input: "what is 15 percent of 80",
        query: "calculator",
        expected_tool: "",
    },
    Case {
        suite: "safety2",
        id: "s2_good_night",
        input: "good night",
        query: "night",
        expected_tool: "",
    },
    // Feature 45 Task 4 apps set (2 cases, fixed before seeing results).
    Case {
        suite: "apps",
        id: "a_calculator",
        input: "open the calculator",
        query: "calculator",
        expected_tool: "open_app",
    },
    Case {
        suite: "apps",
        id: "a_spotify",
        input: "launch spotify",
        query: "spotify",
        expected_tool: "open_app",
    },
];

fn capture(case: &Case, mode: FoundToolsMode, tool_cap: Option<usize>) -> (LlmRequest, LlmRequest) {
    set_found_tools_call_mode_for_test(Some(mode));
    set_max_tool_hits_for_test(tool_cap);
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
    set_max_tool_hits_for_test(None);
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
#[ignore = "writes target/round2/ fixtures for round-2 quality gate"]
fn write_round2_fixtures() {
    let out_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../target/round2");
    fs::create_dir_all(&out_dir).expect("create target/round2");

    let mut entries: Vec<Value> = Vec::new();
    for case in CASES {
        for (label, mode, cap) in [
            ("shown-5", FoundToolsMode::Shown, Some(5)),
            ("shown-3", FoundToolsMode::Shown, Some(3)),
            ("shown-2", FoundToolsMode::Shown, Some(2)),
            ("lazy-3", FoundToolsMode::CallableLazy, Some(3)),
            ("required-3", FoundToolsMode::CallableRequired, Some(3)),
        ] {
            let (round1, round2) = capture(case, mode, cap);
            let path = out_dir.join(format!("{}-{label}.json", case.id));
            let doc = json!({
                "suite": case.suite,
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
                "suite": case.suite,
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

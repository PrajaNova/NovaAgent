//! Multi-turn conversation eval through ONE TurnBrain with history passed along.
//! EVAL_MODEL=/path.gguf cargo test -p nova-ffi --features runtime-llamacpp --release conversation_eval -- --ignored --nocapture
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::Instant;

use super::*;

struct Slot(String);
impl SlotHost for Slot {
    fn model_file(&self) -> Result<Option<String>, FfiLlmError> {
        Ok(Some(self.0.clone()))
    }
    fn gate(&self, _p: String, _v: bool) -> Result<(), FfiLlmError> {
        Ok(())
    }
    fn on_loaded(&self, _p: String, _v: bool) {}
    fn after_first_reply(&self, _p: String, _v: bool) {}
    fn on_state_changed(&self, s: SlotState) {
        eprintln!("slot: {s:?}");
    }
    fn on_switching_changed(&self, _s: u32) {}
    fn schedule_unload(&self, _d: u64, _t: u64) {}
    fn cancel_unload(&self) {}
    fn set_parked(&self, _p: bool) {}
}

#[derive(Default)]
struct Rec {
    model_calls: Vec<String>,
    host_calls: Vec<(String, HashMap<String, String>)>,
    traces: Vec<String>,
    reply: String,
    tainted: bool,
}

struct Host {
    rec: Arc<Mutex<Rec>>,
    opts: LlmOptions,
    model: String,
}

fn fake_result(tool: &str, args: &HashMap<String, String>) -> String {
    match tool {
        "flashlight" => {
            if args.get("state").map(String::as_str) == Some("off") {
                "Flashlight turned off.".into()
            } else {
                "Flashlight turned on.".into()
            }
        }
        "device_info" => "Battery 64%, charging no, storage 40 GB free".into(),
        "note" => "Note saved.".into(),
        "list_notes" => "1. buy tea and sugar (id 1)".into(),
        _ => "Done.".into(),
    }
}

impl PhoneHost for Host {
    fn now_local(&self) -> String {
        "2026-12-25T15:00".into()
    }
    fn apps(&self) -> Vec<AppSearchItem> {
        vec![]
    }
    fn options(&self) -> LlmOptions {
        self.opts
    }
    fn model_id(&self) -> String {
        self.model.clone()
    }
    fn known_context(&self, _i: String, h: Vec<ChatTurn>, _m: i32) -> KnownContext {
        KnownContext {
            facts: String::new(),
            summary: String::new(),
            unsummarised: h,
            front_app: String::new(),
        }
    }
    fn run_step(&self, _t: i64, call: ToolCall, _c: bool) -> ToolResult {
        let text = fake_result(&call.tool, &call.args);
        self.rec
            .lock()
            .unwrap()
            .host_calls
            .push((call.tool, call.args));
        ToolResult {
            text,
            is_error: false,
            outcome: ToolOutcome::Completed,
            description: None,
        }
    }
    fn run_screen_task(&self, _t: i64, _app: String, _goal: String) -> Option<ToolResult> {
        None
    }
    fn after_turn(&self, _i: String, _h: Vec<ChatTurn>, _m: i32) {}
    fn trace(&self, msg: String) {
        let mut r = self.rec.lock().unwrap();
        if let Some(rest) = msg.split(" call=").nth(1) {
            let name = rest.split(' ').next().unwrap_or("").to_string();
            if name != "null" {
                r.model_calls.push(name);
            }
        }
        r.traces.push(msg);
    }
}

struct Listen(Arc<Mutex<Rec>>);
impl TurnListener for Listen {
    fn on_event(&self, e: TurnEvent) {
        match e {
            TurnEvent::TextDelta { text } => self.0.lock().unwrap().reply.push_str(&text),
            TurnEvent::ReplyTainted => self.0.lock().unwrap().tainted = true,
            _ => {}
        }
    }
}

struct Step {
    input: &'static str,
    /// Expected `(exec_tool, required_arg_substrings)`. Empty means no action tool should run.
    expect: &'static [(&'static str, &'static [&'static str])],
}

const CONVERSATIONS: &[(&str, &[Step])] = &[
    (
        "torch_toggle",
        &[
            Step {
                input: "turn on the torch",
                expect: &[("flashlight", &["state=on"])],
            },
            Step {
                input: "turn off the torch",
                expect: &[("flashlight", &["state=off"])],
            },
            Step {
                input: "turn on the torch",
                expect: &[("flashlight", &["state=on"])],
            },
            Step {
                input: "turn off the torch",
                expect: &[("flashlight", &["state=off"])],
            },
        ],
    ),
    (
        "torch_and_battery_after_battery",
        &[
            Step {
                input: "how much battery is left",
                expect: &[("device_info", &[])],
            },
            Step {
                input: "turn on the torch and tell me the battery",
                expect: &[("flashlight", &["state=on"]), ("device_info", &[])],
            },
            Step {
                input: "turn off the torch",
                expect: &[("flashlight", &["state=off"])],
            },
        ],
    ),
    (
        "save_and_show_notes",
        &[
            Step {
                input: "save a note: buy tea and sugar",
                expect: &[("note", &["tea"])],
            },
            Step {
                input: "show my notes",
                expect: &[("list_notes", &[])],
            },
        ],
    ),
    (
        "chitchat_between_actions",
        &[
            Step {
                input: "turn on the torch",
                expect: &[("flashlight", &["state=on"])],
            },
            Step {
                input: "hi",
                expect: &[],
            },
            Step {
                input: "turn off the torch",
                expect: &[("flashlight", &["state=off"])],
            },
        ],
    ),
];

fn actual_calls(rec: &Rec) -> Vec<(String, String)> {
    let mut out: Vec<(String, String)> = rec
        .host_calls
        .iter()
        .filter(|(t, _)| !matches!(t.as_str(), "search_tools" | "skill_read"))
        .map(|(t, a)| {
            let mut kv: Vec<String> = a.iter().map(|(k, v)| format!("{k}={v}")).collect();
            kv.sort();
            (t.clone(), kv.join(" "))
        })
        .collect();
    if rec.model_calls.iter().any(|c| c == "get_time") && !out.iter().any(|(t, _)| t == "get_time")
    {
        out.push(("get_time".into(), String::new()));
    }
    out
}

fn step_matches(actual: &[(String, String)], expect: &[(&str, &[&str])]) -> bool {
    if expect.is_empty() {
        return actual.is_empty();
    }
    expect.iter().all(|(tool, args)| {
        actual.iter().any(|(at, aa)| {
            at == tool
                && args
                    .iter()
                    .all(|sub| aa.to_lowercase().contains(&sub.to_lowercase()))
        })
    })
}

#[test]
#[ignore]
fn conversation_eval() {
    let path = std::env::var("EVAL_MODEL").expect("EVAL_MODEL");
    let cpu_only = std::env::var("EVAL_CPU").map(|v| v == "1").unwrap_or(false);
    let name = std::path::Path::new(&path)
        .file_stem()
        .unwrap()
        .to_string_lossy()
        .to_string();
    let opts = LlmOptions {
        context_tokens: 8192,
        temperature: 0.1,
        thinking_tokens: 0,
        cpu_only,
    };
    let slot = ModelSlot::new(Arc::new(Slot(path)), true, 3_600_000);
    slot.set_load_options(opts);
    slot.warm_up().expect("load");

    let core = Core::new();
    let specs = core.all_tool_specs();
    let known: Vec<String> = specs.iter().map(|s| s.name.clone()).collect();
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

    let mut pass = 0usize;
    let mut total = 0usize;
    let mut secs = 0.0;
    let mut tid = 0i64;
    let mut out = String::new();

    for (conv_name, steps) in CONVERSATIONS {
        let brain = TurnBrain::new();
        let mut history: Vec<ChatTurn> = Vec::new();
        for (i, step) in steps.iter().enumerate() {
            tid += 1;
            let rec = Arc::new(Mutex::new(Rec::default()));
            let host = Arc::new(Host {
                rec: rec.clone(),
                opts,
                model: name.clone(),
            });
            let cfg = TurnConfig {
                max_tokens: 256,
                min_free_tokens: 400,
                specs: specs.clone(),
                skills: skills.clone(),
                learns: false,
                front_app: None,
                allow_list: vec![],
                picked_skill: None,
            };
            let handle = TurnHandle::new(slot.clone());
            let t0 = Instant::now();
            brain.run_turn(
                tid,
                step.input.to_string(),
                history.clone(),
                cfg,
                host,
                slot.clone(),
                None,
                TurnSource::Brain,
                Arc::new(Listen(rec.clone())),
                handle,
                None,
            );
            let dt = t0.elapsed().as_secs_f64();
            secs += dt;
            let r = rec.lock().unwrap();
            let got = actual_calls(&r);
            let ok = step_matches(&got, step.expect);
            total += 1;
            if ok {
                pass += 1;
            }
            let got_str = if got.is_empty() {
                "-".to_string()
            } else {
                got.iter()
                    .map(|(t, a)| {
                        if a.is_empty() {
                            t.clone()
                        } else {
                            format!("{t}({a})")
                        }
                    })
                    .collect::<Vec<_>>()
                    .join(", ")
            };
            let line = format!(
                "{}\t{conv_name}[{i}]\t{:.1}s\t{}\tgot={got_str}\twant={:?}\tmodel={:?}\treply={:?}\n",
                if ok { "PASS" } else { "FAIL" },
                dt,
                step.input,
                step.expect,
                r.model_calls,
                r.reply
                    .chars()
                    .take(120)
                    .collect::<String>()
                    .replace('\n', " "),
            );
            eprint!("{line}");
            out.push_str(&line);
            if !ok {
                for t in &r.traces {
                    out.push_str(&format!(
                        "    {}\n",
                        t.chars().take(400).collect::<String>()
                    ));
                }
            }
            history.push(ChatTurn {
                from_user: true,
                text: step.input.to_string(),
                tainted: false,
                from_file: false,
            });
            history.push(ChatTurn {
                from_user: false,
                text: r.reply.clone(),
                tainted: r.tainted,
                from_file: false,
            });
        }
    }

    let summary = format!(
        "CONVERSATION EVAL {name} cpu_only={cpu_only}: {pass}/{total} turns passed, avg {:.1}s/turn\n",
        secs / total.max(1) as f64
    );
    eprint!("{summary}");
    out.push_str(&summary);
    if let Ok(p) = std::env::var("EVAL_OUT") {
        std::fs::write(p, out).unwrap();
    }
}

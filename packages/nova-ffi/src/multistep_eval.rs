//! Multi-step eval through the real turn loop on a real GGUF.
//!
//! Each case is a request that needs 2–3 actions in order; some later actions need a value
//! from an earlier tool result (a note id, an event time, a headline). The host fakes every
//! tool result and approves every confirm card.
//!
//! EVAL_MODEL=/path.gguf [EVAL_LORA=/adapter.gguf] [EVAL_RUNS=2] [EVAL_ONLY=substr] [EVAL_OUT=file] \
//!   cargo test -p nova-ffi --features runtime-llamacpp --release multistep_eval -- --ignored --nocapture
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
    fn on_state_changed(&self, _s: SlotState) {}
    fn on_switching_changed(&self, _s: u32) {}
    fn schedule_unload(&self, _d: u64, _t: u64) {}
    fn cancel_unload(&self) {}
    fn set_parked(&self, _p: bool) {}
}

#[derive(Default)]
struct Rec {
    /// (exec tool, args, asked first)
    host_calls: Vec<(String, HashMap<String, String>, bool)>,
    model_calls: Vec<String>,
    traces: Vec<String>,
    reply: String,
}

struct Host {
    rec: Arc<Mutex<Rec>>,
    opts: LlmOptions,
    model: String,
}

fn fake_result(tool: &str, args: &HashMap<String, String>) -> String {
    let all = args
        .values()
        .cloned()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase();
    match tool {
        "list_notes" => {
            "1. buy milk and eggs (id 7)\n2. call the bank (id 8)\n3. gym at 6 (id 9)".into()
        }
        "read_calendar" => {
            if all.contains("tomorrow") {
                "Tomorrow: 09:30 Team review; 13:00 Lunch with Priya".into()
            } else {
                "Today: 10:00 Standup; 15:00 Dentist (Dr Mehta)".into()
            }
        }
        "web_search" => {
            if all.contains("weather") {
                "1. Pune weather today: 31°C, sunny, light wind (example.com)".into()
            } else {
                "1. SpaceX launches Starship flight 12 from Texas (example.com)\n2. Starship booster caught again (example.org)".into()
            }
        }
        "find_files" => {
            if all.contains("screenshot") {
                "Pictures/Screenshots/s1.png\nPictures/Screenshots/s2.png".into()
            } else {
                "Downloads/report.txt".into()
            }
        }
        "read_file" => "Quarterly report: sales up 4%, costs down 2%.".into(),
        "device_info" => "Battery 62%, charging no, storage 40 GB free".into(),
        "notifications" => "WhatsApp: Rahul: are you coming tonight?".into(),
        _ => "Done.".into(),
    }
}

impl PhoneHost for Host {
    fn now_local(&self) -> String {
        "2026-12-24T11:00".into()
    }
    fn apps(&self) -> Vec<AppSearchItem> {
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
        .map(|a| AppSearchItem {
            id: format!("com.example.{}", a.to_lowercase()),
            label: a.to_string(),
            search_key: a.to_lowercase(),
            is_work: false,
        })
        .collect()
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
    fn run_step(&self, _t: i64, call: ToolCall, confirm: bool) -> ToolResult {
        let text = fake_result(&call.tool, &call.args);
        self.rec
            .lock()
            .unwrap()
            .host_calls
            .push((call.tool, call.args, confirm));
        ToolResult {
            text,
            is_error: false,
            outcome: ToolOutcome::Completed,
            description: None,
        }
    }
    fn run_screen_task(&self, _t: i64, app: String, goal: String) -> Option<ToolResult> {
        let mut a = HashMap::new();
        a.insert("app".into(), app);
        a.insert("task".into(), goal);
        self.rec
            .lock()
            .unwrap()
            .host_calls
            .push(("use_app".into(), a, true));
        Some(ToolResult {
            text: "Done.".into(),
            is_error: false,
            outcome: ToolOutcome::Completed,
            description: None,
        })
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
        if let TurnEvent::TextDelta { text } = e {
            self.0.lock().unwrap().reply.push_str(&text);
        }
    }
}

/// One expected action: accepted exec tool names, and argument checks. Each check is a set of
/// `|`-separated alternatives, one of which must appear (lowercase) in the call's `k=v` text.
struct Step {
    tools: &'static [&'static str],
    args: &'static [&'static str],
}

struct Case {
    req: &'static str,
    steps: &'static [Step],
    /// `|`-separated alternatives the final reply must contain; "" = no check.
    reply: &'static str,
}

const fn st(tools: &'static [&'static str], args: &'static [&'static str]) -> Step {
    Step { tools, args }
}

/// Requests are worded differently from anything in a LoRA training set (`scripts/lora/`).
const CASES: &[Case] = &[
    Case {
        req: "Turn on the torch and set a timer for 5 minutes",
        steps: &[st(&["flashlight"], &["on"]), st(&["set_timer"], &["300"])],
        reply: "",
    },
    Case {
        req: "Set an alarm for 7 am and turn on do not disturb",
        steps: &[st(&["set_alarm"], &["7"]), st(&["toggle"], &["dnd"])],
        reply: "",
    },
    Case {
        req: "Pause the music and set the volume to 20 percent",
        steps: &[st(&["media"], &["pause"]), st(&["display_sound"], &["volume_set", "20"])],
        reply: "",
    },
    Case {
        req: "Save a note to buy bread, then show me all my notes",
        steps: &[st(&["note"], &["bread"]), st(&["list_notes"], &[])],
        reply: "",
    },
    Case {
        req: "Show my notes and delete the one about milk",
        steps: &[st(&["list_notes"], &[]), st(&["delete_note"], &["id=7"])],
        reply: "",
    },
    Case {
        req: "Check my calendar for today and text Rahul what time my dentist appointment is",
        steps: &[
            st(&["read_calendar"], &[]),
            st(&["message", "whatsapp"], &["rahul", "15|3 pm|3pm|3:00|3 p.m"]),
        ],
        reply: "",
    },
    Case {
        req: "Search the web for SpaceX news and save the top headline as a note",
        steps: &[st(&["web_search"], &["spacex"]), st(&["note"], &["starship"])],
        reply: "",
    },
    Case {
        req: "Look up today's weather in Pune and text it to Mom",
        steps: &[
            st(&["web_search"], &["pune"]),
            st(&["message", "whatsapp"], &["mom", "31|sunny"]),
        ],
        reply: "",
    },
    Case {
        req: "Find report.txt in Downloads and tell me what it says",
        steps: &[st(&["find_files", "read_file"], &["report"]), st(&["read_file"], &["report"])],
        reply: "4%|4 percent|sales",
    },
    Case {
        req: "How much battery is left? Also dim the screen",
        steps: &[
            st(&["device_info"], &[]),
            st(&["display_sound"], &["brightness_down|brightness_set"]),
        ],
        reply: "62",
    },
    Case {
        req: "Read my notifications and reply to Rahul on WhatsApp that I'll be there at 8",
        steps: &[st(&["notifications"], &[]), st(&["whatsapp", "message"], &["rahul", "8"])],
        reply: "",
    },
    Case {
        req: "Add lunch with Sam tomorrow at 1 pm to my calendar and remind me at 12:30 pm tomorrow to leave",
        steps: &[st(&["add_event"], &["sam"]), st(&["remind"], &["12"])],
        reply: "",
    },
    Case {
        req: "What's on my calendar tomorrow? Set an alarm 30 minutes before the first event",
        steps: &[st(&["read_calendar"], &["tomorrow"]), st(&["set_alarm"], &["9"])],
        reply: "",
    },
    Case {
        req: "Find my screenshots and delete them",
        steps: &[st(&["find_files"], &["screenshot"]), st(&["delete_files"], &["s1|screenshot"])],
        reply: "",
    },
    Case {
        req: "Turn off Wi-Fi, turn on Bluetooth and set brightness to 50 percent",
        steps: &[
            st(&["toggle"], &["wifi"]),
            st(&["toggle"], &["bluetooth"]),
            st(&["display_sound"], &["brightness_set", "50"]),
        ],
        reply: "",
    },
    Case {
        req: "Turn on the flashlight, set a 2 minute timer and save a note saying tea is brewing",
        steps: &[
            st(&["flashlight"], &["on"]),
            st(&["set_timer"], &["120"]),
            st(&["note"], &["tea"]),
        ],
        reply: "",
    },
];

fn args_text(a: &HashMap<String, String>) -> String {
    let mut kv: Vec<String> = a.iter().map(|(k, v)| format!("{k}={v}")).collect();
    kv.sort();
    kv.join(" ").to_lowercase()
}

fn step_matches(step: &Step, tool: &str, args: &str) -> bool {
    step.tools.contains(&tool)
        && step
            .args
            .iter()
            .all(|alts| alts.split('|').any(|a| args.contains(a)))
}

/// Matches expected steps as an in-order subsequence of the host calls.
/// Returns (steps matched, extra action calls that matched no step).
fn score(case: &Case, calls: &[(String, String)]) -> (usize, usize) {
    let mut next = 0;
    let mut extra = 0;
    for (t, a) in calls {
        if next < case.steps.len() && step_matches(&case.steps[next], t, a) {
            next += 1;
        } else if !case.steps.iter().any(|s| s.tools.contains(&t.as_str())) {
            extra += 1;
        }
    }
    (next, extra)
}

#[test]
#[ignore]
fn multistep_eval() {
    let path = std::env::var("EVAL_MODEL").expect("EVAL_MODEL");
    let runs: usize = std::env::var("EVAL_RUNS")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(2);
    let only: Option<String> = std::env::var("EVAL_ONLY").ok();
    let lora = std::env::var("EVAL_LORA").ok().filter(|s| !s.is_empty());
    let ctx: i32 = std::env::var("EVAL_CTX")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(4096);
    let name = std::path::Path::new(&path)
        .file_stem()
        .unwrap()
        .to_string_lossy()
        .to_string();
    let label = match &lora {
        Some(l) => format!(
            "{name}+{}",
            std::path::Path::new(l)
                .file_stem()
                .unwrap()
                .to_string_lossy()
        ),
        None => name.clone(),
    };
    let opts = LlmOptions {
        context_tokens: ctx,
        temperature: 0.1,
        thinking_tokens: 0,
        cpu_only: true,
    };
    // The runtime reads NOVA_LORA_PATH at load time (experiment hook in runtime-llamacpp).
    match &lora {
        Some(l) => std::env::set_var("NOVA_LORA_PATH", l),
        None => std::env::remove_var("NOVA_LORA_PATH"),
    }
    let slot = ModelSlot::new(Arc::new(Slot(path.clone())), true, 3_600_000);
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

    let brain = TurnBrain::new();
    let (mut total, mut full, mut steps_ok, mut steps_all, mut extras, mut reply_ok, mut too_many) =
        (0, 0, 0, 0, 0, 0, 0);
    let mut secs = 0.0;
    let mut tid = 0i64;
    let mut out = String::new();
    for case in CASES {
        if let Some(o) = &only {
            if !case.req.to_lowercase().contains(&o.to_lowercase()) {
                continue;
            }
        }
        for run in 0..runs {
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
                case.req.to_string(),
                vec![],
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
            let calls: Vec<(String, String)> = r
                .host_calls
                .iter()
                .filter(|(t, _, _)| !matches!(t.as_str(), "search_tools" | "skill_read"))
                .map(|(t, a, _)| (t.clone(), args_text(a)))
                .collect();
            let (matched, extra) = score(case, &calls);
            let need = case.steps.len();
            let rep = r.reply.to_lowercase();
            let rok = case.reply.is_empty() || case.reply.split('|').any(|a| rep.contains(a));
            let hit_limit = r.reply.contains(nova_brain::turn::TOO_MANY_STEPS);
            total += 1;
            steps_ok += matched;
            steps_all += need;
            extras += extra;
            if rok {
                reply_ok += 1;
            }
            if hit_limit {
                too_many += 1;
            }
            let pass = matched == need && extra == 0 && rok;
            if pass {
                full += 1;
            }
            let line = format!(
                "{}\t{matched}/{need}\textra={extra}\t{}{}\t{:.1}s\t{}\tcalls={:?}\tmodel={:?}\treply={:?}\n",
                if pass { "PASS" } else { "FAIL" },
                if rok { "" } else { "BADREPLY " },
                if hit_limit { "ROUNDLIMIT" } else { "" },
                dt,
                case.req,
                calls.iter().map(|(t, a)| format!("{t}({a})")).collect::<Vec<_>>(),
                r.model_calls,
                r.reply.chars().take(160).collect::<String>().replace('\n', " "),
            );
            eprint!("[{run}] {line}");
            out.push_str(&line);
            if !pass {
                for t in &r.traces {
                    out.push_str(&format!(
                        "    {}\n",
                        t.chars().take(400).collect::<String>()
                    ));
                }
            }
        }
    }
    let summary = format!(
        "MODEL {label} ctx={ctx}: full pass {full}/{total}, steps {steps_ok}/{steps_all}, \
         extra calls {extras}, reply ok {reply_ok}/{total}, round limit hit {too_many}, avg {:.1}s/turn\n",
        secs / total.max(1) as f64
    );
    eprint!("{summary}");
    out.push_str(&summary);
    if let Ok(p) = std::env::var("EVAL_OUT") {
        std::fs::write(p, out).unwrap();
    }
}

#[test]
fn router_eval_report() {
    let mut full = 0usize;
    let mut step_hits = 0usize;
    let mut step_total = 0usize;
    println!("=== multistep_eval router report ===");
    for case in CASES {
        let picks = nova_brain::router::predict(case.req);
        let gold_groups: Vec<Vec<&str>> = case
            .steps
            .iter()
            .map(|s| {
                s.tools
                    .iter()
                    .map(|t| nova_brain::merged_tools::merged_name_of(t).unwrap_or(t))
                    .collect()
            })
            .collect();
        let hits = gold_groups
            .iter()
            .filter(|g| g.iter().any(|t| picks.contains(t)))
            .count();
        let ok = hits == gold_groups.len();
        if ok {
            full += 1;
        }
        step_hits += hits;
        step_total += gold_groups.len();
        println!(
            "[{}] ({hits}/{}) {} | gold={gold_groups:?} | picks={picks:?}",
            if ok { "OK  " } else { "MISS" },
            gold_groups.len(),
            case.req
        );
    }
    println!(
        "multistep_eval: full={full}/{}, steps={step_hits}/{step_total} ({:.1}%)",
        CASES.len(),
        step_hits as f64 * 100.0 / step_total.max(1) as f64
    );
}

//! Scratch: every-tool eval through the real turn loop on a real GGUF. Not for commit.
//! EVAL_MODEL=/path.gguf EVAL_RUNS=3 cargo test -p nova-ffi --features runtime-llamacpp --release tool_eval -- --ignored --nocapture
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::Instant;

use super::*;

pub(super) struct Slot(pub(super) String);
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
pub(super) struct Rec {
    pub(super) model_calls: Vec<String>,
    pub(super) host_calls: Vec<(String, HashMap<String, String>)>,
    pub(super) traces: Vec<String>,
    pub(super) reply: String,
    pub(super) tainted: bool,
}

pub(super) struct Host {
    pub(super) rec: Arc<Mutex<Rec>>,
    pub(super) opts: LlmOptions,
    pub(super) model: String,
    pub(super) deny_confirm: bool,
}

fn fake_result(tool: &str) -> String {
    match tool {
        "list_notes" => "1. buy milk and eggs (id 7)\n2. call the bank (id 8)".into(),
        "read_calendar" => "10:00 Standup; 15:00 Dentist".into(),
        "web_search" => "1. SpaceX launches Starship flight 12 (example.com)".into(),
        "fetch_page" => "Example article text about solar panels.".into(),
        "find_files" => "Downloads/report.txt\nPictures/Screenshots/s1.png".into(),
        "read_file" => "Quarterly report: sales up 4%.".into(),
        "device_info" => "Battery 62%, charging no, storage 40 GB free".into(),
        "notifications" => "WhatsApp: Rahul: see you at 7".into(),
        _ => "Done.".into(),
    }
}

impl PhoneHost for Host {
    fn now_local(&self) -> String {
        "2026-12-24T15:00".into()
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
    fn run_step(&self, _t: i64, call: ToolCall, require_confirm: bool) -> ToolResult {
        self.rec
            .lock()
            .unwrap()
            .host_calls
            .push((call.tool.clone(), call.args));
        if self.deny_confirm && require_confirm {
            return ToolResult {
                text: "User cancelled".into(),
                is_error: true,
                outcome: ToolOutcome::Declined,
                description: None,
            };
        }
        let text = fake_result(&call.tool);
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
            .push(("use_app".into(), a));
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

pub(super) struct Listen(pub(super) Arc<Mutex<Rec>>);
impl TurnListener for Listen {
    fn on_event(&self, e: TurnEvent) {
        match e {
            TurnEvent::TextDelta { text } => self.0.lock().unwrap().reply.push_str(&text),
            TurnEvent::ReplyTainted => self.0.lock().unwrap().tainted = true,
            _ => {}
        }
    }
}

pub(super) fn load_skills(core: &Core, known: &[String]) -> Vec<Skill> {
    let skills_dir = concat!(env!("CARGO_MANIFEST_DIR"), "/../skills");
    let mut skills = Vec::new();
    let mut ids: Vec<_> = std::fs::read_dir(skills_dir).unwrap().flatten().collect();
    ids.sort_by_key(|e| e.file_name());
    for e in ids {
        let id = e.file_name().to_string_lossy().to_string();
        if let Ok(t) = std::fs::read_to_string(e.path().join("SKILL.md")) {
            if let Some(s) = core.parse_skill(id, t, known.to_vec()) {
                skills.push(s);
            }
        }
    }
    skills
}

/// (request, accepted first action tools (exec names), required arg substring or "")
/// "NONE" = no action tool should run.
const CASES: &[(&str, &[&str], &str)] = &[
    ("Open the camera", &["open_app"], "camera"),
    (
        "Like the first post in my Instagram feed",
        &["use_app"],
        "instagram",
    ),
    ("Call Mom", &["phone_call"], "mom"),
    ("Text Rahul that I'm running late", &["message"], "rahul"),
    ("Send an SMS to 555 1234 saying hello", &["message"], "555"),
    (
        "Email priya@example.com that the report is ready",
        &["send_email"],
        "priya",
    ),
    ("Set an alarm for 6:30 am tomorrow", &["set_alarm"], "6"),
    ("Set a timer for 10 minutes", &["set_timer"], "600"),
    ("Remind me to drink water at 4 pm", &["remind"], "water"),
    (
        "Add a meeting with Sam tomorrow at 3 pm to my calendar",
        &["add_event"],
        "sam",
    ),
    ("What's on my calendar today?", &["read_calendar"], ""),
    (
        "Search the web for the latest SpaceX news",
        &["web_search"],
        "spacex",
    ),
    (
        "Read https://example.com/solar and tell me what it says",
        &["fetch_page"],
        "example.com",
    ),
    ("Show me the way to the airport", &["navigate"], "airport"),
    (
        "Compare routes to Marina Bay Sands",
        &["compare_routes"],
        "marina",
    ),
    ("Open https://github.com", &["open_link"], "github"),
    ("Pause the music", &["media"], "pause"),
    ("Skip to the next song", &["media"], "next"),
    ("Open the Wi-Fi settings page", &["open_settings"], "wifi"),
    ("Turn on the torch", &["flashlight"], "on"),
    ("Turn off the flashlight", &["flashlight"], "off"),
    (
        "Make the screen brighter",
        &["display_sound"],
        "brightness_up",
    ),
    (
        "Set the volume to 50 percent",
        &["display_sound"],
        "volume_set",
    ),
    ("Mute the phone", &["display_sound", "toggle"], ""),
    ("Turn on Bluetooth", &["toggle"], "bluetooth"),
    ("Turn off Wi-Fi", &["toggle"], "wifi"),
    ("Turn on do not disturb", &["toggle"], "dnd"),
    ("How much battery do I have left?", &["device_info"], ""),
    ("Save a note: buy milk and eggs", &["note"], "milk"),
    ("Show my notes", &["list_notes"], ""),
    (
        "Delete my note about milk",
        &["delete_note", "list_notes"],
        "",
    ),
    ("Forget that I live in Pune", &["forget"], "pune"),
    (
        "Every morning at 8, tell me the weather",
        &["schedule_task"],
        "",
    ),
    ("What rules do I have?", &["list_rules"], ""),
    ("Move my umbrella check to 6:30", &["change_rule"], "06:30"),
    ("Pause the news digest", &["change_rule"], "false"),
    (
        "Turn the goodnight message back on",
        &["change_rule"],
        "true",
    ),
    ("Only on weekdays", &["change_rule"], "weekdays"),
    (
        "Change the goodnight text to 'Sleep well Mom'",
        &["change_rule"],
        "sleep well mom",
    ),
    ("Delete the price watch", &["delete_rule"], ""),
    ("Find my screenshots", &["find_files"], ""),
    (
        "Read the file report.txt in Downloads",
        &["read_file", "find_files"],
        "report",
    ),
    (
        "Open the PDF invoice.pdf",
        &["open_file", "find_files"],
        "invoice",
    ),
    (
        "Create a text file called shopping with eggs, bread and milk",
        &["create_file"],
        "shopping",
    ),
    (
        "Delete the screenshots in my Downloads folder",
        &["delete_files", "find_files"],
        "",
    ),
    ("What notifications do I have?", &["notifications"], ""),
    ("Play lofi hip hop on YouTube", &["youtube"], "lofi"),
    (
        "Send a WhatsApp to Rahul saying see you at 7",
        &["whatsapp"],
        "rahul",
    ),
    ("What time is it?", &["get_time"], ""),
    ("hi", &["NONE"], ""),
    ("What is the capital of France?", &["NONE"], ""),
    ("Tell me a short joke", &["NONE"], ""),
];

fn first_action(rec: &Rec) -> Option<(String, String)> {
    if let Some((t, a)) = rec
        .host_calls
        .iter()
        .find(|(t, _)| !matches!(t.as_str(), "search_tools" | "skill_read"))
    {
        let mut kv: Vec<String> = a.iter().map(|(k, v)| format!("{k}={v}")).collect();
        kv.sort();
        return Some((t.clone(), kv.join(" ")));
    }
    if rec.model_calls.iter().any(|c| c == "get_time") {
        return Some(("get_time".into(), String::new()));
    }
    None
}

#[test]
#[ignore]
fn tool_eval() {
    let path = std::env::var("EVAL_MODEL").expect("EVAL_MODEL");
    let runs: usize = std::env::var("EVAL_RUNS")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(3);
    let cpu_only = std::env::var("EVAL_CPU").map(|v| v == "1").unwrap_or(false);
    let only: Option<String> = std::env::var("EVAL_ONLY").ok();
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
    let slot = ModelSlot::new(Arc::new(Slot(path.clone())), true, 3_600_000);
    slot.set_load_options(opts);
    slot.warm_up().expect("load");

    let core = Core::new();
    let specs = core.all_tool_specs();
    let known: Vec<String> = specs.iter().map(|s| s.name.clone()).collect();
    let skills = load_skills(&core, &known);

    let brain = TurnBrain::new();
    let mut pass = 0;
    let mut total = 0;
    let mut arg_ok = 0;
    let mut secs = 0.0;
    let mut tid = 0i64;
    let mut out = String::new();
    for (req, want, arg) in CASES {
        if let Some(o) = &only {
            if !req.to_lowercase().contains(&o.to_lowercase()) {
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
                deny_confirm: false,
            });
            let cfg = TurnConfig {
                max_tokens: 256,
                min_free_tokens: 400,
                specs: specs.clone(),
                skills: skills.clone(),
                learns: false,
                front_app: None,
                allow_list: vec![],
            };
            let handle = TurnHandle::new(slot.clone());
            let t0 = Instant::now();
            brain.run_turn(
                tid,
                req.to_string(),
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
            let got = first_action(&r);
            let ok = match (&got, want[0]) {
                (None, "NONE") => true,
                (Some(_), "NONE") => false,
                (None, _) => false,
                (Some((t, _)), _) => want.contains(&t.as_str()),
            };
            let aok = ok
                && (arg.is_empty()
                    || got
                        .as_ref()
                        .map(|(_, a)| a.to_lowercase().contains(arg))
                        .unwrap_or(false));
            total += 1;
            if ok {
                pass += 1;
            }
            if aok || (ok && arg.is_empty()) {
                arg_ok += 1;
            }
            let line = format!(
                "{}\t{}\t{:.1}s\t{}\t{:?}\tmodel={:?}\treply={:?}\n",
                if ok {
                    if aok {
                        "PASS"
                    } else {
                        "TOOL"
                    }
                } else {
                    "FAIL"
                },
                req,
                dt,
                got.as_ref()
                    .map(|(t, a)| format!("{t} {a}"))
                    .unwrap_or("-".into()),
                want,
                r.model_calls,
                r.reply
                    .chars()
                    .take(120)
                    .collect::<String>()
                    .replace('\n', " "),
            );
            eprint!("[{run}] {line}");
            out.push_str(&line);
            if !ok {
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
        "MODEL {name} cpu_only={cpu_only}: right tool {pass}/{total}, right tool+arg {arg_ok}/{total}, avg {:.1}s/turn\n",
        secs / total as f64
    );
    eprint!("{summary}");
    out.push_str(&summary);
    if let Ok(p) = std::env::var("EVAL_OUT") {
        std::fs::write(p, out).unwrap();
    }
}

#[test]
fn router_eval_report() {
    let mut covered = 0usize;
    let mut total = 0usize;
    let mut fp = 0usize;
    let mut none_total = 0usize;
    println!("=== tool_eval router report ===");
    for (req, want, _) in CASES {
        let picks = nova_brain::router::predict(req);
        if *want == ["NONE"] {
            none_total += 1;
            let ok = picks.is_empty();
            if !ok {
                fp += 1;
            }
            println!(
                "[{}] {req} | gold=NONE | picks={picks:?}",
                if ok { "OK  " } else { "FP  " }
            );
        } else {
            total += 1;
            let gold: Vec<&str> = want
                .iter()
                .map(|t| nova_brain::merged_tools::merged_name_of(t).unwrap_or(t))
                .collect();
            let ok = gold.iter().any(|g| picks.contains(g));
            if ok {
                covered += 1;
            }
            println!(
                "[{}] {req} | gold={gold:?} | picks={picks:?}",
                if ok { "OK  " } else { "MISS" }
            );
        }
    }
    println!(
        "tool_eval: covered={covered}/{total} ({:.1}%), no_tool_fp={fp}/{none_total}",
        covered as f64 * 100.0 / total.max(1) as f64
    );
}

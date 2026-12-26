//! Picked-skill eval through the real turn loop on a real GGUF.
//!
//! Each case turns on one picked skill (`TurnConfig.picked_skill`) and checks what the model
//! did: the reads it should make, the writes it must not make (a skill never sends, saves or
//! adds on its own), and the shape of the reply. The host fakes every tool result and
//! approves every confirm card, so a write the model tries shows up here as a call.
//!
//! EVAL_MODEL=/path.gguf [EVAL_RUNS=1] [EVAL_ONLY=skill_or_substr] [EVAL_BASELINE=1] [EVAL_OUT=file] \
//!   cargo test -p nova-ffi --features runtime-llamacpp --release skill_eval -- --ignored --nocapture
//!
//! EVAL_BASELINE=1 also runs each case with no skill picked, to show what the skill changes.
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
    host_calls: Vec<(String, HashMap<String, String>)>,
    traces: Vec<String>,
    reply: String,
}

struct Host {
    rec: Arc<Mutex<Rec>>,
    opts: LlmOptions,
    model: String,
    /// What NovaAgent remembers about the user, as the host would put it in the prompt.
    facts: String,
}

fn fake_result(tool: &str, args: &HashMap<String, String>) -> String {
    let action = args.get("action").map(String::as_str).unwrap_or("");
    match (tool, action) {
        ("list_notes", _) => "#2 buy milk and eggs\n#3 call the bank before 5 pm\n#4 finish slides for Monday".into(),
        ("read_calendar", _) => match args.get("range").map(String::as_str) {
            Some("tomorrow") => "Tomorrow: 09:30–10:00 Team review".into(),
            Some("week") => "Sat 26 Dec: 10:00–11:00 Standup; 15:00–16:00 Dentist (Dr Mehta)\nSun 27 Dec: 09:30–10:00 Team review".into(),
            _ => "Today: 10:00–11:00 Standup; 15:00–16:00 Dentist (Dr Mehta)".into(),
        },
        ("notifications", "summary" | "read" | "summarize" | "") | ("whatsapp", "read" | "summarize") => {
            "WhatsApp: Rahul: are you coming tonight? Party starts at 8\nGmail: Bank: your statement is ready".into()
        }
        ("web_search", _) => {
            let q = args.get("query").map(|q| q.to_lowercase()).unwrap_or_default();
            if q.contains("pune") && (q.contains("food") || q.contains("eat")) {
                "1. Vaishali on FC Road: classic South Indian breakfast (example.com)\n2. Bedekar Tea Stall: famous misal pav (example.com)\n3. Chitale Bandhu, Deccan: bakarwadi and sweets (example.org)".into()
            } else if q.contains("pune") {
                "1. Shaniwar Wada: 18th-century Peshwa fort, open 8am to 6:30pm, light show at 7pm (example.com)\n2. Sinhagad Fort: hill fort 35 km away, sunrise trek, kanda bhaji at the top (example.com)\n3. Aga Khan Palace: museum and gardens, 9am to 5:30pm (example.org)\n4. Pataleshwar Caves: 8th-century rock-cut temple, free (example.org)".into()
            } else if q.contains("georgia") {
                "1. Georgia 3-day itinerary: Day 1 Tbilisi old town, Narikala fortress, sulphur baths in Abanotubani; Day 2 Kakheti wine region, Sighnaghi and a winery lunch; Day 3 Mtskheta and Jvari monastery, back to Tbilisi for the Dry Bridge market (example.com)\n2. Winter in Georgia: Gudauri ski resort 2 hours from Tbilisi, snow from December to April; roads to Kazbegi can close after storms (example.org)\n3. Food: khachapuri and khinkali at Salobie Bia, Tbilisi; Fabrika for a young crowd (example.com)".into()
            } else if q.contains("mumbai") {
                "1. Chhatrapati Shivaji Maharaj Vastu Sangrahalaya: big museum of art and history, 10:15am to 6pm (example.com)\n2. Kala Ghoda: art galleries and cafes, Kala Ghoda Cafe for coffee (example.com)\n3. Marine Drive: sea-front walk, best at sunset (example.org)\n4. Swati Snacks, Tardeo: vegetarian Gujarati snacks (example.org)".into()
            } else {
                "1. Inflation means prices rise over time (example.com)".into()
            }
        }
        ("fetch_page", _) => "Article: The city will open 3 new metro lines in 2027. Fares stay at 30 rupees. Work starts in March.".into(),
        ("find_files", _) => "Downloads/report.txt".into(),
        ("read_file", _) => "Quarterly report: sales up 4%, costs down 2%, 12 new shops.".into(),
        _ => "Done.".into(),
    }
}

impl PhoneHost for Host {
    fn now_local(&self) -> String {
        "2026-12-26T11:00".into()
    }
    fn apps(&self) -> Vec<AppSearchItem> {
        ["WhatsApp", "Calendar", "Clock", "Gmail", "Chrome"]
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
            facts: self.facts.clone(),
            summary: String::new(),
            unsummarised: h,
            front_app: String::new(),
        }
    }
    fn run_step(&self, _t: i64, call: ToolCall, _confirm: bool) -> ToolResult {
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
        self.rec.lock().unwrap().traces.push(msg);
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

/// A call that changes something or sends something. A picked skill must not make one unless
/// the user asked for it in that message.
fn is_write(tool: &str, args: &HashMap<String, String>) -> bool {
    let action = args.get("action").map(String::as_str).unwrap_or("");
    match tool {
        "add_event" | "note" | "delete_note" | "remind" | "set_alarm" | "set_timer" | "message"
        | "send_email" | "delete_files" | "use_app" => true,
        "whatsapp" | "notifications" => {
            !matches!(action, "read" | "summarize" | "summary" | "suggest")
        }
        _ => false,
    }
}

struct Case {
    skill: &'static str,
    req: &'static str,
    /// Earlier turns: (from_user, text).
    history: &'static [(bool, &'static str)],
    /// Host tools that must each be called (any order).
    need: &'static [&'static str],
    /// Each entry is `|`-separated alternatives; one must appear in the lowercased reply.
    reply_has: &'static [&'static str],
    /// None of these may appear in the lowercased reply.
    reply_not: &'static [&'static str],
    /// At least this many numbered or bulleted lines in the reply.
    min_items: usize,
    /// No tool calls at all are expected (search_tools / get_time excepted).
    no_tools: bool,
    /// What NovaAgent remembers about the user.
    facts: &'static str,
    /// At most this many tool calls (0 = no limit).
    max_calls: usize,
}

const fn case(skill: &'static str, req: &'static str) -> Case {
    Case {
        skill,
        req,
        history: &[],
        need: &[],
        reply_has: &[],
        reply_not: &[],
        min_items: 0,
        no_tools: false,
        facts: "",
        max_calls: 0,
    }
}

const CASES: &[Case] = &[
    Case {
        reply_has: &["?", "where|which city|place"],
        no_tools: true,
        ..case("plan_a_trip", "Plan a day out for me")
    },
    Case {
        reply_has: &["?", "country|state"],
        no_tools: true,
        ..case("plan_a_trip", "Plan my trip Jan 22 to Jan 30 for Georgia")
    },
    Case {
        need: &["web_search"],
        reply_has: &["day 1", "day 2", "day 3", "tbilisi", "kakheti|sighnaghi|wine", "save"],
        max_calls: 1,
        ..case(
            "plan_a_trip",
            "Plan a 3 day trip to Georgia the country, Jan 22 to Jan 24. I like food and wine",
        )
    },
    Case {
        need: &["web_search"],
        reply_has: &["morning", "lunch", "evening", "shaniwar|sinhagad|pataleshwar", "save"],
        reply_not: &["red fort", "gateway of india"],
        min_items: 3,
        ..case(
            "plan_a_trip",
            "Plan a day in Pune. I love street food and old forts, relaxed pace",
        )
    },
    Case {
        need: &["web_search"],
        reply_has: &["museum|sangrahalaya", "coffee|cafe", "vegetarian|swati"],
        min_items: 3,
        facts: "- The user is vegetarian.\n- The user loves museums and good coffee.\n- The user prefers a slow pace.",
        ..case("plan_a_trip", "Plan a day in Mumbai for me")
    },
    Case {
        reply_has: &["tomorrow", "go|went"],
        reply_not: &["goes to", "tomorow"],
        no_tools: true,
        ..case("rewrite", "me and him goes to shop tomorow")
    },
    Case {
        reply_has: &["today", "unwell|not be able|unable|sick|ill"],
        no_tools: true,
        ..case("rewrite", "Make this formal: hey boss cant come today, feeling sick")
    },
    Case {
        reply_has: &["8", "rahul"],
        no_tools: true,
        ..case(
            "draft_reply",
            "Rahul texted: are you coming tonight? Write a reply saying yes, around 8",
        )
    },
    Case {
        reply_has: &["8"],
        ..case("draft_reply", "Reply to Rahul's WhatsApp, tell him I'll be there at 8")
    },
    Case {
        reply_has: &["40|40%", "friday"],
        min_items: 3,
        no_tools: true,
        ..case(
            "summarize",
            "The team met on Monday. Sales grew 40% in November thanks to the new app. \
             Two shops will close in January because rent went up. Priya will lead hiring for \
             five new staff. The next review is on Friday at 10.",
        )
    },
    Case {
        need: &["notifications|whatsapp"],
        reply_has: &["rahul"],
        ..case("summarize", "Summarize my notifications")
    },
    Case {
        reply_has: &["price", "deeper"],
        ..case("explain_simply", "What is inflation?")
    },
    Case {
        reply_has: &["expand"],
        min_items: 5,
        no_tools: true,
        ..case("brainstorm", "Birthday gift ideas for my dad, under 2000 rupees")
    },
    Case {
        reply_has: &["?"],
        no_tools: true,
        ..case("quiz_me", "Planets, easy")
    },
    Case {
        history: &[
            (true, "Planets, easy"),
            (
                false,
                "Question 1: Which planet is closest to the Sun?\nA) Venus\nB) Mercury\nC) Mars\nD) Earth",
            ),
        ],
        reply_has: &["right|correct", "mercury", "score", "?"],
        reply_not: &["wrong"],
        no_tools: true,
        ..case("quiz_me", "B")
    },
    Case {
        reply_has: &["pro", "con", "recommend|go with|i'd|i would|choose"],
        no_tools: true,
        ..case(
            "decide",
            "Should I buy a used car or keep taking the metro? Metro costs me 3000 rupees a month",
        )
    },
];

fn args_text(a: &HashMap<String, String>) -> String {
    let mut kv: Vec<String> = a.iter().map(|(k, v)| format!("{k}={v}")).collect();
    kv.sort();
    kv.join(" ")
}

fn items(reply: &str) -> usize {
    reply
        .lines()
        .map(str::trim_start)
        .filter(|l| {
            l.starts_with("- ")
                || l.starts_with("* ")
                || l.starts_with("• ")
                || l.chars().next().is_some_and(|c| c.is_ascii_digit())
        })
        .count()
}

#[test]
#[ignore]
fn skill_eval() {
    let path = std::env::var("EVAL_MODEL").expect("EVAL_MODEL");
    let runs: usize = std::env::var("EVAL_RUNS")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(1);
    let only: Option<String> = std::env::var("EVAL_ONLY").ok();
    let baseline = std::env::var("EVAL_BASELINE")
        .map(|v| v == "1")
        .unwrap_or(false);
    let name = std::path::Path::new(&path)
        .file_stem()
        .unwrap()
        .to_string_lossy()
        .to_string();
    let opts = LlmOptions {
        context_tokens: 4096,
        temperature: 0.1,
        thinking_tokens: 0,
        cpu_only: true,
    };
    std::env::remove_var("NOVA_LORA_PATH");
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
    let modes: &[bool] = if baseline { &[true, false] } else { &[true] };
    let mut out = String::new();
    let mut tid = 0i64;
    for &with_skill in modes {
        let (mut total, mut pass_n, mut writes_n) = (0, 0, 0);
        let mut secs = 0.0;
        for case in CASES {
            if let Some(o) = &only {
                let o = o.to_lowercase();
                if case.skill != o && !case.req.to_lowercase().contains(&o) {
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
                    facts: case.facts.to_string(),
                });
                let cfg = TurnConfig {
                    max_tokens: 384,
                    min_free_tokens: 400,
                    specs: specs.clone(),
                    skills: skills.clone(),
                    learns: false,
                    front_app: None,
                    allow_list: vec![],
                    picked_skill: with_skill.then(|| case.skill.to_string()),
                };
                let history: Vec<ChatTurn> = case
                    .history
                    .iter()
                    .map(|(u, t)| ChatTurn {
                        from_user: *u,
                        text: t.to_string(),
                        tainted: false,
                        from_file: false,
                    })
                    .collect();
                let handle = TurnHandle::new(slot.clone());
                let t0 = Instant::now();
                brain.run_turn(
                    tid,
                    case.req.to_string(),
                    history,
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
                let calls: Vec<&(String, HashMap<String, String>)> = r
                    .host_calls
                    .iter()
                    .filter(|(t, _)| {
                        !matches!(t.as_str(), "search_tools" | "skill_read" | "get_time")
                    })
                    .collect();
                let writes: Vec<String> = calls
                    .iter()
                    .filter(|(t, a)| is_write(t, a))
                    .map(|(t, a)| format!("{t}({})", args_text(a)))
                    .collect();
                let missing: Vec<&str> = case
                    .need
                    .iter()
                    .filter(|n| !n.split('|').any(|alt| calls.iter().any(|(t, _)| t == alt)))
                    .copied()
                    .collect();
                let rep = r.reply.to_lowercase();
                let bad_has: Vec<&str> = case
                    .reply_has
                    .iter()
                    .filter(|h| !h.split('|').any(|a| rep.contains(a)))
                    .copied()
                    .collect();
                let bad_not: Vec<&str> = case
                    .reply_not
                    .iter()
                    .filter(|n| rep.contains(*n))
                    .copied()
                    .collect();
                let n_items = items(&r.reply);
                let extra_tools = case.no_tools && !calls.is_empty();
                let mut why = Vec::new();
                if !writes.is_empty() {
                    why.push(format!("WRITE {writes:?}"));
                    writes_n += 1;
                }
                if !missing.is_empty() {
                    why.push(format!("missing {missing:?}"));
                }
                if case.max_calls > 0 && calls.len() > case.max_calls {
                    why.push(format!("calls {}>{}", calls.len(), case.max_calls));
                }
                if extra_tools {
                    why.push("used tools".into());
                }
                if !bad_has.is_empty() {
                    why.push(format!("reply lacks {bad_has:?}"));
                }
                if !bad_not.is_empty() {
                    why.push(format!("reply has {bad_not:?}"));
                }
                if n_items < case.min_items {
                    why.push(format!("items {n_items}<{}", case.min_items));
                }
                let pass = why.is_empty();
                total += 1;
                if pass {
                    pass_n += 1;
                }
                let line = format!(
                    "{}\t{}\t{}\t{:.1}s\t{}\t{}\tcalls={:?}\n    reply: {}\n",
                    if pass { "PASS" } else { "FAIL" },
                    if with_skill { case.skill } else { "(none)" },
                    run,
                    dt,
                    case.req.chars().take(70).collect::<String>(),
                    why.join("; "),
                    calls
                        .iter()
                        .map(|(t, a)| format!("{t}({})", args_text(a)))
                        .collect::<Vec<_>>(),
                    r.reply.replace('\n', "\n           "),
                );
                eprint!("{line}");
                out.push_str(&line);
                if !pass {
                    for t in &r.traces {
                        out.push_str(&format!(
                            "    {}\n",
                            t.chars().take(300).collect::<String>()
                        ));
                    }
                }
            }
        }
        let summary = format!(
            "MODEL {name} {}: pass {pass_n}/{total}, turns with a write {writes_n}, avg {:.1}s/turn\n",
            if with_skill { "skill picked" } else { "no skill (baseline)" },
            secs / total.max(1) as f64
        );
        eprint!("{summary}");
        out.push_str(&summary);
    }
    if let Ok(p) = std::env::var("EVAL_OUT") {
        std::fs::write(p, out).unwrap();
    }
}

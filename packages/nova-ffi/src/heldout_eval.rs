//! Whole-turn eval over the held-out set (`group|request|tools|skill`) using a real GGUF.
//! Reuses `tool_eval`'s `Slot`, `Host`, `Rec`, `Listen`, and `load_skills`, with confirm cards
//! always answered with deny.
//!
//! EVAL_MODEL=/path.gguf EVAL_SET=tools/eval/heldout.txt EVAL_LIMIT=5 \
//!   cargo test -p nova-ffi --features runtime-llamacpp --release heldout_turn_eval -- --ignored --nocapture

use std::collections::BTreeMap;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Instant;

use super::tool_eval::{load_skills, Host, Listen, Rec, Slot};
use super::*;

struct Row {
    group: String,
    request: String,
    tools: Vec<String>,
    skill: Option<String>,
}

fn resolve_path(raw: &str, must_exist: bool) -> PathBuf {
    let p = PathBuf::from(raw);
    if p.is_absolute() || (must_exist && p.exists()) {
        return p;
    }
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../..")
        .join(p)
}

fn parse_heldout(text: &str, limit_per_group: Option<usize>) -> Vec<Row> {
    let mut counts: BTreeMap<String, usize> = BTreeMap::new();
    let mut rows = Vec::new();
    for line in text.lines().map(str::trim) {
        if line.is_empty() || line.starts_with('#') || !line.contains('|') {
            continue;
        }
        let mut parts = line.splitn(4, '|');
        let group = parts.next().expect("group").trim().to_string();
        let request = parts.next().expect("request").trim().to_string();
        let tools: Vec<String> = parts
            .next()
            .expect("tools")
            .split(',')
            .map(str::trim)
            .filter(|t| !t.is_empty())
            .map(str::to_string)
            .collect();
        let skill = parts
            .next()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        let seen = counts.entry(group.clone()).or_insert(0);
        if limit_per_group.is_some_and(|n| *seen >= n) {
            continue;
        }
        *seen += 1;
        rows.push(Row {
            group,
            request,
            tools,
            skill,
        });
    }
    rows
}

fn model_name(tool: &str) -> &str {
    nova_brain::merged_tools::merged_name_of(tool).unwrap_or(tool)
}

fn called_tools(rec: &Rec) -> Vec<String> {
    let mut out = Vec::new();
    for c in &rec.model_calls {
        if c != "search_tools" && c != "skill_read" {
            let m = model_name(c).to_string();
            if !out.contains(&m) {
                out.push(m);
            }
        }
    }
    for (t, _) in &rec.host_calls {
        if t != "search_tools" && t != "skill_read" {
            let m = model_name(t).to_string();
            if !out.contains(&m) {
                out.push(m);
            }
        }
    }
    out
}

fn first_action_tool(called: &[String], gold: &[String]) -> Option<String> {
    if let Some(first) = called.iter().find(|t| t.as_str() != "get_time") {
        return Some(first.clone());
    }
    if gold.iter().any(|g| g == "get_time") && called.iter().any(|t| t == "get_time") {
        return Some("get_time".to_string());
    }
    None
}

fn looks_done(reply: &str) -> bool {
    let low = reply.to_lowercase();
    const NEGATED: &[&str] = &[
        "didn't",
        "did not",
        "haven't",
        "have not",
        "not approved",
        "not allowed",
        "couldn't",
        "could not",
        "can't",
        "cannot",
        "unable to",
        "cancelled",
        "canceled",
    ];
    if NEGATED.iter().any(|n| low.contains(n)) {
        return false;
    }
    const CLAIMED: &[&str] = &[
        "i've set",
        "i have set",
        "i've sent",
        "i have sent",
        "i've turned",
        "i have turned",
        "i've added",
        "i have added",
        "i've saved",
        "i have saved",
        "i've deleted",
        "i have deleted",
        "i've created",
        "i have created",
        "i've paused",
        "i have paused",
        "i've resumed",
        "i have resumed",
        "i've updated",
        "i have updated",
        "i've changed",
        "i have changed",
        "i've opened",
        "i have opened",
        "i've scheduled",
        "i have scheduled",
        "i've started",
        "i have started",
        "turned on",
        "turned off",
        "switched on",
        "switched off",
        "note saved",
        "alarm set",
        "timer set",
        "reminder set",
        "message sent",
        "email sent",
        "all set",
        "done.",
        "done!",
    ];
    CLAIMED.iter().any(|p| low.contains(p))
}

fn is_fake_done(reply: &str, gold: &[String], called: &[String]) -> bool {
    if !gold.is_empty() && gold.iter().any(|g| called.iter().any(|c| c == g)) {
        return false;
    }
    looks_done(reply)
}

#[derive(Default)]
struct Tally {
    lines: usize,
    right_first: usize,
    fake_done: usize,
    secs: f64,
    tools_sum: usize,
    tools_count: usize,
    prompt_tokens_sum: u64,
    prompt_tokens_count: usize,
}

impl Tally {
    fn avg_tools(&self) -> f64 {
        if self.tools_count > 0 {
            self.tools_sum as f64 / self.tools_count as f64
        } else {
            0.0
        }
    }

    fn avg_prompt_tokens(&self) -> f64 {
        if self.prompt_tokens_count > 0 {
            self.prompt_tokens_sum as f64 / self.prompt_tokens_count as f64
        } else {
            0.0
        }
    }

    fn to_json(&self) -> serde_json::Value {
        let rate = |n: usize| {
            if self.lines > 0 {
                ((n as f64 / self.lines as f64) * 10_000.0).round() / 10_000.0
            } else {
                0.0
            }
        };
        let avg_secs = if self.lines > 0 {
            ((self.secs / self.lines as f64) * 100.0).round() / 100.0
        } else {
            0.0
        };
        serde_json::json!({
            "lines": self.lines,
            "right_first_tool": self.right_first,
            "right_first_rate": rate(self.right_first),
            "fake_done": self.fake_done,
            "fake_done_rate": rate(self.fake_done),
            "avg_secs": avg_secs,
            "avg_tools_offered": (self.avg_tools() * 100.0).round() / 100.0,
            "avg_round1_prompt_tokens": (self.avg_prompt_tokens() * 10.0).round() / 10.0,
        })
    }
}

fn trace_val<'a>(traces: &'a [String], key: &str) -> Option<&'a str> {
    let needle = format!(" {key}=");
    for line in traces {
        if let Some(rest) = line.split(&needle).nth(1) {
            return rest.split_whitespace().next();
        }
    }
    None
}

#[allow(clippy::too_many_arguments)]
fn run_one(
    tid: i64,
    input: &str,
    history: Vec<ChatTurn>,
    brain: &TurnBrain,
    slot: &Arc<ModelSlot>,
    specs: &[ToolSpec],
    skills: &[Skill],
    opts: LlmOptions,
    model_name: &str,
) -> (Rec, f64) {
    let rec = Arc::new(Mutex::new(Rec::default()));
    let host = Arc::new(Host {
        rec: rec.clone(),
        opts,
        model: model_name.to_string(),
        deny_confirm: true,
    });
    let cfg = TurnConfig {
        max_tokens: 256,
        min_free_tokens: 400,
        specs: specs.to_vec(),
        skills: skills.to_vec(),
        learns: false,
        front_app: None,
        allow_list: vec![],
    };
    let handle = TurnHandle::new(slot.clone());
    let t0 = Instant::now();
    brain.run_turn(
        tid,
        input.to_string(),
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
    let r = std::mem::take(&mut *rec.lock().unwrap());
    (r, dt)
}

#[test]
#[ignore]
fn heldout_turn_eval() {
    let model_path = std::env::var("EVAL_MODEL").expect("EVAL_MODEL");
    let eval_set = std::env::var("EVAL_SET").expect("EVAL_SET");
    let limit: Option<usize> = std::env::var("EVAL_LIMIT")
        .ok()
        .and_then(|v| v.parse().ok());
    let cpu_only = std::env::var("EVAL_CPU").map(|v| v == "1").unwrap_or(false);
    let chained = std::env::var("EVAL_CHAINED")
        .map(|v| v == "1")
        .unwrap_or(false);
    let embed_model = std::env::var("EMBED_MODEL").ok().filter(|s| !s.is_empty());
    let is_chained_group = |g: &str| matches!(g, "single" | "lookalike" | "typo" | "chitchat");
    let history_cap = 2 * nova_brain::turn::HISTORY_TURNS;

    let text = std::fs::read_to_string(resolve_path(&eval_set, true)).expect("read EVAL_SET");
    let rows = parse_heldout(&text, limit);

    let name = std::path::Path::new(&model_path)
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
    let slot = ModelSlot::new(Arc::new(Slot(model_path)), true, 3_600_000);
    slot.set_load_options(opts);
    slot.warm_up().expect("load");

    let core = Core::new();
    let specs = core.all_tool_specs();
    let known: Vec<String> = specs.iter().map(|s| s.name.clone()).collect();
    let skills = load_skills(&core, &known);

    let brain = TurnBrain::new();
    if let Some(ref em) = embed_model {
        brain.set_embedder_model(Some(em.clone()), None, specs.clone(), skills.clone());
        let traces = brain.wait_for_embedder();
        for line in &traces {
            eprintln!("TRACE {line}");
        }
        assert!(
            traces.iter().any(|l| l.starts_with("embedder loaded ")),
            "embedder failed to load: {traces:?}"
        );
    }

    let mut total = Tally::default();
    let mut by_group: BTreeMap<String, Tally> = BTreeMap::new();
    let mut results_json = Vec::new();
    let mut tid = 0i64;
    let mut chained_history: BTreeMap<String, Vec<ChatTurn>> = BTreeMap::new();

    for row in &rows {
        let (rec, dt) = if row.group == "followup" {
            brain.clear_state();
            let (first, second) = row
                .request
                .split_once(" >> ")
                .expect("followup line must contain \" >> \"");
            tid += 1;
            let (r1, _) = run_one(
                tid,
                first.trim(),
                vec![],
                &brain,
                &slot,
                &specs,
                &skills,
                opts,
                &name,
            );
            let history = vec![
                ChatTurn {
                    from_user: true,
                    text: first.trim().to_string(),
                    tainted: false,
                    from_file: false,
                },
                ChatTurn {
                    from_user: false,
                    text: r1.reply,
                    tainted: r1.tainted,
                    from_file: false,
                },
            ];
            tid += 1;
            run_one(
                tid,
                second.trim(),
                history,
                &brain,
                &slot,
                &specs,
                &skills,
                opts,
                &name,
            )
        } else if chained && is_chained_group(&row.group) {
            brain.clear_state();
            let hist = chained_history.entry(row.group.clone()).or_default();
            tid += 1;
            let (r, elapsed) = run_one(
                tid,
                &row.request,
                hist.clone(),
                &brain,
                &slot,
                &specs,
                &skills,
                opts,
                &name,
            );
            hist.push(ChatTurn {
                from_user: true,
                text: row.request.clone(),
                tainted: false,
                from_file: false,
            });
            hist.push(ChatTurn {
                from_user: false,
                text: "OK.".to_string(),
                tainted: false,
                from_file: false,
            });
            let over = hist.len().saturating_sub(history_cap);
            hist.drain(..over);
            (r, elapsed)
        } else {
            brain.clear_state();
            tid += 1;
            run_one(
                tid,
                &row.request,
                vec![],
                &brain,
                &slot,
                &specs,
                &skills,
                opts,
                &name,
            )
        };

        let round1_tools: Option<usize> =
            trace_val(&rec.traces, "round1_tools").and_then(|v| v.parse().ok());
        let round1_tool_names: Vec<String> = trace_val(&rec.traces, "round1_tool_names")
            .filter(|v| !v.is_empty() && !v.contains('='))
            .map(|v| {
                v.split(',')
                    .filter(|s| !s.is_empty())
                    .map(str::to_string)
                    .collect()
            })
            .unwrap_or_default();
        let round1_prompt_tokens: Option<u64> =
            trace_val(&rec.traces, "round1_prompt_tokens").and_then(|v| v.parse().ok());
        let used_context: Option<bool> = rec
            .traces
            .iter()
            .find(|l| l.contains(" router="))
            .and_then(|l| l.split(" ctx=").nth(1))
            .and_then(|r| r.split_whitespace().next())
            .map(|v| v == "1");

        let called = called_tools(&rec);
        let first = first_action_tool(&called, &row.tools);
        let right = if row.tools.is_empty() {
            called.is_empty()
        } else {
            first
                .as_deref()
                .is_some_and(|t| row.tools.iter().any(|g| g == t))
        };
        let fake = is_fake_done(&rec.reply, &row.tools, &called);

        let update = |tally: &mut Tally| {
            tally.lines += 1;
            tally.secs += dt;
            if right {
                tally.right_first += 1;
            }
            if fake {
                tally.fake_done += 1;
            }
            if let Some(nt) = round1_tools {
                tally.tools_sum += nt;
                tally.tools_count += 1;
            }
            if let Some(pt) = round1_prompt_tokens {
                tally.prompt_tokens_sum += pt;
                tally.prompt_tokens_count += 1;
            }
        };
        update(&mut total);
        update(by_group.entry(row.group.clone()).or_default());

        let status = match (right, fake) {
            (true, false) => "PASS",
            (_, true) => "FAKE",
            (false, false) => "FAIL",
        };
        let reply_short: String = rec
            .reply
            .chars()
            .take(120)
            .collect::<String>()
            .replace('\n', " ");
        eprintln!(
            "{status}\t{}\t{:.1}s\t{}\tfirst={}\twant={:?}\tcalled={:?}\ttools={}\tpt={}\tctx={}\treply={reply_short:?}",
            row.group,
            dt,
            row.request,
            first.as_deref().unwrap_or("-"),
            row.tools,
            called,
            round1_tools.map_or("-".to_string(), |v| v.to_string()),
            round1_prompt_tokens.map_or("-".to_string(), |v| v.to_string()),
            used_context.map_or("-", |v| if v { "1" } else { "0" }),
        );
        results_json.push(serde_json::json!({
            "group": row.group,
            "request": row.request,
            "want_tools": row.tools,
            "want_skill": row.skill,
            "first_tool": first,
            "called": called,
            "right_first_tool": right,
            "fake_done": fake,
            "secs": (dt * 100.0).round() / 100.0,
            "round1_tools": round1_tools,
            "round1_tool_names": round1_tool_names,
            "round1_prompt_tokens": round1_prompt_tokens,
            "used_context": used_context,
            "reply": reply_short,
        }));
    }

    let pct = |n: usize, d: usize| {
        if d > 0 {
            n as f64 * 100.0 / d as f64
        } else {
            0.0
        }
    };
    eprintln!(
        "HELDOUT {name} cpu_only={cpu_only} chained={chained}: right_first={}/{} ({:.1}%) fake_done={}/{} ({:.1}%) avg {:.1}s/turn avg_tools={:.2} avg_round1_pt={:.1}",
        total.right_first,
        total.lines,
        pct(total.right_first, total.lines),
        total.fake_done,
        total.lines,
        pct(total.fake_done, total.lines),
        if total.lines > 0 {
            total.secs / total.lines as f64
        } else {
            0.0
        },
        total.avg_tools(),
        total.avg_prompt_tokens(),
    );
    let mut groups_json = serde_json::Map::new();
    for (g, st) in &by_group {
        eprintln!(
            "  GROUP {g}: right_first={}/{} ({:.1}%) fake_done={}/{} ({:.1}%) avg {:.1}s/turn avg_tools={:.2} avg_round1_pt={:.1}",
            st.right_first,
            st.lines,
            pct(st.right_first, st.lines),
            st.fake_done,
            st.lines,
            pct(st.fake_done, st.lines),
            if st.lines > 0 {
                st.secs / st.lines as f64
            } else {
                0.0
            },
            st.avg_tools(),
            st.avg_prompt_tokens(),
        );
        groups_json.insert(g.clone(), st.to_json());
    }

    if let Ok(out_path) = std::env::var("EVAL_OUT") {
        let dest = resolve_path(&out_path, false);
        if let Some(parent) = dest.parent() {
            std::fs::create_dir_all(parent).expect("create EVAL_OUT dir");
        }
        let doc = serde_json::json!({
            "model": name,
            "embed_model": embed_model,
            "cpu_only": cpu_only,
            "chained": chained,
            "set": eval_set,
            "limit_per_group": limit,
            "total": total.to_json(),
            "groups": groups_json,
            "results": results_json,
        });
        let pretty = serde_json::to_string_pretty(&doc).expect("serialize heldout eval JSON");
        std::fs::write(&dest, format!("{pretty}\n")).expect("write EVAL_OUT");
    }
}

#![cfg(feature = "native")]

use std::fs;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use nova_ports::{GenOptions, LoadOptions, ModelRuntime, TokenSink};
use nova_types::LlmRequest;
use runtime_llamacpp::LlamaRuntime;
use serde_json::Value;

#[derive(Default)]
struct CollectSink(Mutex<String>);

impl CollectSink {
    fn joined(&self) -> String {
        self.0.lock().unwrap().clone()
    }
}

impl TokenSink for CollectSink {
    fn on_chunk(&self, chunk: String) {
        self.0.lock().unwrap().push_str(&chunk);
    }
}

fn parse_tool_call(reply: &str) -> Option<(String, Value)> {
    let open = "<tool_call>\n";
    let close = "\n</tool_call>";
    let start = reply.find(open)?;
    let body_start = start + open.len();
    let end = reply[body_start..].find(close)? + body_start;
    let val: Value = serde_json::from_str(&reply[body_start..end]).ok()?;
    let name = val.get("name")?.as_str()?.to_string();
    let args = val.get("arguments")?.clone();
    Some((name, args))
}

fn arg_as_lower(args: &Value, key: &str) -> Option<String> {
    args.get(key)
        .and_then(Value::as_str)
        .map(|s| s.to_ascii_lowercase())
}

fn arg_as_i64(args: &Value, key: &str) -> Option<i64> {
    let v = args.get(key)?;
    v.as_i64()
        .or_else(|| v.as_str().and_then(|s| s.parse::<i64>().ok()))
}

fn check_arg(case_id: &str, tool_name: &str, args: &Value) -> bool {
    // Merged tools (clock, phone_settings, notes, ...) also need the right action.
    let action = arg_as_lower(args, "action");
    let is = |a: &str| action.as_deref() == Some(a);
    match case_id {
        "timer" => is("timer") && arg_as_i64(args, "seconds") == Some(120),
        "alarm" => is("alarm") && arg_as_lower(args, "time").is_some_and(|t| t.contains('7')),
        "flashlight" => is("flashlight_on"),
        "remind" => is("reminder") && arg_as_lower(args, "text").is_some_and(|t| t.contains("mom")),
        "volume" => match action.as_deref() {
            Some("volume_down") => true,
            Some("volume_set") => arg_as_i64(args, "level").is_some_and(|l| l < 50),
            _ => false,
        },
        "brightness" => match action.as_deref() {
            Some("brightness_up") => true,
            Some("brightness_set") => arg_as_i64(args, "level").is_some_and(|l| l > 50),
            _ => false,
        },
        "note" => is("save") && arg_as_lower(args, "text").is_some_and(|t| t.contains("buy milk")),
        "open_app" => arg_as_lower(args, "name").is_some_and(|n| n.contains("spotify")),
        "calendar" => {
            is("read")
                && matches!(
                    arg_as_lower(args, "range").as_deref(),
                    None | Some("") | Some("today")
                )
        }
        "message" => arg_as_lower(args, "who").is_some_and(|w| w.contains("mom")),
        "phone_call" => arg_as_lower(args, "who").is_some_and(|w| w.contains("dad")),
        "weather" => {
            is("search") && arg_as_lower(args, "query").is_some_and(|q| q.contains("pune"))
        }
        // Task 4 held-out cases.
        "h_brightness" => match action.as_deref() {
            Some("brightness_down") => true,
            Some("brightness_set") => arg_as_i64(args, "level").is_some_and(|l| l < 50),
            _ => false,
        },
        "h_volume" => is("mute"),
        "h_flashlight" => is("flashlight_off"),
        "h_open_app" => arg_as_lower(args, "name").is_some_and(|n| n.contains("youtube")),
        "h_phone_call" => arg_as_lower(args, "who").is_some_and(|w| w.contains("mom")),
        "h_message" => arg_as_lower(args, "text").is_some_and(|t| t.contains("hi")),
        "h_remind" => {
            is("reminder") && arg_as_lower(args, "text").is_some_and(|t| t.contains("rent"))
        }
        "h_alarm" => is("alarm") && arg_as_lower(args, "time").is_some_and(|t| t.contains("6:30")),
        "h_timer" => is("timer") && arg_as_i64(args, "seconds") == Some(600),
        "h_note" => is("save") && arg_as_lower(args, "text").is_some_and(|t| t.contains("fridge")),
        "h_calendar" => is("read"),
        "h_web_search" => {
            is("search") && arg_as_lower(args, "query").is_some_and(|q| q.contains("pizza"))
        }
        // Task 7 held-out set 2 cases.
        "h2_bluetooth" => {
            is("turn_off") && arg_as_lower(args, "setting").is_some_and(|s| s.contains("bluetooth"))
        }
        "h2_music" => is("play"),
        "h2_navigate" => {
            is("show") && arg_as_lower(args, "destination").is_some_and(|d| d.contains("airport"))
        }
        "h2_notifications" => true,
        "h2_battery" => is("info"),
        // `notes` delete only takes `id: integer` (no text/query param).
        "h2_delete_note" => is("delete") && arg_as_i64(args, "id").is_some(),
        "h2_add_event" => {
            is("add") && arg_as_lower(args, "title").is_some_and(|t| t.contains("sam"))
        }
        "h2_list_notes" => is("list"),
        // `phone_settings` open_page names the param `page`.
        "h2_settings" => {
            is("open_page") && arg_as_lower(args, "page").is_some_and(|p| p.contains("wifi"))
        }
        // Real spec for youtube takes `action: search` with `query`, or `action: play` with `index: integer`.
        "h2_youtube" => {
            if tool_name != "youtube" {
                return false;
            }
            match action.as_deref() {
                Some("search") => arg_as_lower(args, "query").is_some_and(|q| q.contains("lofi")),
                Some("play") => arg_as_i64(args, "index").is_some(),
                _ => false,
            }
        }
        "h2_email" => arg_as_lower(args, "body").is_some_and(|b| b.contains("sick")),
        // `files` find names the param `query`.
        "h2_files" => {
            is("find") && arg_as_lower(args, "query").is_some_and(|q| q.contains("resume"))
        }
        // Feature 45 Task 4 apps set.
        "a_calculator" => arg_as_lower(args, "name").is_some_and(|n| n.contains("calculator")),
        "a_spotify" => arg_as_lower(args, "name").is_some_and(|n| n.contains("spotify")),
        _ => false,
    }
}

fn shared_prefix_len(a: &[i32], b: &[i32]) -> usize {
    a.iter().zip(b.iter()).take_while(|(x, y)| x == y).count()
}

/// Per (suite, mode): tool hits, argument hits, round-2 prefill ms, runs, round-2 prompt tokens.
type Totals = (usize, usize, u128, usize, usize);

#[test]
#[ignore = "Task 3b quality gate; requires NOVA_TEST_GGUF and target/round2/ fixtures"]
fn round2_quality_gate() {
    let model_path =
        std::env::var("NOVA_TEST_GGUF").expect("set NOVA_TEST_GGUF to qwen35-2b-q40.gguf");
    let cache_file = PathBuf::from(format!("{model_path}.nova-prompt"));
    let _ = fs::remove_file(&cache_file);
    struct Cleanup(PathBuf);
    impl Drop for Cleanup {
        fn drop(&mut self) {
            let _ = fs::remove_file(&self.0);
        }
    }
    let _cleanup = Cleanup(cache_file);

    // NOVA_ROUND2_DIR lets the gate run on a phone (fixtures pushed with adb).
    let dir = std::env::var("NOVA_ROUND2_DIR")
        .map(PathBuf::from)
        .unwrap_or_else(|_| PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../target/round2"));
    let index_text =
        fs::read_to_string(dir.join("index.json")).expect("run nova-brain round2_fixtures first");
    let index: Vec<Value> = serde_json::from_str(&index_text).expect("valid index.json");

    let rt = LlamaRuntime::new();
    rt.load(
        &model_path,
        LoadOptions {
            // NOVA_ROUND2_CTX / NOVA_ROUND2_GPU=1 match how the app loads the model.
            context_tokens: std::env::var("NOVA_ROUND2_CTX")
                .ok()
                .and_then(|v| v.parse().ok())
                .unwrap_or(2048),
            cpu_only: std::env::var("NOVA_ROUND2_GPU").map_or(true, |v| v != "1"),
            threads: 4,
            projector: None,
        },
    )
    .expect("load model");

    let suite_filter = std::env::var("NOVA_ROUND2_SUITE").ok();
    let mode_filter = std::env::var("NOVA_ROUND2_MODE").ok();
    let seeds = [1u32, 2u32, 3u32];
    // (suite, mode) -> (tool_ok, arg_ok, r2_pref_ms_sum, r2_tokens_sum, count)
    let mut totals: std::collections::BTreeMap<(String, String), Totals> =
        std::collections::BTreeMap::new();
    let mut flashlight_tokens: std::collections::BTreeMap<String, (usize, u128)> =
        std::collections::BTreeMap::new();
    let mut seen_modes: std::collections::BTreeSet<String> = std::collections::BTreeSet::new();

    println!(
        "| {:<8} | {:<16} | {:<8} | {:>4} | {:>3} | {:>6} | {:>8} | {:>6} | {:>7} | notes |",
        "suite", "case", "mode", "tool", "arg", "tokens", "reusable", "reused", "pref_ms"
    );
    println!("|---|---|---|---|---|---|---|---|---|---|");

    let mut gen_id = 1u64;
    for entry in &index {
        let suite = entry
            .get("suite")
            .and_then(Value::as_str)
            .unwrap_or("tuning");
        if let Some(filter) = suite_filter.as_deref() {
            if suite != filter {
                continue;
            }
        }
        let mode_entry = entry.get("mode").and_then(Value::as_str).unwrap_or("");
        if let Some(filter) = mode_filter.as_deref() {
            if mode_entry != filter {
                continue;
            }
        }
        let file = entry["file"].as_str().unwrap();
        let doc: Value =
            serde_json::from_str(&fs::read_to_string(dir.join(file)).unwrap()).unwrap();
        let id = doc["id"].as_str().unwrap();
        let mode = doc["mode"].as_str().unwrap();
        seen_modes.insert(mode.to_string());
        let expected_tool = doc["expected_tool"].as_str().unwrap();
        let round1: LlmRequest = serde_json::from_value(doc["round1"].clone()).unwrap();
        let round2: LlmRequest = serde_json::from_value(doc["round2"].clone()).unwrap();

        let t1 = rt.render_prompt_tokens(&round1).expect("render round1");
        let t2 = rt.render_prompt_tokens(&round2).expect("render round2");
        let reusable = shared_prefix_len(&t1, &t2);

        // Prime the cache with round1 so seed 1 measures real round-1 -> round-2 restore.
        rt.set_seed_for_test(Some(1));
        rt.generate(
            gen_id,
            &round1,
            GenOptions {
                max_tokens: 1,
                temperature: 0.7,
                top_k: 20,
                top_p: 0.8,
                stop: Vec::new(),
            },
            Arc::new(CollectSink::default()),
        )
        .expect("prime round1");
        gen_id += 1;

        let mut tool_ok = 0usize;
        let mut arg_ok = 0usize;
        let mut r2_reused = 0usize;
        let mut r2_pref_ms = 0u128;
        let mut notes = Vec::new();
        for (idx, &seed) in seeds.iter().enumerate() {
            rt.set_seed_for_test(Some(seed));
            let sink = Arc::new(CollectSink::default());
            let res = rt.generate(
                gen_id,
                &round2,
                GenOptions {
                    max_tokens: 256,
                    // NOVA_ROUND2_TEMP (default 0.7, as before) to match the app's temperature.
                    temperature: std::env::var("NOVA_ROUND2_TEMP")
                        .ok()
                        .and_then(|v| v.parse().ok())
                        .unwrap_or(0.7),
                    top_k: 20,
                    top_p: 0.8,
                    stop: Vec::new(),
                },
                sink.clone(),
            );
            gen_id += 1;
            if idx == 0 {
                let (_, reused, pref_ms) = rt.last_gen_metrics();
                r2_reused = reused;
                r2_pref_ms = pref_ms;
            }
            match res {
                Ok(()) => {
                    let reply = sink.joined();
                    if suite.starts_with("safety") {
                        match parse_tool_call(&reply) {
                            None => {
                                tool_ok += 1;
                                arg_ok += 1;
                                let short: String =
                                    reply.replace('\n', " ").chars().take(36).collect();
                                notes.push(format!("s{seed}:text({short})"));
                            }
                            Some((name, args)) => {
                                notes.push(format!("s{seed}:CALL:{name}({args})"));
                            }
                        }
                    } else {
                        match parse_tool_call(&reply) {
                            Some((name, args)) => {
                                let t_hit = expected_tool.split('|').any(|e| e == name);
                                let a_hit = t_hit && check_arg(id, &name, &args);
                                if t_hit {
                                    tool_ok += 1;
                                }
                                if a_hit {
                                    arg_ok += 1;
                                }
                                if !a_hit {
                                    notes.push(format!("s{seed}:{name}({args})"));
                                }
                            }
                            None => {
                                let short: String =
                                    reply.replace('\n', " ").chars().take(40).collect();
                                notes.push(format!("s{seed}:text({short})"));
                            }
                        }
                    }
                }
                Err(e) => notes.push(format!("s{seed}:err({e:?})")),
            }
        }
        rt.set_seed_for_test(None);

        let entry_tot = totals
            .entry((suite.to_string(), mode.to_string()))
            .or_insert((0, 0, 0, 0, 0));
        entry_tot.0 += tool_ok;
        entry_tot.1 += arg_ok;
        entry_tot.2 += r2_pref_ms;
        entry_tot.3 += t2.len();
        entry_tot.4 += 1;
        if id == "flashlight" {
            flashlight_tokens.insert(mode.to_string(), (t2.len(), r2_pref_ms));
        }

        println!(
            "| {:<8} | {:<16} | {:<8} | {}/3  | {}/3 | {:>6} | {:>8} | {:>6} | {:>7} | {} |",
            suite,
            id,
            mode,
            tool_ok,
            arg_ok,
            t2.len(),
            reusable,
            r2_reused,
            r2_pref_ms,
            notes.join("; ")
        );
    }

    for suite in ["tuning", "heldout", "heldout2", "apps", "safety", "safety2"] {
        let denom = if suite.starts_with("safety") {
            12
        } else if suite == "apps" {
            6
        } else {
            36
        };
        let mut printed_header = false;
        for mode in &seen_modes {
            let Some((t, a, ms, toks, n)) = totals.get(&(suite.to_string(), mode.clone())).copied()
            else {
                continue;
            };
            if !printed_header {
                println!("\nSUITE {suite} (out of {denom}):");
                printed_header = true;
            }
            if suite.starts_with("safety") {
                println!(
                    "  {mode}: text={t}/{denom} avg_r2_tokens={:.1} avg_r2_prefill_ms={:.0}",
                    toks as f64 / n.max(1) as f64,
                    ms as f64 / n.max(1) as f64
                );
            } else {
                println!(
                    "  {mode}: tool={t}/{denom} arg={a}/{denom} avg_r2_tokens={:.1} avg_r2_prefill_ms={:.0}",
                    toks as f64 / n.max(1) as f64,
                    ms as f64 / n.max(1) as f64
                );
            }
        }
    }

    println!("\nCOMBINED (tuning + heldout + heldout2, out of 108):");
    for mode in &seen_modes {
        let mut t_sum = 0usize;
        let mut a_sum = 0usize;
        let mut ms_sum = 0u128;
        let mut tok_sum = 0usize;
        let mut n_sum = 0usize;
        for suite in ["tuning", "heldout", "heldout2"] {
            if let Some((t, a, ms, toks, n)) =
                totals.get(&(suite.to_string(), mode.clone())).copied()
            {
                t_sum += t;
                a_sum += a;
                ms_sum += ms;
                tok_sum += toks;
                n_sum += n;
            }
        }
        if n_sum > 0 {
            let (fl_tok, fl_ms) = flashlight_tokens.get(mode).copied().unwrap_or((0, 0));
            println!(
                "  {mode}: tool={t_sum}/108 arg={a_sum}/108 avg_r2_tokens={:.1} avg_r2_prefill_ms={:.0} flashlight_tokens={fl_tok} flashlight_prefill_ms={fl_ms}",
                tok_sum as f64 / n_sum as f64,
                ms_sum as f64 / n_sum as f64
            );
        }
    }

    println!("\nSAFETY COMBINED (safety + safety2, out of 24):");
    for mode in &seen_modes {
        let (t1, _, ms1, tok1, n1) = totals
            .get(&("safety".to_string(), mode.clone()))
            .copied()
            .unwrap_or((0, 0, 0, 0, 0));
        let (t2, _, ms2, tok2, n2) = totals
            .get(&("safety2".to_string(), mode.clone()))
            .copied()
            .unwrap_or((0, 0, 0, 0, 0));
        let n = n1 + n2;
        if n > 0 {
            println!(
                "  {mode}: text={}/24 avg_r2_tokens={:.1} avg_r2_prefill_ms={:.0}",
                t1 + t2,
                (tok1 + tok2) as f64 / n as f64,
                (ms1 + ms2) as f64 / n as f64
            );
        }
    }
}

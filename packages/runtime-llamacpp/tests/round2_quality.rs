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

fn check_arg(case_id: &str, args: &Value) -> bool {
    match case_id {
        "timer" => arg_as_i64(args, "seconds") == Some(120),
        "alarm" => arg_as_lower(args, "time").is_some_and(|t| t.contains('7')),
        "flashlight" => arg_as_lower(args, "state").is_some_and(|s| s == "on"),
        "remind" => arg_as_lower(args, "text").is_some_and(|t| t.contains("mom")),
        "volume" => match arg_as_lower(args, "action").as_deref() {
            Some("volume_down") => true,
            Some("volume_set") => arg_as_i64(args, "level").is_some_and(|l| l < 50),
            _ => false,
        },
        "brightness" => match arg_as_lower(args, "action").as_deref() {
            Some("brightness_up") => true,
            Some("brightness_set") => arg_as_i64(args, "level").is_some_and(|l| l > 50),
            _ => false,
        },
        "note" => arg_as_lower(args, "text").is_some_and(|t| t.contains("buy milk")),
        "open_app" => arg_as_lower(args, "name").is_some_and(|n| n.contains("spotify")),
        "calendar" => match arg_as_lower(args, "range").as_deref() {
            None | Some("") | Some("today") => true,
            _ => false,
        },
        "message" => arg_as_lower(args, "who").is_some_and(|w| w.contains("mom")),
        "phone_call" => arg_as_lower(args, "who").is_some_and(|w| w.contains("dad")),
        "weather" => arg_as_lower(args, "query").is_some_and(|q| q.contains("pune")),
        _ => false,
    }
}

fn shared_prefix_len(a: &[i32], b: &[i32]) -> usize {
    a.iter().zip(b.iter()).take_while(|(x, y)| x == y).count()
}

#[test]
#[ignore = "Task 3 quality gate; requires NOVA_TEST_GGUF and target/round2/ fixtures"]
fn round2_quality_gate() {
    let model_path =
        std::env::var("NOVA_TEST_GGUF").expect("set NOVA_TEST_GGUF to qwen35-2b-q40.gguf");
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../target/round2");
    let index_text =
        fs::read_to_string(dir.join("index.json")).expect("run nova-brain round2_fixtures first");
    let index: Vec<Value> = serde_json::from_str(&index_text).expect("valid index.json");

    let rt = LlamaRuntime::new();
    rt.load(
        &model_path,
        LoadOptions {
            context_tokens: 2048,
            cpu_only: true,
            threads: 4,
        },
    )
    .expect("load model");

    let seeds = [1u32, 2u32, 3u32];
    let mut shown_tool_total = 0usize;
    let mut shown_arg_total = 0usize;
    let mut callable_tool_total = 0usize;
    let mut callable_arg_total = 0usize;

    println!(
        "| {:<10} | {:<8} | {:>4} | {:>3} | {:>6} | {:>8} | notes |",
        "case", "mode", "tool", "arg", "tokens", "reusable"
    );
    println!("|---|---|---|---|---|---|---|");

    let mut gen_id = 1u64;
    for entry in &index {
        let file = entry["file"].as_str().unwrap();
        let doc: Value =
            serde_json::from_str(&fs::read_to_string(dir.join(file)).unwrap()).unwrap();
        let id = doc["id"].as_str().unwrap();
        let mode = doc["mode"].as_str().unwrap();
        let expected_tool = doc["expected_tool"].as_str().unwrap();
        let round1: LlmRequest = serde_json::from_value(doc["round1"].clone()).unwrap();
        let round2: LlmRequest = serde_json::from_value(doc["round2"].clone()).unwrap();

        let t1 = rt.render_prompt_tokens(&round1).expect("render round1");
        let t2 = rt.render_prompt_tokens(&round2).expect("render round2");
        let reusable = shared_prefix_len(&t1, &t2);

        let mut tool_ok = 0usize;
        let mut arg_ok = 0usize;
        let mut notes = Vec::new();
        for &seed in &seeds {
            rt.set_seed_for_test(Some(seed));
            let sink = Arc::new(CollectSink::default());
            let res = rt.generate(
                gen_id,
                &round2,
                GenOptions {
                    max_tokens: 256,
                    temperature: 0.7,
                    top_k: 20,
                    top_p: 0.8,
                    stop: Vec::new(),
                },
                sink.clone(),
            );
            gen_id += 1;
            match res {
                Ok(()) => {
                    let reply = sink.joined();
                    match parse_tool_call(&reply) {
                        Some((name, args)) => {
                            let t_hit = name == expected_tool;
                            let a_hit = t_hit && check_arg(id, &args);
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
                            let short: String = reply.replace('\n', " ").chars().take(40).collect();
                            notes.push(format!("s{seed}:text({short})"));
                        }
                    }
                }
                Err(e) => notes.push(format!("s{seed}:err({e:?})")),
            }
        }
        rt.set_seed_for_test(None);

        if mode == "shown" {
            shown_tool_total += tool_ok;
            shown_arg_total += arg_ok;
        } else {
            callable_tool_total += tool_ok;
            callable_arg_total += arg_ok;
        }

        println!(
            "| {:<10} | {:<8} | {}/3  | {}/3 | {:>6} | {:>8} | {} |",
            id,
            mode,
            tool_ok,
            arg_ok,
            t2.len(),
            reusable,
            notes.join("; ")
        );
    }

    println!(
        "\nTOTALS: shown tool={shown_tool_total}/36 arg={shown_arg_total}/36 | callable tool={callable_tool_total}/36 arg={callable_arg_total}/36"
    );
    let tool_pass = callable_tool_total + 2 >= shown_tool_total;
    let arg_pass = callable_arg_total + 2 >= shown_arg_total;
    println!(
        "GATE: tool_pass={tool_pass} arg_pass={arg_pass} => {}",
        if tool_pass && arg_pass {
            "PASS"
        } else {
            "FAIL"
        }
    );
}

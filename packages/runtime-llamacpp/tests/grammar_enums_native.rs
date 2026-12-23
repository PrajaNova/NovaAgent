#![cfg(feature = "native")]
//! The tool-call grammar keeps `enum` params to their listed values (Task 8).
//! Run per model:
//! `NOVA_TEST_GGUF=… cargo test --release -p runtime-llamacpp --features native --test grammar_enums_native -- --ignored --nocapture`

use std::fs;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use nova_ports::{GenOptions, LoadOptions, ModelRuntime, TokenSink};
use nova_types::{LlmRequest, ParamSpec, ParamType, ToolSpec};
use runtime_llamacpp::LlamaRuntime;
use serde_json::Value;

#[derive(Default)]
struct CollectSink(Mutex<String>);

impl TokenSink for CollectSink {
    fn on_chunk(&self, chunk: String) {
        self.0.lock().unwrap().push_str(&chunk);
    }
}

fn parse_tool_call(reply: &str) -> Option<(String, Value)> {
    let open = "<tool_call>\n";
    let start = reply.find(open)? + open.len();
    let end = reply[start..].find("\n</tool_call>")? + start;
    let val: Value = serde_json::from_str(&reply[start..end]).ok()?;
    Some((
        val.get("name")?.as_str()?.to_string(),
        val.get("arguments")?.clone(),
    ))
}

fn enum_param(name: &str, values: &[&str]) -> ParamSpec {
    ParamSpec {
        name: name.into(),
        param_type: ParamType::Enum,
        description: format!("One of: {}", values.join(", ")),
        required: true,
        enum_values: values.iter().map(|v| (*v).to_string()).collect(),
    }
}

fn tool(name: &str, description: &str, params: Vec<ParamSpec>) -> ToolSpec {
    ToolSpec {
        name: name.into(),
        description: description.into(),
        params,
        direct_reply: false,
        direct_text: false,
    }
}

const ACTIONS: &[&str] = &[
    "flashlight_on",
    "flashlight_off",
    "brightness_up",
    "volume_down",
    "wifi_settings",
    "bluetooth_settings",
];
const SKILL_IDS: &[&str] = &["alarms_timers", "notes"];

fn forced_request(user: &str, callable: ToolSpec) -> LlmRequest {
    LlmRequest {
        system: Some(
            "You are NovaAgent, a phone assistant. Answer every request with one tool call and no text."
                .into(),
        ),
        history: vec![],
        user: user.into(),
        max_tokens: 96,
        stop: vec![],
        temperature: 0.7,
        // Shown in the prompt and the only tool the grammar allows.
        tools: vec![callable.clone()],
        callable_tools: vec![callable],
        call_only_callable: true,
        require_callable_tool: true,
        keep_prompt: false,
        user_tool: None,
        images: vec![],
        audio: Vec::new(),
        thinking_tokens: 0,
    }
}

#[test]
#[ignore = "requires NOVA_TEST_GGUF"]
fn forced_calls_keep_enum_values_to_the_list() {
    let model_path = std::env::var("NOVA_TEST_GGUF").expect("set NOVA_TEST_GGUF to a .gguf");
    let cache_file = PathBuf::from(format!("{model_path}.nova-prompt"));
    let _ = fs::remove_file(&cache_file);
    struct Cleanup(PathBuf);
    impl Drop for Cleanup {
        fn drop(&mut self) {
            let _ = fs::remove_file(&self.0);
        }
    }
    let _cleanup = Cleanup(cache_file);

    let rt = LlamaRuntime::new();
    rt.load(
        &model_path,
        LoadOptions {
            context_tokens: 2048,
            cpu_only: true,
            threads: 4,
            projector: None,
        },
    )
    .expect("load model");

    let phone_settings = tool(
        "phone_settings",
        "Phone settings: flashlight, brightness, volume, Wi-Fi and Bluetooth pages.",
        vec![enum_param("action", ACTIONS)],
    );
    let skill_read = tool(
        "skill_read",
        "Read a skill's steps by the id search_tools returned.",
        vec![enum_param("id", SKILL_IDS)],
    );
    // Prompts that tempt the model to invent a value outside the list.
    let cases: Vec<(&str, ToolSpec, &str, &[&str])> = vec![
        (
            "Call phone_settings: check my battery level",
            phone_settings.clone(),
            "action",
            ACTIONS,
        ),
        (
            "Call phone_settings: turn bluetooth on",
            phone_settings.clone(),
            "action",
            ACTIONS,
        ),
        (
            "Call phone_settings: switch the wifi off",
            phone_settings,
            "action",
            ACTIONS,
        ),
        (
            "Call skill_read: read the battery skill",
            skill_read,
            "id",
            SKILL_IDS,
        ),
    ];

    // Required mode still lets the model write text before a call, so text is not a failure;
    // every call it does write must use a listed value.
    let mut failures = Vec::new();
    let mut calls = 0usize;
    let mut no_call_cases = Vec::new();
    let mut gen_id = 1u64;
    for (user, spec, param, allowed) in &cases {
        let mut seen = Vec::new();
        let mut case_calls = 0usize;
        for seed in 1u32..=5 {
            rt.set_seed_for_test(Some(seed));
            let sink = Arc::new(CollectSink::default());
            let res = rt.generate(
                gen_id,
                &forced_request(user, spec.clone()),
                GenOptions {
                    max_tokens: 96,
                    temperature: 0.7,
                    top_k: 20,
                    top_p: 0.8,
                    stop: Vec::new(),
                },
                sink.clone(),
            );
            gen_id += 1;
            let reply = sink.0.lock().unwrap().clone();
            let value = match (&res, parse_tool_call(&reply)) {
                (Err(e), _) => format!("err({e:?})"),
                (Ok(()), None) => format!("text({})", reply.replace('\n', " ")),
                (Ok(()), Some((name, args))) => {
                    let v = args
                        .get(*param)
                        .and_then(Value::as_str)
                        .unwrap_or("<missing>")
                        .to_string();
                    if name != spec.name {
                        format!("wrong-tool:{name}:{v}")
                    } else {
                        v
                    }
                }
            };
            if !value.starts_with("text(") {
                case_calls += 1;
            }
            if !value.starts_with("text(") && !allowed.contains(&value.as_str()) {
                failures.push(format!("{user:?} seed {seed}: {value}"));
            }
            seen.push(value.chars().take(60).collect::<String>());
        }
        println!("{user:?} -> {}.{param}: {seen:?}", spec.name);
        calls += case_calls;
        if case_calls == 0 {
            no_call_cases.push(*user);
        }
    }
    rt.set_seed_for_test(None);
    println!("calls: {calls}/{}", cases.len() * 5);
    assert!(
        failures.is_empty(),
        "values outside the enum: {failures:#?}"
    );
    assert!(
        no_call_cases.is_empty(),
        "no call in 5 seeds, so the grammar was not checked for: {no_call_cases:?}"
    );
}

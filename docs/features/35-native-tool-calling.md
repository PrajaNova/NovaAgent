# Feature 35: Native tool calling with llama.cpp — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

Status: **built** (2026-12-22, phone test: pending). Branch: `native-tool-calling`, worktree `../NovaAgent-native-tool-calling`. Builder: `agy`. Claude reviews, builds and tests on the phone (AGENTS.md).

**Goal:** The on-device model's prompt, tool-call grammar and tool-call parsing come from llama.cpp's own chat code (`common/chat.cpp`), driven by the template inside the GGUF. Our hand-written Qwen format (`format-qwen`) and the `ChatFormat` trait are removed.

**Why (owner decision 2026-12-22):** `format-qwen` tells Qwen3.5 to write tool calls as XML (`<function=…><parameter=…>`, the model's real format), but its parser only reads JSON, so correctly written calls are dropped (checked: XML → `[]`, JSON → `set_timer`). llama.cpp already parses Qwen3.5's XML (`common/parsers/qwen3-coder.cpp`), forces well-formed calls with a lazy grammar, and supports other model families with no extra code.

**Architecture:**
- A small C++ file of ours, `packages/runtime-llamacpp/shim/nova_chat.cpp`, wraps `common_chat_session` and `common_sampler` behind a plain C header. bindgen binds that header.
- `ModelRuntime::generate` takes the structured `LlmRequest` instead of prompt text. `runtime-llamacpp` turns it into OpenAI-style JSON, the shim renders it with the GGUF template and samples under the tool-call grammar, and the shim parses the reply.
- The runtime then streams to the `TokenSink` in the same form the hosted model already uses: visible text, reasoning inside `<think>…</think>`, and each tool call as `<tool_call>\n{"name": …, "arguments": {…}}\n</tool_call>` (the brain's `tool_wire` format). The turn loop keeps its existing filters and JSON parser. That wire form is now internal only; the model never sees it.

**Tech Stack:** Rust, C++17 (in llama.cpp `common` and one file of ours), CMake, bindgen, llama.cpp at commit `8fc9d4a`.

**Spec:** This document. Background: `docs/migration/rust-core.md` (layers, section 8 dependencies) and AGENTS.md.

## Global Constraints

- llama.cpp stays pinned at `8fc9d4a`, at `LLAMA_CPP_DIR` (default `~/bench-llamacpp/llama.cpp`). Never edit files inside the llama.cpp checkout.
- No C++ exception may cross the C boundary: every function in `nova_chat.cpp` wraps its body in `try { … } catch (const std::exception & e) { … } catch (...) { … }` and reports failure through its return value and `char ** err`.
- No new Rust dependencies except `serde_json` in `runtime-llamacpp` (already used in the workspace; serde is allowed). No new Android dependencies.
- Layer rules (`packages/nova-layers/tests/layers.rs`) still pass: `runtime-llamacpp` must not depend on `nova-brain` or another adapter.
- `nova-policy` is untouched. Chat and bubble stay one path (`TurnEngine` → `TurnBrain`). The hosted model's behaviour does not change.
- Plain `cargo test --workspace` (CI, no `native` feature, no C++ toolchain) must keep working: everything outside the `native` feature compiles and tests without llama.cpp.
- Before review, from the repo root: `cargo fmt --check`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace`, and with native:
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp cargo clippy -p runtime-llamacpp --features native --all-targets -- -D warnings`
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp NOVA_TEST_GGUF=$HOME/bench-llamacpp/models/Qwen3.5-4B-Q4_K_M.gguf cargo test -p runtime-llamacpp --features native -- --ignored --test-threads=1`
- Commit after each task on branch `native-tool-calling`. Never push, never merge, never touch `main`.
- `agy` never uses the phone. Never print or commit `.env`, keys, model files (`*.gguf`), `*.aar` or `.avm.json`.
- App name in any copy: "NovaAgent".

## Review Focus

1. **A C++ failure** (template error, bad request JSON, grammar that won't parse, parser exception) becomes an `LlmError` and the app keeps running. It never aborts the process. Tests: Task 2 `native_bad_request_json_is_an_error`, Task 3 `begin_turn_error_is_returned_and_turn_not_left_open`.
2. **A malformed or cut-off tool call** (for example stopped by `max_tokens` mid-call) returns `LlmError::ToolCallParse { raw }`, which the loop already handles, and no half-written `<tool_call>` text reaches the sink. Test: Task 3 `bad_final_parse_is_tool_call_parse_error`.
3. **A multi-step turn**: a past tool call and its result must reach the template as an assistant `tool_calls` message followed by a `tool` message. Otherwise the model loses track after `search_tools`. Test: Task 1 `history_call_and_result_become_tool_messages`.
4. **Partial parses that shrink** (content seen while streaming is longer than, or different from, a later parse) must not show text twice or garble it. Test: Task 3 `retracted_content_is_not_repeated`.
5. **Cancel or error mid-generation** frees the native turn (its sampler and parser), and the next request works. Test: Task 3 `turn_is_ended_after_cancel_and_error`.

---

### Task 1: Request JSON and wire output (pure Rust, runs in CI)

**Files:**
- Create: `packages/runtime-llamacpp/src/request_json.rs`
- Create: `packages/runtime-llamacpp/src/wire.rs`
- Modify: `packages/runtime-llamacpp/src/lib.rs` (add `mod request_json; mod wire;`)
- Modify: `packages/runtime-llamacpp/Cargo.toml` (add `serde_json = "1.0.157"` to `[dependencies]`)

**Interfaces:**
- Produces: `pub(crate) fn to_chat_json(req: &LlmRequest) -> serde_json::Value` returning `{"messages": [...], "tools": [...], "enable_thinking": bool}` in OpenAI chat format.
- Produces: `pub(crate) fn call_to_wire(name: &str, arguments: &str) -> Option<String>`.

Mapping rules for `to_chat_json`:
- `req.system` (trimmed, non-empty) → `{"role":"system","content":…}` first.
- History `LlmRole::User` with `tool: None` → `{"role":"user","content":text}`.
- History `LlmRole::User` with `tool: Some(name)` → `{"role":"tool","tool_call_id":<id of the latest assistant call>,"name":name,"content":text}`.
- History `LlmRole::Model` whose trimmed text is `<tool_call>` + JSON `{"name": string, "arguments": object}` + `</tool_call>` → `{"role":"assistant","content":"","tool_calls":[{"id":"call_N","type":"function","function":{"name":…,"arguments":<arguments object as compact JSON string>}}]}`, where N counts calls from 0 within the request. Any other model text → `{"role":"assistant","content":text}`.
- Final message: `req.user_tool: Some(name)` → a `tool` message with `req.user` as content (same id rule). Otherwise, if `req.user` is non-empty → a `user` message.
- `req.images` is ignored (vision is paused).
- Each `ToolSpec` → `{"type":"function","function":{"name","description","parameters":{"type":"object","properties":{…},"required":[…]}}}`. Property type is `"integer"` for `ParamType::Int`, else `"string"`. `ParamType::Enum` adds `"enum": enum_values`. Keep the property order of `spec.params`.
- `enable_thinking` = `req.thinking_tokens > 0`.

`call_to_wire` parses `arguments` as a JSON object (an empty or blank string means `{}`) and returns `"<tool_call>\n" + {"name": name, "arguments": object} as JSON + "\n</tool_call>"`. If it isn't an object, it returns `None`.

- [ ] **Step 1: Write the failing tests** in `#[cfg(test)]` modules of each file:
  - `system_and_user_become_messages`: system `"S"`, user `"hi"` → `messages == [{"role":"system","content":"S"},{"role":"user","content":"hi"}]`, `tools == []`, `enable_thinking == false`.
  - `history_call_and_result_become_tool_messages`: history `[User "set a tea timer", Model "<tool_call>\n{\"name\": \"set_timer\", \"arguments\": {\"seconds\": 60}}\n</tool_call>", User(tool Some("set_timer")) "Timer set"]`, user `""` → 3 messages. `messages[1] == {"role":"assistant","content":"","tool_calls":[{"id":"call_0","type":"function","function":{"name":"set_timer","arguments":"{\"seconds\":60}"}}]}` and `messages[2] == {"role":"tool","tool_call_id":"call_0","name":"set_timer","content":"Timer set"}`.
  - `user_tool_is_final_tool_message`: history ends with a model call to `x`, `user_tool: Some("x")`, user `"Done"` → last message is `{"role":"tool","tool_call_id":"call_0","name":"x","content":"Done"}`.
  - `model_text_turn_stays_text`: Model `"Hello there"` → `{"role":"assistant","content":"Hello there"}`.
  - `tool_spec_becomes_openai_function`: spec `set_timer` with params `seconds` (Int, required), `unit` (Enum `["s","m"]`, optional), `label` (String, optional) → `parameters == {"type":"object","properties":{"seconds":{"type":"integer","description":…},"unit":{"type":"string","description":…,"enum":["s","m"]},"label":{"type":"string","description":…}},"required":["seconds"]}`.
  - `thinking_follows_thinking_tokens`: `thinking_tokens: 100` → `enable_thinking == true`.
  - `call_to_wire_round_trips`: `call_to_wire("set_timer", r#"{"seconds":60,"label":"tea"}"#)` starts with `"<tool_call>\n"`, ends with `"\n</tool_call>"`, and the JSON between parses to `{"name":"set_timer","arguments":{"seconds":60,"label":"tea"}}`.
  - `empty_arguments_is_empty_object`: `call_to_wire("get_time", "")` → arguments `{}`.
  - `non_object_arguments_is_none`: `call_to_wire("x", "[1]") == None`.
- [ ] **Step 2: Run** `cargo test -p runtime-llamacpp` → the new tests fail (not defined).
- [ ] **Step 3: Implement** both functions as specified.
- [ ] **Step 4: Run** `cargo test -p runtime-llamacpp` → PASS. `cargo clippy -p runtime-llamacpp --all-targets -- -D warnings` → clean (mark the items `#[allow(dead_code)]` until Task 3 uses them, then remove the allow).
- [ ] **Step 5: Commit** `runtime-llamacpp: OpenAI request JSON and tool-call wire output`.

---

### Task 2: The `nova_chat` C wrapper over llama.cpp `common`

**Files:**
- Create: `packages/runtime-llamacpp/shim/nova_chat.h`, `packages/runtime-llamacpp/shim/nova_chat.cpp`, `packages/runtime-llamacpp/shim/CMakeLists.txt`
- Create: `packages/runtime-llamacpp/src/chat.rs` (`#[cfg(feature = "native")]`)
- Modify: `packages/runtime-llamacpp/build.rs`, `packages/runtime-llamacpp/src/backend.rs`, `packages/runtime-llamacpp/src/lib.rs`, `packages/runtime-llamacpp/src/real.rs` (only to share the `ffi` module: move `mod ffi` to `lib.rs` under `#[cfg(feature = "native")]`, or make it `pub(crate)`)

**Interfaces:**
- Produces, C (`nova_chat.h`, includes `llama.h`):
  ```c
  typedef struct nova_chat nova_chat;   // chat templates for one loaded model
  typedef struct nova_turn nova_turn;   // one generation: session (prompt + parser) + common_sampler
  typedef struct { float temperature; int32_t top_k; float top_p; uint32_t seed; } nova_sampling;

  // On failure: returns NULL (or -1) and, if err != NULL, sets *err to a message freed with nova_free_string.
  nova_chat * nova_chat_init(const struct llama_model * model, char ** err);
  void        nova_chat_free(nova_chat * chat);
  nova_turn * nova_turn_begin(const nova_chat * chat, const struct llama_model * model,
                              const char * request_json, nova_sampling sampling, char ** err);
  char *      nova_turn_prompt(const nova_turn * turn);              // {"prompt": str, "stops": [str]}
  int32_t     nova_turn_sample(nova_turn * turn, struct llama_context * ctx, char ** err); // sample + accept
  char *      nova_turn_feed(nova_turn * turn, const char * text, char ** err);  // msg JSON, partial parse
  char *      nova_turn_finish(nova_turn * turn, char ** err);                   // msg JSON, final parse
  void        nova_turn_free(nova_turn * turn);
  void        nova_free_string(char * s);
  ```
  Msg JSON: `{"content": str, "reasoning": str, "tool_calls": [{"name": str, "arguments": str}]}`.
- Produces, Rust (`backend.rs`, not feature-gated, so the fake backend in Task 3 can use them):
  ```rust
  pub(crate) struct TurnStart { pub prompt: String, pub stops: Vec<String> }
  #[derive(Debug, Clone, Default, PartialEq)]
  pub(crate) struct ParsedCall { pub name: String, pub arguments: String }
  #[derive(Debug, Clone, Default, PartialEq)]
  pub(crate) struct ParsedMsg { pub content: String, pub reasoning: String, pub tool_calls: Vec<ParsedCall> }
  impl ParsedMsg { pub(crate) fn from_json(s: &str) -> Result<Self, String>; }
  ```
- Produces, Rust (`chat.rs`): `NativeChat::new(model: *const ffi::llama_model) -> Result<NativeChat, String>`; `NativeTurn::begin(chat: &NativeChat, model: *const ffi::llama_model, request_json: &str, s: &SamplerConfig) -> Result<(NativeTurn, TurnStart), String>`; `NativeTurn::sample(&mut self, ctx: *mut ffi::llama_context) -> Result<TokenId, String>`; `NativeTurn::feed(&mut self, text: &str) -> Result<ParsedMsg, String>`; `NativeTurn::finish(&mut self) -> Result<ParsedMsg, String>`. Both types free their C handle in `Drop`. The seed is `LLAMA_DEFAULT_SEED`.

What the C++ does (use the llama.cpp headers at `8fc9d4a` as the reference):
- `nova_chat_init`: `common_chat_templates_init(model, "")`, keeping the `common_chat_templates_ptr`.
- `nova_turn_begin`: parse `request_json` with `common_json` (nlohmann). Fill `common_chat_templates_inputs`: `messages = common_chat_msgs_parse_oaicompat(j["messages"])`, `tools = common_chat_tools_parse_oaicompat(j["tools"])`, `enable_thinking = j["enable_thinking"]`, `reasoning_format = COMMON_REASONING_FORMAT_AUTO`, `tool_choice = AUTO`, `parallel_tool_calls = false`, `add_generation_prompt = true`. Build `common_chat_session(tmpls, llama_model_get_vocab(model), inputs)`. Build `common_params_sampling sp` with `temp`, `top_k`, `top_p`, `seed`, then call `session.apply_sampling(sp)`. Set the reasoning-budget tags the way `tools/server/server-schema.cpp` lines 355–395 do: `reasoning_budget_start` = tokenized `session.thinking_start_tag()`, `reasoning_budget_end` = each of `session.thinking_end_tags()` tokenized, `reasoning_budget_tokens = -1`, all only when the tags are non-empty. Then `common_sampler_init(model, sp)`; `NULL` means the grammar failed, which is an error.
- `nova_turn_prompt`: `session.prompt().str()` and `session.additional_stops()`.
- `nova_turn_sample`: `common_sampler_sample(smpl, ctx, -1)`, then `common_sampler_accept(smpl, tok, true)`.
- `nova_turn_feed` / `nova_turn_finish`: `session.feed(common_chat_input(std::string(text)))` / `session.finish()`. Serialize `content`, `reasoning_content` and the `tool_calls` names and arguments.

Build:
- `shim/CMakeLists.txt` defines project `nova_chat` (C, CXX), runs `add_subdirectory(${LLAMA_CPP_DIR} llama.cpp)`, then `add_library(nova_chat STATIC nova_chat.cpp)`, links `llama-common` and `llama`, and installs `nova_chat` to `lib`.
- `build.rs` points `cmake::Config` at `shim/`, passes `-DLLAMA_CPP_DIR=<dir>`, changes `LLAMA_BUILD_COMMON` to `ON`, and keeps every other define as it is today.
- Link, in this order: `nova_chat`, `llama-common`, `llama-common-base`, `cpp-httplib`, then today's list. Find any archive that is not under `dst/lib` by walking `dst/build` for its `lib<name>.a`, and add that folder as a link-search path.
- bindgen reads `shim/nova_chat.h` (which includes `llama.h`), with an added `allowlist_function("nova_.*")` and `allowlist_type("nova_.*")`. Add `rerun-if-changed` for the three shim files.
- Android and macOS already link the C++ runtime (`c++_static`/`c++abi`, `c++`). Keep that.

- [ ] **Step 1: Write the failing tests** in `chat.rs`, each `#[ignore = "requires NOVA_TEST_GGUF"]`. A test helper loads the GGUF with `llama_model_load_from_file` (CPU, `n_gpu_layers = 0`) and frees it afterwards.
  - `native_prompt_uses_gguf_template_and_tools`: request = one user message `"hi"` plus the `set_timer` tool (from Task 1's test spec) → `prompt` contains `"<|im_start|>system"`, `"set_timer"` and `"<|im_start|>user\nhi"`, and ends after `"<|im_start|>assistant\n"` (plus the template's thinking prefix, if any).
  - `native_parses_qwen_xml_tool_call`: same request. `feed` the literal text `"<tool_call>\n<function=set_timer>\n<parameter=seconds>\n60\n</parameter>\n</function>\n</tool_call>"`, then `finish` → `tool_calls.len() == 1`, `name == "set_timer"`, and `arguments` parses to an object whose `"seconds"` is `60` (number) or `"60"`.
  - `native_plain_text_has_no_tool_calls`: feed `"Hello!"`, then finish → `content == "Hello!"`, `tool_calls` empty.
  - `native_bad_request_json_is_an_error`: `NativeTurn::begin(…, "not json", …)` → `Err(_)`, and the test process is still alive afterwards.
- [ ] **Step 2: Run** the native ignored tests (command under Global Constraints) → they fail to compile (no `chat.rs` items).
- [ ] **Step 3: Implement** the shim, CMake, `build.rs`, the `backend.rs` types and `chat.rs`.
- [ ] **Step 4: Run** the native ignored tests → PASS. Native clippy → clean. `cargo test --workspace` (no native) → PASS.
- [ ] **Step 5: Run** `scripts/build-core-android.sh` → it builds for `arm64-v8a`, linking fine with no undefined symbols.
- [ ] **Step 6: Commit** `runtime-llamacpp: nova_chat C wrapper over llama.cpp common chat`.

---

### Task 3: The runtime takes `LlmRequest` and generates through the native chat

**Files:**
- Modify: `packages/nova-ports/src/lib.rs` (`ModelRuntime::generate`)
- Modify: `packages/runtime-llamacpp/src/backend.rs`, `src/real.rs`, `src/lib.rs`; create `src/reply_stream.rs`
- Modify: `packages/runtime-fake/src/lib.rs`, `packages/runtime-hosted/src/lib.rs`
- Modify: `packages/nova-brain/src/llm.rs` (`SlotLlmEngine`, `gen_options`, tests)
- Modify: `packages/nova-ffi/src/compose.rs`, `packages/nova-ffi/src/lib.rs` (only call sites that break)

**Interfaces:**
- Consumes: Task 1 `to_chat_json`, `call_to_wire`. Task 2 `TurnStart`, `ParsedMsg`, `ParsedCall`, `NativeChat`, `NativeTurn`.
- Produces: `ModelRuntime::generate(&self, gen_id: u64, req: &LlmRequest, opts: GenOptions, sink: Arc<dyn TokenSink>) -> Result<(), LlmError>`, with this doc comment: "Renders `req` with the model's own chat template and streams visible text, reasoning inside `<think>…</think>`, and each tool call as `<tool_call>\n{json}\n</tool_call>`."
- Produces: `nova_brain::llm::gen_options(req: &LlmRequest) -> GenOptions` (stop = `req.stop`).
- Produces: the `Backend` trait, which replaces `sample(&mut self, &SamplerConfig)` and `reset_sampler`:
  ```rust
  fn begin_turn(&mut self, request_json: &str, sampler: &SamplerConfig) -> Result<TurnStart, LlmError>;
  fn sample(&mut self) -> Result<Option<TokenId>, LlmError>;   // None on end-of-generation token
  fn feed(&mut self, text: &str) -> Result<ParsedMsg, LlmError>;
  fn finish_turn(&mut self) -> Result<ParsedMsg, LlmError>;     // parse failure → LlmError::ToolCallParse { raw }
  fn end_turn(&mut self);                                       // frees the turn; safe to call twice
  ```
- Produces: `reply_stream::ReplyStream` with `fn update(&mut self, msg: &ParsedMsg) -> String` and `fn finish(&mut self, msg: &ParsedMsg) -> Result<String, LlmError>`.

Behaviour:
- **`RealBackend`:** loses its own sampler chain (`sampler`, `ensure_sampler`). `load` also creates the `NativeChat`; on failure it frees the model and returns `LoadFailed { "<path>: chat template: <err>" }`. `free` drops the chat and any turn. `begin_turn` holds a `NativeTurn`. A `begin_turn` error is `GenerationFailed`. A `finish_turn` error is `ToolCallParse { raw: <all fed text> }`.
- **`LlamaRuntime::generate`:**
  1. `begin_turn(to_chat_json(req).to_string())`. A guard calls `end_turn` on every exit.
  2. Stops are `opts.stop` plus `start.stops`, deduplicated. Tokenize `start.prompt`; the existing context checks stay.
  3. In the sample loop, each piece goes through `Utf8Decoder` and then `StopFilter`. Text that comes out of the filter goes to `feed`, and `update(&msg)` goes to the sink (when non-empty).
  4. At the end, if not cancelled: flush the decoder and filter remainders through `feed`, call `finish_turn`, and send `finish(&final)` to the sink.
  5. Cancel skips `finish_turn`. Logging (`gen …` line, verbose prompt and reply) stays.
- **`ReplyStream`:**
  - It tracks `content_sent`, `reasoning_sent` and `think_open`.
  - `update`: when `msg.reasoning` extends `reasoning_sent` by a non-empty delta, emit `"<think>\n"` once (on opening) plus the delta. When `msg.content` extends `content_sent` by a non-empty delta, emit `"\n</think>\n\n"` first if think is open, then the delta. A value that doesn't extend what was sent emits nothing.
  - `finish`: run `update(msg)`, close think if it is open, then append `call_to_wire` for each call in order. A `None` from `call_to_wire` is `Err(ToolCallParse { raw: arguments })`.
- **`FakeRuntime`:** `FakeCall::Generate { gen_id, req: LlmRequest, opts }`; update the tests that read `prompt`.
- **`HostedRuntime::generate`:** clone `req`, set `max_tokens`, `stop` and `temperature` from `opts`, and pass it to `stream_chat` as it is. The request is no longer flattened into `user`.
- **`SlotLlmEngine`:** stop calling `format.render`; call `runtime.generate(gen_id, &req, gen_options(&req), sink)`. Keep the `format` field and `set_format` for now (Task 4 removes them).

- [ ] **Step 1: Write the failing tests** with an updated `FakeBackend` in `runtime-llamacpp/src/lib.rs` tests. Its default `feed` returns `ParsedMsg { content: <all text fed so far> }`; it has an optional scripted `VecDeque<ParsedMsg>` for `feed` results, a settable `finish_turn` result, and counters for `begin_turn` and `end_turn`.
  - `tool_call_is_emitted_in_wire_form`: `finish_turn` → content `""`, call `set_timer` / `{"seconds":60}` → `sink.joined() == call_to_wire("set_timer", "{\"seconds\":60}").unwrap()`.
  - `reasoning_is_wrapped_in_think_tags`: feeds give `{reasoning:"plan"}` and then `{reasoning:"plan", content:"Hi"}`; finish gives the same → joined `== "<think>\nplan\n</think>\n\nHi"`.
  - `retracted_content_is_not_repeated`: feeds give content `"Hel"`, then `"He"`; finish gives `"Hello"` → joined `== "Hello"`.
  - `bad_final_parse_is_tool_call_parse_error`: `finish_turn` → `Err(ToolCallParse { raw: "x" })` → `generate` returns that error, and joined does not contain `"<tool_call>"`.
  - `template_stops_are_used`: `begin_turn` gives stops `["</s>"]`; pieces are `"ok "`, `"</s>"`, `" x"` → joined `== "ok "`.
  - `turn_is_ended_after_cancel_and_error`: after a cancelled generate and after a `finish_turn` error, the `end_turn` count is at least the `begin_turn` count, and the next generate succeeds.
  - `begin_turn_error_is_returned_and_turn_not_left_open`: `begin_turn` → `Err(GenerationFailed)` → `generate` returns it, and no `prefill` happened.
  - Keep and adapt the existing tests (`prompt_over_context_is_an_error`, `cancel_then_generate_immediately`, `utf8_split_across_pieces_is_joined`, `stop_string_ends_the_stream`, …).
  - `nova-brain/src/llm.rs`: update the slot tests to the new `FakeCall::Generate { req, .. }` and assert `req.user` where they used to assert the prompt text.
  - Native ignored end-to-end test `real_model_calls_timer_tool` (replaces `real_model_answers_hello`): `LlamaRuntime::new()`, CPU load, `generate` with a `set_timer` tool, user `"Set a timer for 60 seconds."`, temperature 0, 256 tokens → joined contains `"<tool_call>"`, and the wire JSON has `name == "set_timer"`.
- [ ] **Step 2: Run** `cargo test --workspace` → the new tests fail.
- [ ] **Step 3: Implement** the behaviour above.
- [ ] **Step 4: Run** all checks in Global Constraints, including the native ignored tests → PASS.
- [ ] **Step 5: Commit** `Runtime takes LlmRequest; llama.cpp renders and parses tool calls`.

---

### Task 4: Remove the hand-written format

**Files:**
- Delete: `packages/format-qwen/` (whole crate), `scripts/gen-chat-goldens.py`
- Modify: `Cargo.toml` (remove the workspace member), `packages/nova-ffi/Cargo.toml` (remove the dependency), `packages/nova-ffi/src/compose.rs` (remove `build_format`), `packages/nova-ffi/src/lib.rs` (call sites at about lines 1187 and 1287)
- Modify: `packages/nova-ports/src/lib.rs`: delete `ChatFormat`, `Prompt`, `Reply`
- Modify: `packages/nova-brain/src/llm.rs`: delete `PassThroughFormat`, `plain_prompt`, the `format` field, `set_format` and the `FakeFormat` test
- Modify: `packages/nova-brain/src/turn/mod.rs` and `turn/loop_.rs`: remove `TurnBrain.format`, `with_format`, `TurnCtx.format` and the `FakeFormat` test. At `loop_.rs:339`, replace `ctx.format.parse(&st.raw)…` with `st.calls.call().and_then(crate::tool_wire::parse_call)`. Callers use `TurnBrain::new()`.
- Modify: `packages/source-hf/src/hf_catalog.rs:17-18`: the comment becomes "Architectures whose GGUF chat template llama.cpp's `common` chat code supports and that were checked on the phone." The list itself is unchanged.

**Interfaces:**
- Consumes: Task 3's `ModelRuntime::generate(…, req: &LlmRequest, …)`.
- Produces: `TurnBrain::new()` is the only constructor.

- [ ] **Step 1: Delete and edit** as listed. `grep -rn "ChatFormat\|format_qwen\|format-qwen\|PassThroughFormat\|with_format\|set_format" packages apps scripts .github` → no matches (except this doc).
- [ ] **Step 2: Run** `cargo test --workspace` → PASS, including `nova-layers`. The existing turn tests still parse tool calls through `tool_wire`, and the hosted tests pass unchanged.
- [ ] **Step 3: Run** the native clippy and native ignored tests, then `scripts/build-core-android.sh` → PASS.
- [ ] **Step 4: Commit** `Remove format-qwen and ChatFormat`.

---

### Task 5: Docs

**Files:**
- Modify: `AGENTS.md`, `docs/migration/rust-core.md` (section 8 and the `format-qwen` row of the layers table), `docs/features/README.md`, this file's status line.

- [ ] **Step 1: Edit the docs**
  - `AGENTS.md` → `## Code`, dependency sentence: replace "llama.cpp with our own thin C-API binding: cmake and bindgen build tools" with "llama.cpp, including its `common` chat library through our own small C wrapper `nova_chat` (cmake and bindgen build tools)".
  - `AGENTS.md` → `## Owner decisions`, add after the runtime bullet: "- **Native tool calling** (2026-12-22, `docs/features/35-native-tool-calling.md`): llama.cpp's own chat code renders the prompt from the model's GGUF template, constrains tool calls with its grammar and parses them, through our C wrapper `nova_chat` in `packages/runtime-llamacpp/shim/`. There is no hand-written chat format; `format-qwen` is removed."
  - `rust-core.md`, section 8 Rust core line: the same wording as the `## Code` change. Delete the `format-qwen` row in the layers table, and in the `runtime-llamacpp` row add "renders, constrains and parses with llama.cpp `common` through `nova_chat`".
  - `docs/features/README.md`: add row 35 with status **built** and reason "the model's tool calls were dropped; llama.cpp parses them natively".
  - This file: Status → **built** (date), "phone test: pending".
- [ ] **Step 2: Commit** `Docs: native tool calling`.

---

### Task 6 (Claude, not agy): Review and phone test

- [ ] Review the branch diff against this plan and the Review Focus list. Run every command under Global Constraints.
- [ ] Tell the owner before using the phone. Build and install the debug APK on the S22, and check that NovaAgent is on screen before every tap.
- [ ] Chat: "Set a timer for 1 minute" (runs without asking), "what's the time", "hi" (no tool), and a request that needs `search_tools` and then a second tool. Check the run trace: the `call=` lines name the tool, there are no `toolCallParse` lines, and no `<tool_call>` or XML text appears in the bubble or chat. On any confirm card tap ✗ only.
- [ ] Compare the `gen … prefill_ms` lines with the old build on the same request; note any change in this file.
- [ ] Tell the owner the phone is free. Report the result.

## Builder notes

- **Task 1 (`preserve_order`):** Enabled `serde_json = { version = "1.0.157", features = ["preserve_order"] }` in `packages/runtime-llamacpp/Cargo.toml` so `to_chat_json` preserves `spec.params` property order in serialized JSON (`indexmap` was already in `Cargo.lock`; `preserve_order` added `foldhash v0.2.0` to `Cargo.lock`).
- **Task 2 (`nova_turn_feed` / `nova_turn_finish` token IDs):** In llama.cpp `8fc9d4a`, `qwen3-coder.cpp` uses `p.token("<tool_call>")`, `p.token("</tool_call>")`, `p.token("<think>")`, and `p.token("</think>")`, and `common_peg_token_parser` compares `ctx.tokens[pos] != p.token`. Passing `common_chat_input(std::string(text))` leaves every token as `LLAMA_TOKEN_NULL`, so `native_parses_qwen_xml_tool_call` initially put the XML into `content` with `tool_calls: []`. Without changing `nova_chat.h`, `nova_turn` stores `vocab`, `parse_params`, and `raw_text`, appends each fed chunk to `raw_text`, tokenizes with `common_chat_input_tokenize(turn->vocab, turn->raw_text)`, and runs `common_chat_parse` (with a `ponytail:` comment noting the O(n²) ceiling and upgrade path of passing `(piece, token_id)` pairs).
- **Task 2 (toolchain path):** `cmake` and `ninja` are at `$HOME/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin` (not on default `PATH`).
- **Task 3 (`token_to_piece` special flag):** Changed `special` from `false` to `true` in `RealBackend::token_to_piece` (`packages/runtime-llamacpp/src/real.rs`), matching `common_token_to_piece(vocab, tok, true)` in llama.cpp, so `<tool_call>`, `</tool_call>`, `<think>`, and `</think>` tokens decode to text for `nova_turn_feed` (EOG tokens are still intercepted first by `llama_vocab_is_eog`).
- **GPU fix (2026-12-22):** On the S22 the OpenCL `GATED_DELTA_NET` kernel gives nonsense with Qwen3.5 (tested with Qwen3.5-2B-Artemis Q4_K_M); `GGML_OPENCL_OPFILTER=GATED_DELTA_NET` fixes it (`search_tools` -> `set_timer` -> reply works on GPU) at about 3 tok/s decode instead of about 9-10; `GGML_OPENCL_DISABLE_FUSION=1` and smaller `n_ubatch` (64, 8) did not help; upstream fix to follow.

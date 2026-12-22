# Feature 42: Faster turns (stable tool list, saved prompt memory, model stays loaded) — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

Status: **built, phone-tested** (2026-12-23). Round 2 after `search_tools` is still slow; see the phone test notes at the end.

**Goal:** A request takes 25–55 s on the S22, and most of that is reading the prompt. Measured 2026-12-22 23:01 (unsloth Qwen3.5-2B Q4_0, CPU, 4 threads), "set a timer for 2 minutes" took **43.4 s**:

| Round | Prompt tokens | Reused | Prefill | Why |
|---|---|---|---|---|
| 1 → `search_tools` | 793 | 0 | 11.4 s | first request after the model loaded: the prompt cache (feature 36) is empty |
| 2 → `set_timer` | 1235 | 0 | **19.4 s** | `search_tools` added 4 tools to `<tools>`, which is the **start** of the prompt, so everything after it is read again |
| 3 → reply | 1298 | 1235 | 1.2 s | cache hit |

Afterwards "hi" took 1.6 s and "what is the time" 4.0 s (both cache hits). On top of that, `ModelSlot.BACKGROUND_UNLOAD_MS` unloads the model 2 minutes after NovaAgent leaves the front. But the bubble is always there (owner decision 2026-12-20), so a voice request after a short pause also pays the load (3.3 s) and loses the cache: 3.3 + 11.4 + 19.4 + decode ≈ 40–45 s.

Prefill speed itself can't be raised: `llama-bench` pp512 on the S22 gives 58.7 tok/s at 3 threads, **67.2 at 4** (today's setting), 54.7 at 5, 57.1 at 6, 58.1 at 8, and 31.4 when pinned to the big cores. The only lever is reading fewer tokens.

**Target:** the timer request in **under 10 s** with the model loaded, and under 14 s right after a load. Every round after the first reuses the prompt up to the newest message.

**Why it's built this way:**
- **Found tools are callable but not printed.** Qwen3.5's GGUF template puts `<tools>` at the very top of the system message, before ~180 tokens of template text, our ~350-token system prompt and the history. Any change to the tool list makes the cache miss on everything after it. So `<tools>` always lists only the first-round tools (`search_tools`, `get_time`). The tools that `search_tools` (or `skill_read`) finds go into a second list, `callable_tools`. llama.cpp's grammar and parser are built from both lists, so the model can still only call real tools with well-formed arguments (native tool calling, feature 35, stays). The `search_tools` result tells the model each found tool's arguments, which it reads as a normal tool result at the end of the prompt.
- **This changes what the model sees,** so Task 3 measures tool-call quality on the Mac before anything goes to the phone. If the 2B gets worse, `FOUND_TOOLS_CALLABLE_ONLY` (Task 2) goes back to `false`, and the rest of this feature still ships.
- **Saved prompt memory on disk.** The snapshot at the start of the newest user message (feature 36's "user" snapshot) is written next to the model file after each turn, and read back on load. It is keyed by model file and context settings, so a stale or foreign file is never used. A failed restore already falls back to a full read (feature 36).
- **The model stays loaded while the bubble is on.** An idle loaded model costs no CPU. It keeps about 2.1 GB of app memory, which the S22 (12 GB) can hold. When the bubble is closed (dragged onto ✕), the 2-minute unload applies as today.

**Tech Stack:** Rust (`nova-types`, `nova-brain`, `runtime-llamacpp`, `runtime-hosted`, `nova-ffi`), the `nova_chat` C++ wrapper, llama.cpp at `8fc9d4a`, Kotlin (`ModelSlot`, `AppGraph`).

## Global Constraints

- llama.cpp stays at `8fc9d4a`; never edit the checkout. No new Rust or Android dependencies.
- Every new or changed C function in `nova_chat.cpp` catches all exceptions, like the existing ones.
- **With `callable_tools` empty, everything is byte-for-byte as today**: the same prompt, grammar and parsing.
- `nova-policy` is untouched: which tools *run, ask or are refused* doesn't change. Policy is checked on the call, not on which list a tool came from.
- Chat and bubble stay one path (`TurnEngine`). The hosted model gets the same requests: `runtime-hosted` sends `tools` + `callable_tools` together as its tool list.
- Layer rules (`nova-layers`) still pass; `runtime-llamacpp` does not depend on `nova-brain`.
- Before review, from the repo root: `cargo fmt --check`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace`, `scripts/check-kotlin-imports.sh` (no worse than `main`), then:
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp cargo clippy -p runtime-llamacpp --features native --all-targets -- -D warnings`
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp NOVA_TEST_GGUF=$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf cargo test -p runtime-llamacpp --features native -- --ignored --test-threads=1`
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp scripts/build-core-android.sh`
  `cd apps/android && ./gradlew :app:assembleDebug`
  Toolchain PATH: `$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$HOME/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin`.
- Commit after each task on `faster-turns`. Never push, merge or touch `main`. `agy` never uses the phone. Never commit model files, snapshot files, secrets or `designs/`.

## Review Focus

1. **A tool that's neither shown nor callable can't be called**, and a callable one can (grammar and parser both). Test: Task 1 `callable_tool_is_in_grammar_not_prompt`.
2. **The prompt start is identical across all rounds of a turn** (system message, tools). Test: Task 2 `rounds_share_prompt_start`.
3. **Tool-call quality doesn't drop.** Task 3's numbers, recorded under "## Builder notes".
4. **A saved snapshot from another model or settings is never restored.** Test: Task 4 `disk_snapshot_key_mismatch_is_ignored`.
5. **A truncated or corrupt snapshot file** falls back to a full read and is deleted. Test: Task 4 `corrupt_disk_snapshot_falls_back`.
6. **Writing the snapshot never delays the reply**: it happens after the reply is complete, off the generation path.

---

### Task 1: `callable_tools` in the request, the runtime and the shim

**Files:** Modify `packages/nova-types/src/lib.rs` (`LlmRequest`), `packages/nova-ffi` (the FFI mirror of `LlmRequest` and its conversions), `packages/runtime-llamacpp/src/request_json.rs`, `shim/nova_chat.cpp`, `packages/runtime-hosted` (tool list), any other place that builds an `LlmRequest` (use `..Default::default()` or add the field).

**Interfaces:**
- `LlmRequest.callable_tools: Vec<ToolSpec>` (serde default empty).
- Request JSON to the shim gains `"callable_tools": [...]` in the same OpenAI format as `"tools"`, only when non-empty.
- `nova_turn_begin`: the grammar, grammar triggers and parser come from `tools + callable_tools`. The **prompt** that `nova_turn_prompt` returns is rendered with `tools` only. At `8fc9d4a`, check how `common_chat_session` / `common_chat_templates_apply` produce the prompt and the grammar; if one call can't do both, apply the templates a second time with only `tools` and keep that prompt in `nova_turn`. Check that the generation prompt ending (`<think>\n\n</think>\n\n`) and the parser's start state are the same either way, and note what you found under "## Builder notes".
- `runtime-hosted`: sends `tools` followed by `callable_tools` (dropping duplicates by name).

- [ ] **Step 1: Write the failing tests:**
  - `request_json.rs`: `callable_tools_serialized_only_when_present`.
  - `runtime-hosted`: `callable_tools_are_sent_as_tools`.
  - Native ignored (2B Q4_0): `callable_tool_is_in_grammar_not_prompt`: request with tools `[search_tools, get_time]`, callable `[set_timer]`, history = user "set a timer for 2 minutes", assistant call `search_tools {"query":"timer"}`, tool result `Call set_timer(seconds: integer, required; label: string): Start a countdown timer.`. The prompt does not contain `"name": "set_timer"` inside `<tools>`. Generating (temp 0) gives a parsed call to `set_timer` with `seconds` 120.
  - Native ignored: `empty_callable_tools_prompt_unchanged`: the prompt with `callable_tools: []` equals the prompt from a request without the field, and equals today's prompt for the same request (compare against `main`'s rendering of the same JSON).
- [ ] **Step 2: Run** → the new tests fail.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** all the checks in Global Constraints → PASS.
- [ ] **Step 5: Commit** `runtime: callable_tools are in the grammar but not printed`.

---

### Task 2: The brain keeps `<tools>` fixed and puts found tools in `callable_tools`

**Files:** Modify `packages/nova-brain/src/turn/mod.rs` (`TurnState`), `turn/tools.rs` (`add_offered_tools`, the skill path around line 312, the "is this tool offered" check around line 100, `fits_with`), `turn/loop_.rs` (`build_request`), `search_tools.rs` (result text).

**Interfaces:**
- `const FOUND_TOOLS_CALLABLE_ONLY: bool = true;` in `turn/tools.rs`, with a comment pointing to this doc.
- `TurnState.callable: Vec<ToolSpec>`. When the flag is on, every place that adds tools after the first round (`add_offered_tools` from `search_tools`, skill tools from `skill_read`) adds them to `callable`, never to `offered`. `offered` stays what round 1 had for the whole turn. When the flag is off, behaviour is exactly today's.
- `build_request` sets `tools: state.offered.clone()`, `callable_tools: state.callable.clone()`.
- Every check that asks "was this tool offered" also accepts `callable`.
- `fits_with` counts `offered` plus the length of the tool-result lines (the callable tools aren't printed in `<tools>`).
- `search_tools` result line for a tool, when the flag is on: `Call {name}({args}): {description}`, where `{args}` lists each parameter as `{param}: {type}` followed by `, required` when required, separated by `; `, in the schema's order. A tool without parameters gives `Call {name}(): …`. Skill lines are unchanged. When the flag is off, lines are as today.

- [ ] **Step 1: Write the failing tests:**
  - `search_tools.rs`: `result_line_lists_arguments` (`set_timer` → `Call set_timer(seconds: integer, required; label: string): Start a countdown timer.`, using the real spec).
  - `turn/mod.rs`, with the existing fake-LLM helpers: `rounds_share_prompt_start` (timer turn: `reqs[0].tools` == `reqs[1].tools` == `reqs[2].tools` == `[search_tools, get_time]`, `reqs[0].system` == `reqs[1].system`; `reqs[1].callable_tools` contains `set_timer`).
  - `callable_tool_call_runs`: the fake LLM calls `set_timer` in round 2 → the host gets the `set_timer` call, as today.
  - `uncalled_unknown_tool_still_refused`: a call to a tool in neither list is refused, as today.
  - Update the existing tests that expected found tools in `tools` (e.g. `"Call set_timer: Start a countdown timer."` at `turn/mod.rs:1742`, `search_tools.rs:326`).
- [ ] **Step 2: Run** `cargo test -p nova-brain` → the new tests fail.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** all the checks → PASS.
- [ ] **Step 5: Commit** `brain: found tools are callable, the tool list stays fixed`.

---

### Task 3: Quality gate on the Mac (before any phone test)

**Files:** Create `packages/nova-brain/tests/round2_fixtures.rs` (ignored test that writes fixtures) and `packages/runtime-llamacpp/tests/round2_quality.rs` (ignored native test that reads them). Fixtures go to `target/round2/` (not committed).

- The fixture writer runs real `TurnEngine` round 1 → `search_tools` with a fake LLM that returns `search_tools {"query": <q>}` for each case, and dumps the **round-2** `LlmRequest` as JSON twice: flag on (callable) and flag off (today). Give the writer a way to set the mode per run (a `#[cfg(test)]`/`#[doc(hidden)]` override of the flag is fine; the shipped const stays the switch).
- Cases (input → search query → expected tool, expected argument check):
  1. "set a timer for 2 minutes" → "timer" → `set_timer`, seconds 120
  2. "wake me up at 7 tomorrow" → "alarm" → `set_alarm`, a time with 7
  3. "turn on the torch" → "flashlight" → `flashlight`, on
  4. "remind me to call mom at 6pm" → "remind" → `remind`, text mentions mom
  5. "turn the volume down" → "volume" → the volume tool, a lower level
  6. "make the screen brighter" → "brightness" → the brightness tool
  7. "save a note: buy milk" → "note" → the note tool, text "buy milk"
  8. "open spotify" → "open app" → `open_app`, spotify
  9. "what's on my calendar today" → "calendar" → `read_calendar`
  10. "text mom I'm running late" → "message" → `message`, mom
  11. "call dad" → "call" → `phone_call`, dad
  12. "what's the weather in Pune" → "weather" → the weather tool, Pune
- The native test runs each case in both modes with 3 seeds (temp 0.7, top_k 20, top_p 0.8, as the app), on `qwen35-2b-q40.gguf`, and prints one table: case, mode, correct tool (of 3), correct argument (of 3), prompt tokens, and the tokens reusable from round 1 (shared prefix length with the round-1 prompt).
- **Gate:** callable mode is no worse than today's mode by more than 2 of the 36 calls on the tool name and on the argument. Record the table under "## Builder notes". If the gate fails, set `FOUND_TOOLS_CALLABLE_ONLY = false`, write down which cases failed, and continue with Task 4.

- [ ] **Step 1: Write both tests.**
- [ ] **Step 2: Run** the writer, then the native test. Record the table.
- [ ] **Step 3: Commit** `test: round-2 tool-call quality, shown vs callable tools`.

---

### Task 3b: Second try at a fixed tool list (Mac only, after Task 4–5)

Task 3 failed (callable 0/36 against shown 33/36): with only `search_tools` and `get_time` in `<tools>`, the 2B calls `search_tools` again instead of the tool it found. This task measures whether the grammar can stop that loop. In the round **right after a `search_tools` call that found at least one tool**, the grammar allows only the found tools (`callable_tools`), not `search_tools` or `get_time`. `<tools>` in the prompt stays `[search_tools, get_time]` as in Task 3. Every other round is unchanged.

**Interfaces:**
- `LlmRequest.call_only_callable: bool` (serde default false). When true, the shim builds grammar, triggers and parser from `callable_tools` only (the prompt is still rendered from `tools`). Two variants, both measured:
  - **(A) lazy:** tool choice auto. The model may still answer in text; if it calls, it can only call a found tool.
  - **(B) required:** tool choice required. The model must call one of the found tools.
- The `search_tools` result line also carries each parameter's description, when the schema has one: `Call set_timer(seconds: integer, required — Timer duration in seconds, e.g. 300 for 5 minutes; label: string — Timer label): Start a countdown timer.`
- Brain: `const FOUND_TOOLS_CALL_MODE: FoundToolsMode = FoundToolsMode::Shown;` with `Shown` (today), `CallableLazy` (A) and `CallableRequired` (B). `FOUND_TOOLS_CALLABLE_ONLY` folds into this enum. Only the round right after a successful search sets `call_only_callable`.

- [ ] **Step 1: Implement** the shim and brain parts, test-first (`call_only_callable_excludes_search_tools`: native ignored, the request from `callable_tool_is_in_grammar_not_prompt` plus `call_only_callable: true` → never a `search_tools` call over 3 seeds).
- [ ] **Step 2: Run** the Task 3 harness in all three modes (`shown`, `lazy`, `required`), same 12 cases × 3 seeds. Also time each round-2 prefill when restoring the round-1 snapshot (reused tokens and ms), so the gain is a number.
- [ ] **Step 3: Gate**, as in Task 3: a variant passes if it's within 2 of 36 of `shown` on tool and argument. If one or both pass, set `FOUND_TOOLS_CALL_MODE` to the one that scores higher (prefer `CallableLazy` on a tie). If neither passes, keep `Shown`. Record the table under "## Builder notes".
- [ ] **Step 4: Run** all the checks → PASS.
- [ ] **Step 5: Commit** `brain: round after search_tools may call only the found tools (measured)`.

---

### Task 4: Saved prompt memory on disk

**Files:** Modify `packages/runtime-llamacpp/src/prompt_cache.rs`, `src/real.rs`, `src/lib.rs`. Create `src/disk_cache.rs`.

**Interfaces:**
- File: `{model_path}.nova-prompt` (one file). Format: magic `NOVAPC01`, a key string, token count (u32 LE), tokens (i32 LE each), state length (u64 LE), state bytes, then a trailing u64 LE checksum of everything before it (FNV-1a 64 is enough; no new dependencies).
- Key: model file size, model file mtime, `n_ctx`, `n_batch`, the backend (CPU/GPU), and llama.cpp's commit if the build exposes it. Any difference → the file is ignored and deleted.
- **Write:** after a `generate` finishes (reply complete), if the newest user snapshot changed since the last write, hand a copy of it to a background thread that writes `*.tmp` then renames. Only one write at a time; a newer one replaces a pending one. A write error is logged, never returned.
- **Read:** on `load`, after the context is made, read the file if present; if magic, key, length and checksum are all right, `insert_user` it into the cache (restore happens on the next prefill, as feature 36 already does). Otherwise delete the file. Log `disk cache read=ok|miss|bad tokens=N bytes=N ms=N` and `disk cache wrote tokens=N bytes=N ms=N`.
- `unload` keeps the file (that's the point). Deleting or replacing the model file deletes it too (the app's model delete path: find it and remove `{path}.nova-prompt` as well).

- [ ] **Step 1: Write the failing tests:**
  - Pure Rust (`disk_cache.rs`): `round_trip`, `disk_snapshot_key_mismatch_is_ignored`, `truncated_file_is_rejected`, `bad_checksum_is_rejected`.
  - Native ignored (2B Q4_0): `snapshot_survives_unload`: request A, unload, load, request A again → the second prefill reports `reused > 0` and the same tool call. `corrupt_disk_snapshot_falls_back`: flip bytes in the file's state part (keeping the checksum valid by rewriting it, so the restore itself fails) → `reused == 0`, a correct reply, and the file is deleted.
- [ ] **Step 2: Run** → the new tests fail.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** all the checks → PASS. Record file size and read/write times under "## Builder notes".
- [ ] **Step 5: Commit** `runtime-llamacpp: prompt memory saved next to the model`.

---

### Task 4b: Save the first round's snapshot to disk, not the newest (phone finding 2026-12-23)

On the S22, the disk file held the newest user snapshot. After a tool turn that is round 2's (1297 tokens, with the found tools in `<tools>`), which the next turn's round 1 can't use. After a restart, "hi" read the file in 71 ms and then missed (`reused=0`, 15.5 s).

**Interfaces:**
- `LlmRequest.keep_prompt: bool` (serde default false). `build_request` sets it on the **first** request of a turn only. Hosted and fake runtimes ignore it.
- `runtime-llamacpp`: remember the user snapshot saved while reading a `keep_prompt` request (or the snapshot it restored, when nothing new was saved because it was already cached). After `generate`, `save_disk_cache` writes that snapshot, not `newest_user()`. Requests without `keep_prompt` never change what is written.
- Feature 36's in-memory eviction must not drop that snapshot first: when choosing which of the 3 user snapshots to drop, keep the latest `keep_prompt` one.

- [ ] **Step 1: Write the failing tests:** native ignored `disk_keeps_first_round_snapshot`: request A (`keep_prompt: true`, tools `[search_tools, get_time]`), then request B (same history plus a tool round, more tools, `keep_prompt: false`); unload, load; request C = A's history plus one more exchange and a new user message, `keep_prompt: true` → `reused > 0`. A brain test: in a timer turn only `reqs[0].keep_prompt` is true. A pure test for the eviction rule.
- [ ] **Step 2: Run** → the new tests fail.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** all the checks → PASS.
- [ ] **Step 5: Commit** `runtime-llamacpp: the first round's prompt is the one saved to disk`.

---

### Task 5: The model stays loaded while the bubble is on

**Files:** Modify `apps/android/app/src/main/java/com/prajanova/agent/core/ModelSlot.kt`, `app/AppGraph.kt` (around line 485, where `slot?.onBackground()` is called), and wherever the bubble's shown/closed state lives.

- When NovaAgent goes to the background **and the bubble will show**, don't start the 2-minute unload timer. When the bubble is closed (dragged onto ✕) while NovaAgent is in the background, start it then. When the user opens NovaAgent again, as today.
- Keep the rule in one place (`ModelSlot` or the Rust `nova_brain::llm::ModelSlot`, whichever owns the timer today), with a one-line comment pointing to this doc.
- Don't change the bubble's own behaviour or any other owner rule about it.

- [ ] **Step 1: Write the change**, with a Rust unit test if the timer lives in `nova_brain::llm::ModelSlot` (`no_unload_while_bubble_on`, `unload_after_bubble_closed`).
- [ ] **Step 2: Run** all the checks, including `./gradlew :app:assembleDebug` → PASS.
- [ ] **Step 3: Commit** `android: the model stays loaded while the bubble is on`.

---

### Task 6: Docs, then Claude's review and phone test

- [ ] (agy) `docs/features/README.md`: add row 42, status **built**. This file: Status → **built**, "phone test: pending". Commit `Docs: faster turns`.
- [ ] (Claude) Review the branch against this plan and the Review Focus list, and run every check.
- [ ] (Claude) Phone test, after telling the owner (one agent on the phone; check that NovaAgent is in front; ✗ only on confirm cards). Through `BubbleSayReceiver`, with the model freshly loaded and again after a force-stop and relaunch:
  - Silent requests only at night (AGENTS.md, 22:00–08:00): "turn on the torch", "turn off the torch", "hi", "what is the time". By day, also "set a timer for 2 minutes" and "wake me up at 7 tomorrow" (then delete that alarm).
  - Record every `gen … reused= prefill_ms=` and `cache …`/`disk cache …` line and the `NovaSay` total. Compare with the table at the top.
  - Leave NovaAgent in the background with the bubble on for 3 minutes, then send "what is the time" ("set a timer for 1 minute" by day): no `load ok` line, and round 1 reuses the prompt.
  - Check `pss=` stays within ~200 MB of the baseline (2.15 GB).

## Builder notes

### Task 1: `callable_tools` and template behaviour at `8fc9d4a`
- In llama.cpp `8fc9d4a`, `common_chat_session::common_chat_session` calls `common_chat_templates_apply(tmpls, inputs)` once and stores prompt, grammar, triggers, preserved tokens, stops, delimiters, and parser together. It cannot render the prompt from one tool list and build the grammar from another in a single call.
- When `callable_tools` is non-empty, `nova_turn_begin` constructs `common_chat_session` with `tools + callable_tools` (so the grammar, triggers, preserved tokens, and parser cover both lists), then calls `common_chat_templates_apply` a second time with only `tools` and stores that prompt, `additional_stops`, and tokenized `message_delimiters` inside `nova_turn`.
- When `callable_tools` is absent or empty, `nova_turn_begin` takes the original single-call path (`empty_callable_tools_prompt_unchanged` passes).
- Verified with `qwen35-2b-q40.gguf` that the generation prompt ending with `callable_tools` non-empty is still `<|im_start|>assistant\n<think>\n\n</think>\n\n`, matching `session.generation_prompt()` and the parser's start state (`callable_tool_is_in_grammar_not_prompt` passes and calls `set_timer` with `seconds: 120` while `set_timer` is absent from `<tools>`).
- Note on `callable_tool_is_in_grammar_not_prompt`: with a bare `"You are NovaAgent."` system prompt, Qwen3.5-2B replied in prose asking for confirmation of the label/seconds; adding the app's instruction `"To do anything on the phone, call search_tools first, then call the tool it finds."` made it emit the `set_timer` call cleanly.
- `packages/runtime-fake/src/lib.rs`: added `#[allow(clippy::large_enum_variant)]` on `FakeCall` after `LlmRequest` grew by `Vec<ToolSpec>`.

### Task 3: Round-2 quality gate (`qwen35-2b-q40.gguf`, CPU, 4 threads, temp 0.7, top_k 20, top_p 0.8, seeds 1/2/3)

| case       | mode     | tool | arg | tokens | reusable | notes |
|---|---|---|---|---|---|---|
| timer      | shown    | 3/3  | 3/3 |   1110 |      183 |  |
| timer      | callable | 0/3  | 0/3 |    753 |      668 | s1:search_tools({"query":"set timer 2 minutes"}); s2:search_tools({"query":"set timer"}); s3:search_tools({"query":"set timer 2 minutes"}) |
| alarm      | shown    | 3/3  | 3/3 |   1529 |      183 |  |
| alarm      | callable | 0/3  | 0/3 |    807 |      668 | s1:search_tools({"query":"set alarm time"}); s2:search_tools({"query":"alarm set"}); s3:search_tools({"query":"set alarm time"}) |
| flashlight | shown    | 3/3  | 3/3 |   1333 |      183 |  |
| flashlight | callable | 0/3  | 0/3 |    754 |      665 | s1:search_tools({"query":"flashlight state"}); s2:search_tools({"query":"turn on flashlight"}); s3:search_tools({"query":"flashlight state"}) |
| remind     | shown    | 3/3  | 3/3 |    838 |      183 |  |
| remind     | callable | 0/3  | 0/3 |    737 |      671 | s1:search_tools({"query":"call"}); s2:search_tools({"query":"call"}); s3:search_tools({"query":"call"}) |
| volume     | shown    | 3/3  | 3/3 |   1335 |      183 |  |
| volume     | callable | 0/3  | 0/3 |    764 |      665 | s1:search_tools({"query":"volume down"}); s2:search_tools({"query":"volume down"}); s3:search_tools({"query":"volume down"}) |
| brightness | shown    | 3/3  | 3/3 |   1335 |      183 |  |
| brightness | callable | 0/3  | 0/3 |    764 |      665 | s1:search_tools({"query":"brightness"}); s2:search_tools({"query":"flashlight"}); s3:search_tools({"query":"brightness"}) |
| note       | shown    | 3/3  | 3/3 |   1530 |      183 |  |
| note       | callable | 0/3  | 0/3 |    802 |      667 | s1:search_tools({"query":"save a note"}); s2:search_tools({"query":"save note"}); s3:search_tools({"query":"save a note"}) |
| open_app   | shown    | 3/3  | 3/3 |   1349 |      183 |  |
| open_app   | callable | 0/3  | 0/3 |    864 |      663 | s1:search_tools({"query":"spotify"}); s2:search_tools({"query":"spotify"}); s3:search_tools({"query":"spotify"}) |
| calendar   | shown    | 3/3  | 3/3 |   1687 |      183 |  |
| calendar   | callable | 0/3  | 0/3 |    841 |      667 | s1:search_tools({"query":"read_calendar"}); s2:search_tools({"query":"read_calendar"}); s3:search_tools({"query":"read_calendar"}) |
| message    | shown    | 0/3  | 0/3 |   1666 |      183 | s1:whatsapp({"action":"send","text":"I'm running late"}); s2:whatsapp({"action":"send","text":"text mom I'm running late"}); s3:whatsapp({"action":"send","text":"text mom I'm running late"}) |
| message    | callable | 0/3  | 0/3 |    880 |      667 | s1:search_tools({"query":"text message send"}); s2:search_tools({"query":"calendar"}); s3:search_tools({"query":"text message send"}) |
| phone_call | shown    | 3/3  | 3/3 |    990 |      183 |  |
| phone_call | callable | 0/3  | 0/3 |    749 |      663 | s1:search_tools({"query":"call dad"}); s2:text(I need to know who you are calling. Plea); s3:text(I need a phone number to call. Please pr) |
| weather    | shown    | 3/3  | 3/3 |   1154 |      183 |  |
| weather    | callable | 0/3  | 0/3 |    810 |      667 | s1:get_time({}); s2:get_time({}); s3:get_time({}) |

- **TOTALS:** `shown tool=33/36 arg=33/36 | callable tool=0/36 arg=0/36`
- **GATE: FAIL** (`tool_pass=false arg_pass=false`). All 12 cases failed in `callable` mode (`timer`, `alarm`, `flashlight`, `remind`, `volume`, `brightness`, `note`, `open_app`, `calendar`, `message`, `phone_call`, `weather`); in `shown` mode only `message` failed (picked `whatsapp` 3/3 instead of `message`).
- **Why:** Reusable prefix jumped from **183** tokens (shown) to **663–671** tokens (callable), and total round-2 tokens dropped from 838–1687 to 737–880. However, with the full NovaAgent system prompt and Qwen3.5's built-in tool template (`You have access to the following functions: <tools>...</tools>`), Qwen3.5-2B treated `<tools>` as the exhaustive list of callable functions and repeatedly re-called `search_tools` (31/36 calls), called `get_time` (3/36 on `weather`), or replied in prose (2/36 on `phone_call`).
- **Action taken:** Set `FOUND_TOOLS_CALLABLE_ONLY = false` in `packages/nova-brain/src/turn/tools.rs`, keeping the runtime/brain `callable_tools` plumbing behind the flag and updating unit tests to check the `false` default plus explicit `true` overrides.

### Task 4: Saved prompt memory on disk (`qwen35-2b-q40.gguf`, CPU, ctx=2048, 4 threads)
- File path: `{model_path}.nova-prompt` (atomic write via `{path}.nova-prompt.tmp` + rename on a single background worker thread; newer pending write replaces older; `unload`/`free` waits for any active/pending write so nothing races with reload).
- Format: `NOVAPC01`, key string (file size, mtime sec.nsec, `n_ctx`, `n_batch`, backend, optional `NOVA_LLAMA_COMMIT`), token count (`u32 LE`), tokens (`i32 LE`), state length (`u64 LE`), state bytes, trailing FNV-1a 64 checksum (`u64 LE`).
- Measured on Mac (`timer_req`, 305-token user snapshot):
  - File size: **23,958,593 bytes** (~22.8 MiB) (state: 23,957,260 bytes).
  - Write time: **112–116 ms** (background thread, after `gen` log and complete reply).
  - Read time on `load`: **109–116 ms**.
  - Restore time on `prefill`: **1 ms**, prefill dropped from **944 ms → 83 ms** (`reused=305` / `prompt_tokens=326`).
- Delete/replace path: `LlmModels.delete` removes the whole model folder (`deleteRecursively()`), and `source-hf`'s `install_llm_model` calls `remove_dir_all(dest_dir)` before renaming the new file, so `{model_path}.nova-prompt` is removed in both cases without extra code.
- `cache_is_dropped_on_load_and_free` now removes `{model_path}.nova-prompt` between `unload` and `load` so it still exercises the in-memory drop separately from `snapshot_survives_unload`.
- Fixed a pre-existing clippy lint (`match_like_matches_macro`) in `packages/runtime-llamacpp/tests/round2_quality.rs`.
- `corrupt_disk_snapshot_falls_back` flips the first 64 bytes of the state blob (recomputing the checksum) so `llama_state_seq_set_data_ext` rejects the header (`written=0`); the file is deleted and write-back is skipped for that single turn so the file remains deleted and the next turn can save cleanly again.

### Task 5: Model stays loaded while the bubble is on
- Added `bubble_on: bool` and `set_bubble_on(&self, on: bool)` to `nova_brain::llm::ModelSlot` (single owner of the unload timer rule); both `prepare_schedule_unload_locked` and `on_unload_timer` guard on `inner.bubble_on`.
- Exposed `set_bubble_on` through `nova-ffi` and `ModelSlot.kt`.
- Tracked `bubbleOn` alongside `appForeground` under `slotLock` in `AppGraph.kt`, wired from `BubbleOverlay.kt` (`onAppOpened` → `true`, `hideByUser`/`destroy` → `false`, `onHostResumed` leaves it unchanged).
- Android build (`scripts/build-core-android.sh` + `./gradlew :app:assembleDebug`) will run after Task 3b once all `nova-types`/`nova-ffi` edits are in place.

### Task 3b: Grammar-restricted round after `search_tools` (`qwen35-2b-q40.gguf`, CPU, 4 threads, temp 0.7, top_k 20, top_p 0.8, seeds 1/2/3)
- `call_only_callable` + `require_callable_tool` added to `LlmRequest` (default `false`). When `call_only_callable` is true and `callable_tools` is non-empty, `nova_turn_begin` builds `common_chat_session` (grammar/triggers/parser) from `callable_tools` only (with `COMMON_CHAT_TOOL_CHOICE_REQUIRED` for `required`, `AUTO` for `lazy`), while rendering the prompt with `visible_tools` and `COMMON_CHAT_TOOL_CHOICE_AUTO` so round 2 reuses the round-1 prefix verbatim.
- `call_only_callable_excludes_search_tools` passes (never emits `search_tools` or `get_time` over 3 seeds; `set_timer` stays out of `<tools>`).
- Round-2 quality and prefill timing (seed 1 measures round-1 → round-2 snapshot restore):

| case       | mode     | tool | arg | tokens | reusable | reused | pref_ms | notes |
|---|---|---|---|---|---|---|---|---|
| timer      | shown    | 3/3  | 3/3 |   1110 |      183 |      0 |    3243 |  |
| timer      | lazy     | 3/3  | 3/3 |    765 |      668 |    668 |     298 |  |
| timer      | required | 3/3  | 3/3 |    765 |      668 |    668 |     297 |  |
| alarm      | shown    | 3/3  | 3/3 |   1529 |      183 |      0 |    4480 |  |
| alarm      | lazy     | 3/3  | 3/3 |    850 |      668 |    668 |     546 |  |
| alarm      | required | 3/3  | 3/3 |    850 |      668 |    668 |     545 |  |
| flashlight | shown    | 3/3  | 3/3 |   1333 |      183 |      0 |    3898 |  |
| flashlight | lazy     | 3/3  | 1/3 |    758 |      665 |    665 |     290 | s1:flashlight({"state":"true"}); s3:flashlight({"state":"true"}) |
| flashlight | required | 3/3  | 1/3 |    758 |      665 |    665 |     290 | s1:flashlight({"state":"true"}); s3:flashlight({"state":"true"}) |
| remind     | shown    | 3/3  | 3/3 |    838 |      183 |      0 |    2467 |  |
| remind     | lazy     | 3/3  | 3/3 |    756 |      671 |    671 |     265 |  |
| remind     | required | 3/3  | 3/3 |    756 |      671 |    671 |     265 |  |
| volume     | shown    | 3/3  | 3/3 |   1335 |      183 |      0 |    3903 |  |
| volume     | lazy     | 2/3  | 0/3 |    788 |      665 |    665 |     378 | s1:skill_read({"id":"volume"}); s2:display_sound({"action":"volume_set","level":50,"stream":"audio"}); s3:display_sound({"action":"volume_set","level":50}) |
| volume     | required | 2/3  | 0/3 |    788 |      665 |    665 |     377 | s1:skill_read({"id":"volume"}); s2:display_sound({"action":"volume_set","level":50,"stream":"audio"}); s3:display_sound({"action":"volume_set","level":50}) |
| brightness | shown    | 3/3  | 3/3 |   1335 |      183 |   1233 |     325 |  |
| brightness | lazy     | 1/3  | 0/3 |    788 |      665 |    665 |     377 | s1:display_sound({"action":"set_brightness","level":80}); s2:skill_read({"id":"phone_settings"}); s3:skill_read({"id":"phone_settings"}) |
| brightness | required | 1/3  | 0/3 |    788 |      665 |    665 |     378 | s1:display_sound({"action":"set_brightness","level":80}); s2:skill_read({"id":"phone_settings"}); s3:skill_read({"id":"phone_settings"}) |
| note       | shown    | 3/3  | 3/3 |   1530 |      183 |      0 |    4497 |  |
| note       | lazy     | 3/3  | 3/3 |    808 |      667 |    667 |     431 |  |
| note       | required | 3/3  | 3/3 |    808 |      667 |    667 |     429 |  |
| open_app   | shown    | 3/3  | 3/3 |   1349 |      183 |      0 |    3999 |  |
| open_app   | lazy     | 0/3  | 0/3 |    902 |      663 |    663 |     714 | s1:use_app({"app":"spotify","task":"open the app"}); s2:use_app({"app":"spotify","task":"open"}); s3:use_app({"app":"spotify","task":"open"}) |
| open_app   | required | 0/3  | 0/3 |    902 |      663 |    663 |     712 | s1:use_app({"app":"spotify","task":"open the app"}); s2:use_app({"app":"spotify","task":"open"}); s3:use_app({"app":"spotify","task":"open"}) |
| calendar   | shown    | 3/3  | 3/3 |   1687 |      183 |      0 |    4968 |  |
| calendar   | lazy     | 3/3  | 3/3 |    882 |      667 |    667 |     641 |  |
| calendar   | required | 3/3  | 3/3 |    882 |      667 |    667 |     642 |  |
| message    | shown    | 0/3  | 0/3 |   1666 |      183 |      0 |    4916 | s1:whatsapp({"action":"send","text":"I'm running late"}); s2:whatsapp({"action":"send","text":"text mom I'm running late"}); s3:whatsapp({"action":"send","text":"text mom I'm running late"}) |
| message    | lazy     | 0/3  | 0/3 |    953 |      667 |    667 |     848 | s1:skill_read({"id":"skill_call"}); s2:skill_read({"id":"message"}); s3:skill_read({"id":"skill_call"}) |
| message    | required | 0/3  | 0/3 |    953 |      667 |    667 |     848 | s1:skill_read({"id":"skill_call"}); s2:skill_read({"id":"message"}); s3:skill_read({"id":"skill_call"}) |
| phone_call | shown    | 3/3  | 3/3 |    990 |      183 |      0 |    2869 |  |
| phone_call | lazy     | 1/3  | 1/3 |    755 |      663 |    663 |     282 | s2:text(I need the phone number or contact name ); s3:text(I need a phone number to call. Please pr) |
| phone_call | required | 3/3  | 2/3 |    755 |      663 |    663 |     282 | s3:phone_call({"who":"123456789"}) |
| weather    | shown    | 3/3  | 3/3 |   1154 |      183 |      0 |    3359 |  |
| weather    | lazy     | 3/3  | 3/3 |    813 |      667 |    667 |     447 |  |
| weather    | required | 3/3  | 3/3 |    813 |      667 |    667 |     440 |  |

- **TOTALS:** `shown tool=33/36 arg=33/36 avg_r2_prefill_ms=3577` | `lazy tool=25/36 arg=20/36 avg_r2_prefill_ms=460` | `required tool=27/36 arg=21/36 avg_r2_prefill_ms=459`
  (Note: `shown/brightness` reused `shown/volume`'s cached prompt because both share the same tool list, bringing `shown` down from ~3873 ms cold average; `lazy` and `required` reused 663–671 tokens from round 1 on every single case, cutting round-2 prefill by **~7.8x**.)
- **GATE: FAIL** for both `lazy` and `required` (must be within 2 of 36 of `shown` on tool and arg).
- **Why:** `call_only_callable` eliminated the `search_tools` loop completely (0 re-calls across all 72 runs), and `required` fixed `phone_call` prose replies (`1/3 → 3/3` tool). However, `format_tool_line` does not list allowed enum values, so the 2B guessed wrong values for `flashlight` (`"true"` instead of `"on"`), `volume` (`"volume_set"` level 50 instead of `"volume_down"`), and `brightness` (`"set_brightness"` instead of `"brightness_up"`/`"brightness_set"`), and without full tool definitions it also preferred `use_app` over `open_app` (0/3) and `skill_read` on `volume`/`brightness`/`message`.
- **Action taken:** Kept `FOUND_TOOLS_CALL_MODE = FoundToolsMode::Shown`.

### Task 4b: Save the first round's snapshot to disk
- Added `#[serde(default)] pub keep_prompt: bool` to `nova_types::LlmRequest`, mirrored it in `nova-ffi`, and initialized `keep_prompt: false` at all other construction sites (`ModelSlot.kt` included).
- `build_request` in `packages/nova-brain/src/turn/loop_.rs` sets `keep_prompt: true` only when `state.exchange.is_empty()` (round 1).
- `PromptCache` tracks `keep_prompt: bool` on each `UserEntry` (snapshots loaded from disk are marked `keep_prompt: true`; saving or marking a newer `keep_prompt` snapshot clears the flag on older entries). `evict_lru_user` evicts the least-recently-used non-`keep_prompt` entry first, falling back to any entry only if all are protected (e.g., byte cap).
- `Backend::prefill` takes `keep_prompt: bool`; `RealBackend` tracks `disk_keep_tokens` (set on a `keep_prompt` request to the newly saved user snapshot, or else the existing user snapshot matching `last_user_pos`, or else the restored user snapshot; cleared on failed disk restore and `free`). `save_disk_cache` writes only `disk_keep_tokens`, never `newest_user()`, so non-`keep_prompt` rounds never overwrite the disk snapshot.
- `timer_req()` in `runtime-llamacpp` sets `keep_prompt: true` (and `req_b` in `tool_round_reuses_previous_prompt` sets `keep_prompt: false`) so existing Task 4 disk tests still behave as real round-1 requests.
- Verified test-first: `first_request_only_sets_keep_prompt`, `eviction_keeps_latest_keep_prompt_snapshot`, and `disk_keeps_first_round_snapshot` all failed before the implementation (the native test reproduced `disk cache read=ok tokens=455` followed by `reused=0` on `req_c`), and passed after.
- Checks: `cargo fmt --check`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace`, native `clippy` (`--features native --all-targets -- -D warnings`), native ignored `--lib` tests (`17 passed; 0 failed`), `scripts/build-core-android.sh`, and `./gradlew :app:assembleDebug` all passed. `scripts/check-kotlin-imports.sh` reported only the 3 pre-existing `BubbleController.kt` lines.
- Note: `packages/runtime-llamacpp/src/lib.rs` `#[ignore]` integration test `tests/round2_quality.rs` was not re-run (unchanged benchmark harness).





### Phone test (Claude, S22, 2026-12-22 23:56 – 2026-12-23 00:17)

Silent requests only (night rule). Unsloth Qwen3.5-2B Q4_0, CPU, 4 threads.

| Case | Before (main) | After (this branch) |
|---|---|---|
| "hi" with the model loaded | 1.6 s | 1.2 s |
| "what is the time" with the model loaded | 4.0 s | 3.4 s |
| After 3 min in the background, bubble on | reload + cold read (≈15–17 s for round 1) | no reload, round 1 reused 733 tokens, **2.5 s** in total |
| After a force-stop and relaunch, "hi" | 15.5 s (cold read 10.4 s) | disk read 45 ms, reused 713 tokens, prefill 0.24 s, **4.9 s** in total (3.2 s is the model load) |
| A request through `search_tools` ("turn on the torch") | 43 s (timer) | 38 s: round 2 still reads the whole prompt (20.4 s), since `FoundToolsMode::Shown` stays |

- Disk writes: 29–36 MB, 64–154 ms, after the reply. Only round 1's snapshot is written (Task 4b; checked with a weather request: wrote 713 tokens, not round 2's 1219).
- Without the bubble (screen control off after a reinstall), the model still unloads after 2 minutes, as intended.
- The first turn after midnight misses once: the date in the system prompt changes.
- Not caused by this feature, seen during the test: the 2B repeated an earlier wrong reply from the chat history instead of calling a tool ("turn off the torch" → "The flashlight tool turned off the torch." with no call; "what is the time" → "3:00 AM" at 00:09 with no `get_time` call). A new chat fixed it each time. `get_time` itself returned the right time.
- Reinstalling the APK turns NovaAgent's accessibility service off, which also removes the bubble.

**Still open:** round 2 after `search_tools` re-reads the whole prompt (~14–22 s on the S22). Task 3b's `CallableRequired` mode makes it ~8× faster but scored 27/36 against 33/36. Its misses come from enum values missing in the `search_tools` result line and wrong candidates (`use_app`, `skill_read`) in the search hits. Fixing those two and re-running the Task 3 harness is the next step.

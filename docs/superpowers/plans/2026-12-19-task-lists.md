# Task Lists Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A request with several parts is split by the model into a task list (`make_tasks`) and code runs every task in order, each as a small clean sub-turn, until all are done or one fails or is denied.

**Architecture:** All in `nova-brain` (Rust). `run_turn` gets one new branch: when the model's first call is `make_tasks`, it runs `run_task_list`, which calls `run_turn` again per task through two thin wrappers: a `TaskListener` that swallows the sub-turn's `Done`/`Failed` and collects its text, and a `TaskHost` that records each `run_step` result. This reuses every existing exit and rule unchanged, so no exit in the loop has to be rewritten. Kotlin needs no change except the feature-30 level fix.

**Tech Stack:** Rust (nova-brain, nova-policy), Kotlin (one tool file).

**Spec:** `docs/features/31-task-lists.md`

## Global Constraints
- Any rule that decides whether something runs, asks or is refused lives in `nova-policy` and nowhere else.
- `cargo fmt`, `cargo clippy --all-targets -- -D warnings`, `cargo test` must pass. Then `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` in `android/`.
- No new dependencies. Replies in English.
- At most 6 tasks; each under 120 chars; result carried forward capped at 300 chars; each task keeps `MAX_TOOL_ROUNDS` (3).
- PATH for cargo: `export PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$HOME/.cargo/bin:$PATH"`.

## Review Focus
1. A denied card in task 2 → task 3 never runs, the reply shows `– not done` for task 3, and the turn ends with `Done` (no Retry).
2. Stop pressed during task 2 → nothing more runs, no checklist lines after it.
3. Task 1 reads notes (taints) → task 2's action asks first, and the final reply is remembered as tainted.
4. Model calls `make_tasks` as its second call → invalid call "make_tasks must come first", nothing runs twice.
5. A one-part request ("set a timer for 5 minutes") → exactly today's behaviour: `make_tasks` not offered, no task prompt lines.

---

### Task 1: `make_tasks` spec, policy row, multi-part check, prompt lines

**Files:**
- Modify: `core/crates/nova-brain/src/tool_specs.rs` (add spec), `core/crates/nova-brain/src/prompts.rs` (offer + prompt lines + `looks_multi_part`), `core/crates/nova-policy/src/lib.rs` (`("make_tasks", ToolClass::ReadOnly)`), `core/crates/nova-brain/src/tool_registry.rs` (tool count test), Android `ToolRegistryTest.kt` count if it counts Rust specs.

**Interfaces:**
- Produces: `pub fn looks_multi_part(text: &str) -> bool` in `prompts.rs`; tool name `"make_tasks"` with one param `tasks` (list of strings, required).

- [ ] **Step 1: Write failing tests** in `prompts.rs` tests:
  - `looks_multi_part("open YouTube, search lo-fi music, then set volume to 30%")` is true; also true for "turn on the flashlight and then set a timer for 5 minutes", "read my notes after that text Mom".
  - false for "set a timer for 5 minutes", "what is the capital of France", "add milk and eggs to my note" (an "and" joining nouns, not actions).
  - `tools_for` on a multi-part text includes `make_tasks`; on a single-part text it does not.
  - `system(...)` contains `"If the request asks for more than one thing, first call make_tasks"` only when `make_tasks` is among the tools.
  - nova-policy: `classify_tool("make_tasks") == Some(ToolClass::ReadOnly)` and `!taints_turn("make_tasks")`.
- [ ] **Step 2: Run** `cargo test -p nova-brain -p nova-policy` → FAIL.
- [ ] **Step 3: Implement.** `looks_multi_part`: true when a joining word ("then", "and then", "after that", "afterwards", "also", ", and", "and") sits between two clauses that each match some tool's trigger words (use the existing `matches_trigger` over `ALL_TOOL_NAMES`). Offer `make_tasks` from `tools_for` only when `looks_multi_part(input)`, placed first among the offered tools. Prompt lines exactly: "If the request asks for more than one thing, first call make_tasks with each thing as a short task, in order. Otherwise do it directly." Spec description: "Split a request with several parts into 2 to 6 short tasks, in order."
- [ ] **Step 4: Run** the tests → PASS.
- [ ] **Step 5: Commit** `Add make_tasks spec and multi-part check (feature 31)`.

### Task 2: the task loop

**Files:**
- Create: `core/crates/nova-brain/src/task_list.rs` (`TaskListener`, `TaskHost`, `run_task_list`, `checklist`); register in `lib.rs`.
- Modify: `core/crates/nova-brain/src/turn.rs` (one branch where a validated call is handled; one field on `TurnConfig`).

**Interfaces:**
- Consumes: `"make_tasks"` from Task 1.
- Produces: `TurnConfig.in_task_list: bool` (default false); `pub const MAX_TASKS: usize = 6; pub const MAX_TASK_CHARS: usize = 120; pub const MAX_TASK_RESULT_CHARS: usize = 300;`; `enum TaskState { Done, Failed, NotDone }`; `fn checklist(tasks: &[(String, TaskState, String)]) -> String`.

- [ ] **Step 1: Write failing tests** in `turn.rs` tests, using the existing fake LLM/host/listener test helpers:
  - `task_list_runs_every_task`: model script: `make_tasks(["turn on the flashlight","set a timer for 5 minutes"])`, then for task 1 a `flashlight` call + "Flashlight on.", for task 2 a `set_timer` call + "Timer set.". Assert both `run_step` calls happened in order, Status events "Task 1 of 2: turn on the flashlight" and "Task 2 of 2: set a timer for 5 minutes", final text contains "✓ turn on the flashlight" and "✓ set a timer for 5 minutes", exactly one `TurnEvent::Done`, last event.
  - `task_list_stops_on_deny`: 3 tasks; host returns `is_error` "User cancelled" for task 2's call with cancel flag false. Assert task 3's call never happens, text has "✗" on task 2 and "– not done" on task 3, ends with `Done` (not `Failed`).
  - `task_counts_done_only_after_a_tool_succeeded`: task whose model reply is plain text "Sure, searching now" with no call → "✗".
  - `make_tasks_after_another_call_is_invalid`: first call `flashlight`, second `make_tasks` → the model gets "Error: make_tasks must come first"; no task loop.
  - `taint_carries_across_tasks`: task 1 calls `list_notes` (taints); task 2's `send_message`-class call reaches `run_step` with `require_confirm == true`; final reply `is_tainted_reply`.
  - `task_context_is_small`: the `LlmRequest` for task 2 contains "Done: turn on the flashlight → Flashlight on." and does not contain task 1's tool result text nor the original full request.
  - `make_tasks_rejects_bad_lists`: 1 item, 7 items, an empty item, or a 121-char item → invalid call error, no loop.
  - `stop_during_task_list`: cancel set during task 1 → no more `run_step`, no checklist emitted.
- [ ] **Step 2: Run** `cargo test -p nova-brain task_` → FAIL.
- [ ] **Step 3: Implement.**
  - In `run_turn`, where a validated call is about to execute: if `call.tool == "make_tasks"` and `config.in_task_list` → invalid ("make_tasks is not available inside a task"); if it is not the first call of the turn (`rounds > 1`) → invalid ("make_tasks must come first"); validate the list (2–6 items, non-empty, ≤120 chars); otherwise call `run_task_list(...)`, then `listener.on_event(TurnEvent::Done)` and return.
  - `run_task_list`: for each task i: if cancel set, return without emitting. Emit `Status { "Task i of n: <task>" }`. Build a sub-config: clone of `config` with `in_task_list = true` and `make_tasks` removed from `specs`. Sub-history: one model `ChatTurn` per finished task, text `Done: <task> → <result capped 300>`; if the list is tainted so far, `remember_tainted_reply` on that text before the call so the sub-turn starts tainted (reuses the existing history taint rule). Sub-turns skip the local parser (when `in_task_list`, go straight to the model) because a `LocalOutcome` would end the chat card on Android. Facts/known context stay as `run_turn` already fetches them; skip the chat summary when `in_task_list`. Call `self.run_turn(turn_id, task, sub_history, sub_config, &task_host, llm, task_listener, cancel.clone())`.
  - `TaskListener` (implements `TurnListener`): forwards `Status`; collects `TextDelta` into a buffer instead of forwarding; records `Done`/`Failed` without forwarding.
  - `TaskHost` (implements `PhoneHost`, delegates everything): in `run_step`, records `(tool, is_error, text)`; a result that `is_error` with text "User cancelled" or "Timed out waiting for the user" while the cancel flag is false counts as denied. Records whether any run tool `nova_policy::taints_turn`.
  - Task state: `Done` if at least one recorded `run_step` succeeded and the sub-turn ended with `Done`; else `Failed`. A denied or failed task stops the list; the rest are `NotDone`.
  - After each finished task, emit a `TextDelta` with its checklist line (`✓ <task>` / `✗ <task>`), plus the task's collected text on the next line, indented two spaces, when it is non-empty and not one of `NOT_MODEL_OUTPUT`. After a stop, emit `– <task> (not done)` for each remaining task. Lines joined with "\n".
  - At the end: if any task tainted, `remember_tainted_reply(&whole_reply)`.
  - In `offered_tools`/system prompt build: when `config.in_task_list`, never offer `make_tasks` and leave out the task prompt lines.
- [ ] **Step 4: Run** `cargo test -p nova-brain` → PASS; then fmt and clippy.
- [ ] **Step 5: Commit** `Run task lists for multi-part requests (feature 31)`.

### Task 3: display_sound level fix (feature 30 follow-up)

**Files:** Modify `android/app/src/main/java/com/prajanova/agent/host/phone/DisplaySound.kt`; test `android/app/src/test/java/com/prajanova/agent/host/phone/DisplaySoundTest.kt`.

- [ ] **Step 1: Failing tests:** `brightness_down` with `level=30` sets brightness 30 (same as `brightness_set`); `brightness_up` with `level=80` sets 80; `volume_down` with `level=30` on media sets 30. Without `level`, up/down keep today's step.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*DisplaySoundTest*'` → FAIL.
- [ ] **Step 3: Implement:** in the up/down handlers, when `call.args["level"]?.toIntOrNull()` is present, delegate to the matching `_set` handler.
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** `Treat up/down with a level as set (feature 30)`.

### Task 4: full checks
- [ ] Rust: `cargo fmt --all -- --check && cargo clippy --all-targets -- -D warnings && cargo test` in `core/` → all pass.
- [ ] Android: `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` in `android/` → BUILD SUCCESSFUL. (UniFFI bindings regenerate in the build; `TurnConfig.in_task_list` must have a default or be set by `nova-ffi` → set it false there.)
- [ ] Commit any fixes. Phone test is done by Claude, not here.

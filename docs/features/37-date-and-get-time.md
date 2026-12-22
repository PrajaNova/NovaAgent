# Feature 37: Today's date in the system prompt, `get_time` tool — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

Status: **built** (2026-12-22; phone test: pending). Branch: `date-get-time` (from `main`), worktree `../NovaAgent-date-get-time`. Builder: `agy`. Claude reviews, builds and tests on the phone (AGENTS.md).

**Goal:** Stop the model answering the time line instead of the user. Today every user message starts with `Now: Tuesday 22 December 2026, 15:08.` (`prompts::user_with_time`). The 2B treats that line as the question:

- Phone, 2026-12-22 15:04-15:09: "hello" → "I don't see any events scheduled for today, Tuesday, December 22, 2026, at 15:04." Then "set a timer for 1 minute" → "Timer set for 1 minute." Then "Hello" → "Timer set for 1 minute." three times in a row.
- Replayed on the Mac with plain llama.cpp, **no prompt cache** (unsloth Qwen3.5-2B Q4_0, temp 0.7, top_k 20, top_p 0.8). The cache is not the cause:

| Second "hello", with a clean history | Real greetings |
|---|---|
| `Now: …` before the message (today) | about 0 / 12 (it answers the time or calls `search_tools`) |
| Time after the message, or in a `<context>` block | about 5-6 / 12 |
| No time line at all | about 10 / 12 |
| **`Today is Tuesday 22 December 2026.` in the system prompt, no time line** | **12 / 12** |

- A bad reply poisons the history: once "Timer set for 1 minute." was saved as the reply to "Hello", the next "Hello" repeated it 14 times in 20. Good replies stop that chain.

**Why it's built this way:**
- **The date goes in the system prompt.** It changes once a day, so the prompt cache (feature 36) still reuses the system prompt between turns. Only the first turn after midnight misses.
- **The exact time comes from a tool.** `get_time` is read-only and runs in the brain from `ctx.now`, like `search_tools`: no host call, no question, no taint.
- **`get_time` is offered from the first round, next to `search_tools`.** Then "what's the time" takes one tool round, not two (`search_tools` → `get_time`). The tool list stays the same between turns, so the cache still hits.
- **Relative times need no change.** `when_args::normalize_when` already turns "tomorrow 9am" or "in 10 minutes" into exact times in Rust from `ctx.now`. The model never had to know the clock for alarms, reminders or events.
- This replaces the owner decision "Stable system prompt (2026-12-22)": the time no longer goes at the start of the user message.

**Tech Stack:** Rust (`nova-brain`, `nova-policy`). No runtime, FFI or Android changes.

## Global Constraints

- No new dependencies. Don't change `runtime-llamacpp`, `nova-ffi` or the Android app.
- Every rule on whether a tool runs, asks or is refused lives in `nova-policy` (`TOOL_TABLE`). `get_time` is `ToolClass::ReadOnly` and does not taint the turn.
- Chat and bubble stay one path (`TurnEngine`). Stored chat history keeps the raw user text, as today.
- The hosted model gets the same system prompt and the same `get_time` tool.
- Before review, from the repo root: `cargo fmt --check`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace`, and `scripts/check-kotlin-imports.sh` must not get worse than on `main`.
  Toolchain PATH: `$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin`.
- Then build the Android core: `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp scripts/build-core-android.sh` (PATH also needs `$HOME/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin`).
- Commit after each task on `date-get-time`. Never push, merge or touch `main`. `agy` never uses the phone. Never commit model files, secrets or `designs/`.

## Review Focus

1. **No time line left anywhere** in a request: first round, tool rounds, the `fits_with` size estimate (`turn/tools.rs:411`, `turn/mod.rs:1421`, `turn/mod.rs:1726`). Test: Task 2 `user_message_is_raw_input`.
2. **The system prompt is the same for two turns on the same day** (else the cache misses every turn). Test: Task 1 `system_prompt_same_within_a_day`.
3. **`get_time` runs without asking even in a tainted turn**, and doesn't taint. Test: Task 3 policy tests.
4. **The first-round "search only" wording stays.** `prompts::system` must still use `SEARCH_TOOLS_HINT` when the tools are exactly `search_tools` + `get_time`. Test: Task 3 `search_hint_kept_with_get_time`.

---

### Task 1: Today's date in the system prompt

**Files:** Modify `packages/nova-brain/src/prompts.rs`.

**Interfaces:**
- `fn format_date(now_iso: &str) -> String` returns `"Tuesday 22 December 2026"`, reusing `format_when`'s day and month tables (split them out; don't copy them). If parsing fails, return an empty string.
- `system(now_iso, …)` uses `now_iso` (rename `_now_iso`). Right after `{PHONE_LINE}`, it adds ` Today is {date}.` when the date isn't empty.
- `pub fn format_time(now_iso: &str) -> String` returns `"15:08 on Tuesday 22 December 2026"`, for Task 3.

- [ ] **Step 1: Write the failing tests** in `prompts.rs`:
  - `system_has_today_date`: `system(NOW, …)` contains `"Today is Tuesday 15 December 2026."`.
  - `system_prompt_same_within_a_day`: `system("2026-12-15T10:00:00", …)` == `system("2026-12-15T23:59:00", …)`, same other arguments.
  - `system_prompt_changes_next_day`: `…T23:59` != `2026-12-16T00:00`.
  - `bad_now_gives_no_date_line`: `system("garbage", …)` doesn't contain `"Today is"`.
  - Update `system_has_facts_but_no_time`: no `"Now:"` and no `"10:00"`.
- [ ] **Step 2: Run** `cargo test -p nova-brain` → the new tests fail.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** the checks in Global Constraints → PASS.
- [ ] **Step 5: Commit** `prompts: today's date in the system prompt`.

---

### Task 2: Remove the time line from the user message

**Files:** Modify `packages/nova-brain/src/prompts.rs`, `src/turn/loop_.rs`, `src/turn/tools.rs`, `src/turn/mod.rs`.

- Delete `user_with_time` and its test `user_with_time_formats_line`. `build_request` uses `ctx.input` as is (`loop_.rs:232`). The size estimates in `fits_with` and the two in `turn/mod.rs` use `""`.
- Update the doc comment on `system` (it still says the time lives in `user_with_time`).
- Fix the tests in `turn/mod.rs` that expect `starts_with("Now: ")` (around lines 1532 and 1549). They now check that the user message equals the raw input.

- [ ] **Step 1: Write the failing test** `user_message_is_raw_input` (in `turn/mod.rs`, using the existing fake-LLM test helpers): a turn with input `"hello"` → `reqs[0].user == "hello"`. A turn with a tool round → the user turn in `reqs[1].history` has text `"set a timer for 1 minute"` exactly.
- [ ] **Step 2: Run** → fails.
- [ ] **Step 3: Implement.** `grep -rn "user_with_time\|Now: " packages` must find nothing afterwards.
- [ ] **Step 4: Run** the checks → PASS.
- [ ] **Step 5: Commit** `brain: no time line in the user message`.

---

### Task 3: The `get_time` tool

**Files:** Modify `packages/nova-policy/src/lib.rs`, `packages/nova-brain/src/tool_specs.rs`, `src/search_tools.rs`, `src/turn/tools.rs`, `src/prompts.rs`.

**Interfaces:**
- Spec (in `tool_specs.rs`, next to `search_tools`): name `get_time`, description `"Get the current time and date."`, no parameters.
- `nova-policy` `TOOL_TABLE`: `("get_time", ToolClass::ReadOnly)`, in the ReadOnly group.
- `search_tools.rs` keyword table: `("get_time", &["time", "clock", "date", "day"])`.
- `turn/tools.rs` `execute_validated_call`: `get_time` is handled in the brain like `search_tools`. Call `check_permission`, set `state.ran_tool = true`, and return `format!("It is {}.", prompts::format_time(ctx.now))`. No `host.run_step`.
- The first-round tool list (`initial` tools, `turn/tools.rs` around line 375) is `search_tools` then `get_time`. If the window is too small, `get_time` is dropped first (the existing `pop` loop already does that when it is last).
- `prompts::system`: `only_search` is true when every offered tool is `search_tools` or `get_time` (and at least `search_tools` is there). Add one sentence to `SEARCH_TOOLS_HINT`: `"For the current time, call get_time."`

- [ ] **Step 1: Write the failing tests:**
  - `nova-policy`: `get_time_is_readonly_runs_without_asking_and_does_not_taint`, written like `search_tools_is_readonly_runs_without_asking_and_does_not_taint` (every `tainted` / `holds_attachment` / `source` combination).
  - `tool_specs.rs`: the existing `every_spec_is_in_policy_table_and_vice_versa` must pass with the new spec.
  - `turn/mod.rs`: `first_round_offers_search_and_get_time` (replaces `first_round_offers_only_search_tools`: tool names are `["search_tools", "get_time"]`, and the system prompt still contains `"call search_tools first with 1 to 3 keywords"`).
  - `turn/mod.rs`: `get_time_answers_from_now`: the fake LLM calls `get_time`, then replies with text. The tool result in `reqs[1]` is `"It is 10:00 on Tuesday 15 December 2026."` (for the test's `NOW`). No confirm card. The host's `run_step` is never called. The turn isn't tainted.
  - `prompts.rs`: `search_hint_kept_with_get_time`: `system(NOW, &[spec("search_tools"), spec("get_time")], …)` contains `SEARCH_TOOLS_HINT`, not `WITH_TOOLS`.
  - `search_tools.rs`: query `"time"` finds `get_time`.
  - Update the other tests that expect the first round to be `["search_tools"]` only (around `turn/mod.rs` lines 738, 1237 and 1278).
- [ ] **Step 2: Run** → the new tests fail.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** all the checks in Global Constraints, including the Android core build → PASS.
- [ ] **Step 5: Commit** `brain: get_time tool`.

---

### Task 4: Docs

- [ ] (agy) `docs/features/README.md`: add row 37, status **built**. This file: Status → **built**, "phone test: pending".
- [ ] (agy) `AGENTS.md` → Owner decisions: replace the "Stable system prompt" line with:
  "- **Stable system prompt** (2026-12-22, `docs/features/36-prompt-reuse.md`, `docs/features/37-date-and-get-time.md`): the system prompt holds today's date, not the time, so the model's memory can be reused between turns. The exact time comes from the read-only `get_time` tool. Nothing is added to the user's message: a time line there made the model answer the time instead of the user. The facts stay in the system prompt."
  Commit `Docs: date and get_time`.
- [ ] (Claude) Review the branch against this plan and the Review Focus list, and run every check.
- [ ] (Claude) Phone test, after telling the owner (one agent on the phone; NovaAgent in front; ✗ only on confirm cards). Start a new chat, then send through `BubbleSayReceiver`:
  - "hello", "set a timer for 1 minute", "hello", "what's the time", "what day is it", "remind me tomorrow at 9 to call mom" (✗ if it asks).
  - Expected: both hellos are greetings; the time comes from `get_time`; the day comes from the system prompt with no tool; the reminder's time is right.
  - Record the `gen … reused=` lines: the second "hello" should reuse the system prompt and the history.

## Builder notes

- Task 2 deleted `prompts::format_when` along with `user_with_time`, since nothing else called it (would fail `clippy -D warnings` as dead code).
- Task 2 also updated `plain_chat_makes_one_model_call` in `packages/nova-brain/src/turn/mod.rs` from `ends_with("\n\nwhat is 2+2")` to `== "what is 2+2"`.
- Task 3 added `"get_time"` to the exclusion list in `packages/nova-brain/src/skills.rs` (`every_tool_is_covered_by_a_shipped_skill`), alongside `"search_tools"`, `"skill_read"`, `"screen_confirm"`, and `"use_app"`, because `get_time` is a brain-handled built-in tool rather than a skill tool.
- Task 3 updated `packages/nova-brain/src/tool_registry.rs` (`has_41_unique_tools` → `has_42_unique_tools`) to expect 42 tools after adding `get_time`.
- Task 3 `get_time_answers_from_now` asserts `"It is 09:30 on Tuesday 15 December 2026."` because `FakeHost::now_local()` returns `"2026-12-15T09:30"`, not `10:00`. There is no `TurnEvent::Confirm` variant; absence of a confirm card is checked via `host.step_calls.is_empty()` and absence of taint via `!events.contains(&TurnEvent::ReplyTainted)`.
- Task 3 also updated `plain_chat_makes_one_model_call` and `tool_turn_searches_then_calls` in `packages/nova-brain/src/turn/mod.rs` to expect `["search_tools", "get_time"]` on the first round.
- `scripts/build-core-android.sh` printed pre-existing warnings (`rust-objcopy` missing `libLLVM.dylib` and unused `runtime-fake` dependency in `nova-ffi/Cargo.toml`) and exited 0.
- `scripts/check-kotlin-imports.sh` failed identically to `main` (same 3 `BubbleController.kt` imports).
- Follow-up (phone finding): added `GetTime.kt` (`core = true`, `CoreHolder.spec("get_time")`, host fallback format matching `prompts::format_time`) to `ALL_TOOLS` right after `SearchTools`; updated `AllToolsTest.kt` (`everyRustToolSpecIsInAllTools` against `CoreHolder.allToolSpecs()`, and added `"get_time"` to `theAlwaysOfferedToolsAreCore`) and `ToolRegistryTest.kt` (41 → 42).

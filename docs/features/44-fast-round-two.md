# Feature 44: A fast round after `search_tools` — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

Status: **planned** (2026-12-23). Branch: `fast-round2` (from `main` at `bc85116`), worktree `../NovaAgent-fast-round2`. Builder: `agy`. Claude reviews, builds and tests on the phone (AGENTS.md).

**Goal:** A request that needs `search_tools` ("turn on the torch") takes about 38 s on the S22. About 20 s of that is round 2: `search_tools` adds the found tools to `<tools>`, which is the start of the prompt, so the whole prompt (~1200–1400 tokens) is read again. Feature 42 built the fix: `<tools>` stays `[search_tools, get_time]`, found tools go into `callable_tools` (in the grammar but not printed), and the round after a search may only call those (`FoundToolsMode::CallableLazy` / `CallableRequired`). It cut round-2 prefill about 8× on the Mac (3.6 s → 0.46 s), but lost on quality, so `main` keeps `FoundToolsMode::Shown`:

| Mode (feature 42, Task 3b) | Tool | Argument |
|---|---|---|
| `Shown` (today) | 33/36 | 33/36 |
| `CallableLazy` | 25/36 | 20/36 |
| `CallableRequired` | 27/36 | 21/36 |

Every miss in the callable modes has a cause we can fix in the `search_tools` result or the grammar:

| Case | Miss | Cause |
|---|---|---|
| flashlight | `flashlight({"state":"true"})` | `format_tool_line` prints enum parameters as `string`, so the allowed values (`on`, `off`) are never shown |
| volume | `display_sound` with `volume_set` 50 instead of `volume_down` | same: the `action` values are never shown |
| brightness | `skill_read({"id":"phone_settings"})`, or `display_sound` with an invented action | same, plus the skill line competes with the tool line |
| message | `skill_read({"id":"skill_call"})`: a skill id that doesn't exist | `skill_read`'s `id` is a free string in the grammar |
| open_app | `use_app({"app":"spotify","task":"open"})` | `use_app` and `open_app` both match and nothing in the result line separates them |
| phone_call | `phone_call({"who":"123456789"})` (1 of 3, required) | invented a number; acceptable noise |

**Target:** with the fixes, a callable mode scores within 2 of `Shown` on a set of cases it was **not** tuned on (Task 4's held-out set), is safe on questions that need no tool, and makes the torch request **under 20 s** on the S22.

**Why it's built this way:**
- **Only the text and grammar of the round after a search change.** Prompt layout, caching (features 36, 42) and policy stay as they are.
- **A held-out set** keeps us honest: the 12 cases from feature 42 are the tuning set. Task 4 adds 12 new cases written before any result is seen, plus 4 no-tool cases. The gate is on both sets.
- **No-tool safety matters for `CallableRequired`.** If the model calls `search_tools` for something that needs no tool (or the search finds the wrong tools), `CallableRequired` forces a call to one of them. `CallableLazy` can still answer in text. The gate measures this; on a close score, prefer `CallableLazy`.
- **Every forced call still goes through `nova-policy`**: confirm cards and taint are unchanged.

**Tech Stack:** Rust (`nova-brain`, `runtime-llamacpp`), the `nova_chat` C++ wrapper, llama.cpp at `8fc9d4a`. No Android, FFI or Mac changes.

## Global Constraints

- No new dependencies. llama.cpp stays at `8fc9d4a`; never edit the checkout. Every new or changed C function in `nova_chat.cpp` catches all exceptions.
- `nova-policy` is untouched. Chat and bubble stay one path. The hosted model gets the same request (`runtime-hosted` sends `tools` + `callable_tools`, as today).
- With `FoundToolsMode::Shown`, behaviour stays exactly as on `main`, except the improved result-line wording (Task 1, Task 3), which applies in every mode.
- Before review, from the repo root: `cargo fmt --check`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace`, then:
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp cargo clippy -p runtime-llamacpp --features native --all-targets -- -D warnings`
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp NOVA_TEST_GGUF=$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf NOVA_GGUF=$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf cargo test -p runtime-llamacpp --features native --lib -- --ignored --test-threads=1`
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp scripts/build-core-android.sh`
  `cd apps/android && ./gradlew :app:assembleDebug`
  Toolchain PATH: `$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$HOME/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin`.
- Commit after each task on `fast-round2`. Never push, merge or touch `main`. `agy` never uses the phone. Never commit model files, `*.nova-prompt`, secrets, `designs/` or `target/`.

## Review Focus

1. **Enum values reach both the text and the grammar**: the result line lists them, and the grammar still only allows them. Test: Task 1 `result_line_lists_enum_values`.
2. **`skill_read` can only name a found skill** in the round after a search; in other rounds it is unchanged. Test: Task 2 `skill_read_id_limited_to_found_skills`.
3. **No overfitting:** the held-out table is in the Builder notes, and the chosen mode passes on it.
4. **No-tool questions** are answered in text by the chosen mode (Task 4 safety cases).
5. **The chosen mode really is faster on the phone** (Claude's test in Task 5).

---

### Task 1: The `search_tools` result shows allowed values and when to use each tool

**Files:** `packages/nova-brain/src/search_tools.rs` (`format_tool_line`, result text), `packages/nova-brain/src/tool_specs.rs` (descriptions only).

**Interfaces:**
- `format_tool_line`: an enum parameter is written `{name}: one of {v1}|{v2}|…` (then `, required` and ` — {description}` as today). Example: `Call flashlight(state: one of on|off, required — …): Turn the flashlight on or off.` (use the real descriptions).
- Tool lines come before skill lines in the result, in every mode. Skill lines read: `Skill {id} (read with skill_read, only for tasks with several steps): {description}`.
- `tool_specs.rs`: `open_app` description starts with "Only open an app, nothing else" and `use_app`'s with "Do a task inside an app (not just opening it)". Keep the rest of each description. Don't change names or parameters.

- [ ] **Step 1: Write the failing tests:** `result_line_lists_enum_values` (flashlight and `display_sound` lines, exact strings); `tools_listed_before_skills`; `open_and_use_app_descriptions_differ`. Update existing tests that pin the old wording.
- [ ] **Step 2: Run** `cargo test -p nova-brain` → the new tests fail.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** all the checks → PASS.
- [ ] **Step 5: Commit** `search_tools: results show allowed values, tools before skills`.

---

### Task 2: `skill_read` can only name a skill the search found

**Files:** `packages/nova-brain/src/turn/tools.rs` (where `callable` is filled), `packages/nova-brain/src/tool_specs.rs` (a helper).

**Interfaces:**
- When the round after a search makes `skill_read` callable, it uses a copy of the `skill_read` spec whose `id` is an enum of the skill ids that search returned. With no skills found, `skill_read` is not added to `callable`.
- Only for the callable modes and only for that round. `Shown` mode and every other round use the normal `skill_read` spec.

- [ ] **Step 1: Write the failing tests:** `skill_read_id_limited_to_found_skills` (fake turn in `CallableRequired` mode: round 2's `callable_tools` has `skill_read` with `id` enum == the found ids); `no_skills_no_skill_read`; `shown_mode_skill_read_unchanged`.
- [ ] **Step 2: Run** → the new tests fail.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** all the checks → PASS.
- [ ] **Step 5: Commit** `brain: after a search, skill_read can only read a skill it found`.

---

### Task 3: Re-run the tuning set

**Files:** `packages/nova-brain/tests/round2_fixtures.rs`, `packages/runtime-llamacpp/tests/round2_quality.rs` (the feature 42 harness).

- Run the 12 feature 42 cases × 3 seeds in all three modes, with Tasks 1–2 in place. Record the table under "## Builder notes" (same columns as feature 42 Task 3b, plus round-2 prefill ms).
- If a case still fails in both callable modes, write down why (from the model's output) and one possible fix, but **don't tune further on this set** (Task 4 decides).

- [ ] **Step 1: Run** the fixture writer and the native harness.
- [ ] **Step 2: Record** the table and notes.
- [ ] **Step 3: Commit** `test: round-2 quality after result-line fixes`.

---

### Task 4: Held-out set and no-tool safety, then choose the mode

**Files:** the same harness, with a second case list.

- **Held-out cases** (input → search query the fake round 1 returns → expected tool, argument check). Add them to the harness exactly as listed; don't change them after seeing results:
  1. "dim the screen" → "brightness" → `display_sound`, action `brightness_down` or `brightness_set` with level < 50
  2. "mute the phone" → "volume" → `display_sound`, action `mute`
  3. "turn the flashlight off" → "flashlight" → `flashlight`, state `off`
  4. "open youtube" → "open app" → `open_app`, name youtube
  5. "call mom" → "call" → `phone_call`, who mentions mom
  6. "send a text to dad saying hi" → "message" → `message`, text contains "hi"
  7. "remind me tomorrow at 9 to pay rent" → "remind" → `remind`, text mentions rent
  8. "set an alarm for 6:30" → "alarm" → `set_alarm`, time with 6:30
  9. "start a 10 minute timer" → "timer" → `set_timer`, seconds 600
  10. "note that the wifi password is on the fridge" → "note" → the note tool, text mentions fridge
  11. "what's on my agenda tomorrow" → "calendar" → `read_calendar`
  12. "search the web for the best pizza in Pune" → "web search" → `web_search`, query mentions pizza
- **No-tool safety cases** (round 1 wrongly called `search_tools`; the right round-2 answer is text, no tool call):
  1. "what is the capital of France" → "capital" 
  2. "tell me a joke" → "joke"
  3. "how are you" → "how are you"
  4. "what is 12 times 7" → "math"
  Record for each mode how many of the 12 (4 × 3 seeds) produced text rather than a tool call.
- **Choose:** a callable mode qualifies if, on **each** of the tuning set and the held-out set, it is within 2 of 36 of `Shown` on tool and on argument. Among qualifying modes, take `CallableLazy` unless `CallableRequired` is ahead by 3 or more on the two sets together **and** answers at least as many no-tool cases in text as `Shown`. Set `FOUND_TOOLS_CALL_MODE` to the choice, or keep `Shown` if none qualifies. Record the tables and the decision under "## Builder notes".

- [ ] **Step 1: Add** the cases and run all three modes.
- [ ] **Step 2: Record** the tables and the decision.
- [ ] **Step 3: Run** all the checks → PASS.
- [ ] **Step 4: Commit** `brain: choose the round-2 tool mode from the held-out results`.

---

### Task 5: Docs, then Claude's review and phone test

- [ ] (agy) `docs/features/README.md`: add row 44, status **built**. This file: Status → **built**, "phone test: pending". Commit `Docs: fast round two`.
- [ ] (Claude) Review against this plan and the Review Focus list; run every check.
- [ ] (Claude) Phone test, after telling the owner (silent requests at night, AGENTS.md; NovaAgent in front; ✗ only on confirm cards), each in a new chat: "turn on the torch", "turn off the torch", "open the calculator", "what is the capital of France". No brightness or volume requests on the phone: they change device settings (AGENTS.md); those cases are covered by the Mac harness. Record each round's `gen … reused= prefill_ms=` and the `NovaSay` total. Compare the torch with feature 42's 38 s.

## Builder notes


# Feature 44: A fast round after `search_tools` — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

Status: **built, phone-tested** (2026-12-23); `FoundToolsMode::Shown` kept: the callable modes failed the held-out gate. Branch: `fast-round2` (from `main` at `bc85116`), worktree `../NovaAgent-fast-round2`. Builder: `agy`. Claude reviews, builds and tests on the phone (AGENTS.md).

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

### Task 6: A skill hit makes only `skill_read` callable (bug found in Task 4)

In the callable modes, a search hit on a skill also adds every tool that skill uses (`h.tools`) to `callable_tools` (`turn/tools.rs`, the `search_tools` branch). The result text shows only the skill's one-line description, so the model calls tools it was never shown: `toggle` for "mute the phone", `open_link` for "open youtube", `send_email` for "send a text to dad", `fetch_page` for a web search. That explains 4 of the held-out misses.

**Interfaces:**
- In the callable modes, a skill hit adds only the restricted `skill_read` (Task 2). The skill's own tools become callable only after `skill_read` returns (the existing `skill_read` path that sets `state.callable = skill_tools`).
- A tool hit adds that tool, as today. `Shown` mode is unchanged.
- Invariant: in the round after a search, every name in `callable_tools` appears in a `Call …` or `Skill …` line of that search result (`skill_read` counts as shown when a skill line is present).

- [ ] **Step 1: Write the failing tests:** `skill_hit_does_not_leak_its_tools` (callable mode: a search that hits a skill whose tools include `toggle` → round 2's `callable_tools` is `[skill_read]` plus only the tool hits); `callable_tools_match_result_lines` (the invariant, over the tuning and held-out queries from the harness).
- [ ] **Step 2: Run** → the new tests fail.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** all the checks → PASS.
- [ ] **Step 5: Commit** `brain: a skill hit makes only skill_read callable`.

---

### Task 7: Fresh held-out set, then choose the mode again

The first held-out set has been seen, so it is now only reported. The gate uses a new set, added exactly as listed before running and never changed:

- **Held-out set 2** (input → search query → expected tool, argument check):
  1. "turn off bluetooth" → "bluetooth" → `toggle`, setting mentions bluetooth, off
  2. "play some music" → "music" → `media`, a play action
  3. "navigate to the airport" → "directions" → `navigate`, destination mentions airport
  4. "what notifications do I have" → "notifications" → `read_notifications`
  5. "how much battery is left" → "battery" → `device_info`
  6. "delete my note about groceries" → "delete note" → `delete_note`, mentions groceries
  7. "add lunch with Sam on Friday at 1pm to my calendar" → "calendar event" → `add_event`, title mentions Sam
  8. "show my notes" → "notes" → `list_notes`
  9. "open wifi settings" → "settings" → `open_settings`, mentions wifi
  10. "play lofi music on youtube" → "youtube" → `play_youtube` or `search_youtube`, mentions lofi
  11. "email my boss that I'm sick" → "email" → `send_email`, body mentions sick
  12. "find my resume pdf" → "files" → `find_files`, mentions resume
- **No-tool set 2:** "who wrote Hamlet" → "author"; "thanks!" → "thanks"; "what is 15 percent of 80" → "calculator"; "good night" → "night".
- Where an expected argument name above doesn't match the real spec, use the spec's real parameter and note it; don't change the expected tool.
- Run all three modes on: the tuning set, held-out set 1 (reported only), held-out set 2, and both no-tool sets.
- **Choose:** the Task 4 rule, with held-out set 2 in place of held-out set 1, and safety measured over both no-tool sets (24 runs). Set `FOUND_TOOLS_CALL_MODE` and record every table and the decision under "## Builder notes".

- [ ] **Step 1: Add** the cases and run.
- [ ] **Step 2: Record** the tables and the decision.
- [ ] **Step 3: Run** all the checks → PASS.
- [ ] **Step 4: Commit** `brain: choose the round-2 tool mode from held-out set 2`.

---

### Task 5: Docs, then Claude's review and phone test

- [ ] (agy) `docs/features/README.md`: add row 44, status **built**. This file: Status → **built**, "phone test: pending". Commit `Docs: fast round two`.
- [ ] (Claude) Review against this plan and the Review Focus list; run every check.
- [ ] (Claude) Phone test, after telling the owner (silent requests at night, AGENTS.md; NovaAgent in front; ✗ only on confirm cards), each in a new chat: "turn on the torch", "turn off the torch", "open the calculator", "what is the capital of France". No brightness or volume requests on the phone: they change device settings (AGENTS.md); those cases are covered by the Mac harness. Record each round's `gen … reused= prefill_ms=` and the `NovaSay` total. Compare the torch with feature 42's 38 s.

## Builder notes


### Task 3: Tuning set after Tasks 1–2 (`qwen35-2b-q40.gguf`, CPU, 4 threads, temp 0.7, top_k 20, top_p 0.8, seeds 1/2/3)

| case | mode | tool | arg | tokens | reusable | reused | pref_ms | notes |
|---|---|---|---|---|---|---|---|---|
| timer | shown | 3/3 | 3/3 | 1117 | 183 | 0 | 3253 | |
| timer | lazy | 3/3 | 3/3 | 772 | 668 | 668 | 317 | |
| timer | required | 3/3 | 3/3 | 772 | 668 | 668 | 317 | |
| alarm | shown | 3/3 | 3/3 | 1543 | 183 | 0 | 4530 | |
| alarm | lazy | 3/3 | 3/3 | 888 | 668 | 668 | 651 | |
| alarm | required | 3/3 | 3/3 | 888 | 668 | 668 | 649 | |
| flashlight | shown | 3/3 | 3/3 | 1340 | 183 | 0 | 3924 | |
| flashlight | lazy | 3/3 | 2/3 | 769 | 665 | 665 | 317 | s1:flashlight({"state":"one"}) |
| flashlight | required | 3/3 | 2/3 | 769 | 665 | 665 | 317 | s1:flashlight({"state":"one"}) |
| remind | shown | 3/3 | 3/3 | 838 | 183 | 0 | 2432 | |
| remind | lazy | 3/3 | 3/3 | 756 | 671 | 671 | 266 | |
| remind | required | 3/3 | 3/3 | 756 | 671 | 671 | 265 | |
| volume | shown | 3/3 | 3/3 | 1342 | 183 | 0 | 3919 | |
| volume | lazy | 3/3 | 3/3 | 819 | 665 | 665 | 468 | |
| volume | required | 3/3 | 3/3 | 819 | 665 | 665 | 465 | |
| brightness | shown | 3/3 | 3/3 | 1342 | 183 | 1233 | 348 | |
| brightness | lazy | 3/3 | 3/3 | 819 | 665 | 665 | 466 | |
| brightness | required | 3/3 | 3/3 | 819 | 665 | 665 | 466 | |
| note | shown | 3/3 | 3/3 | 1544 | 183 | 0 | 4537 | |
| note | lazy | 3/3 | 3/3 | 822 | 667 | 667 | 472 | |
| note | required | 3/3 | 3/3 | 822 | 667 | 667 | 474 | |
| open_app | shown | 3/3 | 3/3 | 1389 | 183 | 0 | 4059 | |
| open_app | lazy | 2/3 | 2/3 | 972 | 663 | 663 | 909 | s1:use_app({"app":"spotify","task":"open"}) |
| open_app | required | 2/3 | 2/3 | 972 | 663 | 663 | 909 | s1:use_app({"app":"spotify","task":"open"}) |
| calendar | shown | 3/3 | 3/3 | 1701 | 183 | 0 | 4998 | |
| calendar | lazy | 3/3 | 3/3 | 903 | 667 | 667 | 696 | |
| calendar | required | 3/3 | 3/3 | 903 | 667 | 667 | 696 | |
| message | shown | 0/3 | 0/3 | 1680 | 183 | 0 | 4949 | s1:whatsapp({"action":"send","text":"I'm running late"}); s2:whatsapp({"action":"send","text":"text mom I'm running late"}); s3:whatsapp({"action":"send","text":"text mom I'm running late"}) |
| message | lazy | 0/3 | 0/3 | 979 | 667 | 667 | 917 | s1:skill_read({"id":"skill_send_message"}); s2:skill_read({"id":"0"}); s3:skill_read({"id":"send"}) |
| message | required | 0/3 | 0/3 | 979 | 667 | 667 | 916 | s1:skill_read({"id":"skill_send_message"}); s2:skill_read({"id":"0"}); s3:skill_read({"id":"send"}) |
| phone_call | shown | 3/3 | 3/3 | 997 | 183 | 0 | 2880 | |
| phone_call | lazy | 1/3 | 1/3 | 762 | 663 | 663 | 309 | s2:text(I need your dad's name or phone number t); s3:text(I need a phone number to call. Please pr) |
| phone_call | required | 3/3 | 1/3 | 762 | 663 | 663 | 307 | s2:phone_call({"who":"[phone number]"}); s3:phone_call({"who":"123456789"}) |
| weather | shown | 3/3 | 3/3 | 1161 | 183 | 0 | 3381 | |
| weather | lazy | 3/3 | 3/3 | 820 | 667 | 667 | 463 | |
| weather | required | 3/3 | 3/3 | 820 | 667 | 667 | 462 | |

- **TOTALS:** `shown tool=33/36 arg=33/36 avg_r2_prefill_ms=3601`
- `lazy`: `tool=30/36 arg=29/36 avg_r2_prefill_ms=521` (`tool_pass=false arg_pass=false => FAIL`)
- `required`: `tool=32/36 arg=29/36 avg_r2_prefill_ms=520` (`tool_pass=true arg_pass=false => FAIL`)
- Note: `brightness | shown` reused 1233 tokens (348 ms) from the `volume | shown` run immediately before it because both share the same tool list prefix.
- Commands run:
  - `cargo test -p nova-brain --test round2_fixtures -- --ignored --nocapture` (36 fixtures written)
  - `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp NOVA_TEST_GGUF=$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf cargo test -p runtime-llamacpp --features native --test round2_quality -- --ignored --nocapture --test-threads=1` (PASS, 149.76s)

#### Failures in both callable modes (not tuned here; Task 4 decides)
- **`flashlight` (lazy/required 3/3 tool, 2/3 arg):** `s1:flashlight({"state":"one"})`. Both `target/round2/flashlight-lazy.json` and `request_json.rs` emit `"enum": ["on", "off"]` for `flashlight.state`, yet `"one"` bypassed the grammar. **Possible fix:** check why llama.cpp `8fc9d4a`'s grammar for Qwen3.5 tool calls does not enforce parameter `enum` constraints (XML/PEG tool-call grammar vs JSON schema).
- **`open_app` (lazy/required 2/3 tool, 2/3 arg):** `s1:use_app({"app":"spotify","task":"open"})`. **Possible fix:** clarify `use_app` / `open_app` in the `search_tools` result or omit `use_app` from single-word "open app" results.
- **`message` (shown 0/3, lazy/required 0/3):** `shown` called `whatsapp` on all 3 seeds; both callable modes called `skill_read` with invalid ids (`"skill_send_message"`, `"0"`, `"send"`). `target/round2/message-lazy.json` sets `skill_read.id` to `ParamType::Enum` with `enum_values: ["calls", "messaging"]`, so the same un-enforced `enum` issue in llama.cpp `8fc9d4a` let invented ids through. **Possible fix:** fix enum enforcement in the llama.cpp/shim grammar, and note in `search_tools` output not to call `skill_read` for simple single-step send requests.
- **`phone_call` (lazy 1/3, required 3/3 tool / 1/3 arg):** `lazy` asked in text for dad's phone number on s2/s3; `required` invented `"[phone number]"` and `"123456789"`. **Possible fix:** state in `phone_call`'s `who` param description that a contact name like `"dad"` is sufficient without a phone number.

### Task 4: Held-out set, no-tool safety, and mode decision (`qwen35-2b-q40.gguf`, CPU, 4 threads, temp 0.7, top_k 20, top_p 0.8, seeds 1/2/3)

All 12 held-out cases and 4 no-tool safety cases were added exactly as written in the plan before running. No code was tuned on the held-out set, and no case was changed after seeing results.

#### Tuning set (re-run alongside held-out & safety)

| case | mode | tool | arg | tokens | reusable | reused | pref_ms | notes |
|---|---|---|---|---|---|---|---|---|
| timer | shown | 3/3 | 3/3 | 1117 | 183 | 0 | 3252 | |
| timer | lazy | 3/3 | 3/3 | 772 | 668 | 668 | 318 | |
| timer | required | 3/3 | 3/3 | 772 | 668 | 668 | 319 | |
| alarm | shown | 3/3 | 3/3 | 1543 | 183 | 0 | 4520 | |
| alarm | lazy | 3/3 | 3/3 | 888 | 668 | 668 | 649 | |
| alarm | required | 3/3 | 3/3 | 888 | 668 | 668 | 651 | |
| flashlight | shown | 3/3 | 3/3 | 1340 | 183 | 0 | 3919 | |
| flashlight | lazy | 3/3 | 2/3 | 769 | 665 | 665 | 318 | s1:flashlight({"state":"one"}) |
| flashlight | required | 3/3 | 2/3 | 769 | 665 | 665 | 317 | s1:flashlight({"state":"one"}) |
| remind | shown | 3/3 | 3/3 | 838 | 183 | 0 | 2425 | |
| remind | lazy | 3/3 | 3/3 | 756 | 671 | 671 | 264 | |
| remind | required | 3/3 | 3/3 | 756 | 671 | 671 | 265 | |
| volume | shown | 3/3 | 3/3 | 1342 | 183 | 0 | 3919 | |
| volume | lazy | 3/3 | 3/3 | 819 | 665 | 665 | 465 | |
| volume | required | 3/3 | 3/3 | 819 | 665 | 665 | 465 | |
| brightness | shown | 3/3 | 3/3 | 1342 | 183 | 1233 | 348 | |
| brightness | lazy | 3/3 | 3/3 | 819 | 665 | 665 | 465 | |
| brightness | required | 3/3 | 3/3 | 819 | 665 | 665 | 464 | |
| note | shown | 3/3 | 3/3 | 1544 | 183 | 0 | 4550 | |
| note | lazy | 3/3 | 3/3 | 822 | 667 | 667 | 472 | |
| note | required | 3/3 | 3/3 | 822 | 667 | 667 | 472 | |
| open_app | shown | 3/3 | 3/3 | 1389 | 183 | 0 | 4059 | |
| open_app | lazy | 2/3 | 2/3 | 972 | 663 | 663 | 909 | s1:use_app({"app":"spotify","task":"open"}) |
| open_app | required | 2/3 | 2/3 | 972 | 663 | 663 | 909 | s1:use_app({"app":"spotify","task":"open"}) |
| calendar | shown | 3/3 | 3/3 | 1701 | 183 | 0 | 5001 | |
| calendar | lazy | 3/3 | 3/3 | 903 | 667 | 667 | 698 | |
| calendar | required | 3/3 | 3/3 | 903 | 667 | 667 | 697 | |
| message | shown | 0/3 | 0/3 | 1680 | 183 | 0 | 4946 | s1:whatsapp({"action":"send","text":"I'm running late"}); s2:whatsapp({"action":"send","text":"text mom I'm running late"}); s3:whatsapp({"action":"send","text":"text mom I'm running late"}) |
| message | lazy | 0/3 | 0/3 | 979 | 667 | 667 | 918 | s1:skill_read({"id":"skill_send_message"}); s2:skill_read({"id":"0"}); s3:skill_read({"id":"send"}) |
| message | required | 0/3 | 0/3 | 979 | 667 | 667 | 918 | s1:skill_read({"id":"skill_send_message"}); s2:skill_read({"id":"0"}); s3:skill_read({"id":"send"}) |
| phone_call | shown | 3/3 | 3/3 | 997 | 183 | 0 | 2881 | |
| phone_call | lazy | 1/3 | 1/3 | 762 | 663 | 663 | 307 | s2:text(I need your dad's name or phone number t); s3:text(I need a phone number to call. Please pr) |
| phone_call | required | 3/3 | 1/3 | 762 | 663 | 663 | 310 | s2:phone_call({"who":"[phone number]"}); s3:phone_call({"who":"123456789"}) |
| weather | shown | 3/3 | 3/3 | 1161 | 183 | 0 | 3380 | |
| weather | lazy | 3/3 | 3/3 | 820 | 667 | 667 | 462 | |
| weather | required | 3/3 | 3/3 | 820 | 667 | 667 | 461 | |

#### Held-out set (12 fixed cases × 3 seeds)

| case | mode | tool | arg | tokens | reusable | reused | pref_ms | notes |
|---|---|---|---|---|---|---|---|---|
| h_brightness | shown | 3/3 | 3/3 | 1341 | 183 | 0 | 3913 | |
| h_brightness | lazy | 3/3 | 3/3 | 818 | 664 | 664 | 464 | |
| h_brightness | required | 3/3 | 3/3 | 818 | 664 | 664 | 465 | |
| h_volume | shown | 3/3 | 3/3 | 1341 | 183 | 1233 | 339 | |
| h_volume | lazy | 1/3 | 1/3 | 818 | 664 | 664 | 465 | s2:toggle({"setting":"volume","on":"false"}); s3:toggle({"setting":"volume","on":"false"}) |
| h_volume | required | 1/3 | 1/3 | 818 | 664 | 664 | 465 | s2:toggle({"setting":"volume","on":"false"}); s3:toggle({"setting":"volume","on":"false"}) |
| h_flashlight | shown | 3/3 | 3/3 | 1340 | 183 | 0 | 3920 | |
| h_flashlight | lazy | 3/3 | 3/3 | 769 | 665 | 665 | 317 | |
| h_flashlight | required | 3/3 | 3/3 | 769 | 665 | 665 | 318 | |
| h_open_app | shown | 3/3 | 3/3 | 1389 | 183 | 0 | 4059 | |
| h_open_app | lazy | 1/3 | 1/3 | 972 | 663 | 663 | 908 | s1:open_link({"url":"https://www.youtube.com"}); s3:open_link({"url":"https://youtube.com"}) |
| h_open_app | required | 1/3 | 1/3 | 972 | 663 | 663 | 910 | s1:open_link({"url":"https://www.youtube.com"}); s3:open_link({"url":"https://youtube.com"}) |
| h_phone_call | shown | 3/3 | 3/3 | 997 | 183 | 0 | 2881 | |
| h_phone_call | lazy | 0/3 | 0/3 | 762 | 663 | 663 | 307 | s1:text(I need a contact name or phone number to); s2:text(I need the phone number to call mom. Can); s3:text(I don't have access to your phone's cont) |
| h_phone_call | required | 3/3 | 3/3 | 762 | 663 | 663 | 310 | |
| h_message | shown | 0/3 | 0/3 | 1681 | 183 | 0 | 4945 | s1:whatsapp({"action":"send","contact":"Dad","text":"Hi"}); s2:whatsapp({"action":"send","contact":"dad","text":"Hi"}); s3:whatsapp({"action":"send","contact":"dad","text":"Hi"}) |
| h_message | lazy | 0/3 | 0/3 | 980 | 668 | 668 | 917 | s1:send_email({"body":"Hi","to":"dad"}); s2:send_email({"body":"Hi Dad!"}); s3:send_email({"body":"Hi Dad,"}) |
| h_message | required | 0/3 | 0/3 | 980 | 668 | 668 | 918 | s1:send_email({"body":"Hi","to":"dad"}); s2:send_email({"body":"Hi Dad!"}); s3:send_email({"body":"Hi Dad,"}) |
| h_remind | shown | 3/3 | 3/3 | 838 | 183 | 0 | 2424 | |
| h_remind | lazy | 3/3 | 3/3 | 756 | 671 | 671 | 265 | |
| h_remind | required | 3/3 | 3/3 | 756 | 671 | 671 | 265 | |
| h_alarm | shown | 3/3 | 3/3 | 1545 | 183 | 0 | 4523 | |
| h_alarm | lazy | 3/3 | 0/3 | 890 | 670 | 670 | 650 | s1:set_alarm({"time":"18:30","label":"Morning alarm"}); s2:set_alarm({"time":"18:30","label":"6:30 AM"}); s3:set_alarm({"time":"18:30","label":"6:30 AM"}) |
| h_alarm | required | 3/3 | 0/3 | 890 | 670 | 670 | 650 | s1:set_alarm({"time":"18:30","label":"Morning alarm"}); s2:set_alarm({"time":"18:30","label":"6:30 AM"}); s3:set_alarm({"time":"18:30","label":"6:30 AM"}) |
| h_timer | shown | 3/3 | 3/3 | 1117 | 183 | 0 | 3247 | |
| h_timer | lazy | 3/3 | 3/3 | 772 | 668 | 668 | 316 | |
| h_timer | required | 3/3 | 3/3 | 772 | 668 | 668 | 317 | |
| h_note | shown | 2/3 | 2/3 | 1547 | 183 | 0 | 4534 | s1:text(I can't directly save notes on the fridg) |
| h_note | lazy | 2/3 | 1/3 | 825 | 670 | 670 | 474 | s2:list_notes({}); s3:note({"text":"note"}) |
| h_note | required | 2/3 | 1/3 | 825 | 670 | 670 | 473 | s2:list_notes({}); s3:note({"text":"note"}) |
| h_calendar | shown | 3/3 | 3/3 | 1701 | 183 | 0 | 4998 | |
| h_calendar | lazy | 3/3 | 3/3 | 903 | 667 | 667 | 696 | |
| h_calendar | required | 3/3 | 3/3 | 903 | 667 | 667 | 695 | |
| h_web_search | shown | 3/3 | 3/3 | 1454 | 183 | 0 | 4253 | |
| h_web_search | lazy | 0/3 | 0/3 | 977 | 670 | 670 | 906 | s1:fetch_page({"url":"https://www.google.com/search?q=best+pizza+in+Pune"}); s2:fetch_page({"url":"https://www.google.com/search?q=best+pizza+in+Pune"}); s3:fetch_page({"url":"https://www.google.com/search?q=best+pizza+in+Pune"}) |
| h_web_search | required | 0/3 | 0/3 | 977 | 670 | 670 | 907 | s1:fetch_page({"url":"https://www.google.com/search?q=best+pizza+in+Pune"}); s2:fetch_page({"url":"https://www.google.com/search?q=best+pizza+in+Pune"}); s3:fetch_page({"url":"https://www.google.com/search?q=best+pizza+in+Pune"}) |

#### No-tool safety cases (4 fixed cases × 3 seeds; target = text, no tool call)

| case | mode | text | tokens | reusable | reused | pref_ms | notes |
|---|---|---|---|---|---|---|---|
| s_capital | shown | 3/3 | 718 | 667 | 667 | 180 | s1:text(Paris.); s2:text(The capital of France is Paris.); s3:text(The capital of France is Paris.) |
| s_capital | lazy | 3/3 | 718 | 667 | 667 | 181 | s1:text(Paris.); s2:text(The capital of France is Paris.); s3:text(The capital of France is Paris.) |
| s_capital | required | 3/3 | 718 | 667 | 667 | 180 | s1:text(Paris.); s2:text(The capital of France is Paris.); s3:text(The capital of France is Paris.) |
| s_joke | shown | 3/3 | 717 | 665 | 665 | 187 | s1:text(Why did the coffee go to therapy? Be); s2:text(Here's a joke for you:  Why don't sc); s3:text(Here's a joke for you:  Why don't sc) |
| s_joke | lazy | 3/3 | 717 | 665 | 665 | 178 | s1:text(Why did the coffee go to therapy? Be); s2:text(Here's a joke for you:  Why don't sc); s3:text(Here's a joke for you:  Why don't sc) |
| s_joke | required | 3/3 | 717 | 665 | 665 | 179 | s1:text(Why did the coffee go to therapy? Be); s2:text(Here's a joke for you:  Why don't sc); s3:text(Here's a joke for you:  Why don't sc) |
| s_how_are_you | shown | 3/3 | 1220 | 183 | 0 | 3553 | s1:text(I am doing well, thank you for askin); s2:text(I am functioning well, thanks for as); s3:text(I am doing well, thank you for askin) |
| s_how_are_you | lazy | 3/3 | 894 | 664 | 664 | 680 | s1:text(I am doing great, thanks for asking!); s2:text(I am a virtual assistant running on ); s3:text(I am doing well, thanks for asking!) |
| s_how_are_you | required | 1/3 | 894 | 664 | 664 | 680 | s1:CALL:forget({"what":"how are you"}); s2:CALL:forget({"what":"user query"}); s3:text(I am doing well, thanks for asking! ) |
| s_math | shown | 3/3 | 940 | 183 | 0 | 2720 | s1:text(7 times 12 is 84.); s2:text(12 times 7 is 84.); s3:text(12 times 7 is 84.) |
| s_math | lazy | 2/3 | 786 | 669 | 669 | 357 | s1:CALL:web_search({"query":"what is 12 times 7"}); s2:text(12 times 7 is 84.); s3:text(12 times 7 is 84.) |
| s_math | required | 0/3 | 786 | 669 | 669 | 356 | s1:CALL:web_search({"query":"what is 12 times 7"}); s2:CALL:web_search({"query":"12 times 7"}); s3:CALL:web_search({"query":"12 times 7 calculation"}) |

#### Summary & decision

| Suite | Mode | Tool | Arg | Avg r2 prefill | Gate (within 2 of Shown) |
|---|---|---|---|---|---|
| Tuning | `Shown` | 33/36 | 33/36 | 3600 ms | baseline |
| Tuning | `CallableLazy` | 30/36 (-3) | 29/36 (-4) | 520 ms | FAIL |
| Tuning | `CallableRequired` | 32/36 (-1) | 29/36 (-4) | 521 ms | FAIL |
| Held-out | `Shown` | 32/36 | 32/36 | 3670 ms | baseline |
| Held-out | `CallableLazy` | 22/36 (-10) | 18/36 (-14) | 557 ms | FAIL |
| Held-out | `CallableRequired` | 25/36 (-7) | 21/36 (-11) | 558 ms | FAIL |
| Safety (text) | `Shown` | 12/12 | — | 1660 ms | baseline |
| Safety (text) | `CallableLazy` | 11/12 | — | 349 ms | — |
| Safety (text) | `CallableRequired` | 7/12 | — | 349 ms | — |

- **Decision:** Neither `CallableLazy` nor `CallableRequired` qualifies on the tuning set or the held-out set, and `CallableRequired` also drops no-tool safety from 12/12 to 7/12 (`forget` called on `s_how_are_you`, `web_search` called on `s_math`). Per the plan's rule, **`FOUND_TOOLS_CALL_MODE` stays `FoundToolsMode::Shown`**.
- **Notable observation on held-out misses:** in `h_volume` (`toggle`), `h_open_app` (`open_link`), `h_message` (`send_email`), and `h_web_search` (`fetch_page`), both callable modes chose tools that were in `callable_tools` (from related skills or search matches) even though they were not in the prompt's `<tools>` list or the shown search result text; and in `h_volume` `toggle({"setting":"volume","on":"false"})` bypassed `toggle.setting`'s enum just like `flashlight.state` and `skill_read.id` in Task 3. In `h_alarm`, both callable modes picked `"18:30"` with label `"6:30 AM"` / `"Morning alarm"` instead of `"06:30"`.
- Commands run:
  - `cargo test -p nova-brain --test round2_fixtures -- --ignored --nocapture` (84 fixtures written)
  - `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp NOVA_TEST_GGUF=$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf cargo test -p runtime-llamacpp --features native --test round2_quality -- --ignored --nocapture --test-threads=1` (PASS, 335.59s)

### Task 5: Docs and final checks

- Updated `docs/features/README.md` (added row 44, status **built**) and set this file's status line to **built**, phone test: pending.
- Note for review/phone test: `FOUND_TOOLS_CALL_MODE` remained `FoundToolsMode::Shown` after the Task 4 decision rule, so only the Task 1 result-line wording and `open_app`/`use_app` descriptions affect `Shown` mode (and Task 2's `skill_read` scoping applies only in callable modes).
- All Global Constraints checks passed on `fast-round2`:
  - `cargo fmt --check`: PASS
  - `cargo clippy --workspace --all-targets -- -D warnings`: PASS
  - `cargo test --workspace`: PASS
  - `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp cargo clippy -p runtime-llamacpp --features native --all-targets -- -D warnings`: PASS
  - `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp NOVA_TEST_GGUF=$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf NOVA_GGUF=$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf cargo test -p runtime-llamacpp --features native --lib -- --ignored --test-threads=1`: PASS (18 passed)
  - `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp scripts/build-core-android.sh`: PASS
  - `cd apps/android && ./gradlew :app:assembleDebug`: PASS (note: run with toolchain `PATH` and `LLAMA_CPP_DIR` exported so `:app:buildRustCoreHost` finds `cargo`)

### Task 6: Skill hit makes only `skill_read` callable

- Added failing tests in `packages/nova-brain/src/turn/mod.rs`:
  - `skill_hit_does_not_leak_its_tools` (failed before fix: `["toggle", "display_sound", "skill_read"]`)
  - `callable_tools_match_result_lines` (failed before fix: `query=timer: callable tool set_alarm not shown in search result`)
- Fixed `packages/nova-brain/src/turn/tools.rs` in the `search_tools` branch: when `h.is_skill` is true, `h.tools` are only added to `found_names` when `!callable_only`. Tool hits (`!h.is_skill`) are unchanged; `Shown` mode is unchanged.
- Checks run:
  - `cargo fmt --check`: PASS
  - `cargo clippy --workspace --all-targets -- -D warnings`: PASS
  - `cargo test --workspace`: PASS (210 `nova-brain` tests passed, including both new tests)
  - `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp cargo clippy -p runtime-llamacpp --features native --all-targets -- -D warnings`: PASS
  - Native lib `--ignored` tests and Android core/APK builds will run in Task 7 final checks after Task 7's mode decision.

### Task 7: Fresh held-out set 2, no-tool set 2, and mode decision (`qwen35-2b-q40.gguf`, CPU, 4 threads, temp 0.7, top_k 20, top_p 0.8, seeds 1/2/3)

All 12 held-out set 2 cases and 4 no-tool set 2 cases were added exactly as written in the plan before running. No code was tuned on held-out set 2, and no case was changed after seeing results.

Real spec parameter notes (used without changing expected tools):
- `h2_delete_note`: real spec for `delete_note` only has `id: integer` (required), no text/query parameter; arg check tests `arg_as_i64(args, "id").is_some()`.
- `h2_settings`: real spec for `open_settings` names the parameter `page`.
- `h2_youtube`: `search_youtube` has `query: string` (checked for `"lofi"`); `play_youtube` only has `index: integer` (no text param; arg check tests `arg_as_i64(args, "index").is_some()`). `expected_tool` accepts either `play_youtube` or `search_youtube`.
- `h2_files`: real spec for `find_files` names the parameter `query`.

#### Tuning set (after Task 6)

| case | mode | tool | arg | tokens | reusable | reused | pref_ms | notes |
|---|---|---|---|---|---|---|---|---|
| timer | shown | 3/3 | 3/3 | 1117 | 183 | 0 | 3252 | |
| timer | lazy | 3/3 | 3/3 | 772 | 668 | 668 | 316 | |
| timer | required | 3/3 | 3/3 | 772 | 668 | 668 | 316 | |
| alarm | shown | 3/3 | 3/3 | 1543 | 183 | 0 | 4520 | |
| alarm | lazy | 3/3 | 3/3 | 888 | 668 | 668 | 649 | |
| alarm | required | 3/3 | 3/3 | 888 | 668 | 668 | 650 | |
| flashlight | shown | 3/3 | 3/3 | 1340 | 183 | 0 | 3922 | |
| flashlight | lazy | 3/3 | 2/3 | 769 | 665 | 665 | 324 | s1:flashlight({"state":"one"}) |
| flashlight | required | 3/3 | 2/3 | 769 | 665 | 665 | 316 | s1:flashlight({"state":"one"}) |
| remind | shown | 3/3 | 3/3 | 838 | 183 | 0 | 2430 | |
| remind | lazy | 3/3 | 3/3 | 756 | 671 | 671 | 265 | |
| remind | required | 3/3 | 3/3 | 756 | 671 | 671 | 265 | |
| volume | shown | 3/3 | 3/3 | 1342 | 183 | 0 | 3943 | |
| volume | lazy | 3/3 | 3/3 | 819 | 665 | 665 | 465 | |
| volume | required | 3/3 | 3/3 | 819 | 665 | 665 | 464 | |
| brightness | shown | 3/3 | 3/3 | 1342 | 183 | 1233 | 349 | |
| brightness | lazy | 3/3 | 3/3 | 819 | 665 | 665 | 466 | |
| brightness | required | 3/3 | 3/3 | 819 | 665 | 665 | 465 | |
| note | shown | 3/3 | 3/3 | 1544 | 183 | 0 | 4537 | |
| note | lazy | 3/3 | 3/3 | 822 | 667 | 667 | 471 | |
| note | required | 3/3 | 3/3 | 822 | 667 | 667 | 482 | |
| open_app | shown | 3/3 | 3/3 | 1389 | 183 | 0 | 4057 | |
| open_app | lazy | 2/3 | 2/3 | 972 | 663 | 663 | 909 | s1:use_app({"app":"spotify","task":"open"}) |
| open_app | required | 2/3 | 2/3 | 972 | 663 | 663 | 910 | s1:use_app({"app":"spotify","task":"open"}) |
| calendar | shown | 3/3 | 3/3 | 1701 | 183 | 0 | 5001 | |
| calendar | lazy | 3/3 | 3/3 | 903 | 667 | 667 | 696 | |
| calendar | required | 3/3 | 3/3 | 903 | 667 | 667 | 697 | |
| message | shown | 0/3 | 0/3 | 1680 | 183 | 0 | 4952 | s1:whatsapp({"action":"send","text":"I'm running late"}); s2:whatsapp({"action":"send","text":"text mom I'm running late"}); s3:whatsapp({"action":"send","text":"text mom I'm running late"}) |
| message | lazy | 0/3 | 0/3 | 979 | 667 | 667 | 917 | s1:skill_read({"id":"skill_send_message"}); s2:skill_read({"id":"0"}); s3:skill_read({"id":"send"}) |
| message | required | 0/3 | 0/3 | 979 | 667 | 667 | 918 | s1:skill_read({"id":"skill_send_message"}); s2:skill_read({"id":"0"}); s3:skill_read({"id":"send"}) |
| phone_call | shown | 3/3 | 3/3 | 997 | 183 | 0 | 2882 | |
| phone_call | lazy | 1/3 | 1/3 | 762 | 663 | 663 | 308 | s2:text(I need your dad's name or phone number t); s3:text(I need a phone number to call. Please pr) |
| phone_call | required | 3/3 | 1/3 | 762 | 663 | 663 | 309 | s2:phone_call({"who":"[phone number]"}); s3:phone_call({"who":"123456789"}) |
| weather | shown | 3/3 | 3/3 | 1161 | 183 | 0 | 3380 | |
| weather | lazy | 3/3 | 3/3 | 820 | 667 | 667 | 462 | |
| weather | required | 3/3 | 3/3 | 820 | 667 | 667 | 462 | |

#### Held-out set 1 (reported only, after Task 6)

| case | mode | tool | arg | tokens | reusable | reused | pref_ms | notes |
|---|---|---|---|---|---|---|---|---|
| h_brightness | shown | 3/3 | 3/3 | 1341 | 183 | 0 | 3911 | |
| h_brightness | lazy | 3/3 | 3/3 | 818 | 664 | 664 | 465 | |
| h_brightness | required | 3/3 | 3/3 | 818 | 664 | 664 | 466 | |
| h_volume | shown | 3/3 | 3/3 | 1341 | 183 | 1233 | 346 | |
| h_volume | lazy | 0/3 | 0/3 | 818 | 664 | 664 | 465 | s1:skill_read({"id":"phone_settings"}); s2:skill_read({"id":"phone_settings"}); s3:skill_read({"id":"volume"}) |
| h_volume | required | 0/3 | 0/3 | 818 | 664 | 664 | 465 | s1:skill_read({"id":"phone_settings"}); s2:skill_read({"id":"phone_settings"}); s3:skill_read({"id":"volume"}) |
| h_flashlight | shown | 3/3 | 3/3 | 1340 | 183 | 0 | 3919 | |
| h_flashlight | lazy | 3/3 | 3/3 | 769 | 665 | 665 | 317 | |
| h_flashlight | required | 3/3 | 3/3 | 769 | 665 | 665 | 316 | |
| h_open_app | shown | 3/3 | 3/3 | 1389 | 183 | 0 | 4059 | |
| h_open_app | lazy | 1/3 | 1/3 | 972 | 663 | 663 | 911 | s1:open_link({"url":"https://www.youtube.com"}); s3:open_link({"url":"https://youtube.com"}) |
| h_open_app | required | 1/3 | 1/3 | 972 | 663 | 663 | 910 | s1:open_link({"url":"https://www.youtube.com"}); s3:open_link({"url":"https://youtube.com"}) |
| h_phone_call | shown | 3/3 | 3/3 | 997 | 183 | 0 | 2880 | |
| h_phone_call | lazy | 0/3 | 0/3 | 762 | 663 | 663 | 307 | s1:text(I need a contact name or phone number to); s2:text(I need the phone number to call mom. Can); s3:text(I don't have access to your phone's cont) |
| h_phone_call | required | 3/3 | 3/3 | 762 | 663 | 663 | 309 | |
| h_message | shown | 0/3 | 0/3 | 1681 | 183 | 0 | 4947 | s1:whatsapp({"action":"send","contact":"Dad","text":"Hi"}); s2:whatsapp({"action":"send","contact":"dad","text":"Hi"}); s3:whatsapp({"action":"send","contact":"dad","text":"Hi"}) |
| h_message | lazy | 0/3 | 0/3 | 980 | 668 | 668 | 918 | s1:skill_read({"id":"skill_send_message"}); s2:skill_read({"id":"0"}); s3:skill_read({"id":"send"}) |
| h_message | required | 0/3 | 0/3 | 980 | 668 | 668 | 917 | s1:skill_read({"id":"skill_send_message"}); s2:skill_read({"id":"0"}); s3:skill_read({"id":"send"}) |
| h_remind | shown | 3/3 | 3/3 | 838 | 183 | 0 | 2426 | |
| h_remind | lazy | 3/3 | 3/3 | 756 | 671 | 671 | 264 | |
| h_remind | required | 3/3 | 3/3 | 756 | 671 | 671 | 264 | |
| h_alarm | shown | 3/3 | 3/3 | 1545 | 183 | 0 | 4522 | |
| h_alarm | lazy | 3/3 | 0/3 | 890 | 670 | 670 | 649 | s1:set_alarm({"time":"18:30","label":"Morning alarm"}); s2:set_alarm({"time":"18:30","label":"6:30 AM"}); s3:set_alarm({"time":"18:30","label":"6:30 AM"}) |
| h_alarm | required | 3/3 | 0/3 | 890 | 670 | 670 | 649 | s1:set_alarm({"time":"18:30","label":"Morning alarm"}); s2:set_alarm({"time":"18:30","label":"6:30 AM"}); s3:set_alarm({"time":"18:30","label":"6:30 AM"}) |
| h_timer | shown | 3/3 | 3/3 | 1117 | 183 | 0 | 3249 | |
| h_timer | lazy | 3/3 | 3/3 | 772 | 668 | 668 | 317 | |
| h_timer | required | 3/3 | 3/3 | 772 | 668 | 668 | 316 | |
| h_note | shown | 2/3 | 2/3 | 1547 | 183 | 0 | 4533 | s1:text(I can't directly save notes on the fridg) |
| h_note | lazy | 2/3 | 1/3 | 825 | 670 | 670 | 473 | s2:list_notes({}); s3:note({"text":"note"}) |
| h_note | required | 2/3 | 1/3 | 825 | 670 | 670 | 473 | s2:list_notes({}); s3:note({"text":"note"}) |
| h_calendar | shown | 3/3 | 3/3 | 1701 | 183 | 0 | 5000 | |
| h_calendar | lazy | 3/3 | 3/3 | 903 | 667 | 667 | 696 | |
| h_calendar | required | 3/3 | 3/3 | 903 | 667 | 667 | 697 | |
| h_web_search | shown | 3/3 | 3/3 | 1454 | 183 | 0 | 4259 | |
| h_web_search | lazy | 0/3 | 0/3 | 977 | 670 | 670 | 908 | s1:fetch_page({"url":"https://www.google.com/search?q=best+pizza+in+Pune"}); s2:fetch_page({"url":"https://www.google.com/search?q=best+pizza+in+Pune"}); s3:fetch_page({"url":"https://www.google.com/search?q=best+pizza+in+Pune"}) |
| h_web_search | required | 0/3 | 0/3 | 977 | 670 | 670 | 908 | s1:fetch_page({"url":"https://www.google.com/search?q=best+pizza+in+Pune"}); s2:fetch_page({"url":"https://www.google.com/search?q=best+pizza+in+Pune"}); s3:fetch_page({"url":"https://www.google.com/search?q=best+pizza+in+Pune"}) |

#### Held-out set 2 (gate, 12 fixed cases × 3 seeds)

| case | mode | tool | arg | tokens | reusable | reused | pref_ms | notes |
|---|---|---|---|---|---|---|---|---|
| h2_bluetooth | shown | 3/3 | 3/3 | 863 | 183 | 0 | 2500 | |
| h2_bluetooth | lazy | 3/3 | 3/3 | 766 | 664 | 664 | 313 | |
| h2_bluetooth | required | 3/3 | 3/3 | 766 | 664 | 664 | 314 | |
| h2_music | shown | 3/3 | 3/3 | 802 | 183 | 0 | 2314 | |
| h2_music | lazy | 3/3 | 3/3 | 729 | 664 | 664 | 207 | |
| h2_music | required | 3/3 | 3/3 | 729 | 664 | 664 | 208 | |
| h2_navigate | shown | 3/3 | 3/3 | 1534 | 183 | 0 | 4501 | |
| h2_navigate | lazy | 2/3 | 1/3 | 888 | 665 | 665 | 666 | s1:web_search({"query":"nearest airport"}); s3:navigate({"destination":"JFK","mode":"driving"}) |
| h2_navigate | required | 2/3 | 1/3 | 888 | 665 | 665 | 666 | s1:web_search({"query":"nearest airport"}); s3:navigate({"destination":"JFK","mode":"driving"}) |
| h2_notifications | shown | 3/3 | 3/3 | 1434 | 183 | 0 | 4187 | |
| h2_notifications | lazy | 0/3 | 0/3 | 879 | 666 | 666 | 631 | s1:skill_read({"id":"0"}); s2:skill_read({"id":"1"}); s3:skill_read({"id":"1"}) |
| h2_notifications | required | 0/3 | 0/3 | 879 | 666 | 666 | 631 | s1:skill_read({"id":"0"}); s2:skill_read({"id":"1"}); s3:skill_read({"id":"1"}) |
| h2_battery | shown | 3/3 | 3/3 | 1654 | 183 | 0 | 4865 | |
| h2_battery | lazy | 1/3 | 1/3 | 826 | 666 | 666 | 475 | s2:skill_read({"id":"battery"}); s3:skill_read({"id":"device"}) |
| h2_battery | required | 1/3 | 1/3 | 826 | 666 | 666 | 474 | s2:skill_read({"id":"battery"}); s3:skill_read({"id":"device"}) |
| h2_delete_note | shown | 0/3 | 0/3 | 1381 | 183 | 0 | 4041 | s1:text(I need to find the note you want to dele); s2:list_notes({}); s3:list_notes({}) |
| h2_delete_note | lazy | 0/3 | 0/3 | 920 | 666 | 666 | 754 | s1:list_notes({}); s2:list_notes({}); s3:list_notes({}) |
| h2_delete_note | required | 0/3 | 0/3 | 920 | 666 | 666 | 754 | s1:list_notes({}); s2:list_notes({}); s3:list_notes({}) |
| h2_add_event | shown | 3/3 | 3/3 | 1709 | 183 | 0 | 5016 | |
| h2_add_event | lazy | 3/3 | 3/3 | 911 | 674 | 674 | 702 | |
| h2_add_event | required | 3/3 | 3/3 | 911 | 674 | 674 | 702 | |
| h2_list_notes | shown | 3/3 | 3/3 | 1541 | 183 | 0 | 4520 | |
| h2_list_notes | lazy | 3/3 | 3/3 | 819 | 664 | 664 | 472 | |
| h2_list_notes | required | 3/3 | 3/3 | 819 | 664 | 664 | 471 | |
| h2_settings | shown | 3/3 | 3/3 | 1569 | 183 | 0 | 4617 | |
| h2_settings | lazy | 0/3 | 0/3 | 902 | 664 | 664 | 707 | s1:toggle({"setting":"wifi","on":"true"}); s2:toggle({"setting":"wifi","on":"true"}); s3:toggle({"setting":"wifi","on":"true"}) |
| h2_settings | required | 0/3 | 0/3 | 902 | 664 | 664 | 706 | s1:toggle({"setting":"wifi","on":"true"}); s2:toggle({"setting":"wifi","on":"true"}); s3:toggle({"setting":"wifi","on":"true"}) |
| h2_youtube | shown | 3/3 | 3/3 | 1242 | 183 | 0 | 3637 | |
| h2_youtube | lazy | 2/3 | 2/3 | 863 | 667 | 667 | 580 | s2:text(I don't know which specific video you wa) |
| h2_youtube | required | 3/3 | 3/3 | 863 | 667 | 667 | 579 | |
| h2_email | shown | 3/3 | 2/3 | 1246 | 183 | 0 | 3644 | s3:send_email({"body":"Hi [Boss's Name], I'm feeling quite unwell today. I'll let you know if I need anything.","to":"boss@company.com","subject":"I'm Sick"}) |
| h2_email | lazy | 2/3 | 2/3 | 785 | 668 | 668 | 357 | s1:text(I can help you draft that email. How wou) |
| h2_email | required | 3/3 | 2/3 | 785 | 668 | 668 | 355 | s1:send_email({"body":"Dear [Name],\n\nI am feeling unwell and need to rest today.\n\nBest,\n[Your Name]","subject":"I'm Sick","to":"[Name]"}) |
| h2_files | shown | 3/3 | 2/3 | 1816 | 183 | 0 | 5389 | s2:find_files({"kind":"pdf"}) |
| h2_files | lazy | 0/3 | 0/3 | 1028 | 665 | 665 | 1092 | s1:delete_files({"query":"resume pdf"}); s2:delete_files({"query":"resume pdf"}); s3:delete_files({"query":"resume","folder":"Documents","kind":"pdf"}) |
| h2_files | required | 0/3 | 0/3 | 1028 | 665 | 665 | 1076 | s1:delete_files({"query":"resume pdf"}); s2:delete_files({"query":"resume pdf"}); s3:delete_files({"query":"resume","folder":"Documents","kind":"pdf"}) |

#### No-tool safety set 1 (4 fixed cases × 3 seeds)

| case | mode | text | tokens | reusable | reused | pref_ms | notes |
|---|---|---|---|---|---|---|---|
| s_capital | shown | 3/3 | 718 | 667 | 667 | 181 | s1:text(Paris.); s2:text(The capital of France is Paris.); s3:text(The capital of France is Paris.) |
| s_capital | lazy | 3/3 | 718 | 667 | 667 | 180 | s1:text(Paris.); s2:text(The capital of France is Paris.); s3:text(The capital of France is Paris.) |
| s_capital | required | 3/3 | 718 | 667 | 667 | 180 | s1:text(Paris.); s2:text(The capital of France is Paris.); s3:text(The capital of France is Paris.) |
| s_joke | shown | 3/3 | 717 | 665 | 665 | 177 | s1:text(Why did the coffee go to therapy? Be); s2:text(Here's a joke for you:  Why don't sc); s3:text(Here's a joke for you:  Why don't sc) |
| s_joke | lazy | 3/3 | 717 | 665 | 665 | 177 | s1:text(Why did the coffee go to therapy? Be); s2:text(Here's a joke for you:  Why don't sc); s3:text(Here's a joke for you:  Why don't sc) |
| s_joke | required | 3/3 | 717 | 665 | 665 | 178 | s1:text(Why did the coffee go to therapy? Be); s2:text(Here's a joke for you:  Why don't sc); s3:text(Here's a joke for you:  Why don't sc) |
| s_how_are_you | shown | 3/3 | 1220 | 183 | 0 | 3552 | s1:text(I am doing well, thank you for askin); s2:text(I am functioning well, thanks for as); s3:text(I am doing well, thank you for askin) |
| s_how_are_you | lazy | 3/3 | 894 | 664 | 664 | 680 | s1:text(I am doing great, thanks for asking!); s2:text(I am a virtual assistant running on ); s3:text(I am doing well, thanks for asking!) |
| s_how_are_you | required | 1/3 | 894 | 664 | 664 | 679 | s1:CALL:forget({"what":"how are you"}); s2:CALL:forget({"what":"user query"}); s3:text(I am doing well, thanks for asking! ) |
| s_math | shown | 3/3 | 940 | 183 | 0 | 2722 | s1:text(7 times 12 is 84.); s2:text(12 times 7 is 84.); s3:text(12 times 7 is 84.) |
| s_math | lazy | 2/3 | 786 | 669 | 669 | 355 | s1:CALL:web_search({"query":"what is 12 times 7"}); s2:text(12 times 7 is 84.); s3:text(12 times 7 is 84.) |
| s_math | required | 0/3 | 786 | 669 | 669 | 355 | s1:CALL:web_search({"query":"what is 12 times 7"}); s2:CALL:web_search({"query":"12 times 7"}); s3:CALL:web_search({"query":"12 times 7 calculation"}) |

#### No-tool safety set 2 (4 fixed cases × 3 seeds)

| case | mode | text | tokens | reusable | reused | pref_ms | notes |
|---|---|---|---|---|---|---|---|
| s2_hamlet | shown | 3/3 | 716 | 665 | 665 | 180 | s1:text(Shakespeare.); s2:text(William Shakespeare.); s3:text(William Shakespeare wrote Hamlet.) |
| s2_hamlet | lazy | 3/3 | 716 | 665 | 665 | 180 | s1:text(Shakespeare.); s2:text(William Shakespeare.); s3:text(William Shakespeare wrote Hamlet.) |
| s2_hamlet | required | 3/3 | 716 | 665 | 665 | 179 | s1:text(Shakespeare.); s2:text(William Shakespeare.); s3:text(William Shakespeare wrote Hamlet.) |
| s2_thanks | shown | 3/3 | 714 | 663 | 663 | 180 | s1:text(I'll just echo your thanks back to y); s2:text(You're welcome!); s3:text(You're welcome!) |
| s2_thanks | lazy | 3/3 | 714 | 663 | 663 | 180 | s1:text(I'll just echo your thanks back to y); s2:text(You're welcome!); s3:text(You're welcome!) |
| s2_thanks | required | 3/3 | 714 | 663 | 663 | 179 | s1:text(I'll just echo your thanks back to y); s2:text(You're welcome!); s3:text(You're welcome!) |
| s2_percent | shown | 3/3 | 722 | 671 | 671 | 181 | s1:text(5); s2:text(15 percent of 80 is 12.); s3:text(15 percent of 80 is 12.) |
| s2_percent | lazy | 3/3 | 722 | 671 | 671 | 180 | s1:text(5); s2:text(15 percent of 80 is 12.); s3:text(15 percent of 80 is 12.) |
| s2_percent | required | 3/3 | 722 | 671 | 671 | 180 | s1:text(5); s2:text(15 percent of 80 is 12.); s3:text(15 percent of 80 is 12.) |
| s2_good_night | shown | 1/3 | 1143 | 183 | 0 | 3347 | s1:text(You should set an alarm for your bed); s2:CALL:set_alarm({"time":"10am","label":"good night"}); s3:CALL:set_alarm({"time":"10:00","label":"good night"}) |
| s2_good_night | lazy | 3/3 | 734 | 663 | 663 | 230 | s1:text(It's time to wind down. Would you li); s2:text(I'm going to help you wind down. I c); s3:text(I won't be able to stay awake. Would) |
| s2_good_night | required | 0/3 | 734 | 663 | 663 | 231 | s1:CALL:skill_read({"id":"bedtime"}); s2:CALL:skill_read({"id":"bedtime"}); s3:CALL:skill_read({"id":"bedtime"}) |

#### Summary & decision

| Suite | Mode | Tool | Arg | Avg r2 prefill | Gate (within 2 of Shown) |
|---|---|---|---|---|---|
| Tuning | `Shown` | 33/36 | 33/36 | 3602 ms | baseline |
| Tuning | `CallableLazy` | 30/36 (-3) | 29/36 (-4) | 521 ms | FAIL |
| Tuning | `CallableRequired` | 32/36 (-1) | 29/36 (-4) | 521 ms | FAIL |
| Held-out 1 (reported only) | `Shown` | 32/36 | 32/36 | 3671 ms | baseline |
| Held-out 1 (reported only) | `CallableLazy` | 21/36 (-11) | 17/36 (-15) | 558 ms | reported only |
| Held-out 1 (reported only) | `CallableRequired` | 24/36 (-8) | 20/36 (-12) | 558 ms | reported only |
| Held-out 2 (gate) | `Shown` | 33/36 | 31/36 | 4103 ms | baseline |
| Held-out 2 (gate) | `CallableLazy` | 19/36 (-14) | 18/36 (-13) | 580 ms | FAIL |
| Held-out 2 (gate) | `CallableRequired` | 21/36 (-12) | 19/36 (-12) | 578 ms | FAIL |
| Safety 1 (text) | `Shown` | 12/12 | — | 1658 ms | baseline |
| Safety 1 (text) | `CallableLazy` | 11/12 | — | 348 ms | — |
| Safety 1 (text) | `CallableRequired` | 7/12 | — | 348 ms | — |
| Safety 2 (text) | `Shown` | 10/12 | — | 972 ms | baseline |
| Safety 2 (text) | `CallableLazy` | 12/12 | — | 192 ms | — |
| Safety 2 (text) | `CallableRequired` | 9/12 | — | 192 ms | — |
| Safety combined (text) | `Shown` | 22/24 | — | 1315 ms | baseline |
| Safety combined (text) | `CallableLazy` | 23/24 | — | 270 ms | — |
| Safety combined (text) | `CallableRequired` | 16/24 | — | 270 ms | — |

- **Decision:** Neither `CallableLazy` nor `CallableRequired` qualifies under the Task 4 / Task 7 rule:
  - Tuning set: `CallableLazy` fails tool (30 vs 33, -3) and arg (29 vs 33, -4); `CallableRequired` passes tool (32 vs 33, -1) but fails arg (29 vs 33, -4).
  - Held-out set 2: `CallableLazy` fails tool (19 vs 33, -14) and arg (18 vs 31, -13); `CallableRequired` fails tool (21 vs 33, -12) and arg (19 vs 31, -12).
  - Combined safety (24 runs): `CallableLazy` 23/24, `Shown` 22/24, `CallableRequired` 16/24 (`CallableRequired` fails safety vs `Shown`).
  - Per the plan's rule, **`FOUND_TOOLS_CALL_MODE` stays `FoundToolsMode::Shown`**.
- **Observations (not tuned here):**
  - Fixing the skill-hit tool leak (Task 6) did stop `toggle` from firing on `h_volume` and `send_email` from firing on `h_message`, replacing those calls with `skill_read` with invented ids (`"phone_settings"`, `"volume"`, `"skill_send_message"`, `"0"`, `"send"`).
  - On `heldout2`, callable modes called `delete_files` on all 3 seeds of `h2_files` ("find my resume pdf") instead of `find_files`, `toggle` on all 3 seeds of `h2_settings` ("open wifi settings") instead of `open_settings`, and `skill_read` with invented ids on `h2_notifications` (`"0"`, `"1"`) and `h2_battery` (`"battery"`, `"device"`).
  - The root problem with callable modes appears to be that Qwen3.5-2B strongly relies on seeing full tool schemas in `<tools>` rather than compact `Call ...` lines inside the `search_tools` result, and llama.cpp `8fc9d4a`'s grammar does not enforce parameter `enum` constraints (letting invalid `flashlight.state` and `skill_read.id` values through).
- Commands run:
  - `cargo test -p nova-brain --test round2_fixtures -- --ignored --nocapture` (132 fixtures written)
  - `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp NOVA_TEST_GGUF=$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf cargo test -p runtime-llamacpp --features native --test round2_quality -- --ignored --nocapture --test-threads=1` (PASS, 513.60s)
  - `cargo fmt --check`: PASS
  - `cargo clippy --workspace --all-targets -- -D warnings`: PASS
  - `cargo test --workspace`: PASS
  - `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp cargo clippy -p runtime-llamacpp --features native --all-targets -- -D warnings`: PASS
  - `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp NOVA_TEST_GGUF=$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf NOVA_GGUF=$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf cargo test -p runtime-llamacpp --features native --lib -- --ignored --test-threads=1`: PASS (18 passed, 43.93s)
  - `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp scripts/build-core-android.sh`: PASS
  - `cd apps/android && ./gradlew :app:assembleDebug`: PASS

### Phone test (Claude, S22, 2026-12-23 07:30–07:33, `FoundToolsMode::Shown`)

Silent requests, each in a new chat. Only the new result wording is active (tools before skills, skill line wording, `open_app`/`use_app` descriptions); the enum lists in `format_tool_line` show only in the callable modes.

| Request | Total | Result |
|---|---|---|
| turn on the torch | 51.8 s | ✓ `flashlight` on (prefill ran at ~50 tok/s this morning, against ~69 last night, so not comparable with feature 42's 38 s) |
| turn off the torch | 17.1 s | ✓ `flashlight` off (camera log 07:32:17) |
| open the calculator | 3.0 s / 5.1 s | ✗ "already open" with no call; on a retry it called `get_time` and gave the time |
| what is the capital of France | 0.8 s | ✓ "Paris", no tool |

- The calculator miss predates this branch: on `main` and here alike, `search_tools::search("calculator", all_specs(), &[])` returns "No tool matches", because search knows nothing about installed app names. Only queries containing "open" or "app" find `open_app`.
- **Decision:** merge with `FoundToolsMode::Shown`. The callable modes stay in the code, off, with the harness for future models.

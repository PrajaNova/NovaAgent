# Feature 45: A shorter round after `search_tools`, and app names in search — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

Status: **built, phone-tested** (2026-12-23), cap 2. Branch: `short-round2` (from `main` at `d32a066`), worktree `../NovaAgent-short-round2`. Builder: `agy`. Claude reviews, builds and tests on the phone (AGENTS.md).

**Goal:** Round 2 after `search_tools` re-reads the whole prompt, because the found tools are added to `<tools>` at the top. Feature 44 showed that the 2B needs the full tool definitions there, so instead of hiding tools, add **fewer** of them. On the S22 (~69 tok/s prefill), every 100 tokens cut from round 2 saves about 1.5 s.

Measured on the phone (feature 44, 2026-12-23): "turn on the torch" → `search_tools("flashlight")` added `flashlight, skill_read, toggle, display_sound, open_settings` and made round 2 **1404 tokens** (28 s at that morning's speed). Only `flashlight` was needed. `toggle`, `display_sound` and `open_settings` came from the `phone_settings` skill: in `Shown` mode a skill hit puts all of its tools into `<tools>` right away (`turn/tools.rs`, the `search_tools` branch, `for tool in &h.tools`), even though the model has only seen the skill's one-line description.

A second, separate gap from the same phone test: "open the calculator" failed twice. `search_tools::search("calculator", …)` returns "No tool matches", because search doesn't know installed app names (the model searched for just "calculator"). On `main` only queries containing "open" or "app" find `open_app`.

**Target:** the torch request's round 2 under 1000 tokens, with tool-call quality within 3 of today over all 108 harness cases (tuning set, held-out sets 1 and 2), and "open the calculator" opening the calculator.

**Why it's built this way:**
- **Skill tools wait for `skill_read`,** in every mode: a skill hit adds only `skill_read`; the skill's tools are added when the model reads the skill (the existing `skill_read` path, which already adds the skill's tools). Feature 44 Task 6 did this for the callable modes only.
- **Fewer tool hits.** `MAX_HITS` is 5 today. Variants with 2 and 3 are measured; the result line and `<tools>` always show the same tools.
- **Apps are matched by name.** When a search query word matches an installed app's label (from `PhoneHost::apps()`, already used by `open_app`), `open_app` is the first hit and the result line names the app: `Call open_app: … Installed app matching your search: Calculator.`
- **The decision is measured, not guessed:** the feature 42/44 harness in `Shown` mode, all 108 cases × 3 seeds, plus the 24 no-tool runs.

**Tech Stack:** Rust (`nova-brain`). No runtime, FFI, Android or Mac changes, unless the harness needs a fixture field.

## Global Constraints

- No new dependencies. `nova-policy` untouched. Chat and bubble stay one path. Hosted model gets the same requests.
- `FoundToolsMode` stays `Shown`. The callable-mode code from feature 44 stays as it is.
- Before review, from the repo root: `cargo fmt --check`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace`, then:
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp cargo clippy -p runtime-llamacpp --features native --all-targets -- -D warnings`
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp NOVA_TEST_GGUF=$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf NOVA_GGUF=$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf cargo test -p runtime-llamacpp --features native --lib -- --ignored --test-threads=1`
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp scripts/build-core-android.sh`
  `cd apps/android && ./gradlew :app:assembleDebug`
  Toolchain PATH: `$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$HOME/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin`.
- Commit after each task on `short-round2`. Never push, merge or touch `main`. `agy` never uses the phone. Never commit model files, `*.nova-prompt`, secrets, `designs/` or `target/`.

## Review Focus

1. **A skill's tools still arrive after `skill_read`** (multi-step skills keep working). Test: Task 1 `skill_tools_added_after_skill_read`.
2. **`<tools>` and the result lines name the same tools** in `Shown` mode. Test: Task 2 `offered_tools_match_result_lines`.
3. **App matching never fires on common words** ("call", "set", "note", "the"): only on a full app label or a label word of 4+ letters that isn't a tool keyword. Test: Task 3 `app_match_ignores_common_words`.
4. **The chosen variant's numbers** are in the Builder notes, with round-2 token counts.

---

### Task 1: A skill hit adds only `skill_read`, in every mode

**Files:** `packages/nova-brain/src/turn/tools.rs`.

- In the `search_tools` branch, a skill hit adds `skill_read` (in `Shown` mode the normal spec; in the callable modes the restricted one from feature 44) and **not** `h.tools`. The `skill_read` branch already adds the skill's tools when the skill is read; check that it still does in `Shown` mode.

- [ ] **Step 1: Write the failing tests:** `shown_skill_hit_adds_only_skill_read` (a search hitting `phone_settings` → round 2's `tools` has no `toggle`/`display_sound`/`open_settings` unless they were tool hits themselves); `skill_tools_added_after_skill_read` (then the model calls `skill_read` → round 3's `tools` has the skill's tools).
- [ ] **Step 2: Run** → the new tests fail.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** all the checks → PASS.
- [ ] **Step 5: Commit** `brain: a skill's tools are offered after the skill is read`.

---

### Task 2: The number of tool hits is a setting

**Files:** `packages/nova-brain/src/search_tools.rs`.

- `MAX_HITS` stays the overall cap (tools + skills). Add `MAX_TOOL_HITS` (tool lines; default 5, today's behaviour), with a test-only override like feature 44's mode override, so the harness can run 2, 3 and 5.
- Invariant: in `Shown` mode, the tools added to `<tools>` by a search are exactly the tools on its `Call …` lines, plus `skill_read` when a `Skill …` line is present.

- [ ] **Step 1: Write the failing tests:** `tool_hits_capped` (with the override at 2, `search("flashlight")` has at most 2 `Call` lines); `offered_tools_match_result_lines`.
- [ ] **Step 2: Run** → fail. **Step 3: Implement.** **Step 4: Run** all the checks → PASS.
- [ ] **Step 5: Commit** `search_tools: a cap on tool hits`.

---

### Task 3: Installed app names find `open_app`

**Files:** `packages/nova-brain/src/search_tools.rs`, `turn/tools.rs` (pass the app list into the search).

**Interfaces:**
- `search` gains the installed apps (`&[AppSearchItem]`; pass `&[]` where there are none). A query matches an app when the query contains the app's full label, or a word of the label of 4+ letters that isn't a keyword of any tool in `KEYWORDS` and isn't a common word (keep a short stop list).
- On a match, `open_app` is the first hit and its line ends with ` Installed app matching your search: {label}.` (up to 2 labels).
- Work apps (`is_work`) match like any other; no change to how `open_app` runs.

- [ ] **Step 1: Write the failing tests:** `app_name_finds_open_app` (apps `[Calculator, Spotify]`: "calculator" → first hit `open_app`, line mentions Calculator; "spotify" likewise); `app_match_ignores_common_words` (an app named "Notes" must not hijack "save a note"; "call mom" with an app "Call Recorder" still finds `phone_call` first); `no_apps_no_change` (empty app list → results as today).
- [ ] **Step 2: Run** → fail. **Step 3: Implement.** **Step 4: Run** all the checks → PASS.
- [ ] **Step 5: Commit** `search_tools: installed app names find open_app`.

---

### Task 4: Measure and choose the tool-hit cap

**Files:** the harness (`packages/nova-brain/tests/round2_fixtures.rs`, `packages/runtime-llamacpp/tests/round2_quality.rs`).

- The fixture writer builds round 2 the way the app now does (Tasks 1–3 in place; give it a small fixed app list including Calculator, Spotify, YouTube, so the open-app cases see apps).
- Add two cases to a new "apps" set (fixed, don't change after seeing results): "open the calculator" → search "calculator" → `open_app`, name Calculator; "launch spotify" → search "spotify" → `open_app`, name Spotify.
- Run `Shown` mode with the tool-hit cap at **5** (today), **3** and **2**, on: the tuning set, held-out sets 1 and 2, the apps set, and both no-tool sets, 3 seeds each. For each run record: tool and argument scores per set, the **round-2 prompt tokens** (average and the torch/flashlight case), and the Mac round-2 prefill ms.
- Also record, for comparison, `main`'s numbers (before Task 1) from feature 44's Task 7 tables: `Shown` tuning 33/33, held-out 1 32/32, held-out 2 33/31.
- **Choose:** the smallest cap whose total over the tuning set and both held-out sets (108) is within 3 of the cap-5 run on tool **and** on argument, and whose no-tool score is at least the cap-5 score minus 1. Set `MAX_TOOL_HITS` to it and record the tables and the decision under "## Builder notes".

- [ ] **Step 1: Run.** **Step 2: Record and choose.** **Step 3: Run** all the checks → PASS.
- [ ] **Step 4: Commit** `search_tools: choose the tool-hit cap from the harness`.

---

### Task 5: Docs, then Claude's review and phone test

- [ ] (agy) `docs/features/README.md`: add row 45, status **built**. This file: Status → **built**, "phone test: pending". Commit `Docs: short round two`.
- [ ] (Claude) Review against this plan and the Review Focus list; run every check.
- [ ] (Claude) Phone test (silent requests at night, AGENTS.md; NovaAgent in front; ✗ only on confirm cards), each in a new chat: "turn on the torch", "turn off the torch", "open the calculator", "what is the capital of France". Record round-2 `prompt_tokens` and `prefill_ms`, and the `NovaSay` total. Compare the torch's round 2 with 1404 tokens.

## Builder notes


### Task 4: Tool-hit cap (run by Claude, 2026-12-23; `agy` stopped on a refused command after writing the harness changes)

`qwen35-2b-q40.gguf`, CPU, temp 0.7, top_k 20, top_p 0.8, seeds 1/2/3, `Shown` mode, Tasks 1–3 in place. Tool / argument, out of 36 per set (apps: 6; no-tool sets: text answers out of 12).

| Set | `main` (feature 44 Task 7) | cap 5 | cap 3 | cap 2 |
|---|---|---|---|---|
| Tuning | 33 / 33 | 36 / 36 | 36 / 36 | 36 / 36 |
| Held-out 1 | 32 / 32 | 36 / 36 | 36 / 36 | 36 / 36 |
| Held-out 2 | 33 / 31 | 33 / 29 | 33 / 29 | 33 / 30 |
| **108 total** | 98 / 96 | **105 / 101** | 105 / 101 | **105 / 102** |
| Apps (calculator, spotify) | — | 6 / 6 | 6 / 6 | 6 / 6 |
| No-tool 1 + 2 (text) | 12 + 10 | 12 + 9 | 12 + 9 | 12 + 9 |
| Avg round-2 prompt tokens (108 cases) | — | 1098 | 1079 | 1050 |
| Flashlight round-2 prompt tokens | 1404 (phone, feature 44) | 919 | 919 | 919 |

- **Task 1 gives almost all of the gain:** the torch's round 2 drops from 1404 to 919 tokens, and quality goes up (98 → 105 tool), because the model no longer chooses among tools it was not looking for.
- The one new no-tool miss is "what is 15 percent of 80": with app names in search, the model opens the calculator (3/3) instead of answering. Reasonable behaviour; noted.
- Held-out 2 misses at every cap: `delete_note` → `list_notes` (it needs a note id first), `send_email` arguments (`to` is a guess).
- **Decision (plan rule):** cap 2. 105/102 against cap 5's 105/101, and no-tool 21 against 21. `MAX_TOOL_HITS = 2`. `tool_hits_capped` now sets cap 5 explicitly for its "more than 2" check, and the harness's totals map got a named type for clippy.

### Phone test (Claude, S22, 2026-12-23 08:09–08:11, cap 2)

Silent requests, each in a new chat. Prefill ran at ~50 tok/s again this morning, so compare with feature 44's test from the same morning (07:31), not with last night.

| Request | Round-2 prompt | Total | Feature 44 (07:31) | Result |
|---|---|---|---|---|
| turn on the torch | **983** tokens, 19.9 s | **43.3 s** | 1404 tokens, 28.3 s; 51.8 s | ✓ on; search added only `flashlight, skill_read` |
| turn off the torch | 983 (876 reused) | **6.1 s** | 17.1 s | ✓ off (camera log 08:09:25) |
| open the calculator | 965 tokens | 26.8 s | 3.0 s, no call | ½: search found `open_app` ("Installed app matching your search: Calculator"), and the Calculator opened, but the model called `open_app` three times after "Opening Calculator" and ended with "That needs more steps than I can take" |
| what is the capital of France | — | 0.8 s | 0.8 s | ✓ |

- **The repeated `open_app`** is a separate issue: the result "Opening Calculator" doesn't tell the model it's done. Not fixed here.

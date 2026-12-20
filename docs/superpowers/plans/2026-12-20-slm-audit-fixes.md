# SLM audit fixes

In this repo `agy` writes the code (AGENTS.md); Claude reviews, builds and tests on the phone.

**Goal:** Make the on-phone small model do less (code routes, splits and converts times; the model fills one call), and delete duplicate rules. From the 2026-12-19 audit, findings 1–13.

## Global constraints
- Read `AGENTS.md` first. Any run/ask/refuse rule lives in `nova-policy` only.
- No new dependencies. Replies in English. Keep the codebase's structure and naming.
- Smallest change that works. Prefer deleting code. No new layers, options or config.
- Rust: `cargo fmt`, `cargo clippy --all-targets -- -D warnings`, `cargo test` (in `core/`) must pass.
- Kotlin tasks: `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` in `android/` must pass.
- PATH for cargo: `export PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$HOME/.cargo/bin:$PATH"`.
- Never print or commit `.env`, keys, model files. Do not commit; Claude reviews the diff.
- Do only the task you are given. Do not touch the phone.

---

### Task 1: Local parser and tool routing (findings 1, 8, 11, 12, 13)
Files: `core/crates/nova-brain/src/local_parser.rs`, `prompts.rs`, `turn.rs`.

1. **Shared splitter.** In `prompts.rs` add `pub fn split_parts(text: &str) -> Vec<String>`: cut at a `JOINER_RE` match only when the text since the last cut matches some tool trigger AND the text after the joiner matches some tool trigger (same test as `looks_multi_part`). Returns one item when there is no cut. `looks_multi_part(t)` becomes `split_parts(t).len() > 1`.
2. **Local parser** (`local_parser::parse`): do not try the whole text first when `split_parts` gives 2+ parts; parse each part with `parse_one` (strip a leading "then"/"also"), all must parse, else `None`. Remove the old `AND` split. One-part text is parsed as today.
   - `CALL`: verbs `call|dial` only (no `phone`; "phone storage" must not become a call).
   - `SEARCH`: do not match when the rest starts with `my ` (private data, e.g. "search for my latest screenshot" → `None`).
   - Tests: "phone storage" → None; "call mom and tell her I'm late" → not a phone_call with who containing "and"; "search for my latest screenshot" → None; "turn on the flashlight and then set a timer for 5 minutes" → [flashlight on, set_timer 300].
3. **One validator** (finding 8): `local_parser::validate_call` becomes `tool_registry::validate(specs, c).is_none()`; delete the parser's own `check_value`, `TIME_RE` and anything now unused.
4. **One schedule regex**: `turn.rs` `schedule_triggers()` reuses the regex in `prompts.rs` (`TRIGGERS.schedule_task`, expose a `pub(crate)` accessor). Delete the copy.
5. **Previous message** (finding 11, `turn.rs` `offered_tools`): add the previous user message to the routing query only when the current input matches no trigger at all.
6. **Always-on tools** (finding 12): `is_core` keeps `open_app` and `skill_read` only (drop `set_alarm`, `set_timer`); they are still offered by their trigger words. Fix tests that relied on this.
7. **Word ends** (finding 13): in `words_re`, add a closing `\b` so "ready" doesn't match `read`, "apple" doesn't match `app`, "lightning" doesn't match `light`. Keep stems open by listing them with `\w*` explicitly (e.g. `navigat\w*`, `rotat\w*`, `charg\w*`, `notif\w*`, `vibrat\w*`, `direction`→`directions?`, `setting`→`settings?`, `file`→`files?`, plurals as `s?`). Existing trigger tests must still pass; add tests: "are you ready" offers no `read_file`; "open apple music" still offers `open_app` (via `open`).

### Task 2: Code splits task lists, skills scope tools (findings 4, 2)
Files: `prompts.rs`, `turn.rs`, `task_list.rs`, `tool_specs.rs`, tests; Kotlin only if a test counts specs.

1. **Split in code.** In `run_turn` (not inside a task list), when `split_parts(&input)` has 2..=`MAX_TASKS` parts, each ≤ `MAX_TASK_CHARS`, call `task_list::run_task_list` with those parts directly, with no model generation first. Then `Done` and `after_turn` exactly as the current make_tasks branch does. Otherwise go on as a single request (no make_tasks offered).
2. **Delete make_tasks as a model tool**: its spec in `tool_specs.rs`, the auto-add at the top of `run_turn`, the prompt line in `system()`, the make_tasks-only branch in `tools_for`, the make_tasks validation/branch in the loop, `parse_tasks`, `split_plain`, `task_text` and their tests. KEEP: `run_task_list`, the approval card call (`host.run_step` with tool `make_tasks` and JSON `tasks`), the `nova-policy` row, Kotlin `ToolCardQueue` handling. If `tool_registry` / Android tests count specs, update the count.
3. **Skill scope** (finding 2): when a skill is active (auto by app name or after `skill_read`), the offered tools are exactly the skill's tools that exist in `config.specs`, plus `use_app` if present in specs. Not `skill_read`, not other tools. `prompts::system` must not print the skills index when `active` is `Some`.
4. Tests: "turn on the flashlight and then set a timer for 5 minutes" (via the model path: make local parser not apply, e.g. use a phrasing it can't parse like "please turn on the torch and then start a 5 minute timer") runs a task list with 2 tasks and the fake LLM's first generation is a task's sub-turn, not a make_tasks call; "play lofi on YouTube" with the youtube skill offers only `open_link, open_app, media` (+`use_app`) and the system prompt has no "Skills:" index. Rewrite existing task-list tests in `turn.rs` to the new entry (no make_tasks call from the model); keep their assertions on approval, deny, taint and checklist.

### Task 3: Natural time words (finding 3)
Files: `local_parser.rs` (or a new small `when.rs` in nova-brain if cleaner), `tool_specs.rs`, `turn.rs`/`tool_registry.rs` call site, tests.

1. Add `pub fn normalize_when(call: &ToolCall, specs: &[ToolSpec], now_iso: &str) -> ToolCall`: for each param of type `TimeHhmm`, `Datetime` or the `seconds` param of `set_timer`, if the value already validates keep it; else try to convert the user's words:
   - TimeHhmm: "7", "7am", "7:30 pm", "19:30", "7.30", "noon", "midnight". A bare hour with no am/pm: next occurrence after now (reuse the alarm logic already in `local_parser.rs`).
   - Datetime: optional day part + time part. Day: "today", "tonight" (evening default 20:00 if no time), "tomorrow", a weekday name (next one, not today), "in N minutes|hours|days". Time as above; no time with a day → 09:00. Output `yyyy-MM-ddTHH:mm`.
   - `set_timer.seconds`: "5 minutes", "1h 30m", "90 seconds", "half an hour", "an hour" (reuse `DUR_PART`).
   - If conversion fails, leave the value; `validate` then returns the usual error to the model.
2. Call it in `run_turn` right after `normalize_model_call` (before `tool_registry::validate`).
3. Param descriptions in `tool_specs.rs`: `set_alarm.time` "Time, e.g. 7am or 19:30"; `remind.at`, `add_event.start/end` "When, in the user's words, e.g. tomorrow 9am"; `set_timer.seconds` "Duration, e.g. 5 minutes". Keep the param types.
4. Tests (now `2026-12-15T10:00`, a Tuesday): "tomorrow 9am" → `2026-12-16T09:00`; "friday 5pm" → `2026-12-18T17:00`; "in 2 hours" → `2026-12-15T12:00`; "7:30 pm" → `19:30`; "1h 30m" → `5400`; "banana" → unchanged.

### Task 4: Split `run_turn` by job, no behaviour change (finding 5)
File: `turn.rs`.

- Put the loop's mutable flags (`trimmed, reloading, retried_empty, emitted, rounds, refused, ran_tool, tainted, fallback_text, visible_reply, active_skill, skill_reads, offered, exchange, turns`) into one private `TurnState` struct.
- Split into private functions by job: build the request; run one generation and filter the stream (returns shown/call/error); handle one tool call (validate, skill check, execute, feed result); handle a generation error. `execute_validated_call` takes `&mut TurnState` instead of many `&mut` args.
- The skill refusal is checked before the call is run, so `execute_validated_call(...)` appears once.
- Every existing test must pass unchanged. Do not change any message text, order of events, or limits.

### Task 5: One local parse, one confirm rule, docs (findings 7, 6, 10)
Files: Kotlin `core/AgentEngine.kt`, `core/PhoneBrain.kt`, `core/LocalParser.kt`, `ui/chat/ToolCardQueue.kt`, `host/phone/*.kt`, `app/AppGraph.kt`, tests; Rust `turn.rs` (`TurnConfig`), `nova-ffi` if the config crosses FFI; `AGENTS.md`.

1. **Local parse once** (finding 7): only the Rust call in `run_turn` stays. Pass the real app list to Rust: `PhoneBrain`'s `FfiPhoneHost.apps()` returns the launcher apps (the same source `LocalParser` uses today, mapped to `FfiAppSearchItem`). Add `parse: bool` (default true) to `TurnConfig` so attachment turns with a new attachment skip it (today `parse = !isNew`). Delete the Kotlin parse calls in `AgentEngine.runUntimed` and `PhoneBrain.run`, and `core/LocalParser.kt` if nothing else uses it. Find every other caller first (bubble, scheduled tasks, voice) and keep their behaviour.
2. **One confirm rule** (finding 6): remove `needsConfirm` from `PreparedStep.Ready` and from `intentStep`. Every place that read `step.needsConfirm` uses `CoreHolder.requiresConfirm(call.tool, source = …)` with the source it already uses there (LOCAL in the card queue). Find all readers first (card queue, bubble/ScreenCommandRunner, scheduled task worker, voice) and make sure none starts running an Outward tool without a card. In `ToolCardQueue` simplify: `cancelPrimary` stays as today; `needsConfirm = if (decidedByCore) requireConfirm else cancelPrimary`.
3. **AGENTS.md** line "The lists are in `brain/PhoneBrain.kt`." → "The list is `TOOL_TABLE` in `core/crates/nova-policy/src/lib.rs`."

### Task 6: Taint stored on the message (finding 9)
Files: `nova-types` (`ChatTurn`), `nova-store/src/chats.rs` (+ tests), `nova-brain` (`turn.rs`, `task_list.rs`), `nova-ffi`, Kotlin `ChatTurn.kt`, `PhoneBrain.kt`, `AppGraph.kt`, `ChatPersistence.kt`, chat view model / store mapping, `ChatMemory.kt`, tests.

1. `ChatTurn` gets `tainted: bool` and `from_file: bool`. Kotlin `ChatTurn` mirrors them (defaults false).
2. `messages` table: add `tainted INTEGER NOT NULL DEFAULT 0`. Chats schema version +1 with a migration that adds the column and sets `tainted = 1` for every existing non-user row (today every reopened reply counts as tainted, so this keeps old chats as safe as now). Store test for the migration and the round trip.
3. Rust turn: `tainted` at start = `initial_tainted || unsummarised.any(!from_user && (tainted || from_file))`; `holds_attachment = history.any(!from_user && from_file)`. At the end, instead of remembering a hash, emit a new `TurnEvent::ReplyTainted` (before `Done` / the final event) when the turn was tainted and the visible reply is not empty. Task-list `sub_history` lines set `tainted: list_tainted` directly. Delete `TaintStore`, `reply_hash`, `MAX_TAINTED_REPLIES`, `remember_*_reply`, `is_*_reply`, their FFI exports; `should_skip_summary` → summary skips turns with `tainted || from_file` or `NOT_MODEL_OUTPUT` text.
4. Kotlin: on `ReplyTainted` mark the current agent reply tainted and save it; attachment replies are saved with `fromFile` as today. History passed to the brain carries both flags. Delete `rememberReopened` plumbing (`AgentEngine`, `ChatPersistence:81`, `AppGraph:205-206,233`) and `PhoneBrain.rememberTaintedReply/rememberAttachmentReply`.
5. Tests: a reopened chat whose replies are not tainted → "turn the torch on please" via the model runs flashlight without asking; a reply saved tainted → next action asks; existing taint tests pass.

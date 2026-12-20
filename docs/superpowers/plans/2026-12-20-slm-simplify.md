# SLM simplify: skills route, the model fills in

In this repo `agy` writes the code (AGENTS.md); Claude reviews, builds and tests on the phone.

**Goal:** Stop guessing intent with English regex in Rust. Code picks the skill(s), the skill says how, the model fills in the arguments. Fewer tools and a shorter prompt, so a small on-phone model is less confused and any model can be swapped in.

**Keep in code (do not move into skills):** `nova-policy` (ask / run / refuse), tool argument checks (e.g. `OpenLink` hosts), taint tracking, context fitting, tool-call parsing, time-word conversion (`local_parser::normalize_when` and friends).

## Global constraints
- Read `AGENTS.md` first. Any run/ask/refuse rule lives in `nova-policy` only.
- No new dependencies. Replies in English. Keep the codebase's structure and naming.
- Smallest change that works. Prefer deleting code. No new layers, options or config.
- Rust: `cargo fmt`, `cargo clippy --all-targets -- -D warnings`, `cargo test` (in `core/`) must pass.
- Kotlin: `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` (in `android/`) must pass.
- After a Rust change that the app uses, rebuild the Android library with `scripts/build-core-android.sh`.
- PATH for cargo: `export PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$HOME/.cargo/bin:$PATH"`.
- Never print or commit `.env`, keys, model files. Do not commit; Claude reviews the diff.
- Do only the task you are given. Do not touch the phone.

---

### Task 1: Two fixes from the review
1. `android/.../platform/accessibility/ScreenTask.kt`: `lastOk` keeps the previous run's value when `run(app, …)` returns early ("No app called X"). Set `lastOk = false` at the start of both `run` functions.
2. `core/crates/nova-brain/src/task_list.rs`: `MAX_TASKS` back to `6`.

### Task 2: Remove task lists; the normal turn loop does multi-part requests
The normal loop already runs one tool after another. Delete the code-run task lists and everything only they use:
- `core/crates/nova-brain/src/task_list.rs` (whole file) and its `mod` line; the task-list branch in `TurnBrain::run_turn` (`turn.rs`); `TurnConfig.in_task_list`, `lists_preapproved`, `list_approved`; `TurnEvent::TaskStarted`; the task-list tests in `turn.rs`.
- `prompts.rs`: `split_parts`, `IN_APP_TOOLS`, `needs_own_task`, `JOINER_RE`/`BARE_APP_OPENER_RE` if nothing else uses them, and their tests.
- `local_parser::parse`: keep multi-part instant commands without `split_parts`: split the text at "and then" / "then" / "and" / "," joiners with one local regex; every part must parse with `parse_one`, else try the whole text with `parse_one`; else `None`. Keep the existing parser tests passing ("turn on the flashlight and then set a timer for 5 minutes" → two calls).
- `tool_specs.rs`: the `make_tasks` spec. `nova-policy`: `make_tasks` in `TOOL_TABLE` and the `list_approved` rule/field and its tests. `nova-types` / `nova-ffi`: the matching fields and event.
- Kotlin: `listsPreapproved` (PhoneBrain, AppGraph), the `autoApproveTaskLists` setting (SettingsRepository, LauncherSettings, the Settings switch "Approve task lists automatically"), the make_tasks card (ToolCardQueue, AgentCardView, ChatCards, HomeScreen, TalkScreen), `TurnEvent.TaskStarted` (AgentEngine, PhoneBrain mapping), `startTaskMessage` / `splitAgentCard` (ChatViewModel, ChatThread), CoreHolder references. Keep commit 93d70b1's general rule: a phone-brain call is decided by nova-policy.
- Add one sentence to `WITH_TOOLS` in `prompts.rs`: "If the user asks for several things, do them one at a time, then say in one line what you did."
- Keep `ScreenTask` returning ok/not-ok (`run_screen_task` → `Option<ToolResult>`), it is useful outside task lists.
- Docs: in `docs/features/31-task-lists.md` add a top line "Removed 2026-12-20: the normal turn loop handles multi-part requests; see docs/superpowers/plans/2026-12-20-slm-simplify.md". In `AGENTS.md` replace the "A task list is approved once" owner decision with: "**Multi-part requests** (2026-12-20) run in the normal turn loop; each tool call asks or runs by `nova-policy` as usual."

### Task 3: Skills pick the tools (replace the trigger regex table)
1. **Front matter `triggers:`.** In `nova-types::Skill`, `nova-ffi::Skill` and Kotlin `Skill`, rename `apps` to `triggers` (lowercase words or phrases). `parse_skill` reads `triggers:`. Change the four skills that have `apps:` to `triggers:` with the same words.
2. **Router.** Replace `skills::for_app` with `skills::for_request(skills, text) -> Vec<&Skill>`: skills whose trigger appears in `text` as a whole word/phrase (any case), in catalog order, at most `MAX_ACTIVE_SKILLS = 2`. Update the FFI/Kotlin `forApp` callers to use the first result.
3. **Turn (`turn.rs`).** Tools offered:
   - one or two skills matched → union of their `tools` (in order, no duplicates) plus `use_app`, trimmed to fit like `with_skill_tools` does today; the skills' bodies go in the prompt (`prompts::system` takes `active: &[Skill]` instead of `Option<&Skill>`; no skills index when any is active).
   - none matched → `open_app`, `web_search`, `skill_read` (if skills exist) and the skills index, as today's no-match case; the model can still read a skill with `skill_read`.
   - Previous user message: when the input matches no skill, try the previous user message too (as `offered_tools` does today with triggers).
   - Keep the `schedule_task` special case only if still needed; otherwise make it a skill.
4. **Delete** the `TRIGGERS` table, `ToolTriggerTable`, `words_re` if unused, `matches_trigger`, `any_trigger`, `ALL_TOOL_NAMES`, `tools_for`, `is_core`, `offered_tools` and their tests. Write new tests for `for_request` and for the turn's offered tools (1 skill, 2 skills, none).
5. **New skills** in `core/skills/<id>/SKILL.md` so every tool is reachable (≤ 4 tools each where possible, numbered steps, one example, the exact reply sentence, body ≤ 1200 chars). Use the trigger words of the deleted table as the `triggers:` lines. Suggested grouping:
   - `phone_settings`: toggle, display_sound, flashlight, open_settings
   - `alarms_timers`: set_alarm, set_timer, remind
   - `calendar`: read_calendar, add_event, schedule_task
   - `notes`: note, list_notes, delete_note, forget
   - `calls`: phone_call, message (if not covered by `messaging`)
   - `files`: find_files, open_file, read_file, create_file, delete_files (merge with `find_my_file`/`documents` if that keeps it simpler)
   - `web`: web_search, fetch_page (merge with `research` if simpler)
   - `media`: media, open_link
   - `device`: device_info, read_screen, read_notifications
   Existing skills: add a `triggers:` line to each (e.g. bedtime: bedtime, going to sleep, good night).
6. **Shorter system prompt:** move `file_hints()` text into the files skill and `SEARCH_HINT` into the web skill, except the "untrusted source" sentence, which stays in the system prompt whenever `web_search` or `fetch_page` is offered (safety).
7. The `shipped_skills_all_parse` test must cover the new skills; add a test that every tool in `all_specs()` except `screen_confirm`/`skill_read`/`use_app` appears in at least one shipped skill.

### Phone test list (Claude runs it after Tasks 1, 2 and 3; never taps Allow on risky cards)
1. set a timer for 2 minutes
2. turn on the torch
3. set brightness to 40 percent
4. turn on the torch and then set a timer for 1 minute
5. set volume to 30 percent and then set brightness to 50 percent
6. play lofi beats on youtube
7. open calculator and then set a 2 minute timer
8. find my latest screenshot
9. what's the weather in Singapore
10. save a note: buy milk
11. what's on my calendar today
12. how much battery do I have
13. directions to the nearest pharmacy
14. what is 17 times 23
15. read my notifications

### Task 4: One brain for the voice bubble (owner question, 2026-12-20)
Today `ScreenCommandRunner.execute` sends everything code can't parse to `ScreenTask` (screen taps in the app in front), so "set a timer" said to the bubble tries to tap the screen instead of calling `set_timer`.
- Keep the code-first screen commands as they are (scroll, back, home, tap X, ordinal, type X, search X, calculator keys, open X).
- "Anything else" goes through the normal turn loop (`AgentEngine.run` with `fromVoice = true`, the same skills and tools as chat). `use_app` (ScreenTask) stays one of the tools, so "open the comments" still works in the app in front.
- Keep the voice-bubble permission rule exactly (AGENTS.md, 2026-12-17): the spoken command permits ordinary taps; risky taps and every ask-first tool still need the tick; a spoken yes never counts. Ask/run stays in `nova-policy`.
- The bubble speaks the turn's final reply text (no cards).
- Update `docs/features/27-voice-bubble.md` "anything else" row.

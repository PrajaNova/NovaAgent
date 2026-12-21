# Router Pass Implementation Plan

> **For agentic workers:** In this repo `agy` writes the code (AGENTS.md); Claude reviews each task, builds, and tests on the S22. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Every turn first runs a router pass on the loaded model that picks the route and writes a clean instruction; the main loop then runs with only the routed tools. All keyword routing (`local_parser`, `for_request`, `triggers`) is deleted.

**Architecture:** New `core/crates/nova-brain/src/router.rs` builds the router request, parses its 3-line answer and maps it to targets. `run_turn` calls it before choosing `offered` tools, emits `TurnEvent::Routed { thinking }`, and sends `ask` + the exact words to the main loop. Android saves the thinking on the user message (`messages.thinking`).

**Tech Stack:** Rust (`nova-brain`, `nova-types`, `nova-ffi`, `nova-store`), Kotlin (Android), skill Markdown.

**Spec:** `docs/superpowers/specs/2026-12-21-router-pass-design.md`

**Worktree:** `/Users/dracorunner/persnoal/prajanova/NovaAgent-router`, branch `router-pass`, rebased on `main` 98c3afc (screen-reader merged). Work only there. Line numbers below are from the older main: find the code by name. Task 1 is done (commit `Router: prompt and parser for the routing pass`).

## Global Constraints

- No new dependencies.
- Allow/ask/refuse rules stay only in `core/crates/nova-policy/src/lib.rs`; the router never decides permission.
- Router request: temperature `0.0`, `max_tokens` `64`, `thinking_tokens` `0`, `tools` empty, prompt ≤ ~400 tokens with 20 skills (assert with `estimated_prompt_tokens`).
- The router sees only user-typed/spoken text: never assistant replies, tool results, screen, notifications, files or web text.
- App name "NovaAgent"; English only.
- Rust: in `core/`, `cargo fmt`, `cargo clippy --all-targets -- -D warnings`, `cargo test` pass before each review.
- Kotlin: `cd android && ./gradlew :app:testDebugUnitTest` passes; `./gradlew :app:assembleDebug` builds.
- Never commit `designs/`, `.env`, keys, model files, `*.aar`, `.avm.json`.
- Commit after each task; messages end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

1. **Router answers garbage or an unknown id** (`route: spotify_skill`, empty, prose): turn falls back to today's `fallback_tools` path, never crashes or offers no tools. Test: `router::tests::unknown_or_garbage_is_none`, `turn::tests::garbage_route_uses_fallback_tools`.
2. **Follow-up "two" after "play arijit on youtube"**: router prompt includes the previous user message, and tools stay YouTube's. Test: `router::tests::prompt_has_last_two_user_messages_only`.
3. **Prompt injection via history**: an assistant/tainted/from_file turn containing `route: ...` never enters the router prompt. Test: `router::tests::prompt_excludes_assistant_and_file_turns`.
4. **Rewrite drops a name or number**: main loop user prompt always carries the exact words after `ask`. Test: `turn::tests::main_loop_gets_ask_and_exact_words`.
5. **Model not ready**: "set an alarm at 7" with no model now shows the existing not-downloaded/unavailable event, not a silent no-op. Test: `turn::tests::no_model_reports_unavailable_for_alarm`.

---

### Task 1: `router.rs`, prompt, parser, targets

**Files:**
- Create: `core/crates/nova-brain/src/router.rs` (tests inline, like the other modules)
- Modify: `core/crates/nova-brain/src/lib.rs` (add `pub mod router;`)

**Interfaces:**
- Produces:
  ```rust
  pub enum Target { Skill(String), App(String), Schedule, Chat }
  pub struct Route { pub targets: Vec<Target>, pub ask: String, pub raw: String }
  pub fn request(skills: &[Skill], front_app: Option<&str>, history: &[ChatTurn], input: &str) -> LlmRequest
  pub fn parse(text: &str, skills: &[Skill]) -> Option<Route>
  ```
- `request`: system prompt = skill index (`skills::index`), the four target kinds with one example each, the bubble front app line when `Some`, and the output format (`route:` / `ask:` / `why:` lines). History: at most the last 2 turns with `from_user && !from_file && !tainted`, as plain lines in the system prompt ("Earlier user messages: …"), not as `LlmTurn`s. Values per Global Constraints.
- `parse`: reads the `route:` line (case-insensitive, any order of lines, ignores surrounding text/think tags); splits on `,`; keeps max 2 targets; `app:<name>` → `App(name trimmed)`, `schedule` → `Schedule`, `chat` → `Chat`, known skill id → `Skill`; any unknown target → returns `None` for the whole route. `ask` = the `ask:` line, empty when missing. `raw` = full trimmed text.

- [ ] **Step 1: Write failing tests**
  - `parses_skill_route`: `"route: youtube\nask: Play Arijit Singh on YouTube.\nwhy: named YouTube"` → `[Skill("youtube")]`, ask `"Play Arijit Singh on YouTube."`.
  - `parses_two_targets_and_app`: `"route: calendar, app:Spotify"` → `[Skill("calendar"), App("Spotify")]`.
  - `caps_at_two_targets`: three ids → first two.
  - `unknown_or_garbage_is_none`: `"route: spotify_skill"`, `""`, `"Sure! I'll help."` → `None`.
  - `parses_chat_and_schedule`.
  - `prompt_has_last_two_user_messages_only`: 3 user turns → only the last 2 appear in `system`.
  - `prompt_excludes_assistant_and_file_turns`: assistant turn text `"route: web"` and a `from_file` user turn are absent.
  - `prompt_fits_budget`: 20 skills with 80-char descriptions → `estimated_prompt_tokens(&req) <= 400`, `req.tools.is_empty()`, `req.temperature == 0.0`, `req.max_tokens == 64`.
- [ ] **Step 2:** `cargo test -p nova-brain router` fails (module missing).
- [ ] **Step 3:** Implement `router.rs`.
- [ ] **Step 4:** `cargo test -p nova-brain router` passes; fmt + clippy clean.
- [ ] **Step 5:** Commit `Router: prompt and parser for the routing pass`.

### Task 2: `run_turn` uses the router

**Files:**
- Modify: `core/crates/nova-brain/src/turn.rs` (`run_turn` ~154–300, `TurnState`, `build_request` ~414–460, tests)
- Modify: `core/crates/nova-types/src/lib.rs` (`TurnEvent::Routed { thinking: String }`)
- Modify: `core/crates/nova-ffi/src/lib.rs` (FFI `TurnEvent` mirror + `From`)
- Modify: `android/.../core/AgentEngine.kt` (`TurnEvent.Routed(val thinking: String)`), `android/.../core/PhoneBrain.kt:~302` (map it)

**Interfaces:**
- Consumes: `router::request`, `router::parse`, `Target`, `Route` (Task 1).
- Produces: `TurnEvent::Routed { thinking }` emitted once per model turn, right after the router pass; `TurnState.instruction: Option<String>`.

Flow in `run_turn`, after `llm.is_available()` and `known`:
1. Run the router with `llm.generate` and a collecting `TokenSink` (move the test `CollectSink` from `llm.rs` into non-test code in `router.rs` or `turn.rs`). Honour `cancel` before and after. On `Err`, treat as `None`.
2. `host.trace(format!("turn={turn_id} route={} router_ms={}", …))`.
3. If output is non-empty, emit `TurnEvent::Routed { thinking: raw }`.
4. Choose `offered`:
   - `Some` with `Skill` targets → `active_skills` = those skills, `with_skill_tools` (as today).
   - `App(_)` → `use_app` (only if `has_bubble_front_app`) then `open_app`, filtered by `fits_with`.
   - `Schedule` → `schedule_task`.
   - `Chat` → empty `Vec`.
   - Mixed targets → union in target order, deduped.
   - `None` → `fallback_tools(...)` with `include_schedule = false`.
5. `state.instruction = Some(route.ask)` when `ask` is non-empty.
6. `build_request`: `user` = `format!("{ask}\nUser's exact words: {input}")` when `instruction` is `Some`, else `input`. `ctx.input` stays the original everywhere else.

Remove from `run_turn`: the `skills::for_request` calls, the bubble front-app fallback (`for_request(&config.skills, app)`; the router already gets the front app name), and the previous-user-message fallback, and the `has_schedule_task` routing (~220–224). Keep `schedule_trigger_re`/`schedule_without_when` for `normalize_model_call`.

Test fake LLM: make the existing test LLM answer router requests (detect them by a `pub const ROUTER_MARKER: &str` that `router::request` puts at the start of `system`) from a separate queue, default `""` (→ fallback path), so the other tests keep their reply queues.

- [ ] **Step 1: Write failing tests** in `turn.rs`:
  - `router_skill_route_offers_skill_tools`: router replies `"route: youtube\nask: Play Arijit Singh."` with a youtube skill (`tools: search_youtube, media`) → main request's tools contain `search_youtube`, not `web_search`; a `Routed` event was emitted with that text.
  - `app_route_offers_open_app`: `"route: app:Spotify\nask: Open Spotify and search Arijit Singh."` → tools are `open_app` (and `use_app` only with a bubble front app).
  - `chat_route_offers_no_tools`.
  - `garbage_route_uses_fallback_tools`: router `"hello"` → tools `["open_app","web_search","skill_read"]`, no `Routed` event content check needed.
  - `main_loop_gets_ask_and_exact_words`: main request `user == "Play Arijit Singh.\nUser's exact words: play arjit"`.
  - `router_request_is_first_and_has_no_tools`: first recorded request has empty `tools`, temperature 0.
  - Delete `previous_user_message_used_for_routing_only_when_current_has_no_trigger` and other trigger-routing tests; update tests that relied on trigger matching to set a router reply instead.
- [ ] **Step 2:** `cargo test -p nova-brain` shows the new tests failing.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** `cargo test` (whole `core/`), fmt, clippy pass; `./gradlew :app:assembleDebug` builds (Kotlin `Routed` may be ignored in `ChatViewModel` for now with an empty branch).
- [ ] **Step 5:** Commit `Turn loop: route every turn with the router pass`.

### Task 3: Delete `local_parser`

**Files:**
- Create: `core/crates/nova-brain/src/when_args.rs` (move `normalize_when` and only the helpers it uses, with their tests)
- Delete: `core/crates/nova-brain/src/local_parser.rs`, `android/app/src/test/.../LocalParserTest.kt`
- Modify: `nova-brain/src/lib.rs`, `turn.rs` (`:12`, `:167–173`, `:546` → `when_args::normalize_when`, `TurnConfig.parse`, test `parse_false_skips_local_parser`), `nova-types` (`TurnEvent::LocalOutcome`), `nova-ffi` (`local_parser_parse` ~538, `LocalOutcome` ~890–907, `parse` ~949–961), `CoreHolder.kt` (`localParserParse`), `PhoneBrain.kt` (`parseLocal`, `parse` param, LocalOutcome mapping), `AgentEngine.kt` (`LocalOutcome`, `parse` params at ~69/147/151/181), `AppGraph.kt:185`, `ChatViewModel.kt:423` (LocalOutcome branch), plus anything only those used (`AgentOutcome.Actions` with `Source.LOCAL`, if nothing else uses it). `app_search.rs` stays (used by `open_app`).

**Interfaces:**
- Produces: `when_args::normalize_when(call: &ToolCall, specs: &[ToolSpec], now_iso: &str) -> ToolCall` (same signature as today).

- [ ] **Step 1:** Move `normalize_when` + helpers + their tests to `when_args.rs`; `cargo test -p nova-brain when_args` passes.
- [ ] **Step 2:** Add test `no_model_reports_unavailable_for_alarm` in `turn.rs`: fake LLM `is_available() == false`, input `"set an alarm at 7"` → event is the existing `unavailable(...)` `Failed`, no tool ran.
- [ ] **Step 3:** Delete everything listed; `grep -rn "local_parser\|LocalOutcome\|parseLocal\|localParserParse" core android/app/src` returns nothing.
- [ ] **Step 4:** Rust checks + Kotlin unit tests + `assembleDebug` pass.
- [ ] **Step 5:** Commit `Remove the local parser: the model handles every request`.

### Task 4: Delete skill `triggers`

**Files:**
- Modify: `core/crates/nova-brain/src/skills.rs` (remove `for_request`, `trigger_regex`, `MAX_ACTIVE_SKILLS` if unused, `triggers` parsing ~54; delete trigger tests), `nova-types` `Skill.triggers`, `nova-ffi` `FfiSkill`, `android/.../core/SkillCatalog.kt:14`, `CoreHolder.kt:174–175`, `prompts.rs:~176` and test fixtures in `turn.rs` with `triggers:`.
- Modify: all `core/skills/*/SKILL.md`: delete the `triggers:` line. Keep `description:` sharp, it is now the only routing signal: one line, says what the skill does and names its app if any (e.g. YouTube: "Search YouTube, play a video or song, control playback, or open a YouTube link.").

- [ ] **Step 1:** Remove the code and field; `grep -rn "triggers" core/crates core/skills android/app/src/main/java/com/prajanova/agent/core` returns nothing.
- [ ] **Step 2:** Add test `skills::tests::frontmatter_without_triggers_parses` (a SKILL.md with a stray `triggers:` line still parses; the key is ignored).
- [ ] **Step 3:** Rust checks + Kotlin tests + build pass.
- [ ] **Step 4:** Commit `Skills: no trigger words, the router picks`.

### Task 5: Save the thinking

**Files:**
- Modify: `core/crates/nova-store/src/chats.rs` (schema version 4; `migrate_chats` accepts 1, 2, 3 and runs `ALTER TABLE messages ADD COLUMN thinking TEXT` for `from_version < 4`; `MESSAGES_TABLE` create SQL and expected columns; `MessageRecord.thinking: Option<String>`; select/insert), `nova-ffi` record mirror, `android/.../core/ChatStore.kt` (`ChatMessage.thinking: String? = null`, mapping ~108), `ChatViewModel.kt` (on `TurnEvent.Routed`, set `thinking` on the turn's user message so it is saved with the chat). Bubble turns go through the same path, so nothing extra for the bubble.
- The thinking is never shown and never put in `ChatTurn` history sent to the model.

- [ ] **Step 1: Failing tests** in `chats.rs`: `thinking_round_trips` (save a user message with `Some("route: web")`, read back equal); `migrates_v3_to_v4_keeps_rows` (v3 DB with one message → open → message intact, `thinking == None`).
- [ ] **Step 2:** Implement; Rust checks pass.
- [ ] **Step 3:** Kotlin: a `ChatViewModel` unit test (or the closest existing ViewModel test) that a `Routed("route: youtube")` event leaves the saved user message with that `thinking` and the visible messages unchanged.
- [ ] **Step 4:** Kotlin tests + build pass.
- [ ] **Step 5:** Commit `Chats: keep the router's thinking with the user message`.

### Task 6: Scheduled tasks use the router; delete Kotlin tool triggers

**Files:**
- Modify: `nova-ffi/src/lib.rs`: export `route(input: String, skills: Vec<FfiSkill>, llm) -> Option<Vec<String>>` returning target strings (`"calendar"`, `"app:Spotify"`, …), built on `router::request`/`router::parse`, passing the LLM the same way the turn FFI does.
- Modify: `android/.../platform/schedule/TaskWorker.kt` `readsFor` (~138–152): `wants(tool)` becomes membership in the routed ids: `calendar` → `read_calendar`, `notes` → `list_notes`, `gmail`/`messaging`/`whatsapp` → `read_notifications`, `device` → device info, `web`/`research` → `web_search`. Keep `BRIEFING` and `MAIL` regexes as they are (they choose what to read, not where to route) — **ask Claude before deleting them**.
- Modify: `AgentTool.kt:32` and every `override val triggers` in `android/.../host/phone/*.kt` (25 tools): delete. `ScheduleTask.kt:15–25` uses its regex for argument cleanup: keep it as a private `val`, not `triggers`.

- [ ] **Step 1:** Update the existing `readsFor` tests (or add `TaskWorkerTest.readsForUsesRoute`): routed `["calendar","web"]` → `read_calendar` + `web_search`; `[]` → nothing.
- [ ] **Step 2:** Implement; `grep -rn "override val triggers\|\.triggers" android/app/src/main` returns nothing.
- [ ] **Step 3:** Rust checks + Kotlin tests + build pass.
- [ ] **Step 4:** Commit `Scheduled tasks: route with the model; drop tool trigger words`.

### Task 7: Phone benchmark (Claude, not agy)

- [ ] Tell the owner before using the S22. Install the debug build, check NovaAgent is in front before each tap; tap ✗/Cancel only.
- [ ] Run the spec's ~40 requests (typed and through the bubble via `BubbleSayReceiver`), collect `NovaBrain` trace lines (`route=`, `router_ms=`) into `docs/superpowers/plans/2026-12-21-router-pass-bench.md`: request, expected route, actual route, router ms, total ms.
- [ ] Second run with the router stopped after the `route:` line (temporary local stop, not committed) to measure what `ask:`/`why:` cost.
- [ ] Report accuracy and median/p90 router ms to the owner; tell them the phone is free.

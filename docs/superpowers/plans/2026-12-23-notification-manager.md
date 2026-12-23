# Notification Manager Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. In this repo `agy` writes the code from a brief; Claude reviews, builds and tests on the phone (AGENTS.md).

**Goal:** One `notifications` tool (`summary`, `read`, `suggest`, `reply`) whose code does the grouping so the small model only reads out or writes a few lines.

**Architecture:** Grouping and the suggest context are pure Rust in `nova-brain/src/notices.rs`, exposed through `nova-ffi` like `app_search_filter`. The Android tool in `host/apptools/notifications/` reads the in-memory `NoticeStore`, calls the core, and returns text. The turn loop says `summary`/`read`/`reply` results straight to the user (like `youtube`); `suggest` goes back to the model to write 2–3 options.

**Tech Stack:** Rust (nova-brain, nova-types, nova-ffi, nova-policy), UniFFI, Kotlin/Android.

**Spec:** `docs/superpowers/specs/2026-12-23-notification-manager-design.md`

## Global Constraints
- No new dependencies.
- No `nova-policy` rule changes; only table entries for the new keys with the classes of the tools they replace.
- `cargo fmt`, `cargo clippy -D warnings`, `cargo test` pass from the repo root before review.
- Replies in English. App is "NovaAgent" in any user text.
- `NovaNotificationListener` stays at `platform/notifications/` (moving the class changes its component name and the user would lose notification access).
- Phone: deny every reply card; silent requests only 22:00–08:00.

## Review Focus
- Same name in two apps (Mom on WhatsApp and Mom on Messages): summary counts them under each app, `suggest`/`reply` by person pick the newest repliable one. Test in Task 1 (`summary_same_person_two_apps`) and Task 3 (`reply_by_person_picks_newest_repliable`).
- More than 5 apps: summary folds the rest into one line, never more than 5 lines plus the header. Task 1 `summary_caps_at_five_lines`.
- `reply` with no text must never show a card or send. Task 3 `reply_without_text_asks_and_does_not_send`.
- `reply` to a notification that can't be replied to (e.g. Gmail): clear text, no card. Task 3 `reply_cannot_reply`.
- "send 2" in the next turn: recall must keep `notifications` available after a `suggest`. Task 2 `recall_keeps_notifications_after_suggest`.

---

### Task 1: Grouping and suggest context in Rust

**Files:**
- Modify: `packages/nova-types/src/lib.rs` (add `NoticeItem`)
- Create: `packages/nova-brain/src/notices.rs` (+ `pub mod notices;` in `lib.rs`)
- Modify: `packages/nova-ffi/src/lib.rs` (record + two `Core` methods)

**Interfaces:**
- Produces: `nova_types::NoticeItem { id: u32, app: String, title: String, text: String, posted_ms: i64, can_reply: bool }`
- Produces: `nova_brain::notices::summary(items: &[NoticeItem]) -> String` (items newest first)
- Produces: `nova_brain::notices::suggest_context(items: &[NoticeItem], target_id: u32) -> Option<String>` (None if id absent)
- Produces FFI: `Core.notices_summary(items: Vec<NoticeItem>) -> String`, `Core.notices_suggest_context(items: Vec<NoticeItem>, target_id: u32) -> Option<String>`; Kotlin names `noticesSummary`, `noticesSuggestContext`.

Summary format (exact):
- Empty: `No new notifications.`
- Header `N new notifications:` then one line per app, ordered by its newest notification.
- App with any repliable notification: `WhatsApp 3: Mom 2, Ravi 1` (people by newest first). Otherwise `Gmail 3`.
- At most 5 app lines; if more, the 5th line is `M more from K other apps`.

Suggest context (exact shape): the target's app and title, then up to the last 5 texts from the same app+title, oldest first, then the instruction:
```
Chat: Mom (WhatsApp), reply id 12
- are you free?
- call me when free
Write 3 short replies the user could send, numbered 1 to 3, each under 12 words. Do not send anything.
```

- [ ] **Step 1: Write failing tests in `notices.rs`:** `summary_empty` (== `"No new notifications."`), `summary_groups_people_first` (3 WhatsApp from Mom×2/Ravi×1 + 3 Gmail → `"6 new notifications:\nWhatsApp 3: Mom 2, Ravi 1\nGmail 3"`), `summary_same_person_two_apps` (Mom on WhatsApp and Messages → both lines show `Mom 1`), `summary_caps_at_five_lines` (7 apps → 6 lines total, last `"... more from 3 other apps"`), `suggest_context_last_five_oldest_first` (7 Mom texts → only the 5 newest, oldest first, ends with the instruction), `suggest_context_unknown_id_is_none`.
- [ ] **Step 2:** `cargo test -p nova-brain notices` → FAIL (not defined).
- [ ] **Step 3:** Implement the two functions and the FFI record/methods (`From<NoticeItem>` like `AppSearchItem`).
- [ ] **Step 4:** `cargo test -p nova-brain notices` → PASS; `cargo build -p nova-ffi` ok.
- [ ] **Step 5:** Commit `Core: notification summary and suggest context`.

### Task 2: Tool spec, policy keys, search and turn loop

**Files:**
- Modify: `packages/nova-brain/src/tool_specs.rs`, `packages/nova-policy/src/lib.rs`, `packages/nova-brain/src/search_tools.rs`, `packages/nova-brain/src/turn/recall.rs`, `packages/nova-brain/src/turn/tools.rs`, `packages/nova-brain/src/turn/mod.rs` (tests), `packages/nova-brain/tests/round2_fixtures.rs`

**Interfaces:**
- Produces spec `notifications`: description `"Notifications from all apps: summary for what's new or missed, read the full text, suggest replies for a chat, or reply. Put the person or app the user said in who."`; params `action` enum `["summary","read","suggest","reply"]` (required), `who` str ("Person or app the user said, e.g. Mom or WhatsApp", optional), `id` int ("Notification id from read or suggest", optional), `text` str ("The exact reply words. Leave empty if the user has not said them", optional), `limit` int ("How many, 1-10", optional).
- Removes specs `read_notifications`, `reply_notification`; `whatsapp` action enum loses `unread` (description loses "or list unread chats (new messages)").

- [ ] **Step 1: Failing tests:**
  - nova-policy: `notifications_actions_classes`: `classify_tool(policy_key("notifications", Some(a)))` is `ReadsUserData` for summary/read/suggest, `Outward` for reply; `policy_key("notifications", None)` asks. Remove asserts on the old names; `whatsapp.unread` gone.
  - search_tools: `"missed"`, `"notifications"`, `"suggest a reply"`, `"inbox"` return `notifications`; remove the `hide_notifications` rule and its tests (no longer two notification tools to hide).
  - recall: `recall_keeps_notifications_after_suggest`: an exchange with tool `notifications` → `recall_tools` returns `&["notifications"]`; `is_whatsapp_call` true for `notifications` with `who` containing whatsapp or result mentioning WhatsApp.
  - turn/mod.rs: `notifications_summary_is_said_directly` (ScriptedLlm calls `notifications {"action":"summary"}`; the turn's final text equals the tool result; no second model call), same for `read` and `reply` (also when the result is an error); `notifications_suggest_goes_back_to_model` (second scripted model output becomes the reply).
- [ ] **Step 2:** `cargo test` → those FAIL.
- [ ] **Step 3:** Implement: spec; `ACTION_TOOLS` adds `"notifications"`; TOOL_TABLE `notifications` Outward, `.summary/.read/.suggest` ReadsUserData, `.reply` Outward, old rows removed; KEYWORDS `("notifications", &["alerts","missed","unread","inbox","suggest"])`; `RECALL_TOOLS`/`recall_tools` use `"notifications"`; in `tools.rs` next to the `youtube` branch, for `notifications` with action summary/read/reply push the replay pair and `state.say(r.text)` + Done; suggest falls through. Update round2 fixture `expected_tool` to `notifications`. Drop `"unread"` from the whatsapp replay list.
- [ ] **Step 4:** `cargo fmt && cargo clippy --all-targets -- -D warnings && cargo test` → all PASS.
- [ ] **Step 5:** Commit `Core: one notifications tool`.

### Task 3: Android `notifications` tool in one folder

**Files:**
- Move: `host/phone/Notices.kt` → `host/apptools/notifications/Notices.kt` (package `...host.apptools.notifications`; fix imports in `AppGraph.kt`, `SettingsUi.kt`, `NovaNotificationListener.kt`, `ToolExecutor.kt`, tests)
- Create: `host/apptools/notifications/NotificationsTool.kt`
- Delete: `host/phone/NoticeTools.kt` (keep `describeNotices`, moved into the new file)
- Modify: `host/phone/AllTools.kt` (replace `ReadNotifications, ReplyNotification` with `NotificationsTool`), `host/apptools/whatsapp/WhatsAppTool.kt` (drop `unread`), `host/phone/ToolExecutor.kt` `ToolTexts` (drop `WHATSAPP_UNREAD*`, `whatsappUnread`; add texts below), `core/CoreHolder.kt` (`noticesSummary(List<NoticeView>)`, `noticesSuggestContext(List<NoticeView>, Int)`), `docs/features/notifications.md` (Built section)
- Test: `app/src/test/.../host/apptools/notifications/NotificationsToolTest.kt`; remove unread cases from `WhatsAppToolTest.kt` and notice cases from `PhoneToolsExecutorTest.kt` that moved.

**Interfaces:**
- Consumes: Task 1 FFI methods; Task 2 spec name `notifications` and args `action, who, id, text, limit`.
- Produces: `object NotificationsTool : AgentTool` with `spec = CoreHolder.spec("notifications")`.

Behaviour:
- Any action without notification access → `Unavailable(NEED_NOTIFICATION_ACCESS, NOTIFICATION_ACCESS_PERMISSION)`.
- `summary`: `who` filters by app; items = `notices.recent(who, 50)` → `CoreHolder.noticesSummary`.
- `read`: `who` matches app or title (contains, ignore case); limit default 5, max 10; `describeNotices` format unchanged; none → `noNotices(who)`.
- Target for `suggest`/`reply`: `id` if given, else newest `canReply` notice whose app or title contains `who`, else newest `canReply`. None → `ToolTexts.NO_REPLYABLE = "I don't see a message I can reply to."`; found but `!canReply` → existing `cantReply(app)`.
- `suggest`: `Ready` returning `noticesSuggestContext(recent(null, 50), target.id)`.
- `reply` with blank `text` → `Unavailable(ToolTexts.askReplyText(title) = "What should I say to $title?")` (no card, nothing sent). With text → `Ready(replyDesc(n, text))` running `notices.reply` → `replied(n)` / `replyFailed(app)` (existing texts).

- [ ] **Step 1: Failing tests** with a fake `NoticeBoard`: `summary_calls_core_with_recent`, `read_filters_by_person`, `reply_without_text_asks_and_does_not_send` (Unavailable with "What should I say to Mom?", fake `reply` never called), `reply_by_person_picks_newest_repliable`, `reply_cannot_reply` (id of a non-repliable Gmail notice → cantReply), `suggest_unknown_person_says_no_replyable`, `no_access_asks_for_permission`. (Core calls behind an injectable function, as `WhatsAppTool` injects its helpers.)
- [ ] **Step 2:** `./gradlew :app:testDebugUnitTest --tests '*NotificationsToolTest*'` → FAIL. (If `cargo: command not found` exit 127, run with `PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$PATH"` from `apps/android`; `assembleDebug` also needs the Android SDK cmake `~/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin` on PATH.)
- [ ] **Step 3:** Implement as above.
- [ ] **Step 4:** `./gradlew :app:testDebugUnitTest` → PASS; `./gradlew :app:assembleDebug` ok.
- [ ] **Step 5:** Commit `Android: notifications tool replaces read/reply_notification and whatsapp unread`.

### Task 4: Mac test loop and phone check

**Files:**
- Create: `scripts/mac-llama-server.sh` (builds `llama-server` from `~/bench-llamacpp/llama.cpp` with Metal into `~/bench-llamacpp/build-mac` if missing, then runs `llama-server -m ~/bench-llamacpp/models/qwen35-2b-q40.gguf --jinja --host 127.0.0.1 --port 8080 -c 8192`, and runs `adb reverse tcp:8080 tcp:8080`). No model or binary committed.

- [ ] **Step 1:** Run the script; `curl -s 127.0.0.1:8080/v1/models` lists the model.
- [ ] **Step 2:** Tell the owner before using the phone. Install debug build; set hosted model OpenAI-compatible `http://127.0.0.1:8080/v1`.
- [ ] **Step 3:** Typed chat, NovaAgent on screen before each tap: "what did I miss" (names/counts right, ≤5 app lines), "what did Mom say", "suggest something" (2–3 numbered options), "send 2" (card shows option 2's words → **Deny**), "reply for me" (asks "What should I say to …?").
- [ ] **Step 4:** Fix tool texts/spec wording from what failed; repeat Step 3.
- [ ] **Step 5:** Switch hosted model off, repeat Step 3 on the on-device model by voice (silent requests only at night). Tell the owner when done.
- [ ] **Step 6:** Commit `Scripts: Mac llama-server for fast tool tests`.

---

## Part 2: a prompt that only grows

**Spec:** `docs/superpowers/specs/2026-12-23-stable-prompt-full-history-design.md`

### Task 5: Exchange log — every past turn's tool exchange stays in the history

**Files:**
- Modify: `packages/nova-brain/src/turn/mod.rs` (engine field + tests), `packages/nova-brain/src/turn/loop_.rs` (insert on build, log on turn end), `packages/nova-brain/src/turn/recall.rs` (helpers)

**Interfaces:**
- Produces: engine field `exchanges: Mutex<Vec<recall::Remembered>>` (oldest first, at most `MAX_LOGGED_EXCHANGES = 12`).
- Produces: `recall::insert_all(history: &[LlmTurn], log: &[Remembered]) -> Vec<LlmTurn>` — for each entry whose `(user_text, reply_text)` pair is in `history` (searched over the whole history, not only the last `RECALL_SCAN_TURNS`), its `exchange` goes right after that user message. Entries not found are skipped. Deterministic: same history + log → same output.

Behaviour:
- At the end of every turn that completed at least one tool call (and was not a `fake_claim`), push `Remembered { user_text, reply_text, exchange: trim_whatsapp_results(state.exchange), at }`. Then drop entries whose pair is no longer in the unsummarised history, and keep the newest 12.
- When building a turn: `base_turns = insert_all(recent(unsummarised, max_turns), log)`. The existing recall path keeps its flags (`used_recall`, `recall_whatsapp`, `recall_youtube`, hints), but must not insert the same exchange twice (if the recall entry is already in the log, use `base_turns` as is).
- Tools that appear in the inserted exchanges' calls (other than `search_tools`, `get_time`) are made callable for the turn: added to `state.callable` when `found_tools_callable_only()`, else to `state.offered` (today's behaviour for recall `extra`).
- `history.fit` still trims to the window; trimming drops whole turns from the oldest end (exchange together with its user/reply), never a part of an exchange.

- [ ] **Step 1: Failing tests (turn/mod.rs, ScriptedLlm):**
  - `exchange_log_keeps_every_tool_turn`: turn 1 "what did I miss" → `notifications summary`; turn 2 "set a timer for 5 minutes" → `search_tools` + `set_timer`; turn 3 "hi". Turn 3's request history contains turn 1's call and result and turn 2's calls and results, each right after its user message.
  - `prompt_only_grows`: turn 3's history starts with exactly turn 2's request history followed by turn 2's user message, exchange and reply.
  - `logged_tools_stay_callable`: after turn 1 used `notifications`, turn 2's request has `notifications` in `callable_tools` (callable mode forced via `set_found_tools_call_mode_for_test(Some(CallableLazy))`) and `tools` is exactly `["search_tools","get_time"]`.
  - `exchange_log_drops_summarised_turns`: an entry whose user/reply pair is no longer in `unsummarised` is not inserted and is removed.
  - Existing recall tests keep passing (no double insertion).
- [ ] **Step 2:** `cargo test -p nova-brain` → new tests FAIL.
- [ ] **Step 3:** Implement as above.
- [ ] **Step 4:** `cargo fmt && cargo clippy --all-targets -- -D warnings && cargo test` → PASS.
- [ ] **Step 5:** Commit `Core: every tool turn stays in the history`.

### Task 6: Callable mode on, one search rule in the system prompt (after the round-2 gate)

**Files:** `packages/nova-brain/src/turn/tools.rs` (`FOUND_TOOLS_CALL_MODE`), `packages/nova-brain/src/prompts.rs` (rule line), tests that assume `Shown`.

- [ ] Re-run the round-2 gate on current code (`cargo test -q -p nova-brain --test round2_fixtures -- --ignored`, then `NOVA_TEST_GGUF=… cargo test --release -p runtime-llamacpp --features native --test round2_quality -- --ignored --nocapture`); show the owner the totals and failing cases before switching.
- [ ] `FOUND_TOOLS_CALL_MODE = CallableLazy`; system prompt's first sentence: "To use any phone feature, first call search_tools with 1 to 3 keywords: it finds the tool or skill and shows how to call it." (rest unchanged).
- [ ] Update tests that assert found tools land in `tools`; add `found_tool_is_callable_not_listed`.
- [ ] fmt/clippy/test; commit `Core: found tools are callable, the tool list never changes`.
- [ ] Phone: same 4 requests; record `reused`, `prompt_tokens`, `prefill_ms` per round and total time, against the 34 s baseline.

### Task 7: Fewer tools — merge related tools into action tools (owner: "keep as small a list as possible", calls delegated to Claude, 2026-12-23)

39 → 22 tools. Each merged tool takes a required `action` enum and joins `ACTION_TOOLS`; every `tool.action` key keeps the policy class its old tool had (no rule change).

| New tool | actions → old tool |
|---|---|
| `clock` | alarm → set_alarm, timer → set_timer, reminder → remind |
| `calendar` | add → add_event, read → read_calendar |
| `notes` | save → note, list → list_notes, delete → delete_note |
| `files` | find → find_files, read → read_file, open → open_file, create → create_file, delete → delete_files |
| `maps` | show → navigate, routes → compare_routes |
| `web` | search → web_search, read_page → fetch_page |
| `phone_settings` | flashlight → flashlight, brightness/volume → display_sound, toggle → toggle, open_page → open_settings, info → device_info |

Kept as is: open_app, use_app, phone_call, message, send_email, media, forget, schedule_task, notifications, whatsapp, youtube, open_link, search_tools, get_time, skill_read.

Touches: `tool_specs.rs`, `nova-policy` TOOL_TABLE/ACTION_TOOLS (+ tests), `search_tools.rs` KEYWORDS, `packages/skills/*/SKILL.md`, round-2 fixtures, Android tool classes/registry/TaskWorker/tests, docs/features. Done after Task 6 so its effect is measured on its own (round-2 gate + phone).

**Short descriptions (owner, 2026-12-23):** while merging, rewrite every tool and parameter description sent to the model:
- Tool description: one plain sentence, at most ~15 words; for action tools, the actions as a short list, e.g. `Clock: alarm (time of day), timer (countdown), reminder (date and time).`
- Parameter description: at most ~8 words, with one example where it helps (`e.g. 07:30`).
- Keep only rules the model needs to pick and fill the call (e.g. "Put the name the user said in contact."); move explanations to skills or code.
- Measure: total tokens of all definitions before/after (today 4,769 with 39 tools) and the round-2 gate.

**Task 7 design (controller rulings, 2026-12-23):**
- The merge lives in the core. New module `packages/nova-brain/src/merged_tools.rs`: `pub fn to_exec(call: &ToolCall) -> ToolCall` turns a merged call into the old tool's call (old name, old args); any other call comes back unchanged. Unknown/missing action → the call unchanged (the normal unknown-tool / bad-args path handles it).
- **The model sees only merged names** (tool list, callable_tools, search_tools results, skills, exchange log, history). **Everything that asks nova-policy or the host uses `to_exec(call)`**: `decide`/`policy_key`/`taints_turn`/ToolClass checks, `when_args` normalisation, `run_step`, confirm cards, always-allow keys. TOOL_TABLE rows are unchanged, so no rule changes and the Android/Mac hosts are untouched.
- The old specs stay in the core for hosts (`CoreHolder.spec("set_alarm")`, Mac `MacTool`) but are never offered to the model or found by search_tools. `tool_registry` exposes the 22 model tools; the old specs move to a host-only list.
- Arg maps (merged → old):
  - `clock`: alarm {time,text→label} → set_alarm; timer {seconds,text→label} → set_timer; reminder {text,time→at} → remind.
  - `calendar`: add {title,start,end,location} → add_event; read {range} → read_calendar.
  - `notes`: save {text} → note; list → list_notes; delete {id} → delete_note.
  - `files`: find {query,folder,kind,period,date,limit,showing} → find_files; delete {query,folder,kind,period,date} → delete_files; create {name,format→kind,content} → create_file; open {path} → open_file; read {path} → read_file.
  - `maps`: show {destination,mode} → navigate; routes {destination,mode} → compare_routes.
  - `web`: search {query} → web_search; read_page {url} → fetch_page.
  - `phone_settings`: flashlight_on/flashlight_off → flashlight {state on/off}; brightness_up/brightness_down/brightness_set/volume_up/volume_down/volume_set/mute {level,stream} → display_sound {action same}; turn_on/turn_off {setting} → toggle {setting, on true/false}; open_page {page} → open_settings; info → device_info.
- Tests: one `to_exec` test per action; a turn test that a merged call reaches `run_step` as the old call and asks/runs exactly as the old tool did (e.g. phone_settings turn_on → toggle asks; flashlight_on runs); tool_registry count 22; total definition tokens measured and written to the report.
- Update search_tools KEYWORDS, skills (`packages/skills/*/SKILL.md` and any skill→tools lists), prompts that name old tools, round-2 fixtures expected tools/args, docs/features/tools.md.

### Task 8: Calls the grammar can't get wrong (owner, 2026-12-23, after the LFM3 round-2 gate)

LFM3 callable modes: tool 69–71/108 vs 108/108 shown; ~30 of the misses are `skill_read` with invented ids instead of the found tool; the rest are invented `action` values ("battery", "bluetooth", "wifi"; Qwen: flashlight "one").

**Files:** `packages/nova-brain/src/turn/tools.rs` (what is callable after a search), `packages/runtime-llamacpp/shim/nova_chat.cpp` and/or `packages/runtime-llamacpp/src/chat.rs` (grammar from tool schemas), tests in `turn/mod.rs`, `runtime-llamacpp` tests.

1. **Enums are enforced by the grammar.** Every `enum` in a tool's JSON schema (above all `action`) constrains the generated value, for every model template llama.cpp's chat code supports (Qwen3.5 XML, LFM3 XML, Gemma). Find why llama.cpp's tool-call grammar lets free strings through (e.g. XML formats emitting `string` params without the schema's enum) and fix it in our wrapper (`nova_chat`), not in vendored llama.cpp unless unavoidable. Test: a native test (`#[cfg(feature = "native")]`, `NOVA_TEST_GGUF`, ignored like round2_quality) that forces a call to a tool with an enum and checks the value is in the enum over 5 seeds; plus a unit test of any schema/grammar transform without a model.
2. **After a search that found a tool, `skill_read` is not callable in the next round.** It stays callable only when the search found skills and no tool. When it is callable, its `id` is an enum of the skill ids that search returned (in the spec sent with that round), so the grammar refuses invented ids. Applies in every FoundToolsMode. Tests: `search_with_tool_hit_drops_skill_read`, `search_with_only_skill_hit_offers_skill_read_with_found_ids`.
3. fmt/clippy/test; Android unit tests once; commit `Core: grammar keeps actions and skill ids to the listed ones`.
4. Then (controller): regenerate fixtures and run the round-2 gate in shown-3, lazy-3, required-3 for LFM3-1.7B-QAD-Q4_0, Qwen3.5-2B Q4_0 and gemma-4-E2B-it-qat-UD-Q4_K_XL; one table to the owner.

### Task 9: Accept what small models write (owner go-ahead 2026-12-23, after the 3-model gate)

3-model gate (bench2, 020713d): LFM3 lazy tool 101/108 arg 81/108, shown 108/94; Qwen lazy 85/67; Gemma lazy 14 (writes calls as text). LFM3 lazy misses: open_link for "open youtube" (6), flashlight as `phone_settings turn_on setting flashlight`, timer `time:"10"` without seconds, files `name` instead of `query`.

**Files:** `packages/nova-brain/src/merged_tools.rs` (+ validation path in `turn/tools.rs` if needed), `tool_specs.rs` (open_link wording), tests.
- `open_link` description: say it needs a full URL the user gave or a skill built, and that opening an app is `open_app` (≤ ~15 words).
- `phone_settings` `turn_on`/`turn_off` with `setting` "flashlight" or "torch" → `flashlight {state on/off}` (same policy as flashlight_on/off: runs without asking).
- `clock` `timer` with no `seconds` but a `time` duration: "10" (bare number = minutes), "10 minutes", "90s", "1h30m", "1 hour" → `seconds`. A time of day ("7:30", "7am") for a timer stays an error (as today).
- `files` `name` when `query` is missing → `query`.
- Extra keys the model adds that a merged action doesn't use must not make validation fail when every required key is there (check current behaviour; only change it if it refuses today).
- Tests: one per alias in merged_tools; a turn test that `phone_settings turn_on setting flashlight` runs without asking as flashlight on.
- fmt/clippy/test; commit `Core: accept the small models' common call shapes`.
- Controller: regenerate fixtures, rerun LFM3 lazy-3 and shown-3.

### Task 10: LFM3-1.7B Q4_0 is the default model (owner, 2026-12-23)

**Files:** `apps/android/app/src/main/java/com/prajanova/agent/core/LlmModel.kt` (built-in list and default), `apps/apple/Sources/NovaAgentMac/Models/BuiltInModels.swift`, `packages/runtime-llamacpp/src/real.rs` (CPU/GPU choice), AGENTS.md owner decision, docs.
- Built-in `lfm3_1_7b`: `https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/cd0c74c575b5c416f3011b5b4c298077f26ca8c2/LFM3-1.7B-QAD-Q4_0.gguf`, sha256 `43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452`, size 1049615680. It becomes the default for new installs and for users still on the old default (users who picked another model keep it). Qwen3.5-2B and 4B stay built-in options.
- Backend: keep the app's current choice for LFM3 (it loads on the GPU today); the controller decides CPU vs GPU from the phone round-2 run and changes it in a follow-up if needed. Don't touch `real.rs` backend logic in this task.
- AGENTS.md: replace the "Default model" owner decision line with "LFM3-1.7B QAD Q4_0 (2026-12-23)", keeping the Qwen3.5 CPU/GPU note as history in one clause; leave the backend wording as a TODO the controller fills after the phone run.
- Tests where the default id is asserted; Android unit tests; commit `App: LFM3 1.7B is the default model`.

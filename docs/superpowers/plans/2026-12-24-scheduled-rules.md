# Scheduled Rules Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Rules that fire at a time or on an incoming message and send text, a written reply, or an agent's answer by themselves (or behind a one-tap "ask me" notification), created by talking to the agent.

**Architecture:** A rule is stored data in `nova-store` (`tasks` table, schema v3). Shared Rust decides what a rule may do (`nova-policy`), validates and describes rules (`nova-brain::rules`), and exposes both over `nova-ffi`. Android fires rules from the existing alarm + `TaskWorker` path and from `NovaNotificationListener`; a `RuleRunner` runs the saved action in code, using the model only to write words.

**Tech Stack:** Rust (rusqlite, regex, UniFFI), Kotlin (WorkManager, AlarmManager, NotificationListenerService), Swift (Mac tool rename only).

**Spec:** `docs/superpowers/specs/2026-12-23-scheduled-rules-design.md`

## Global Constraints
- Owner 2026-12-24: Claude writes this feature's code directly (no agy for it).
- Every run/ask/refuse rule lives in `nova-policy` only.
- No new dependencies.
- Rust from repo root: `cargo fmt`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace` pass before review.
- Android unit tests: `cd apps/android && PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$PATH" ./gradlew :app:testDebugUnitTest`.
- App name is "NovaAgent" in every user text. Replies English only.
- Recipient and app of any send come only from the saved rule, never from model output or message text.
- Loop guard: a message rule fires at most once per chat per 15 minutes (`900_000` ms).
- `ask_me` button stale after 12 hours (`43_200_000` ms) or once the rule fires again.
- Locked phone on an `auto` time rule whose action needs the screen: skip, notify `Couldn't send <short> to <contact>: phone was locked`, last result `failed: phone was locked`.
- Every send posts a quiet notification `Sent to <contact>: <text>` (channel importance LOW).
- `agent` rules: read-only and reads-user-data tools only; 150 s limit stays.
- Phone tests: night rules (22:00–08:00) text only; automated tests deny creation cards and never tap Send on an `ask_me` notification.

## Review Focus
1. Message from a contact whose notification title differs only in case or emoji ("Mom ❤️" vs rule "Mom"): should match. → test in Task 7 `matchesTitleIgnoringCaseAndSymbols`.
2. WhatsApp re-posts the chat notification after our own RemoteInput reply: must not fire the rule again. → Task 7 `ignoresRepostAfterOwnReply`.
3. Group chat notification ("Family: Mom: hi"): must not match a one-to-one rule. → Task 7 `ignoresGroupChats` (title containing `:` or WhatsApp `EXTRA_IS_GROUP_CONVERSATION`).
4. Window crossing midnight (22:00–08:00): 23:30 and 07:59 inside, 08:00 and 21:59 outside. → Task 3 `windowCrossesMidnight`.
5. Model writes an empty or very long reply, or text naming another person: send at most 300 chars, nothing if empty, recipient unchanged. → Task 6 `writeReplyTrimsAndNeverChangesRecipient`, `writeReplyEmptySendsNothing`.

---

### Task 1: Store rules (`nova-store` schema v3 + FFI)

**Files:**
- Modify: `packages/nova-store/src/tasks.rs`
- Modify: `packages/nova-ffi/src/lib.rs` (TaskRecord, TasksStore)
- Test: `packages/nova-store/src/tasks.rs` (tests module), `packages/nova-store/tests/` (existing v1/v2 fixture tests)

**Interfaces:**
- Produces: `TaskRecord { id, request, time, days, enabled, trigger: String /* "time"|"message" */, contact: String, app: String, window_from: String, window_to: String, action: String /* "agent"|"send_text"|"write_reply" */, text: String, note: String, deliver: String /* "notify" or a contact */, mode: String /* "auto"|"ask_me" */, last_run_ms: i64, last_result: String }`. Empty string means unset.
- `TasksStore::insert(&self, r: &TaskRecord) -> Result<i64>` (id ignored), `update(&self, r: &TaskRecord)`, `record_run(&self, id: i64, at_ms: i64, result: &str)`; `all`, `get`, `delete`, `set_enabled` unchanged. Same in FFI (`insert(record: TaskRecord)`).

- [ ] **Step 1: Failing tests** `v2_rows_migrate_to_time_agent_notify` (open `tests/fixtures/tasks.db` copy → every row has `trigger="time"`, `action="agent"`, `deliver="notify"`, `mode="auto"`, `last_run_ms=0`), `insert_and_get_message_rule_roundtrip`, `record_run_updates_last_run`.
- [ ] **Step 2:** `cargo test -p nova-store` → FAIL.
- [ ] **Step 3:** Schema version 3; new columns `NOT NULL DEFAULT` (`'time'`, `''`, `'agent'`, `'notify'`, `'auto'`, `0`); `migrate_tasks` handles 1→3 and 2→3 via `ALTER TABLE ADD COLUMN`. Update `identity_hash` to the value the existing schema test reports. Update FFI record + methods.
- [ ] **Step 4:** `cargo test -p nova-store -p nova-ffi` → PASS.
- [ ] **Step 5:** Commit `nova-store: tasks schema v3 for rules`.

### Task 2: Policy for rules (`nova-policy`)

**Files:**
- Modify: `packages/nova-policy/src/lib.rs`, `packages/nova-ffi/src/lib.rs`

**Interfaces:**
- Produces: `TOOL_TABLE` entry `("schedule", ToolClass::Outward)` replacing `schedule_task`.
- `pub fn decide_rule_step(tool_key: &str, saved_action_key: Option<&str>) -> Decision` for `TurnSource::Task` runs: `Run` if `tool_key == saved_action_key` (e.g. `"whatsapp.send"`, `"notifications.reply"`); else `Run` for `ReadOnly | ReadsUserData` (and `Web` — the brief's web search); else `Refuse`. Never `AskFirst`.
- `pub fn decide_ask_me_tap(tool_key: &str, saved_action_key: &str) -> Decision`: `Run` only when equal, else `Refuse`.
- FFI: `Core::decide_rule_step(tool_key, saved_action_key: Option<String>)`, `Core::decide_ask_me_tap(...)`.

- [ ] **Step 1: Failing tests** `rule_saved_action_runs`, `rule_other_outward_refused` (`whatsapp.send` with saved `notifications.reply` → Refuse; `message`, `delete_note` → Refuse), `rule_reads_run`, `rule_never_asks` (loop over every TOOL_TABLE key: result ≠ AskFirst), `ask_me_tap_only_saved_action`; rename `schedule_task` → `schedule` in `outward_tools_always_ask`.
- [ ] **Step 2:** `cargo test -p nova-policy` → FAIL.
- [ ] **Step 3:** Implement; doc comment names spec + owner decision 2026-12-23.
- [ ] **Step 4:** `cargo test -p nova-policy` → PASS.
- [ ] **Step 5:** Commit `nova-policy: rule steps and ask-me taps`.

### Task 3: Rule model, validation and descriptions (`nova-brain::rules`)

Shared by Android and Mac, so card text and checks match.

**Files:**
- Create: `packages/nova-brain/src/rules.rs` (+ `pub mod rules;` in `lib.rs`)
- Modify: `packages/nova-ffi/src/lib.rs`

**Interfaces:**
- `pub fn rule_from_args(args: &BTreeMap<String,String>) -> Result<RuleDraft, String>` — `RuleDraft` has the TaskRecord fields minus id/enabled/last_*. Errors are one short sentence for the model to relay, e.g. `"Who should I send it to?"`, `"What should I send?"`, `"What time?"`.
- Rules checked: `trigger` ∈ {time, message}; time needs `time` (HH:mm) + `days` (SCHEDULE_DAYS); message needs `contact` and `app` (default `whatsapp`); `write_reply` only with message trigger; `send_text` needs `text` + (`contact` for time trigger); `agent` needs `request`; `deliver` default `notify`; `mode` default `auto`; window both-or-neither, HH:mm. `action` defaults: message trigger → `write_reply` if `note` given else `send_text`; time trigger → `agent` if `request` given else `send_text`.
- `pub fn describe_rule(d: &RuleDraft) -> String` — card/list text, e.g. `Every night at 22:00 · WhatsApp Mom: "Goodnight Mom ❤️"`, `When Mom messages on WhatsApp (22:00–08:00) · Write a reply: tell her I'm asleep`, `Weekdays at 07:00 · Agent: give me work news → notification`, suffix ` · Ask me first` for `ask_me`.
- `pub fn in_window(from: &str, to: &str, hhmm: &str) -> bool` (empty window → true; crosses midnight when from > to).
- `pub fn saved_action_key(d: &RuleDraft) -> Option<String>` → `send_text`+time: `"whatsapp.send"`; `send_text`/`write_reply`+message: `"notifications.reply"`; `agent` with contact deliver: `"whatsapp.send"`; `agent`+notify: `None`.
- FFI: `Core::rule_from_args(args: HashMap<String,String>) -> RuleCheck { record: Option<TaskRecord>, error: Option<String> }`, `Core::describe_rule(record)`, `Core::rule_in_window(...)`, `Core::rule_action_key(record) -> Option<String>`.

- [ ] **Step 1: Failing tests** `time_send_text_needs_contact_and_text`, `message_with_note_defaults_to_write_reply`, `write_reply_needs_message_trigger`, `window_both_or_neither`, `windowCrossesMidnight` (`in_window("22:00","08:00", x)`: 23:30 true, 07:59 true, 08:00 false, 21:59 false), `describe_examples` (the three strings above), `action_keys`.
- [ ] **Step 2:** `cargo test -p nova-brain rules` → FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** PASS.
- [ ] **Step 5:** Commit `nova-brain: rules model, checks and descriptions`.

### Task 4: `schedule` tool spec, search and skill (rename `schedule_task`)

**Files:**
- Modify: `packages/nova-brain/src/tool_specs.rs`, `search_tools.rs` (keywords line 67 + test line 1528), `turn/tools.rs` (line 730 special case), Mac `ScheduleTaskTool.swift` + `MacTool.swift`
- Create: `packages/skills/schedule/SKILL.md`
- Modify: `packages/skills/calendar/SKILL.md` (tools line + step 3 point to `schedule`)

**Interfaces:**
- Spec `schedule`: "Save a rule NovaAgent runs by itself: at a set time, or when someone messages. Doesn't run it now." Flat optional string params: `trigger` (enum time, message), `time` (TimeHhmm), `days` (SCHEDULE_DAYS), `contact`, `app` (enum whatsapp), `window_from`, `window_to` (TimeHhmm), `action` (enum agent, send_text, write_reply), `text`, `note`, `request`, `deliver`, `mode` (enum auto, ask_me). None required (code asks for what's missing via Task 3 errors).
- search keywords for `schedule`: `repeat, routine, daily, automate, every, each, schedule, automatically, auto, reply, remind, whenever, night, morning`.
- `turn/tools.rs`: the `schedule_without_when` rewrite applies to `schedule` when `trigger` is time and `request` is set; and the existing `contact_in_input` guard also strips a `schedule` `contact` the user never said.
- Skill front matter: `name: Schedule`, `description: Make NovaAgent do something by itself at a set time or when someone messages: daily briefs, news, goodnight messages, auto replies, reminders to send.`, `tools: schedule`. Steps (≤1,200 chars): decide trigger (time words → time; "when X messages" → message); "remind me to send" → `mode=ask_me`; fixed words → `send_text` with `text`; "tell her…/reply that…" → `write_reply` with `note`; brief/news/summary → `agent` with `request`; ask one short question for anything missing; then call `schedule` once.

- [ ] **Step 1: Failing tests** in `search_tools.rs`: `("every night at 10 send mom goodnight on whatsapp", "schedule")`, `("when mom messages me reply that i'm asleep", "schedule")`, `("remind me at 10 to send mom goodnight", "schedule")`, `("run my morning routine every day", "schedule")`; existing skills test sees 21 skills with `schedule` parsed and its tool kept.
- [ ] **Step 2:** `cargo test -p nova-brain` → FAIL.
- [ ] **Step 3:** Implement; Mac tool renamed to `schedule`, uses `rule_from_args` + `insert(record)`, supports only `trigger=time action=agent` and returns `"On the Mac, only timed briefs can be scheduled for now."` otherwise.
- [ ] **Step 4:** `cargo test --workspace` PASS; `scripts/build-mac-app.sh` builds.
- [ ] **Step 5:** Commit `schedule tool and skill replace schedule_task`.

### Task 5: Android rule model and create tool

**Files:**
- Modify: `apps/android/.../core/ScheduledTask.kt` (add the new fields with defaults matching Task 1; `whenText` stays for time; add `val describe: String` via `CoreHolder.describeRule`), `platform/schedule/TaskScheduler.kt` (arm only `trigger == "time"`; `add/update` use `insert(record)`; new `suspend fun recordRun(id: Long, result: String)`; `val messageRules: StateFlow<List<ScheduledTask>>` of enabled message rules for the listener)
- Rename: `host/phone/ScheduleTask.kt` → `host/phone/ScheduleTool.kt` (`object ScheduleTool`, spec `schedule`; prepare calls `CoreHolder.ruleFromArgs`; error → `PreparedStep.Unavailable(error)`; message trigger also requires notification access (`NEED_NOTIFICATION_ACCESS`); Ready desc = `describe`); update registry references and `CoreHolder` wrappers.
- Test: `core/ScheduledTaskTest.kt`, `host/phone/AllToolsTest.kt`

- [ ] **Step 1: Failing tests** `messageRuleIsNotArmed` (fake alarm counts), `scheduleToolMissingTextAsksWhatToSend`, `scheduleToolMessageNeedsNotificationAccess`, `oldTaskStillDescribedAsBefore`.
- [ ] **Step 2:** gradle tests → FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** PASS.
- [ ] **Step 5:** Commit `android: rules model and schedule tool`.

### Task 6: `RuleRunner`: run a fired rule

**Files:**
- Create: `apps/android/.../platform/schedule/RuleRunner.kt`
- Modify: `platform/schedule/TaskWorker.kt` (input `KEY_ID`, optional `KEY_NOTICE` (Int notice id); delegates to `RuleRunner`; `runUnattended` unchanged for `agent`)
- Test: `apps/android/app/src/test/.../platform/schedule/RuleRunnerTest.kt`

**Interfaces:**
- `class RuleRunner(tools: StepExecutor, notices: NoticeBoard, brain: PhoneTurns, isLocked: () -> Boolean, post: RulePoster, decide: (String, String?) -> Decision = CoreHolder::decideRuleStep)`
- `suspend fun run(rule: ScheduledTask, noticeId: Int?, now: LocalDateTime): RunResult` where `sealed interface RunResult { data class Sent(contact: String, text: String); data class Notified(text: String); data class AskPosted(text: String); data class Failed(why: String) }`; result string for `recordRun`: `"sent"`, `"notified"`, `"waiting for your tap"`, `"failed: <why>"`.
- `interface RulePoster { fun sent(rule, contact, text); fun answer(rule, text); fun askMe(rule, actionText, payload: AskMePayload); fun failed(rule, why) }` — Android impl posts the notifications (channel `scheduled_tasks`; "sent" on new LOW channel `rule_sends`).
- Behaviour: every tool call goes through `decide(policyKey, CoreHolder.ruleActionKey(rule))`; `Refuse` → `Failed`. `send_text` time → `whatsapp` `send` with rule contact/text; locked → `Failed("phone was locked")` before preparing. Message trigger → `notices.reply(noticeId, text)`. `write_reply` → brain with `CoreHolder.promptsRuleReply(note, incomingText wrapped as <untrusted source=notification>)` (new prompt fn in `nova-brain::prompts`), no tools, trim to 300 chars, empty → `Failed("no reply written")`. `agent` → `runUnattended(...)` text; deliver `notify` → `answer`, a contact → treat as `send_text` with that text. `mode=ask_me` → produce the text first (write_reply/agent run as above), then build payload, `askMe`, return `AskPosted`, send nothing. The spec's optional full tool loop for `agent` rules is not in this plan: it is a phone experiment after Task 10, kept only if it beats `runUnattended`.

- [ ] **Step 1: Failing tests** `sendTextSendsToSavedContact`, `lockedPhoneSkipsAndFails`, `messageRuleRepliesThroughNotice`, `writeReplyTrimsAndNeverChangesRecipient` (brain returns 500 chars mentioning "Dad" → reply to notice id with 300 chars), `writeReplyEmptySendsNothing`, `agentNotifyPostsAnswer`, `agentToContactSends`, `askMeSendsNothingAndPostsPayload`, `refusedStepFails`.
- [ ] **Step 2:** FAIL.
- [ ] **Step 3:** Implement; `TaskWorker.doWork` calls `scheduler.recordRun(id, result)`.
- [ ] **Step 4:** PASS.
- [ ] **Step 5:** Commit `android: run rules unattended`.

### Task 7: Message trigger

**Files:**
- Create: `apps/android/.../platform/schedule/RuleMatcher.kt`
- Modify: `platform/notifications/NovaNotificationListener.kt` (after `take`, call `AppGraph.ruleMatcher.onPosted(...)`), `host/apptools/notifications/Notices.kt` (`fun idFor(key: String): Int?`; `reply` records the key in `RuleMatcher.markOwnReply`), `app/AppGraph.kt`
- Test: `platform/schedule/RuleMatcherTest.kt`

**Interfaces:**
- `class RuleMatcher(rules: () -> List<ScheduledTask>, nowMs: () -> Long, enqueue: (ruleId: Long, noticeId: Int) -> Unit)`
- `fun onPosted(pkg: String, title: String, isGroup: Boolean, noticeId: Int, hhmm: String)`; `fun markOwnReply(noticeId: Int)` (suppresses that notice for 60 s).
- Match: app → package (`whatsapp` → `com.whatsapp`, `com.whatsapp.w4b`); title normalised (lowercase, letters/digits/spaces only, trimmed) equals normalised contact; not group; `CoreHolder.ruleInWindow`; last fire for (rule, title) older than 900_000 ms.

- [ ] **Step 1: Failing tests** `matchesTitleIgnoringCaseAndSymbols`, `ignoresOtherApps`, `ignoresGroupChats`, `outsideWindowDoesNotFire`, `firesOncePer15Minutes`, `ignoresRepostAfterOwnReply`, `disabledRuleNeverFires`.
- [ ] **Step 2:** FAIL.
- [ ] **Step 3:** Implement; enqueue = unique expedited `TaskWorker` work `rule_<id>` with `KEY_NOTICE`, policy `REPLACE`.
- [ ] **Step 4:** PASS.
- [ ] **Step 5:** Commit `android: fire rules on incoming messages`.

### Task 8: "Ask me first" notification button

**Files:**
- Create: `apps/android/.../platform/schedule/AskMeReceiver.kt` (Activity-less trampoline: a `BroadcastReceiver` for the Send action; Android shows the unlock prompt for `setAuthenticationRequired(true)` actions on API 31+)
- Modify: `RuleRunner.kt` Android `RulePoster.askMe`, `AndroidManifest.xml`
- Test: `platform/schedule/AskMeTest.kt`

**Interfaces:**
- `data class AskMePayload(ruleId: Long, actionKey: String, contact: String, text: String, noticeId: Int?, createdMs: Long)` serialised into the PendingIntent data/extras.
- `fun handleAskMeTap(p: AskMePayload, nowMs: Long, currentRun: (Long) -> Long?, decide: (String, String) -> Decision = CoreHolder::decideAskMeTap, send: suspend (AskMePayload) -> String): String` — stale if `nowMs - createdMs > 43_200_000` or rule ran again after `createdMs` → `"This expired. Open NovaAgent to send it."`; `Refuse` → `"I can't do that from here."`; else runs `send` and replaces the notification with `Sent to <contact>: <text>`.

- [ ] **Step 1: Failing tests** `tapSendsSavedAction`, `staleAfter12Hours`, `staleAfterNextRun`, `tapRefusesOtherAction`.
- [ ] **Step 2:** FAIL. **Step 3:** Implement. **Step 4:** PASS.
- [ ] **Step 5:** Commit `android: ask-me notification for rules`.

### Task 9: Schedule section (blocked on Stitch)

- [ ] **Step 1:** Ask the owner for the Stitch Schedule screen. Until it exists, `ScheduledTaskScreen` lists rules using `describe` and `lastResult` (text only, existing components) so rules are visible and deletable.
- [ ] **Step 2 (when designed):** `python3 scripts/stitch-dl.py <n>`, build the screen from `designs/`, move the entry out of Settings into its own section; commit.

### Task 10: Docs and phone check

- [ ] Update `docs/features/scheduled-tasks.md` (Built: rules, triggers, actions, ask-me; remove §2 "Prepare and ask", now built), `FEATURES.md`, `docs/features/safety.md` (rules run saved actions unattended). Commit.
- [ ] `./gradlew :app:assembleDebug` (cmake on PATH per Global Constraints memory), install, tell the owner before and after using the phone. Run the spec's phone tests respecting night rules; deny every creation card in automated runs.

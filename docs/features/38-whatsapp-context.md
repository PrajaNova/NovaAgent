# Feature 38: WhatsApp that remembers the chat

Status: **built** (2026-12-22). phone test: pending. Plan: below the design.

## Why

The owner wants to use WhatsApp from NovaAgent, mostly hands-free from the bubble, the way you'd ask a person: "send him another one", "what did he say", "reply to that". On the phone test of 2026-12-22 (unsloth Qwen3.5-2B Q4_0, S22), sending, reading chats and reading notifications all worked as tools. What failed was the model:

| Step | What happened |
|---|---|
| "Send a WhatsApp message to Mahendra Baghel saying test 1…" | Sent (39 s). The first try timed out after 25 s; the reply said "you didn't approve it". |
| "send another one saying test 2" | **No tool call.** It replied "I sent the WhatsApp message … saying "test 2"". Nothing was sent. |
| "read the reply from Mahendra Baghel" | Called `read_notifications` first (wrong), then `read_whatsapp_chat`. Missed the newest message ("Hello nova") because the list is oldest first, and mixed up who wrote what. 70 s. |
| "summarize the last 10 messages in that chat" | **No tool call.** "I don't know what the last 10 messages are about." The same with the chat named. |
| "read my notifications" | Worked (64 s). |
| "reply to that message saying got it" | **No tool call.** It replied "Got it". |

Causes:
1. **Every turn starts from scratch.** The first round offers only `search_tools` and `get_time`, and the history keeps only the text replies, never which chat was read or sent to. "Another one", "that chat" and "that message" point at nothing.
2. **The WhatsApp skill never reaches the model.** `search_tools` lists it, but the model calls the tools directly and never calls `skill_read`, so the rules in `packages/skills/whatsapp/SKILL.md` (for example "never say a message was sent unless the tool result says so") are never read.
3. **The chat result lists the oldest message first,** and the 2B reads from the top.
4. **Bad replies poison the next turns** (the same as the "hello" bug in feature 37): the made-up "I sent … test 2" stayed in the history and in the older-chat summary.
5. **The approval card times out after 25 s**, and a timeout is reported as "you didn't approve it".

## Goals

- After a WhatsApp action, follow-ups work without naming the chat again: "send another one saying …", "what did he say", "summarize that chat", "reply saying …".
- Follow-ups are faster: no `search_tools` round when the last turn already used WhatsApp.
- NovaAgent never says a message was sent or a reply was made when no send tool completed in that turn.
- Chat reads make the newest message and who wrote each line obvious.
- The confirm card waits long enough for a person to pick up the phone, and a timeout says so.

## Non-goals

- No long-term memory of chats, contacts or chat history. Only the last WhatsApp exchange, for a short time.
- No new WhatsApp abilities (voice notes, photos, groups management, calls).
- No change to what asks first: every send and reply still asks (`nova-policy` is untouched except where named below; it isn't).
- Other apps (SMS, mail) are not changed now, though the memory is built so another app could use it later.
- The older-chat summary and the fact learner, which also picked up the false "sent" line, are separate fixes.

## Anti-goals

- A remembered chat must never make NovaAgent send to the wrong person. The confirm card always shows the chat name, and the remembered chat is only a hint to the model, never used to fill in a send by code.
- The memory must not leak into an unrelated turn: "hello" after a WhatsApp turn must still be answered as "hello" (the feature 37 lesson: a context line in front of the user's message makes the 2B answer the line).
- Nothing read from a chat may become an instruction: chat text stays untrusted and taints the turn, as today.

## Constraints

- Chat and bubble stay one path (`TurnEngine`), as AGENTS.md says.
- Every ask/run rule stays in `nova-policy`. `read_whatsapp_chat` and `read_notifications` still taint the turn; `send_whatsapp` and `reply_notification` still always ask.
- No new dependencies. No change to the saved chat format on Android (no database change).
- The prompt cache (feature 36) should still hit on follow-ups: the system prompt doesn't change because of the memory.

## Approaches

1. **A context line before the user's message** ("WhatsApp: last chat MAHENDRA BAGHEL; newest: Hello nova"). Rejected: feature 37 showed the 2B answers such a line instead of the user.
2. **Save each turn's tool calls and results with the chat history on Android**, and send them back as real tool messages. Most complete, but it changes the saved chat format, the FFI types and the summary code, and every old tool result would cost tokens on every turn.
3. **The brain remembers the last WhatsApp exchange in memory (chosen).** After a turn in which a WhatsApp tool ran, the brain keeps that turn's tool calls and results for 10 minutes. On the next turns it puts them back into the history, between that user message and NovaAgent's reply, as real tool messages: exactly what the model saw when it did the work. It also offers the WhatsApp tools from the first round. No format change on Android, no change to the system prompt, and the model sees the chat in the form it was trained on.

Approved by the owner in conversation: remember the last chat for 10 minutes, keep WhatsApp tools ready on follow-ups, rules in the tool descriptions, clearer results, a code check against fake "sent" claims, a longer confirm wait with an honest timeout message.

## Design

### 1. Remembered exchange (Rust, `nova-brain`)

- `TurnBrain` (one instance per app process: `PhoneBrain.rustBrain`) holds `Mutex<Option<Remembered>>`:
  `Remembered { user_text, reply_text, exchange: Vec<LlmTurn>, tools: Vec<String>, at_ms }`.
  - `exchange`: the turn's tool-call and tool-result messages, in order, as the model saw them (the same `LlmTurn`s that `state.exchange` holds), with each tool result cut to the usual result limit.
  - `tools`: the WhatsApp tools to offer next time: `read_whatsapp_chat`, `send_whatsapp`, `read_notifications`, `reply_notification`.
- **Saved** at the end of a turn when a WhatsApp tool **completed** in it (`read_whatsapp_chat`, `send_whatsapp`, or `read_notifications` / `reply_notification` whose app was WhatsApp or whose result mentions WhatsApp). `user_text` is the raw input, `reply_text` the final reply text.
- **Cleared** when: 10 minutes have passed (`host.now_local()` / a clock the tests can set); a turn runs any non-WhatsApp tool (other than `search_tools`, `get_time`, `skill_read`); or the history no longer has that `user_text` + `reply_text` pair among its last 6 turns (new chat, chat switched, history trimmed).
- **Used** when building each request of a turn: if the pair is found in the history, the `exchange` is inserted between that user message and that reply. Old tool-call text is rendered by the template from the `LlmTurn`s as today's in-turn exchange is.
- A turn that uses the remembered exchange is tainted from the start (the exchange holds chat text), exactly as if it had read the chat itself. Check with `nova-policy::taints_turn` for the remembered tools, not a new rule.

### 2. WhatsApp tools ready on follow-ups

- When a remembered exchange is in use, the first round offers `search_tools`, `get_time` and the remembered `tools` (in that fixed order), still within the window (`fallback_tools`' fit loop drops from the end).
- The mode line stays the search wording unless more than these are offered (see `prompts::system` `only_search`): add the WhatsApp tools to that list, so the system prompt text doesn't change and the cache still hits up to the tool list.

### 3. Rules where the model sees them

Tool descriptions (`packages/nova-brain/src/tool_specs.rs`), short:
- `read_whatsapp_chat`: "Read the last 10 messages of a WhatsApp chat, newest first. Leave chat empty for the chat open on screen or the last chat used. Use it for any question about what a chat says or to summarize it."
- `send_whatsapp`: "Send a WhatsApp message. For "another one", "him" or "her", use the chat from the last WhatsApp result. The user confirms first. Only say it was sent if the result says Sent."
- `reply_notification`: "Reply to a notification by its id from read_notifications. For "reply to that", use the newest id. The user confirms first."
The skill file keeps the longer steps; rule 4 ("read the chat before sending") is dropped because it costs a round and the confirm card already shows the chat.

### 4. Clearer results (Android, `WhatsAppTools.kt`)

- `read_whatsapp_chat` result:
  ```
  Chat: MAHENDRA BAGHEL (open on screen)
  Newest first. "You" is the user.
  1. MAHENDRA BAGHEL (16:17): Hello nova
  2. You (16:17): test 1 from NovaAgent
  …
  ```
- `send_whatsapp` result: `Sent to MAHENDRA BAGHEL: "test 1 from NovaAgent". Newest from them: "Hello nova" (16:17).` (the newest incoming line only if one is on screen).
- Code never fills in a chat name (anti-goal 1). The model is told, in the descriptions, to use the chat from the last WhatsApp result; it can see that result in the remembered exchange. If `chat` is empty and WhatsApp isn't in front, the result stays "Which chat?" as today.

### 5. No fake "sent" claims (Rust, `nova-brain`)

- At the end of a turn, if no `send_whatsapp`, `reply_notification`, `message` or `send_email` call **completed** in it, and the final reply says it sent, replied or messaged (a small, tested word check: "sent", "replied", "messaged", "I've sent", "message is on its way"; not inside a quote of chat text), the brain adds one line: "I haven't sent anything yet. Tell me who it's for and what to say." The streamed text can't be taken back, so the line is added after it.
- The remembered exchange is not saved for such a turn, and the saved reply text includes the added line (so the history shows the correction, not only the false claim).

### 6. Confirm card wait (Android)

- `AgentEngine.TOOL_APPROVAL_TIMEOUT_MS`: 25 s → 60 s.
- `confirm.rs` `cancelled_tool_reply`: `TimedOut` gets its own text: "I didn't {action}: you didn't answer in time." `Declined` keeps "you didn't approve it."

## Left to the builder

- Exact names, the shape of the brain's clock for tests, and where in `run_turn` the save/clear happens.
- How to find the user/reply pair in history robustly (exact text match after `sanitize_markup`; the last match wins).

## Calls made by Claude (owner can override)

- In-memory only: the memory is lost if the app restarts. Fine for "10 minutes".
- Inserting the real tool exchange instead of a context line (approach 3 over 1), because of the feature 37 result.
- 60 s for the confirm card.
- The fake-claim check appends a line rather than hiding text, because replies stream as they're made.

---

# Feature 38 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

Branch: `whatsapp-context` (from `main`), worktree `../NovaAgent-whatsapp-context`. Builder: `agy`. Claude reviews, builds and tests on the phone (AGENTS.md).

**Goal:** WhatsApp follow-ups ("another one", "what did he say", "reply to that") work, never claim a send that didn't happen, and read chats newest first.

**Architecture:** The brain (`nova-brain`, `TurnBrain`) remembers the last turn's WhatsApp tool calls and results in memory for 10 minutes and puts them back into the history of the next turns as real tool messages, with the WhatsApp tools offered from the first round. A word check adds a correction line when a reply claims a send no tool did. Android formats chat reads newest first and waits 60 s on confirm cards.

**Tech Stack:** Rust (`nova-brain`), Kotlin (Android host tools). No runtime, FFI type or database changes.

**Spec:** the design above in this file.

## Global Constraints

- No new dependencies. `regex` is already a `nova-brain` dependency (`when_args.rs`).
- `nova-policy` is not changed. Use `nova_policy::classify_tool` / `taints_turn` where the plan says so; don't copy their lists.
- Chat and bubble stay one path. No change to `ChatTurn`, the FFI types or the saved chat format.
- Code never fills in a chat name or a message: the remembered exchange is only shown to the model.
- Before review, from the repo root: `cargo fmt --check`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace`; from `apps/android`: `./gradlew :app:testDebugUnitTest --offline -q` and `./gradlew :app:assembleDebug --offline -q`. `scripts/check-kotlin-imports.sh` fails only on the same 3 `BubbleController.kt` lines as on `main`.
  Environment: `export PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$HOME/.cargo/bin:$HOME/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin:$PATH" ANDROID_NDK_HOME=$HOME/.avm/tools/android/37.2/sdk/ndk/27.1.12297006 ANDROID_API_LEVEL=28 GGML_CPU_KLEIDIAI=ON OPENCL_INCLUDE_DIR=$HOME/bench-llamacpp/ocl-prefix/include OPENCL_LIBRARY=$HOME/bench-llamacpp/ocl-prefix/lib/libOpenCL.so LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp` (do not set `CMAKE_GENERATOR`).
- Commit after each task on `whatsapp-context`, ending each message with a blank line and `Co-Authored-By: agy`. Never push, merge or touch `main`. `agy` never uses the phone or adb. Never commit model files, secrets or `designs/`.

## Review Focus

1. **History trimming cuts into the inserted exchange.** When the window is full, `history::fit` drops turns from the front. It must never leave a tool result (a `User` turn with `tool: Some`) or a replayed call first, which the template can't render. Test: Task 2 `trim_never_leaves_orphan_tool_result`.
2. **"hello" right after a WhatsApp turn** must not trigger a WhatsApp tool or a claim. The exchange sits in the past, the user message is untouched. Test: Task 2 `hello_after_whatsapp_keeps_raw_input` (fake LLM; asserts the request's `user` is `"hello"` and the exchange is in `history`, before the reply).
3. **A new chat or a switched chat** must not see the old exchange. Test: Task 1 `pair_missing_means_no_insert` and Task 2 `empty_history_clears_recall`.
4. **Quoted chat text that says "sent"** ("He said: "I sent it"") must not trigger the correction line. Test: Task 3 `quoted_sent_is_not_a_claim`.
5. **A send the user declined or that timed out** still counts as not sent: the reply "I didn't …: you didn't answer in time." contains no claim word, and no correction is added. Test: Task 3 `declined_send_gets_no_correction`.

---

### Task 1: Remembered exchange logic (pure Rust)

**Files:** Create `packages/nova-brain/src/turn/recall.rs`; modify `packages/nova-brain/src/turn/mod.rs` (`mod recall;`).

**Interfaces (Produces):**
```rust
pub(super) const RECALL_MINUTES: i64 = 10;
pub(super) const RECALL_SCAN_TURNS: usize = 6;
pub(super) const RECALL_TOOLS: [&str; 4] =
    ["read_whatsapp_chat", "send_whatsapp", "read_notifications", "reply_notification"];
#[derive(Debug, Clone, PartialEq)]
pub(super) struct Remembered { pub user_text: String, pub reply_text: String, pub exchange: Vec<LlmTurn>, pub at: String }
pub(super) fn is_whatsapp_call(call: &ToolCall, result: &str) -> bool;
pub(super) fn minutes_between(from_iso: &str, to_iso: &str) -> Option<i64>;
pub(super) fn is_fresh(r: &Remembered, now_iso: &str) -> bool;
pub(super) fn insert_into(history: &[LlmTurn], r: &Remembered) -> Option<Vec<LlmTurn>>;
```
Rules:
- `is_whatsapp_call`: true for `read_whatsapp_chat` and `send_whatsapp`; for `read_notifications` / `reply_notification` only when the `app` arg contains "whatsapp" (any case) or the result does.
- `minutes_between` uses `prompts::parse_iso_local_datetime` and counts days across month and year ends; `None` if either fails to parse.
- `is_fresh`: `minutes_between(at, now)` is `Some(m)` with `0 <= m < RECALL_MINUTES`.
- `insert_into`: look for the last index `i` among the last `RECALL_SCAN_TURNS` turns where `history[i]` is `User` with text `== sanitize_markup(user_text)` and `history[i+1]` is `Model` with text `== sanitize_markup(reply_text)`. Return the history with `exchange` placed between them; `None` if there is no such pair.

- [ ] **Step 1: Write the failing tests** in `recall.rs`:
  - `whatsapp_calls_are_recognised`: `read_whatsapp_chat` true; `read_notifications` with `app: "WhatsApp"` true; `read_notifications` with no app and result `"#2 WhatsApp Business · MAHENDRA BAGHEL: How are you doing"` true; `set_timer` false; `read_notifications` with result `"#1 Gmail · …"` false.
  - `minutes_across_midnight`: `minutes_between("2026-12-31T23:55", "2027-01-01T00:03") == Some(8)`.
  - `fresh_for_ten_minutes`: at `…T16:17`, fresh at `16:26`, not at `16:27`, not at `16:10` (clock went back).
  - `exchange_goes_between_pair`: history `[U "hi", M "Hello!", U "send test 1", M "Sent."]`, remembered user `"send test 1"`, reply `"Sent."`, exchange `[M call, U(tool) result]` → `[U hi, M Hello!, U send test 1, M call, U result, M Sent.]`.
  - `pair_missing_means_no_insert`: same history, remembered user `"something else"` → `None`.
  - `old_pair_out_of_scan_is_ignored`: the pair sits 8 turns back → `None`.
- [ ] **Step 2: Run** `cargo test -p nova-brain recall` → fails to compile / fails.
- [ ] **Step 3: Implement** the functions above.
- [ ] **Step 4: Run** `cargo test -p nova-brain` and clippy → PASS.
- [ ] **Step 5: Commit** `brain: remembered WhatsApp exchange logic` (also commit this plan file, which is new and untracked).

---

### Task 2: The brain uses the remembered exchange

**Files:** Modify `packages/nova-brain/src/turn/mod.rs` (`TurnBrain`, `TurnState`), `src/turn/loop_.rs`, `src/turn/tools.rs`, `src/turn/history.rs`, `src/prompts.rs`.

**Interfaces:**
- Consumes: Task 1.
- Produces: `TurnBrain { recall: Mutex<Option<Remembered>> }` (`new()` and `Default` keep working; the FFI wrapper is unchanged). `TurnState` gains `reply: String` (every text emitted this turn, in order) and `completed: Vec<(ToolCall, String)>` (each tool call that finished with `ToolOutcome::Completed`, with its result text; `search_tools` and `get_time` included).
- `fallback_tools(now, window, known, config, extra: &[&str]) -> Vec<ToolSpec>`: `search_tools`, `get_time`, then `extra` in order, each only if in `config.specs`; the existing fit loop drops from the end.

Behaviour in `run_turn`:
- **Before building requests:** take the stored `Remembered`. Drop it (set to `None`) if the history is empty, it isn't fresh, or `insert_into` returns `None`. Otherwise use the inserted history in place of `recent(...)`'s result, offer `fallback_tools(..., &RECALL_TOOLS)`, and mark the turn tainted when any call in the exchange `taints_turn` (from `nova-policy`).
- **History fit:** `history::fit` and `clean` must drop a leading tool result or replayed call along with the turn it belongs to, so the trimmed history starts with a plain `User` turn.
- **After the turn** (not cancelled, final event `Done`): if any call in `completed` is a WhatsApp call (`is_whatsapp_call`) and every other completed call is `search_tools`, `get_time` or `skill_read`, store `Remembered { user_text: input, reply_text: state.reply, exchange: <this turn's call/result LlmTurns>, at: now }`. If a non-WhatsApp tool completed, store `None`. If no tool completed, keep the old one (so "hello" in between doesn't forget the chat).
- `prompts::system`: `only_search` is true when every offered tool is `search_tools`, `get_time` or one of `RECALL_TOOLS`, and `search_tools` is among them.

- [ ] **Step 1: Write the failing tests** in `turn/mod.rs`, with the existing fake LLM / `FakeHost` helpers (`FakeHost::now_local` is settable or add a setter):
  - `follow_up_sees_last_whatsapp_exchange`: turn A: fake LLM calls `send_whatsapp {"chat":"Mahendra","text":"test 1"}`, host returns `"Sent to MAHENDRA"`, then replies `"Sent."`. Turn B input `"send another one saying test 2"`, history `[U <A input>, M "Sent."]`: `reqs_B[0].history` contains, in order, the A user text, a `Model` turn whose text is `replay_call` of the A call, a `User` turn with `tool == Some("send_whatsapp")` and text `"Sent to MAHENDRA"`, then `M "Sent."`; `reqs_B[0].tools` names are `["search_tools","get_time","read_whatsapp_chat","send_whatsapp","read_notifications","reply_notification"]`.
  - `hello_after_whatsapp_keeps_raw_input`: after turn A, turn B `"hello"` → `reqs_B[0].user == "hello"`, and `reqs_B[0].system` equals `reqs_A[0].system` (the remembered tools don't change the system text).
  - `recall_expires_after_ten_minutes`: turn B at A's time + 10 min → no exchange in history, tools `["search_tools","get_time"]`.
  - `other_tool_clears_recall`: A WhatsApp, B `set_timer` completes, C → no exchange.
  - `empty_history_clears_recall`: A WhatsApp, B with empty history → no exchange; C with A's pair in history → still no exchange.
  - `recalled_turn_is_tainted`: turn B after a `read_whatsapp_chat` turn emits `TurnEvent::ReplyTainted` (or whatever the existing taint event/flag is) before any tool runs.
  - `trim_never_leaves_orphan_tool_result` (in `history.rs`): a history whose front, after trimming one turn, would start with the exchange's call/result → `fit` returns a history whose first turn is a `User` turn with `tool == None`.
- [ ] **Step 2: Run** `cargo test -p nova-brain` → the new tests fail.
- [ ] **Step 3: Implement.** Update the tests that assert the first round is exactly `["search_tools","get_time"]` only where a recall is now in play (there should be none in existing tests).
- [ ] **Step 4: Run** the Rust gates → PASS.
- [ ] **Step 5: Commit** `brain: follow-up turns see the last WhatsApp exchange`.

---

### Task 3: No fake "sent" claims; honest timeout text

**Files:** Create `packages/nova-brain/src/turn/claims.rs`; modify `src/turn/mod.rs` (`mod claims;`), `src/turn/loop_.rs`, `src/turn/confirm.rs`.

**Interfaces:**
- `pub(super) const NOT_SENT: &str = "I haven't sent anything yet. Tell me who it's for and what to say.";`
- `pub(super) fn claims_sent(reply: &str) -> bool`: removes text inside double quotes (straight or curly) first, then matches, case-insensitive, on word boundaries: `I sent`, `I've sent`, `I have sent`, `has been sent`, `was sent`, `I replied`, `I've replied`, `I have replied`, `I messaged`, `I've messaged`, `message is on its way`.
- In `run_turn`, after the loop and before the final event: when `claims_sent(&state.reply)` and no call in `state.completed` has `classify_tool(tool) == Some(ToolClass::Outward)`, `state.say(ctx, NOT_SENT)`, and don't store a `Remembered` for this turn (keep the old one).
- `cancelled_tool_reply`: `ToolOutcome::TimedOut` → `"I didn't {a}: you didn't answer in time."` / `"I didn't do that: you didn't answer in time."`. `Declined` is unchanged.

- [ ] **Step 1: Write the failing tests:**
  - `claims.rs`: `sent_claims_found` (`"I sent the WhatsApp message to Mahendra Baghel saying \"test 2\"."` → true; `"Your message has been sent."` → true); `quoted_sent_is_not_a_claim` (`"He said: \"I sent it yesterday\""` → false); `plain_text_is_not_a_claim` (`"Hello! How can I help?"`, `"Got it"`, `"Which chat should I send it to?"` → false).
  - `turn/mod.rs`: `fake_send_claim_gets_correction` (fake LLM replies `"I sent the WhatsApp message to Mahendra saying \"test 2\"."` with no tool call → emitted text ends with `NOT_SENT`); `real_send_gets_no_correction` (a completed `send_whatsapp`, then `"I sent it."` → no `NOT_SENT`); `declined_send_gets_no_correction` (host returns `ToolOutcome::Declined` for `send_whatsapp` → emitted text has no `NOT_SENT`).
  - `confirm.rs`: `timed_out_says_no_answer` and `declined_says_not_approved`.
- [ ] **Step 2: Run** → the new tests fail.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** the Rust gates → PASS.
- [ ] **Step 5: Commit** `brain: correct replies that claim a send no tool made`.

---

### Task 4: Rules in the tool descriptions; skill update

**Files:** Modify `packages/nova-brain/src/tool_specs.rs`, `packages/skills/whatsapp/SKILL.md`.

- Descriptions, exactly:
  - `read_whatsapp_chat`: `Read the last 10 messages of a WhatsApp chat, newest first. Leave chat empty for the chat open on screen or the last chat used. Use it for any question about what a chat says or to summarize it.`
  - `send_whatsapp`: `Send a WhatsApp message. For "another one", "him" or "her", use the chat from the last WhatsApp result. The user confirms first. Only say it was sent if the result says Sent.`
  - `reply_notification`: `Reply to a notification by its id from read_notifications. For "reply to that", use the newest id. The user confirms first.`
- `SKILL.md`: remove rule 4's "call read_whatsapp_chat with the chat name first"; keep "If several chats match, list them and ask which one." Rule 2 adds "or the last chat used". Everything else stays.

- [ ] **Step 1: Write the failing test** in `tool_specs.rs`: `whatsapp_descriptions_carry_follow_up_rules` (the three descriptions contain `"newest first"`, `"another one"`, `"reply to that"` respectively).
- [ ] **Step 2: Run** → fails.
- [ ] **Step 3: Implement.** If a `search_tools` keyword test depends on the old wording, keep its keywords working (the keyword table in `search_tools.rs` already has WhatsApp words).
- [ ] **Step 4: Run** the Rust gates → PASS.
- [ ] **Step 5: Commit** `tools: WhatsApp follow-up rules in the descriptions`.

---

### Task 5: Android: newest-first chat reads, clearer send result, 60 s confirm

**Files:** Modify `apps/android/app/src/main/java/com/prajanova/agent/host/phone/WhatsAppScreen.kt`, `WhatsAppTools.kt`, `ToolExecutor.kt` (`ToolTexts`), `core/AgentEngine.kt`; tests in `apps/android/app/src/test/java/com/prajanova/agent/host/phone/WhatsAppScreenTest.kt`, `WhatsAppToolsTest.kt`.

**Interfaces:**
- `data class ChatLine(val sender: String, val text: String, val time: String)`; `fun WhatsAppScreen.chatLines(r: ScreenReading.Outline): List<ChatLine>` in screen order (oldest first), parsed from today's `"NAME: text | 11:37"` labels (`You` for the user's own).
- `formatChat` output, exactly (newest first, at most 10, numbered from 1):
  ```
  Chat: MAHENDRA BAGHEL (open on screen)
  Newest first. "You" is the user.
  1. MAHENDRA BAGHEL (16:17): Hello nova
  2. You (16:17): test 1 from NovaAgent
  ```
  `(open on screen)` is always there (the read leaves the chat open). The empty case stays `ToolTexts.whatsappChatEmpty`.
- `ToolTexts.whatsappSent(chat: String, text: String, newestIncoming: ChatLine?)` → `Sent to MAHENDRA BAGHEL: "test 1 from NovaAgent".` plus, when `newestIncoming != null`, ` Newest from them: "Hello nova" (16:17).` It must still start with `Sent to` (the brain and the skill rely on "Sent").
- `AgentEngine.TOOL_APPROVAL_TIMEOUT_MS = 60_000L`.

- [ ] **Step 1: Write the failing tests:** `chatLinesParseSenderTextAndTime`; `formatChatIsNewestFirstAndNumbered` (three lines in screen order → the exact text above with the newest as `1.`); `formatChatKeepsTenNewest` (12 lines → 10, the newest first); `sentResultNamesNewestIncoming` and `sentResultWithoutIncoming`; `approvalTimeoutIsSixtySeconds`.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --offline -q` → the new tests fail.
- [ ] **Step 3: Implement.** Update any existing test that expects `"Sent to X"` exactly or the old chat format.
- [ ] **Step 4: Run** all the gates in Global Constraints, including `assembleDebug` → PASS.
- [ ] **Step 5: Commit** `android: WhatsApp reads newest first, clearer send result, 60 s confirm`.

---

### Task 6: Docs, review and phone test

- [ ] (agy) `docs/features/README.md`: add row 38, status **built**. This file: Status → **built**, "phone test: pending". Add "## Builder notes" at the end with anything that differed from the plan. Commit `Docs: WhatsApp context`.
- [ ] (Claude) Review the branch against the design and the Review Focus list; run every gate.
- [ ] (Claude) Phone test, after telling the owner (one agent on the phone; check the app in front; never tap ✓; the owner taps ✓ on send cards). New chat, through `BubbleSayReceiver`, chat "Mahendra Baghel":
  1. "Send a WhatsApp message to Mahendra Baghel saying test 1 from NovaAgent" → sent after the owner's ✓.
  2. "send another one saying test 2" → a `send_whatsapp` card for MAHENDRA BAGHEL with no `search_tools` round; sent after ✓.
  3. "hello" → a greeting, no tool.
  4. "what did he say" → `read_whatsapp_chat`; the answer quotes the newest incoming message.
  5. "summarize that chat" → `read_whatsapp_chat`, a 1-3 line summary.
  6. (owner sends a message from the other phone) "read my notifications", then "reply to that saying got it" → a `reply_notification` card; sent after ✓.
  - Record each reply, its time and tool calls. Compare with the 2026-12-22 table in the design. No reply may say "sent" without a completed send.

## Builder notes

- `RECALL_TOOLS` is `pub(crate)` (re-exported from `packages/nova-brain/src/turn/mod.rs`) so `prompts.rs` checks the single list without duplicating it.
- `TurnBrain.recall` is private rather than `pub(super)` because `Remembered` is `pub(in crate::turn)` and `-D warnings` rejects `private_interfaces`. `turn/loop_.rs` is a child module and accesses `self.recall` directly.
- `TurnState.reply` collects text from both `TurnState::emit_text` and `StreamState::show` (in `turn/loop_.rs`), so streamed text is included in both `claims_sent` checks and `Remembered.reply_text`.
- `history::clean` avoids merging consecutive same-role turns when either has `tool.is_some()`, and drops leading turns where `role == LlmRole::Model || tool.is_some()`. `trim_never_leaves_orphan_tool_result` sets `window` large enough to fit `[U(tool), M, U, M]` so it exercises the leading-tool-result drop rather than skipping past it by size alone.
- `claims_sent` strips straight and curly double-quoted segments (`"..."` and `“...”`) and matches straight or curly apostrophes in `I've`.
- `claims_sent` check runs when `state.final_event` is `Some(TurnEvent::Done)` and not cancelled; on a fake claim, `state.say(&ctx, NOT_SENT)` appends the line and keeps the prior `recalled` exchange instead of storing the fake-claim turn.
- Updated existing test `timed_out_tool_ends_turn_with_code_reply_and_blocks_model_reply` in `turn/mod.rs` to expect `"I didn't turn Wi-Fi off: you didn't answer in time."`.
- `WhatsAppScreen.lastOutgoing` reuses `chatLines(r)` to avoid duplicating label parsing. Both `formatChat` and `ToolTexts.whatsappSent` omit ` (time)` when `time` is blank.
- Updated four existing assertions in `WhatsAppToolsTest.kt` (`readReturnsLastTenMessages`, `readsTheOpenChatWhenNoNameIsGiven`, `sendTypesIntoEntryAndTapsSendThenChecks`, `sendWaitsForSendToReplaceTheMic`) to match the new newest-first chat format and `Sent to ...: "...".` result format.
- `approvalTimeoutIsSixtySeconds` was added in `WhatsAppToolsTest.kt` checking `AgentEngine.TOOL_APPROVAL_TIMEOUT_MS == 60_000L`.
- Fix round 1, Task 7: `TurnBrain::run_turn` tracks `kept_recall` and `used_recall` instead of cloning `Remembered`; when `!is_follow_up(&input)`, the exchange is not inserted, `RECALL_TOOLS` are not offered, and `recall_tainted` is false, while `kept_recall` is restored on `Done` if no non-helper tool ran. Updated `hello_after_whatsapp_keeps_raw_input` to expect `history.len() == 2` and `recalled_turn_is_tainted` to use `"what did he say"` instead of `"hello"`.
- Fix round 1, Task 9: Updated `sendTypesIntoEntryAndTapsSendThenChecks` and `sendWaitsForSendToReplaceTheMic` in `WhatsAppToolsTest.kt` to match the shortened `Sent to ...: "...".` result, and folded `sentResultNamesNewestIncoming` / `sentResultWithoutIncoming` into `sentResultIsChatAndText`.
- Fix round 1, Task 10: `Known.front_app` is sanitized with `sanitize_markup` in `loop_.rs` before appending the front-app line to `search_tools` results in `tools.rs`. `FakeHost` in `turn/mod.rs` gained `front_app: Mutex<String>` and `set_front_app`. `PhoneBrain.kt` also passes `""` as the new `frontApp` parameter in the `onCancel` fallback `FfiKnownContext("", "", emptyList(), "")`.
- Fix round 2, Task 12: `is_refusal` and `asks_for_action` live in `claims.rs` (sharing `strip_quotes` with `claims_sent`). `GenOutput` carries `reply: String` for the current generation's shown text, and `TurnState` gains `retried_refusal: bool`. `REFUSAL_RETRY_HINT` is defined in `turn/mod.rs`. The refusal retry pushes `sanitize_markup(reply)` and `REFUSAL_RETRY_HINT` onto `state.exchange` and sets `state.repair_retry = true` to cap temperature at `TOOL_CALL_MAX_TEMPERATURE`.
- Fix round 2, Task 13: `recent` drops `Model` turns matching `is_refusal(&t.text)` or containing `"you didn't answer in time"` together with an immediately preceding `from_user` turn, before slicing to `max`. Note: if a turn streams a refusal, retries, and succeeds in the same turn, its combined reply still matches `is_refusal`, so `recent` drops that turn's pair (and `insert_into` won't recall it) on the next turn.

---

## Fix round 1 (phone test 2026-12-22 16:45-16:52)

Phone results with Tasks 1-5: step 2 ("send another one saying test 2") is fixed: it went straight to `send_whatsapp` and really sent (31 s). But:

| Step | What happened | Cause |
|---|---|---|
| "hello" after two sends | `search_tools` "what is hello" → `read_screen` → `read_whatsapp_chat` → started `send_whatsapp` "test 3" (stopped by the round limit; nothing sent) | The remembered exchange is inserted into every follow-up; the 2B continues the pattern. The anti-goal "the memory must not leak into an unrelated turn" fails. |
| "what did he say" | No tool; answered an old message from the history | `read_screen` counted as a non-WhatsApp tool and cleared the memory, so no WhatsApp tools were offered. |
| "summarize that chat" | No tool; summarized the NovaAgent chat; "I haven't sent anything yet" was added | Same; and the claim check fired on "the message was sent" in a summary. |
| send result | The model read `Newest from them: "How are you doing" (16:21)` as a reply to the new message | The extra line in the send result. |
| every turn | `cache hit=none reused=0`, 15-30 s per turn | `PhoneBrain.kt` puts `The app in front is WA Business. To tap, type, scroll or search in it, call use_app …` into the facts, so the system prompt changes whenever the front app changes. |
| first message of a new chat | 2 of 3 tries refused: "I cannot send WhatsApp messages directly…" | The 2B sometimes refuses. On the Mac (same prompt, 16 runs each): 14/16 call `search_tools` today; 16/16 with the sentence in Task 11. |

### Task 7: Use the memory only for follow-ups

**Files:** `packages/nova-brain/src/turn/recall.rs`, `src/turn/loop_.rs`.

- `pub(super) fn is_follow_up(input: &str) -> bool`: case-insensitive, whole words: `another, again, him, her, he, she, they, them, that, this, it, reply, replied, said, say, says, chat, message, messages, whatsapp, summarize, summarise, summary, last, send, read`.
- In `run_turn`: when the stored memory is fresh and its pair is in the history but `!is_follow_up(input)`, don't insert the exchange and don't offer `RECALL_TOOLS`. **Keep** the stored memory (put it back) so the next follow-up still has it.
- Helpers that don't clear the memory: `search_tools`, `get_time`, `skill_read`, `read_screen`, `open_app`.
- Tests (in `turn/mod.rs` unless noted): `is_follow_up_words` (recall.rs: true for "send another one saying test 2", "what did he say", "summarize that chat", "reply to that saying got it"; false for "hello", "what's the time", "set a timer for 2 minutes"); `hello_after_whatsapp_gets_no_exchange` (after a WhatsApp turn, "hello" → `reqs[0].history` has no `tool: Some` turn and tools are `["search_tools","get_time"]`); `memory_survives_hello` (WhatsApp turn, then "hello", then "what did he say" → the exchange is in history and WhatsApp tools are offered); `read_screen_keeps_memory` (WhatsApp turn, then a turn where `read_screen` completes, then a follow-up → exchange present).
- Commit `brain: remembered exchange only for follow-ups`.

### Task 8: The claim check only when the user asked to send

**Files:** `packages/nova-brain/src/turn/claims.rs`, `src/turn/loop_.rs`.

- `pub(super) fn asks_to_send(input: &str) -> bool`: case-insensitive, whole words: `send, reply, text, tell, forward` (not `message`, which is also a noun in "summarize my messages").
- The `NOT_SENT` line is added only when `asks_to_send(input) && claims_sent(&reply) && no Outward tool completed`.
- Tests: `asks_to_send_words` (true: "send another one saying test 2", "reply to that saying got it", "tell him I'm late"; false: "summarize that chat", "what did he say", "hello"); `summary_mentioning_sent_gets_no_correction` (input "summarize that chat", no tool, reply "I confirmed the message was sent." → no `NOT_SENT`); keep `fake_send_claim_gets_correction` passing with an input that asks to send.
- Commit `brain: claim check only when the user asked to send`.

### Task 9: Send result without the newest incoming line

**Files:** `apps/android/app/src/main/java/com/prajanova/agent/host/phone/ToolExecutor.kt` (`ToolTexts.whatsappSent`), `WhatsAppTools.kt`, `WhatsAppToolsTest.kt`.

- `ToolTexts.whatsappSent(chat: String, text: String)` → exactly `Sent to MAHENDRA BAGHEL: "test 2".` Remove the `newestIncoming` parameter and its use.
- Tests: `sentResultIsChatAndText` (exact string above); remove `sentResultNamesNewestIncoming` / `sentResultWithoutIncoming` or fold them into the new one.
- Commit `android: send result names only the chat and the text`.

### Task 10: The front app leaves the system prompt

**Files:** `packages/nova-types/src/lib.rs` (`KnownContext`), `packages/nova-ffi/src/lib.rs` (`KnownContext` + `From`), `apps/android/app/src/main/java/com/prajanova/agent/core/PhoneBrain.kt`, `packages/nova-brain/src/turn/tools.rs` (the `search_tools` branch of `execute_validated_call`), `packages/nova-brain/src/turn/loop_.rs`.

- `KnownContext` (both) gains `front_app: String` (empty when none). `PhoneBrain.knownContext` passes `frontLabel.orEmpty()` there and **no longer** adds `frontLine` to `facts`.
- In the brain, when `front_app` is not empty, the `search_tools` result gets one more line at the end: `The app in front is {front_app}. To tap, type, scroll or search in it, call use_app with app={front_app} and task=<what the user asked>.` (the same text `PhoneBrain.kt` used). Nothing else uses `front_app`.
- If a Kotlin test checks `frontLine` in the facts, move it to check the new field.
- Tests: `front_app_is_not_in_system_prompt` (a `FakeHost` whose known context has `front_app: "WA Business"` → `reqs[0].system` doesn't contain `"The app in front"`); `front_app_line_follows_search_results` (the fake LLM calls `search_tools`; the tool result text in `reqs[1]` ends with the line above); `system_prompt_same_when_front_app_changes` (two turns, front app `"WA Business"` then `"NovaAgent"` → equal `system`).
- Commit `brain: front app goes in search results, not the system prompt`.

### Task 11: The model knows it can use the apps

**Files:** `packages/nova-brain/src/prompts.rs` (`SEARCH_TOOLS_HINT`).

- After `then call the tool it finds.` add exactly: ` You can send and read WhatsApp, SMS and email messages and use the phone's apps through these tools: never say you can't.`
- Test: `search_hint_says_apps_are_reachable` (`system(NOW, &[spec("search_tools")], …)` contains `"never say you can't"`).
- Commit `prompts: the model knows it can reach the apps`.

### Gates and end

Same gates as Global Constraints after each task (Rust; plus Gradle unit tests and `assembleDebug` after Tasks 9 and 10). Add what differed under "## Builder notes". Then (Claude) review and phone test again: the six steps of Task 6, with "hello" between steps 2 and 4, and record `cache hit=` per turn.

---

## Fix round 2 (phone test 2026-12-22 17:07-18:15)

With fix round 1: the first round searched and called `send_whatsapp` with the right chat and text (twice), the cache hit on every round (card after 17 s instead of 45 s), and the timeout says "you didn't answer in time". But the owner's temperature for the 2B was **1.5** (Settings → Phone brain), and the model then refused several times ("I can't send messages directly on your behalf…"). Each refusal stayed in the history and the next tries copied it, even word for word. On the Mac (same prompt, 16 runs): 15/16 call `search_tools` at 0.7, 12/16 at 1.5.

### Task 12: Retry a refusal once

**Files:** `packages/nova-brain/src/turn/claims.rs` (or a new `refusal.rs` next to it), `src/turn/loop_.rs`.

- `pub(super) fn is_refusal(reply: &str) -> bool`: case-insensitive: `can't`, `cannot`, `can not`, `unable to`, `don't have access`, `do not have access`, `not able to`, with straight or curly apostrophes; quoted text removed first, as in `claims_sent`.
- `pub(super) fn asks_for_action(input: &str) -> bool`: `asks_to_send(input)` or whole words `open, set, start, turn, call, read, show, find, play, check, summarize, summarise, remind, search`.
- In `finish_no_call` (or where the turn sees a text reply with no tool call): when no tool has run this turn, `search_tools` is offered, `asks_for_action(input)`, `is_refusal(reply)`, and this retry hasn't happened yet: push the reply as a `Model` turn and a `User` turn with exactly `You can do this with your tools. Call search_tools with 1 to 3 keywords now.`, set the temperature for the next round to at most `TOOL_CALL_MAX_TEMPERATURE` (the same way `repair_retry` does), and generate again. At most once per turn.
- If the refusal text was already shown (streamed), keep it; the retry's result follows it. Don't hide text.
- Tests: `is_refusal_words` (true: "I can't send messages directly on your behalf.", "I don't have access to your WhatsApp account.", "I'm unable to open that."; false: "Hello! How can I help?", "He said \"I can't come\"."); `refusal_is_retried_once_with_low_temperature` (fake LLM: first reply "I can't send WhatsApp messages.", then a `search_tools` call → the second request has the hint as its last user turn and `temperature <= TOOL_CALL_MAX_TEMPERATURE`, and the turn goes on to the tool); `second_refusal_is_final` (two refusals → exactly two model calls, no third); `small_talk_refusal_not_retried` (input "can you fly?" → reply "I can't fly." → one model call).
- Commit `brain: retry a refusal once with the tool hint`.

### Task 13: Refusals and timeouts don't go back into the history

**Files:** `packages/nova-brain/src/turn/history.rs` (`recent`).

- In `recent`, drop every `Model` turn whose text `is_refusal` or contains `you didn't answer in time`, **together with the `User` turn just before it**, so two requests are never merged into one.
- Tests: `refusal_pair_dropped_from_history` (`[U "send x", M "I can't send messages.", U "hello", M "Hi!"]` → `[U "hello", M "Hi!"]`); `timeout_pair_dropped_from_history`; `normal_pairs_kept`.
- Commit `brain: refusals and timeouts stay out of the model's history`.

Same gates as before after each task. Add what differed under "## Builder notes".

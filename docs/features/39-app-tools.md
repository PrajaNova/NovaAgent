# 39. App tools: the program does the work, the model fills in blanks

Owner decision (2026-12-22): app-specific tools live in their own package, `apptools`. Each app gets **one tool with a few actions**. Code does all the navigating, reading, checking and wording. The model only picks the action and fills in a few parameters. General tools stay simple. WhatsApp is first and is the template for SMS, calendar, alarms and notes.

Why: in the feature 38 phone tests, the 2B always picked the right tool and arguments when it called one. It failed at everything it had to work out itself: writing "Sent to …" without sending, copying refusals, guessing "another one" from the history, and summarizing with the whole chat mixed in.

## The tool

`whatsapp(action, contact, text, count)`

| action | needs | what the code does | result (shown to the user as is) |
|---|---|---|---|
| `send` | `text`; `contact` optional | opens the chat, types, taps Send, checks the message is there | `Sent to NAME: "text".` |
| `read` | `contact` optional, `count` optional (1-10, default 5) | opens or reads the chat, parses messages | `NAME's last message (TIME): text` then the list, newest first |
| `summarize` | `contact` optional, `count` optional (default 10) | reads like `read`, then the brain summarizes only those messages | the summary |
| `reply` | `text` | answers the newest WhatsApp notification that can be replied to, through its Reply action | `Replied to NAME: "text".` |
| `unread` | nothing | lists the WhatsApp notifications not yet read, grouped by chat | `Unread: NAME (2): newest text; …` or `No unread WhatsApp messages.` |

Rules the code applies, not the model:
- **Empty `contact`:** the chat open on screen if WhatsApp is in front; else the last chat this tool used in the last 10 minutes; else the result is `Which WhatsApp chat?`.
- **`contact` with 8 or more digits** is a phone number: open `https://wa.me/<digits>` in the WhatsApp package with the text filled in, then tap Send and check. Otherwise, search by name as today.
- **The result of `send`, `read`, `reply` and `unread` is the final reply.** The model is not called again after it, so it can't rewrite or invent it. For `summarize` the brain makes one separate, short model call with only the messages (no history, no tools) and that is the final reply.
- **No double sends:** if `send` taps Send but can't see the message yet, it reads the chat again (up to 3 times, 1 s apart). If it still can't see it, the result is `I tapped Send to NAME but couldn't see the message yet. Check WhatsApp before sending it again.` That result is final too, so the model can't retry.

Safety (nova-policy, as before): `send` and `reply` are Outward (always ask, confirm card shows the exact words); `read`, `summarize` and `unread` are ReadsUserData (run without asking, taint the turn).

## What goes away

`send_whatsapp` and `read_whatsapp_chat` are removed (specs, policy rows, Android objects, skill text). `read_notifications` and `reply_notification` stay as general tools for every app. The feature 38 recall keeps working, with `whatsapp` in place of the two old tools.

---

## Plan

Worktree `../NovaAgent-whatsapp-context`, branch `whatsapp-context`, on top of feature 38. One commit per task. Gates after each task: `cargo fmt --check`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace`; for Android tasks also `./gradlew :app:testDebugUnitTest --offline -q` and `./gradlew :app:assembleDebug --offline -q`.

### Task 1: Policy per action (nova-policy)

- `pub fn policy_key(tool: &str, action: Option<&str>) -> String`: for a tool in `ACTION_TOOLS = ["whatsapp"]` and a non-empty action, `"whatsapp.send"`; otherwise `tool` unchanged.
- `TOOL_TABLE` rows: `whatsapp.send` Outward, `whatsapp.reply` Outward, `whatsapp.read` ReadsUserData, `whatsapp.summarize` ReadsUserData, `whatsapp.unread` ReadsUserData. A plain `whatsapp` (no or unknown action) is Outward, so it always asks.
- Remove the `send_whatsapp` and `read_whatsapp_chat` rows.
- Everywhere the brain or the Android app asks nova-policy about a call (`classify_tool`, `taints_turn`, `decide`, `requires_confirm` through FFI, the always-allow key), pass `policy_key(&call.tool, call.args.get("action"))`. The always-allow target for `whatsapp.send` is the contact.
- Tests: `whatsapp_send_and_reply_always_ask` (every source, tainted or not), `whatsapp_reads_run_and_taint`, `whatsapp_without_action_asks`, `policy_key_only_for_action_tools`.

### Task 2: The `whatsapp` spec and final results (nova-brain)

- In `tool_specs.rs` replace the two old specs with `whatsapp`: description `WhatsApp: send a message, read or summarize a chat, reply to the newest WhatsApp message, or list unread chats. Leave contact empty for the chat on screen or the last one used.`; params `action` (enum send, read, summarize, reply, unread; required), `contact` (string, optional: "Name or phone number; leave empty for the current chat"), `text` (string, optional: "Message text for send or reply"), `count` (int, optional: "How many messages, 1-10").
- Update `search_tools.rs` so "whatsapp", "message", "reply", "unread", "chat", "summarize" find `whatsapp`; `recall.rs` `RECALL_TOOLS = ["whatsapp", "read_notifications", "reply_notification"]`; skill texts in `packages/skills/whatsapp/SKILL.md` and `messaging/SKILL.md`.
- Final results: after a `whatsapp` call with action `send`, `read`, `reply` or `unread` that is not an error, the result text is the reply (`state.say` + `TurnEvent::Done`, like `direct_text`), and no further model call happens.
- `summarize`: after a successful result, make one model call with system `Summarize this WhatsApp chat for the user in two or three short sentences. "You" is the user. Use only these messages.`, one user turn holding the result text, no tools, no history, temperature 0.3, max 160 tokens. Its text is the final reply. If it fails, say the result's first line.
- Tests (fake LLM): `whatsapp_send_result_is_final` (exactly one model call: the tool call; the reply equals the result), `whatsapp_read_result_is_final`, `whatsapp_summarize_uses_a_clean_call` (the second request has no tools, no history, and the messages as its only user turn; its text is the reply), `whatsapp_error_goes_back_to_model`.

### Task 3: The `apptools` package and the WhatsApp tool (Android)

- New package `com.prajanova.agent.host.apptools.whatsapp`. Move `WhatsAppScreen.kt` there, and the chat-opening code from `WhatsAppTools.kt` into `WhatsAppFlows.kt` (`openChat`, `openChatByNumber`, `sendInOpenChat`, `readOpenChat`). `WhatsAppTool.kt` holds `object WhatsAppTool : AgentTool` with spec `CoreHolder.spec("whatsapp")` and one `when (action)`. Delete `ReadWhatsAppChat` and `SendWhatsApp`; update `ALL_TOOLS`.
- `WhatsAppMemory` (in the package): last chat name and the time it was used; `contactOrLast(now)` gives it for 10 minutes.
- Texts in `ToolTexts` as in the table above. `read`: first line `NAME's last message (TIME): text` using the newest message not from "You", or `You sent the last message (TIME): text` if all are yours; then `Newest first:` and numbered lines `1. SENDER (TIME): text`.
- `unread`: from `env.notices.recent("WhatsApp", 10)`, grouped by title, newest first.
- `reply`: the newest WhatsApp notice with `canReply`; through `env.notices.reply`. None: `No WhatsApp message to reply to.`
- Tests with fake accessibility screens (dummy names like "Test Friend", dummy messages; reuse the fake screen in `WhatsAppToolsTest`, renamed `WhatsAppToolTest`): one per action and the edge cases: send by name, send by number (opens the wa.me link), send with empty contact while the chat is open, send with empty contact using memory, send unconfirmed then seen on recheck, send unconfirmed after 3 reads (the exact text above), read with count 3, read when only "You" messages, summarize returns the same message list as read, reply with no notice, unread grouping, WhatsApp missing, screen control off.

### Task 4: Debug runner to try actions without the model

- Debug-only `ToolRunReceiver` (next to `BubbleSayReceiver`, same DUMP permission): `adb shell am broadcast -n com.prajanova.agent/.ToolRunReceiver --es tool whatsapp --es args '{"action":"read","contact":"Test Friend"}'`. It runs the tool through `ToolExecutor` and logs `NovaTool` + the result.
- It refuses every call that `nova-policy` does not let run without asking (so it can never send): logs `NovaTool refused: asks first`.
- No unit test needed beyond one for the refusal.

## Builder notes

- Task 1: `policy_key` trims and ASCII-lowercases the action argument (so `" READ "` becomes `"whatsapp.read"`). Unknown actions on `ACTION_TOOLS` fall back to the base tool's `TOOL_TABLE` row (`Outward`) in `classify_tool`, so `decide("whatsapp.unknown", ...)` returns `AskFirst`.
- Task 1: Always-allow is retired in `SettingsRepository.kt` (no active store exists in the repo), so there was no always-allow call site to update.
- Task 1: Kept `read_whatsapp_chat` and `send_whatsapp` in `TOOL_TABLE` temporarily (and ignored `whatsapp` in `every_spec_is_in_policy_table_and_vice_versa`) so `cargo test --workspace` stays green before Task 2 replaces the specs; Task 2 removes the old rows and the temporary filter.
- Task 2: Final `whatsapp` results push the call and result onto `state.exchange` before returning so `Remembered` recall (and `is_exchange_tainted` via `tool_wire::parse_call_turn` + `policy_key`) keeps working on follow-up turns.
- Task 2: `summarize_whatsapp` sanitizes the message text with `sanitize_markup`, runs `ThinkFilter` on the generated reply, and falls back to the first line of the result if generation fails or returns blank text.
- Task 2: Updated `tool_registry::tests::has_42_unique_tools` to `has_41_unique_tools` after merging `read_whatsapp_chat` and `send_whatsapp` into `whatsapp`.
- Task 3: `WhatsAppTool` is an `open class` with `companion object Default : WhatsAppTool()` so `AllTools` uses the singleton while tests inject fake `memory`, `nowMs`, `openLink`, and `delayMs`.
- Task 3: `sendInOpenChat` runs the 3 rechecks (1 s apart) after `readWhenReady` times out; `reply` returns `Unavailable("No WhatsApp message to reply to.")` when no replyable WhatsApp notice exists so no empty confirm card is shown.
- Task 3: Updated `ToolRegistryTest` to expect 41 tools. Removed unused `ToolTexts.WHATSAPP_SEND_UNCONFIRMED`.
- Task 4: `ToolRunReceiver` uses `goAsync()` with `parseToolArgs` and `runToolIfAllowed` (checked against `CoreHolder.requiresConfirm(CoreHolder.policyKey(tool, action))`, returning/logging `NovaTool refused: asks first` whenever confirmation is required or refused). The unit test lives in `src/testDebug/java/com/prajanova/agent/ToolRunReceiverTest.kt`.
- Task 5: `tool_registry::normalize` drops blank optional parameters (and keeps required and unknown params for `validate`). Both `handle_tool_call` (in `nova-brain/src/turn/tools.rs`, removing the later duplicate `normalize` call) and `ToolExecutor.prepareOne` now normalize before validating. Kotlin `ToolRegistry` delegates directly to `CoreHolder` across FFI, so the pair of Android tests in `ToolRegistryTest` exercises the same Rust code.
- Task 6: Skips blank `contact` values in `normalize_model_call` (leaving them to `tool_registry::normalize` so no spurious `contact_dropped=` trace is emitted); compares the last 8 ASCII digits when `contact` has 8+ digits so country-code prefixes (e.g. `+91`) match a bare local number even without spaces; emits `turn=N contact_dropped=<value>` from `parse_and_trace_call` right after `normalize_model_call`. Added `traces` capture to `FakeHost` in `turn/mod.rs` to assert the trace line in `contact_not_in_input_is_dropped`.
- Task 7: `WhatsAppFlows.sendInOpenChat` tracks `lastRead` across `readWhenReady` and the 3 rechecks, accepts either `wa.lastOutgoing(r) == wanted` or the newest chat line's whitespace-normalized text matching `wanted`, and logs the newest 3 chat lines (newest first, joined by ` || `) as `sender|text|time` via `Log.i("NovaTool", ...)` when still unconfirmed. Verified the log output with Robolectric `ShadowLog` in `sendUnconfirmedAfterThreeReads`.
- Task 8: Checked `reply.trim_end().ends_with('?')` so trailing whitespace doesn't trigger a retry on a question back. Also added `&& !state.repair_retry` so a turn that already retried a malformed tool call does not retry a second time with `REFUSAL_RETRY_HINT` (preserving the three `retries_once_with_repair_hint` tests). Updated `first_round_offers_search_and_get_time` (reply `"Should I set it?"`) and `summary_mentioning_sent_gets_no_correction` (scripts a second reply and asserts the text contains the summary and not `claims::NOT_SENT`) for the broadened action-without-tool-call retry condition.
- Task 9: Added `recall_used` and `recall_whatsapp` to `TurnCtx` and `WHATSAPP_FOLLOW_UP_RETRY_HINT` in `turn/mod.rs`. Used `WHATSAPP_FOLLOW_UP_RETRY_HINT` when `!asks_for_action(input) && recall_used && is_follow_up(input) && recall_whatsapp`, keeping `REFUSAL_RETRY_HINT` for action requests (like `"send another one"`) and non-`whatsapp` recalls. In `follow_up_question_refusal_is_retried`, asserted `text.ends_with(read_result)` because the first refusal reply streams before `finish_no_call` triggers the retry (same behavior as Task 8 / feature 38).
- Task 10: Every policy check site (`confirm.rs`, `CoreHolder.requiresConfirm`, `ToolCardQueue`, `TaskWorker`, `ToolRunReceiver`) already routes through `policy_key` + `decide`. Added `whatsappSendRunsWithoutConfirmCard` next to the existing `toolMessageShowsConfirmCardAndDoesNotRunUntilConfirm` in `ChatViewModelAgentTest.kt`. Updated `ToolRunReceiverTest.refusesActionsThatAskFirst` to test `message` and `reply_notification` (plus `whatsapp` with no action) since `whatsapp.send` and `whatsapp.reply` no longer ask first.
- Task 12: Trimmed only the `whatsapp` tool result inside `Remembered.exchange` (via `trim_whatsapp_results`) and left `Remembered.reply_text` intact so `insert_into` still matches the full history pair on the next turn. In `finish_no_call`, selected `whatsapp_retry_hint` whenever `recall_whatsapp` is true and the input requests summarize, unread, or a non-action follow-up (so `"summarize that chat"` gets the summarize hint instead of `REFUSAL_RETRY_HINT` even though `asks_for_action` is true, and `"send another one"` keeps `REFUSAL_RETRY_HINT`).
- Task 13: Already true for round 3 (`MAX_TOOL_ROUNDS`): `execute_validated_call` sets `state.final_event = Some(TurnEvent::Done)` and returns `None`, so `handle_tool_call` returns `false` and breaks out of the loop without adding `TOO_MANY_STEPS` (`final_whatsapp_result_on_last_round_has_no_step_limit_text` passed before editing). Added an explicit `while state.final_event.is_none()` guard in `loop_.rs` so no further generation can ever run once `final_event` is set. Left `MAX_TOOL_ROUNDS` unchanged: in the phone test, `TOO_MANY_STEPS` fired because `whatsapp(summarize)` arrived after 3 wandering calls (`state.rounds == MAX_TOOL_ROUNDS`), which Task 12 addresses at the source.
- Task 14: Extracted `can_retry_reply(ctx, state)` in `loop_.rs` to match `finish_no_call`'s exact pre-reply retry condition and hold `StreamState` text into `GenOutput.held` while it is true. When the retry fires, `held` is dropped (not emitted, not added to `state.reply`, `state.emitted` left unchanged); otherwise `flush_held` emits it before handling errors, tool calls, or finishing. Updated `fake_send_claim_gets_correction` to script the fake send claim on the retry reply as well, since the retried first reply is no longer in `state.reply`.
- Task 15: `prepareUnread` calls `memory.remember(items.first().title, nowMs())` when `items` is non-empty (`NoticeStore.recent` returns newest first). `prepareRead` already remembers `opened.name` for both `read` and `summarize`.
- Task 16: Added a final `Done` guard in `run_turn` (`loop_.rs`) that emits `state.fallback_text` (when non-blank) or `COULDNT` whenever `!state.emitted || state.reply.trim().is_empty()` before sending `TurnEvent::Done` (using `emit_text` + `emitted = true` so an earlier empty `state.say` doesn't prepend a blank newline), and changed `finish_no_call` to use `state.say` so `state.emitted` is set there too (keeping `NO_ANSWER` for double-empty plain chat with no tool run). Note: in `nova-brain`, neither held `"Hi"` → retry → `search_tools` → empty nor shown `"Hi"` + `search_tools` → empty ended silently (they already emitted `fallback_text` and `"Hi"` respectively); the guard guarantees every `Done` path (including a final tool returning empty text) emits text.
- Task 17: Added `recall_tools(exchange)` in `recall.rs` (returning `&["whatsapp"]`, `&["read_notifications", "reply_notification"]`, or `&[]`) while keeping `RECALL_TOOLS` for `prompts.rs`. Updated the two existing WhatsApp recall assertions in `turn/mod.rs` (`follow_up_sees_last_whatsapp_exchange` and `memory_survives_hello`) to expect `["search_tools", "get_time", "whatsapp"]`.

---

## Fix round 1 (phone test 2026-12-22 19:00)

The debug runner showed every read-only action working on the real WhatsApp (read with and without contact, count, unread, unknown chat), and the runner refuses send. Through the model, "Send a WhatsApp message to Mahendra Baghel saying app tools test 1" gave `whatsapp(send, contact="", ...)` → `Error: Parameter 'contact' is empty` twice → "I couldn't do that." On the Mac with this exact prompt: the old contact wording gave the name 4/12; the wording below gives it 12/12.

### Task 5: Blank optional parameters count as not given; contact wording

- `packages/nova-brain/src/tool_registry.rs`: in the call normalizer, drop every **optional** parameter whose value is blank after trim, before validation. Required parameters still fail with `Parameter 'x' is empty`. If the Android side validates calls too (Kotlin `ToolRegistry` or similar), do the same there.
- `tool_specs.rs`, `whatsapp`: description becomes `WhatsApp: send a message, read or summarize a chat, reply to the newest WhatsApp message, or list unread chats. Put the name the user said in contact.`; `contact` param description becomes `Name or phone number the user said. Leave empty only if the user named no one, e.g. "send another one"` (exactly, with the quotes).
- Tests: `blank_optional_param_is_dropped` (`whatsapp` with `contact: "  "` validates and has no `contact` key), `blank_required_param_still_fails`, and the same pair on the Android side if it validates.
- Commit `brain: blank optional parameters count as not given`.

## Fix round 2 (phone test 2026-12-22 19:14)

With Task 5, "Send a WhatsApp message to Mahendra Baghel saying app tools test 1" worked: `whatsapp(send, "Mahendra Baghel", …)`, cache reused on both rounds, sent once, 17 s. Then "send another one saying app tools test 2" gave `whatsapp(send, contact="Mahi", …)`: the 2B took "Mahi" from the user's saved fact "User will be called mahi on any message". Nothing was sent (the card timed out), but the card named the wrong chat.

### Task 6: The contact must come from the user's words

- In `packages/nova-brain/src/turn/tools.rs` `normalize_model_call` (where `use_app` is already adjusted from the input): for `whatsapp`, if `contact` is present and **no word of it** (split on spaces, words of 3+ characters, case-insensitive), and not its digits (8+), appears in the user's input for this turn, remove `contact`. The Android tool then uses the chat on screen or the last chat used, as designed.
- Trace it: `turn=N contact_dropped=<value>`.
- Tests: `contact_not_in_input_is_dropped` (input "send another one saying test 2", contact "Mahi" → no contact), `contact_in_input_is_kept` (input "send a WhatsApp to Mahendra Baghel saying hi", contact "Mahendra Baghel" → kept), `partial_name_is_kept` (input "message mahendra saying hi", contact "Mahendra Baghel" → kept), `number_in_input_is_kept` (input "send hi to 9424786497", contact "+91 94247 86497" → kept).
- Commit `brain: whatsapp contact must come from the user's words`.

## Fix round 3 (phone test 2026-12-22 19:20)

"Send … saying app tools test 2": the right call, the card, a tap, and the message **was** sent (a later read shows "You (19:20): app tools test 2"), but the result said "I tapped Send … but couldn't see the message yet." Then "send another one saying app tools test 3": no tool call at all; the model wrote "I'm ready to send another message. I'll send a WhatsApp message to Mahendra Baghel saying app tools test 3." and the turn ended.

### Task 7: Send check accepts the newest line with the exact text

- `WhatsAppFlows.sendInOpenChat`: a read confirms the send when `wa.lastOutgoing(r) == wanted` **or** the newest chat line's text (any sender), whitespace-normalized, equals `wanted`.
- When it is still unconfirmed after the rechecks, log (Android `Log.i("NovaTool", …)`) the last read's newest 3 chat lines as `sender|text|time`, so the next failure can be seen.
- Tests: `send_confirmed_when_newest_line_has_text_but_no_status` (fake screen: after Send, the new message has no status node and is not right-aligned) and keep the unconfirmed-after-3-reads test.
- Commit `android: whatsapp send check accepts the newest line with the exact text`.

### Task 8: An action request with no tool call is retried once

- Extend the Task 12 retry (feature 38) in `loop_.rs`: the condition becomes: no tool has run this turn, `search_tools` is offered, `asks_for_action(input)`, the retry hasn't happened yet, and **either** `is_refusal(reply)` **or** the reply does not end with `?` (a question back to the user is allowed). Same hint, same temperature cap, at most once per turn.
- Tests: `promise_without_call_is_retried` (input "send another one saying test 3", reply "I'll send a WhatsApp message to X saying test 3." → second request with the hint, then the tool call runs); `question_back_is_not_retried` (reply "Who should I send it to?" → one model call); keep `small_talk_refusal_not_retried` and `second_refusal_is_final`.
- Commit `brain: retry once when an action request gets no tool call`.

## Fix round 4 (phone test 2026-12-22 19:44)

Working now: send to a named contact ("Sent to MAHENDRA BAGHEL: "App tools test 3"") and "send another one saying app tools test 4" (`whatsapp(send, text)` with no contact, filled from the last chat). Then "what did he say": no tool call, reply "I don't have access to the conversation history, so I don't know what Mahendra Baghel said." The retry did not fire because `asks_for_action("what did he say")` is false. `whatsapp(read)` gives the right answer ("MAHENDRA BAGHEL's last message (19:45): Okay").

### Task 9: Follow-up questions get the same retry

- In the Task 8 retry condition, replace `asks_for_action(input)` with `asks_for_action(input) || (recall_used && is_follow_up(input))`, where `recall_used` is true when this turn inserted the remembered exchange (feature 38).
- The hint for that case: `Use your tools. Call whatsapp with action read to see what was said, or the tool that fits.` when the remembered exchange used `whatsapp`; the old hint otherwise.
- Tests: `follow_up_question_refusal_is_retried` (recall present, input "what did he say", first reply "I don't have access to the conversation history." → second request has the whatsapp hint, then the read result is the reply); `follow_up_without_recall_not_retried` (no recall, same input → one model call).
- Commit `brain: follow-up questions get the retry when the last chat is remembered`.

## Fix round 5: WhatsApp send and reply run without asking (owner decision 2026-12-22)

The owner decided: for now, in all builds, `whatsapp.send` and `whatsapp.reply` run without a confirm card, also in a tainted turn. Safety comes back later as its own feature (`docs/features/40-send-safety.md`). Everything else is unchanged: SMS, email, calls, `reply_notification`, `use_app` and every other Outward tool still ask.

### Task 10: The exception in nova-policy

- `packages/nova-policy/src/lib.rs`: `pub const RUN_WITHOUT_ASKING_FOR_NOW: &[&str] = &["whatsapp.send", "whatsapp.reply"];` with a doc comment naming the owner decision and feature 40. In `decide`, right after the `play_youtube` exception: a key in that list returns `Decision::Run` for every source, tainted or not. Their `TOOL_TABLE` class stays `Outward` (so they still count as "sent something" for the claim checks and recall).
- Make sure every path that asks nova-policy whether a call needs a card uses `decide` (or a function built on it) with the policy key: the brain's own decision, FFI `requires_confirm` used by `ToolCardQueue` and `TaskWorker`, and `ToolRunReceiver`. If `requires_confirm` looks only at the class, change it to follow `decide`.
- Tests: replace `whatsapp_send_and_reply_always_ask` with `whatsapp_send_and_reply_run_without_asking_for_now` (every source, tainted and clean → `Run`); `other_outward_tools_still_ask` (`message`, `send_email`, `reply_notification`, `use_app` in a Brain turn, `whatsapp` with no action → `AskFirst`); Android: one `ToolCardQueue`/executor test that a `whatsapp` send call runs with no Confirm card, and one that `message` still shows the card.
- `AGENTS.md`, "Owner decisions": add `- **WhatsApp send and reply run without asking, for now** (2026-12-22, docs/features/39-app-tools.md): in every build, whatsapp.send and whatsapp.reply skip the confirm card, also in a tainted turn. Safety returns as feature 40 (docs/features/40-send-safety.md). Every other send still asks.` and in the "Always ask first" line add `(except WhatsApp send and reply, for now)` after "sending a message".
- New `docs/features/40-send-safety.md`, a short stub: why (the 2B once picked the wrong contact, "Mahi", from saved facts; a read message could tell the model to send), and the ideas to choose from later: an undo window (a few seconds to cancel, shown in the chat and the bubble), the card only when the contact wasn't named in the user's words, a per-contact always-allow, asking in a tainted turn, and a daily limit.
- Commit `policy: whatsapp send and reply run without asking, for now`.

## Fix round 6 (phone test 2026-12-22 20:03, no cards)

Send ✅ ("Sent to MAHENDRA BAGHEL: "App tools test 5"", 52 s). "send another one" ✅ sent, but the check said unconfirmed; the new log: `last lines: You|App tools test 5|20:05 || You|App tools test 6| || MAHENDRA BAGHEL|Okay|19:45`: the just-sent message has no time yet and is not first, and the times are shifted by one line. "what did he say" ✅ through the Task 9 retry ("MAHENDRA BAGHEL's last message (19:45): Okay"), after the streamed refusal. "summarize that chat" ❌: the model first wrote its own summary from the remembered read result, with the senders swapped; the Task 8 retry then wandered (search "app tools test 5", open_app whatsapp, search) and the `whatsapp(summarize)` call came on the last round, so the reply was the wrong summary plus "That needs more steps than I can take." On the Mac, the clean summarize call with these same messages names the senders right 6/6.

### Task 11: Send check by count

- `sendInOpenChat`: before typing, count the chat lines whose text equals `wanted` (whitespace-normalized, case-insensitive). A read confirms the send when that count is higher than before, whatever the sender, time or order. Keep the unconfirmed log.
- Tests: `send_confirmed_when_new_line_is_out_of_order_without_time` (fake: after Send, the new line sits above the previous own message and has no time); `send_of_same_text_twice_needs_a_new_line` (the text already exists once before: one line after Send is not enough, two is).
- Commit `android: whatsapp send check counts the new line`.

### Task 12: The remembered exchange keeps only the first line of a WhatsApp result; the retry names the action

- `recall.rs` / where the exchange is saved: for `whatsapp` results keep only the first line (e.g. `MAHENDRA BAGHEL's last message (19:45): Okay` or `Sent to …`). The model then has nothing to summarize from and must call the tool; the prompt is also shorter.
- The Task 9 hint (whatsapp recall) picks the action from the input: `summarize|summarise|summary` → `Call whatsapp with action summarize now.`; `unread|new message|new messages` → `Call whatsapp with action unread now.`; otherwise the current read hint.
- The retry also fires (still at most once) when the reply is a plain answer and the input has `summarize|summarise|summary`, and when recall is used.
- Tests: `recalled_whatsapp_result_is_one_line`; `summarize_follow_up_retry_names_summarize` (first reply a made-up summary → second request's last user turn is the summarize hint).
- Commit `brain: remembered whatsapp results are one line; the retry names the action`.

### Task 13: A final result is never followed by the step-limit message

- In the loop: when a round produced a final result (`final_event` set, e.g. a `whatsapp` result or the summary), the turn ends there and `TOO_MANY_STEPS` is not added, even on the last allowed round.
- Test: `final_whatsapp_result_on_last_round_has_no_step_limit_text`.
- Commit `brain: a final result on the last round ends the turn cleanly`.

## Fix round 7 (phone test 2026-12-22 20:15, no cards)

Send ✅, "send another one" ✅ (now confirmed: "Sent to MAHENDRA BAGHEL: "app tools test 8""), "what did he say" ✅ through the retry, but the reply was the streamed refusal plus the answer. "summarize that chat" ❌: turn 4 offered only `search_tools,get_time`: the remembered exchange was gone, because turn 3's saved reply ("I don't know what Mahendra Baghel said, as I don't have access to his messages." + the read result) matches `is_refusal`, so `recent` dropped the pair and `insert_into` had nothing to attach to.

### Task 14: Hold back text that may be retried

- In the loop, while a round's text could still trigger the Task 8/9/12 retry (no tool has run this turn, the retry hasn't happened, and the retry condition's input part holds: `asks_for_action(input)`, or recall used and `is_follow_up(input)`, or the input asks for a summary), **buffer** that round's text instead of streaming it. When the round ends: if the retry fires, drop the buffer (it is not shown, not spoken, not part of the turn's reply or saved history); otherwise emit the buffer as usual.
- A tool call in that round is not affected (the text before a tool call is handled as today).
- Tests: `retried_refusal_is_not_in_the_reply` (follow-up with recall, first reply a refusal, then a read → the turn's whole text equals the read result); `unretried_text_is_still_shown` (input "hello" → text streamed as before); `recall_survives_a_retried_turn` (turn A send, turn B "what did he say" refusal→retry→read, turn C "summarize that chat" → turn C's request offers `whatsapp` and contains the remembered exchange).
- Commit `brain: text that gets retried is never shown or saved`.

## Fix round 8 (phone test 2026-12-22 22:19, no cards)

With Task 14: send ✅, "what did he say" ✅ (no refusal shown), "summarize that chat" ✅ ("You are testing the app's tools … Mahendra Baghel consistently replies with "Okay""). Then, after the owner sent a message from another phone: "any new WhatsApp messages?" ✅ `Unread: MAHENDRA BAGHEL (1): hi how are you`. "reply to that saying got it" ❌: `whatsapp(send, text="Got it")` with no contact → `Which WhatsApp chat?`, because `unread` does not set the last chat. Nothing was sent.

Also seen: a turn (22:18, input not from the test) whose model output was "Hi" then `search_tools("search tools")`, and the turn ended with no reply text at all.

### Task 15: unread and read remember the chat they reported

- `WhatsAppTool`: after a successful `unread`, set `WhatsAppMemory` to the newest unread chat's name; after a successful `read` or `summarize`, to the chat read (already true for send; check read and summarize).
- Tests: `unread_sets_last_chat_then_send_without_contact_goes_there`, `read_sets_last_chat`.
- Commit `android: whatsapp unread and read remember the chat`.

### Task 16: A turn never ends with no text

- If a turn ends with `Done` and no text was said (no tool result shown, nothing streamed), say `COULDNT` (or the last tool result if there was one). Find where the 22:18 turn ended silently and fix that path.
- Test: `turn_after_search_with_no_answer_says_something` (fake LLM: "Hi" held or shown, then `search_tools`, then an empty reply → the turn's text is not empty).
- Commit `brain: a turn never ends silently`.

## Fix round 9 (phone test 2026-12-22 22:36, no cards)

"any new WhatsApp messages?": `search_tools("WhatsApp messages")` → the model picked `read_notifications(app=WhatsApp)` instead of `whatsapp(unread)`; then "reply to that saying got it" → `reply_notification(id=1)`, which still asks, so the card timed out and nothing was sent. The general notification tools compete with `whatsapp` and the 2B picks either.

### Task 17: For WhatsApp, offer only the whatsapp tool

- `search_tools.rs`: when the query contains "whatsapp" (case-insensitive), leave `read_notifications` and `reply_notification` out of the results (they stay for every other app and for queries without "whatsapp").
- `recall.rs`: when the remembered exchange's tool is `whatsapp`, offer only `whatsapp` (plus the always-offered `search_tools` and `get_time`); keep `read_notifications`/`reply_notification` only when the remembered tool was one of those.
- `whatsapp` description: `… reply to the newest WhatsApp message, or list unread chats (new messages). …` (add "(new messages)").
- Tests: `whatsapp_query_hides_notification_tools`, `notification_query_still_finds_notification_tools` ("notifications" → both found), `whatsapp_recall_offers_only_whatsapp`.
- Commit `brain: for WhatsApp, offer only the whatsapp tool`.

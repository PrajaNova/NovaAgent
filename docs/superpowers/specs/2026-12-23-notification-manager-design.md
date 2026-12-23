# Notification manager: one `notifications` tool

Branch `feat/notification-manager`. Owner brainstorm 2026-12-23.

## Why
Small on-device models are bad at sorting and summing up a pile of raw notifications. So the tool's code does that work (collect, group, count, trim) and the model only reads out what the tool hands it, or writes a few short lines from a clean, small input. Like the `whatsapp` and `youtube` tools: one tool, a few actions, each action does its own job fast. Tools never call each other; the model picks the next call.

## What the user sees
- "What did I miss?" / "any notifications?" → `summary`: "You got 2 new on WhatsApp (Mom 2), 3 on Gmail, 1 on Messages." People first, at most 5 lines.
- "Read my WhatsApp notifications" / "what did Mom say?" → `read`: the full text, filtered by app or person, newest first, each with an id.
- "Reply for me" → Nova asks "What should I say to Mom?", the user says it, `reply` sends it through the notification's own Reply action.
- "Suggest something" → `suggest`: Nova gives 2–3 short reply options that fit that chat ("1. On my way 2. Can I call you in 10 min? 3. Sure, see you then"). The user says "send 2" or "2 but say 20 min", and `reply` sends it.

## Goals
- One `notifications` tool with actions `summary`, `read`, `reply`, `suggest`.
- All notification code in one place: Android `host/apptools/notifications/` (listener, tool, reply); grouping/summary text in the Rust core so the Mac app can share it later.
- `read_notifications`, `reply_notification` and `whatsapp unread` move into it and are removed, so the model has one tool for this job.
- Fast Mac test loop (below) before phone tests.

## Non-goals (this branch)
- No `nova-policy` rule changes: confirm cards, taint and the feature 39 WhatsApp rule stay as they are. No OTP/banking hiding yet (planned in `docs/features/notifications.md` §1, later).
- No storing notifications on disk, no learning who matters, no background triage.
- No second model call inside a tool.

## Anti-goals
- The model inventing counts or senders. Counts and names come only from the tool text.
- A reply going to the wrong chat ("reply to that" must hit the notification the user means).

## Approaches considered (suggestions)
- **A. Tool collects, main model writes (picked by owner).** `suggest` returns the last few messages of that chat in a tight form plus one line asking for 3 short replies; the model writes them in its normal reply. No core change, the model's cached prompt between turns stays reused, so the next turn stays fast.
- B. Tool runs its own focused generation and the model reads out the result. Cleaner prompt, but needs a new Android→Rust model path and throws away the cached prompt, so the next turn is seconds slower on the S22. Can be added later behind the same `suggest` action if A's options are weak.

## Decided
- `reply` with no `text` does not send: it returns a line that makes the model ask "What should I say to <name>?".
- `reply` takes the id from `read`/`suggest`; with no id it uses the newest repliable notification of the person/app talked about.
- Policy: the new keys get the same classes the old tools have today, which is only a table entry, not a rule change: `notifications` joins `ACTION_TOOLS`; `notifications.summary`, `.read`, `.suggest` are `ReadsUserData` (like `read_notifications`); `notifications.reply` is `Outward` (like `reply_notification`, so it shows the card as today).
- `search_tools` finds it from "missed", "unread", "alerts", "inbox", "notifications", "reply", "suggest a reply".

## Test loop
1. On the Mac: build `llama-server` from `~/bench-llamacpp/llama.cpp` and serve the phone's default model (`qwen35-2b-q40.gguf`, Qwen3.5-2B Q4_0) with `--jinja` so tool calls work.
2. Phone reaches it through `adb reverse tcp:8080 tcp:8080` (nothing open on the network); in NovaAgent set the hosted model to OpenAI-compatible at `http://127.0.0.1:8080/v1`. Typed chat only, as the hosted path is.
3. Iterate on tool texts and spec wording with fast turns. Then switch back to the on-device model and run the same requests on the phone.
4. Silent requests only at night; deny every reply card in automated tests.

Phone checks: notifications from 3+ apps give right names and counts in at most 5 lines; "what did Mom say" then "suggest something" gives 2–3 options; "send 2" shows the card with option 2's words (deny it); "reply for me" asks what to say.

## Left to the builder
How many messages `suggest` packs (start with the last 5 of that person, text trimmed); exact wording of the tool texts; how the Rust grouping is exposed over FFI.

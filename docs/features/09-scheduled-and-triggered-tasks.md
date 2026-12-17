# Feature 9: Scheduled and condition-triggered tasks

Status: time-based tasks built (2026-12-16) in `schedule/` and `agent/tools/ScheduleTask.kt`. Conditions ("when the battery drops below 15%") are not built. The code differs from the idea below:
- "Every morning at 7 give me my briefing" calls `schedule_task`, always with a card. The request is kept in the user's own words, without the time. The Scheduled screen lists tasks, adds suggested ones, and turns them on or off; a task's page edits, runs or deletes it.
- An exact alarm starts an expedited WorkManager job: WorkManager's own delay can be hours late on a phone left alone overnight.
- A run is read-only by construction: the model gets **no tools**. Code reads the calendar, notes, notifications, battery or the web (by the words of the request) and the model only writes the answer. With tools, Gemma 4 E2B said "I will check your calendar..." and called none.
- The answer is a notification. A failure (no memory, no model, over 150 s) is a notification too. A run missed while the phone is off is skipped. A web search that finds nothing is tried once more, then the notification says so.
- Adding, turning on or running a task asks for the notification permission first: without it Android drops the answer silently (seen 2026-12-17).
- On the S22 Ultra: alarm to briefing in 8 s; two tasks in the same minute with the screen off in 37 s. Debug hook: `SpikeReceiver --es task "..."`.
- Not checked: deep Doze overnight, and alarms after a reboot.

Original idea, copied from Mika (2026-12-16):
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; NovaAgent runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
"Every morning at 7 give me my briefing", "when I get home turn Wi-Fi on", "tell me if the battery drops below 15%". A task runs at a time or when a condition holds.

## Mika reference
`TriggerRuntime.startTrigger` is the single entry for scheduled, restart and condition-passed runs; a condition is checked by a read-only run before the task fires. Scheduled/non-present origins are refused on payment steps.

## Design
- `Trigger(id, kind: TIME | CONDITION, schedule, request, enabled)` in Room; WorkManager runs time triggers (we already use it for reminders).
- A fired trigger starts a normal turn with the stored request, flagged `origin = scheduled`.
- Scheduled turns may only use SAFE read-only or SAFE tools; anything with a confirm card posts a notification with the card instead of acting.
- Condition checks (battery, charging, Wi-Fi name is not available by policy) are code, not model calls.
- `schedule_task` tool with a confirm card to create; list and delete in Settings.

## Safety
No outward action (call, message, delete, toggle) ever runs unattended; the notification asks for a tap.

## Prerequisites
Morning briefing skill (04) as the first user.

## Open questions
Exact alarms vs WorkManager flex windows; battery cost of condition polling (use broadcast receivers, not polling).

## Update (2026-12-16): AnythingLLM Mobile
They have a `createScheduledJob` tool (implementation not read). One thing is confirmed from their `openInApp`: tools that need a person to tap a card **return early and are hidden when a job runs unattended**. Same rule as ours: unattended turns get no outward tools. See [23](23-tool-review-vs-anythingllm-mobile.md).

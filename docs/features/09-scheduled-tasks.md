# Feature 9: Scheduled tasks

Status: **time tasks built** (2026-12-16), phone-tested by day. Named routines and condition triggers are **planned**. Rewritten 2026-12-23: this doc replaces `09-scheduled-and-triggered-tasks.md` and folds in feature 08 (named routines); both old docs are in git history.

## Summary
NovaAgent does things without being asked each time: at a set time ("every morning at 7 give me my briefing"), by a short name ("bedtime"), or when something on the phone changes ("when the battery drops below 15%"). One rule for all three: nothing that would ask first runs unattended.

## 1. Time tasks (built)

How it works today:
- "Every morning at 7 give me my briefing" calls `schedule_task` (`host/phone/ScheduleTask.kt`; Mac: `ScheduleTaskTool.swift`). It is `Outward` in `nova-policy`, so it always shows a card. The request is kept in the user's own words, without the time.
- Tasks are saved in `nova-store` (`tasks.rs`). Settings > Scheduled lists them, adds suggested ones and turns them on or off; a task's page edits, runs or deletes it (`ScheduledScreen.kt`, `ScheduledTaskScreen.kt`).
- `TaskScheduler` keeps one exact alarm (`setExactAndAllowWhileIdle`) per task for its next run; the alarm starts an expedited WorkManager job (`TaskWorker`). WorkManager's own delay can be hours late on a phone left alone overnight. `TaskAlarmReceiver` re-arms every task after a reboot, a clock change or a time-zone change.
- A run is read-only by construction (`runUnattended`): the model gets **no tools**. `search_tools` picks what the request needs; code reads the calendar, notes, notifications, battery or the web, skipping any tool that `nova-policy` says must ask, and the model only writes the answer. With tools, the small model said "I will check your calendar..." and called none.
- The answer is a notification. A failure (no memory, no model, over 150 s) is a notification too. A run missed while the phone is off is skipped. A web search that finds nothing is tried once more, then the notification says so.
- Adding, turning on or running a task asks for the notification permission first: without it Android drops the answer silently (seen 2026-12-17).
- Measured on the S22 Ultra: alarm to briefing in 8 s; two tasks in the same minute with the screen off in 37 s. Debug hook: `SpikeReceiver --es task "..."`.

Still to check on the phone:
- A run after a night of deep Doze.
- Tasks firing again after a reboot (the receiver exists; never tested).
- With Qwen3.5-2B, the default model since these numbers were measured.

The notification channel makes a sound (`IMPORTANCE_DEFAULT`), so test runs by day, or schedule only silent requests at night.

## 2. Named routines (planned, was feature 08)

"Save this as bedtime" stores the tool calls of the last turn that worked under that name; "bedtime" later replays them without the model writing each step.

Why: a skill like `bedtime` costs about 5 model rounds (`search_tools`, `skill_read`, one per tool, the reply), and features 42 to 45 measured one round after a search at 14 to 28 s on the S22. A routine is one round to find and call it, then the steps run straight away. It only helps for a fixed set of actions repeated often; anything that changes each time ("message X about Y") stays a skill or a user skill (feature 34).

Design:
- Saved routines go in `nova-store`: name, the tool calls with their arguments, and a hash of each tool's spec. A routine whose tool spec changed stops working and says so.
- `run_routine(name)` is a tool the model finds with `search_tools`, like any other (no router, owner decision 2026-12-22). `save_routine` asks first (`Outward`), and its card shows every step.
- Every step goes through `nova-policy` as usual. Harmless steps (alarm, torch, brightness, volume, open an app) run; sends and toggles ask; after a step that reads notes, notifications or the web, later steps ask too.
- Direct tools only. Screen taps are never saved: a recorded tap hits the wrong button when the screen changes.
- The calls come from the turn's own history. Run records (feature 17) are not needed.
- A routine can also be scheduled (section 1). Then the unattended rule applies: harmless and read-only steps run, and any step that would ask becomes a notification to tap (see "Prepare & Ask" in feature 34) instead of running.

## 3. Condition triggers (planned)

"Tell me when the battery drops below 15%", "when I plug in, give me tomorrow's calendar", "when headphones connect, resume my music".

- Conditions are code, not model calls: Android broadcasts (battery low or level, charging started or stopped, headphones connected), never polling.
- No location permission (owner decision): "when I get home" and Wi-Fi names are not possible.
- A trigger fires a time task's run (section 1) or a routine (section 2), with the same unattended rule.
- Battery cost: only broadcast receivers that Android still delivers to a manifest receiver or a running app; check each one on Android 16.

Worth it? Only the battery and charging triggers are clearly useful; build them after routines, when a real request needs one.

## Safety
- No outward action (call, message, delete, toggle) ever runs unattended; the notification asks for a tap.
- Unattended runs get no tools the model can call; code does the reads.
- Every allow, ask or refuse rule stays in `nova-policy`.

## Order
1. Phone checks for section 1 (Doze, reboot, Qwen3.5-2B).
2. Named routines, if the same actions are really repeated.
3. Battery and charging triggers.

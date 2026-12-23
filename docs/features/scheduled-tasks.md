# Scheduled tasks and routines

## Built: tasks at set times
- "Every morning at 7 give me my briefing" calls `schedule_task` (always a card). Saved in `nova-store` (`tasks.rs`); Settings > Scheduled lists, edits, runs, turns on or off and deletes tasks.
- One exact alarm per task starts an expedited WorkManager job (`TaskWorker`); `TaskAlarmReceiver` re-arms after a reboot or a clock change.
- A run is read-only: the model gets no tools. `search_tools` picks what to read, code reads it (skipping anything `nova-policy` says must ask), the model writes the answer, and it arrives as a notification. Failures (no model, over 150 s) are notifications too.

## To build

### 1. Named routines
"Save this as bedtime" stores the tool calls of the last turn that worked; "bedtime" replays them without a model round per step. A skill like `bedtime` costs about 5 model rounds (14 to 28 s each after a search on the S22); a routine costs one.
- `nova-store` keeps the name, the calls with their arguments, and a hash of each tool's spec. A routine whose tool changed stops and says so.
- `run_routine(name)` is found with `search_tools` (no router). `save_routine` asks first and its card shows every step.
- Every step goes through `nova-policy` as usual. Direct tools only: screen taps are never saved.
- Build it only if the same set of actions is really repeated. Anything that changes each time stays a skill.

### 2. Prepare and ask
A scheduled run that finds something needing a reply attaches a staged action (tool, arguments, one-line summary) to its notification. Tapping it opens the chat on a normal tap-only card, checked again by `nova-policy` at tap time. Nothing is ever sent unattended.

### 3. Battery and charging triggers
"Tell me when the battery drops below 15%", "when I plug in, give me tomorrow's calendar". Android broadcasts, never polling; a trigger fires a task or a routine with the same unattended rule. No location, so no "when I get home".

## Not doing
Other condition triggers, until a real request needs one.

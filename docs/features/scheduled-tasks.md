# Scheduled tasks and routines

## Built: tasks at set times
- "Every morning at 7 give me my briefing" calls `schedule_task` (always a card). Saved in `nova-store` (`tasks.rs`); Settings > Scheduled lists, edits, runs, turns on or off and deletes tasks.
- One exact alarm per task starts an expedited WorkManager job (`TaskWorker`); `TaskAlarmReceiver` re-arms after a reboot or a clock change.
- A run uses the same turn loop as chat (`taskBrain` with the full tool registry and skills). `nova-policy` `decide_rule_step` lets only reads run (nothing ever asks), a web search only ever searches the rule's own request text, and the answer arrives as a notification. Failures (no model, over 150 s) are notifications too.

## Built: rules (owner design 2026-12-23, `docs/superpowers/specs/2026-12-23-scheduled-rules-design.md`)
- A rule is a trigger (a time, or a WhatsApp message from a contact, optionally only inside a time window), an action (`agent`: a read-only turn through the chat loop; `send_text`: the same words; `write_reply`: the model writes a reply from up to the last 10 messages and the user's note) and a mode (`auto` sends by itself; `ask_me` posts a notification with one Send button, stale after 12 hours or the rule's next run).
- Created by talking: the `schedule` skill and the flat `schedule_task` arguments, checked and described in `nova-brain::rules`; one tap-only card shows the whole rule.
- Code does every send; the model only writes words; recipient and app come from the saved rule. Message rules reply through the notification's own Reply action, so they work locked; a timed WhatsApp send with the phone locked is skipped and reported as failed.
- `RuleMatcher` (fed by `NovaNotificationListener`) fires a message rule at most once per chat per 15 minutes, never for group chats, and never on the re-post after our own reply.
- Every send posts a quiet "Sent to …" notification; Settings > Scheduled shows each rule's last run.
- Screens (Settings > Scheduled): the list (Stitch 28) shows each rule with what, when and its last run; a tap opens its history (Stitch 70), the last 30 runs with copy, and a Send button on the newest waiting run of a timed "ask me first" rule (12 hours); its tune button opens the rule editor (Stitch 55): what starts it, the hours, what it does, and whether it asks first.
- Still to do: trying the screens and the full agent tool loop for `agent` rules on the phone.

## To build

### 1. Named routines
"Save this as bedtime" stores the tool calls of the last turn that worked; "bedtime" replays them without a model round per step. A skill like `bedtime` costs about 5 model rounds (14 to 28 s each after a search on the S22); a routine costs one.
- `nova-store` keeps the name, the calls with their arguments, and a hash of each tool's spec. A routine whose tool changed stops and says so.
- `run_routine(name)` is found with `search_tools` (no router). `save_routine` asks first and its card shows every step.
- Every step goes through `nova-policy` as usual. Direct tools only: screen taps are never saved.
- Build it only if the same set of actions is really repeated. Anything that changes each time stays a skill.

### 2. Battery and charging triggers
"Tell me when the battery drops below 15%", "when I plug in, give me tomorrow's calendar". Android broadcasts, never polling; a trigger fires a task or a routine with the same unattended rule. No location, so no "when I get home".

## Not doing
Other condition triggers, until a real request needs one.

---
name: Alarms and timers
description: Set an alarm, start a countdown timer, or set a reminder.
tools: set_alarm, set_timer, remind
triggers: alarm, alarms, wake, timer, timers, countdown, countdowns, remind, reminder, reminders
---
1. For an alarm at a time of day, call set_alarm with time (e.g. "07:00" or "7am") and optional label.
2. For a countdown, convert the duration to integer seconds and call set_timer with seconds and optional label.
3. For a reminder at a date and time, call remind with text and at in the user's words (e.g. "tomorrow 9am").
Example, user: set a timer for 2 minutes -> call set_timer with seconds=120.
Reply in one short sentence confirming the alarm, timer or reminder.

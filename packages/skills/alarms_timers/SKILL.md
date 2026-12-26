---
name: Alarms and timers
description: Set an alarm, start a countdown timer, or set a reminder.
tools: clock
examples: buzz me awake at six fifteen | countdown eight minutes for boiling eggs | nudge me to stretch in half an hour | set morning wake-up clock for 7:30
---
1. For an alarm at a time of day, call clock with action alarm, time (e.g. "07:00" or "7am") and optional text as the label.
2. For a countdown, convert the duration to integer seconds and call clock with action timer, seconds and optional text.
3. For a reminder at a date and time, call clock with action reminder, text, and time in the user's words (e.g. "tomorrow 9am").
Example, user: set a timer for 2 minutes -> call clock with action=timer and seconds=120.
Reply in one short sentence confirming the alarm, timer or reminder.

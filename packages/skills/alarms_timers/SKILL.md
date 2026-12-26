---
name: Alarms and timers
description: Set an alarm, start a countdown timer, or set a reminder.
tools: clock
examples: buzz me awake at six fifteen | countdown eight minutes for boiling eggs | alert me to take medicine thirty minutes from now | set morning wake-up clock for 7:30 | set buzzer for six am | set alram for 8 45 | start a 10 min timr | remidner to call the vet at 4 | alarm for weekday mornings at 7 | timer for 3 minutes tea steep | ping me tmr morning at nine | put a countdown for 45 seconds
search: alarm | wake alarm | morning buzzer | countdown timer | kitchen countdown | focus timer | stopwatch | one time reminder | nudge alert | alram | alrm | timr | remidner | remnd
---
1. For an alarm at a time of day, call clock with action alarm, time (e.g. "07:00" or "7am") and optional text as the label.
2. For a countdown, convert the duration to integer seconds and call clock with action timer, seconds and optional text.
3. For a reminder at a date and time, call clock with action reminder, text, and time in the user's words (e.g. "tomorrow 9am").
Example, user: set a timer for 2 minutes -> call clock with action=timer and seconds=120.
Reply in one short sentence confirming the alarm, timer or reminder.

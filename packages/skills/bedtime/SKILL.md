---
name: Bedtime
description: Wind down for the night: alarm, quiet settings, battery check.
tools: clock, phone_settings, notes
---
1. Ask for the wake-up time only if the user did not say it. Then call clock with action alarm.
2. Call phone_settings with action info. If the battery is under 30% and not charging, tell the user to plug in.
3. Call notes with action list and mention any note about tomorrow.
4. If the user asked for it, call phone_settings with action turn_off and setting wifi or bluetooth. Never switch anything off unasked.
5. Reply in 2 or 3 short sentences: the alarm time, the battery, anything for tomorrow.

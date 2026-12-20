---
name: Bedtime
description: Wind down for the night: alarm, quiet settings, battery check.
tools: set_alarm, toggle, device_info, list_notes
triggers: bedtime, going to sleep, good night, wind down
---
1. Ask for the wake-up time only if the user did not say it. Then call set_alarm.
2. Call device_info. If the battery is under 30% and not charging, tell the user to plug in.
3. Call list_notes and mention any note about tomorrow.
4. If the user asked for it, call toggle to turn off Wi-Fi or Bluetooth. Never switch anything off unasked.
5. Reply in 2 or 3 short sentences: the alarm time, the battery, anything for tomorrow.

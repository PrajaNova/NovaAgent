---
name: Morning briefing
description: A short start-of-day summary: calendar, battery, notes, new messages, commute.
tools: calendar, device_info, notes, notifications, maps
examples: give me my morning rundown | brief me to start the day | catch me up on today calendar battery and alerts | daily morning overview before work | mornig briefing pls | whats my day looking like | start of day summary with commute | run my morning update | tell me today events notes and battery | quick morning catch up | brief me before I leave home | overview of calendar alerts and notes today
search: morning briefing | start of day summary | daily morning update | morning rundown | day overview | commute and calendar | battery and alerts | agenda and notes | mornig brief | morning catch up | daily overview | morning status
---
1. Call calendar with action read and range today. Give each event's time and title.
2. Call device_info. Note the battery level and whether it is charging.
3. Call notes with action list. Pick the notes that matter today.
4. Call notifications with action summary. The summary gives counts and names only, so say how many new and from whom; do not promise or invent their content.
5. Only if the user named a destination, call maps with action routes for it.
6. Reply in 3 to 5 short sentences. Start with today's date from the system prompt. Say plainly if a step found nothing.

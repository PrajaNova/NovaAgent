---
name: Morning briefing
description: A short start-of-day summary: calendar, battery, notes, new messages, commute.
tools: read_calendar, device_info, list_notes, notifications, compare_routes
---
1. Call read_calendar with range today. Give each event's time and title.
2. Call device_info. Note the battery level and whether it is charging.
3. Call list_notes. Pick the notes that matter today.
4. Call notifications with action summary. The summary gives counts and names only, so say how many new and from whom; do not promise or invent their content.
5. Only if the user named a destination, call compare_routes for it.
6. Reply in 3 to 5 short sentences. Start with today's date from the system prompt. Say plainly if a step found nothing.

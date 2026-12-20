---
name: Calendar
description: Read calendar events, add a new event, or schedule a repeating task.
tools: read_calendar, add_event, schedule_task
triggers: calendar, calendars, event, events, meeting, meetings, appointment, appointments, schedule, agenda, daily, weekdays, weekends
---
1. To check upcoming events, call read_calendar with range (today, tomorrow, or week).
2. To add an event, call add_event with title, start (in the user's words, e.g. "tomorrow 9am"), and optional end and location.
3. For a repeating request (every day, weekdays, weekends), call schedule_task with request (without the time), time (24h HH:mm), and days.
Example, user: what's on my calendar today -> call read_calendar with range=today.
Reply with the event times and titles, or one short sentence confirming what you added.

---
name: Schedule
description: Make NovaAgent do something by itself every day, every night, at a set time, or whenever someone messages: daily briefs, work news, goodnight messages, automatic replies, reminders to send.
tools: schedule_task
---
1. A time ("every night at 10", "weekdays at 7") is trigger time with time (24h HH:mm) and days. "When/whenever Mom messages" is trigger message with contact.
2. Same words each time ("send Mom goodnight") is action send_text with text and contact.
3. "Reply that…", "tell her…" when someone messages is action write_reply with note (what the reply should say).
4. A brief, news or summary is action agent with request (without the time). Add deliver only if it goes to someone else.
5. "Only at night", "between 10 and 8" sets window_from and window_to.
6. "Remind me to send…" or "ask me first" sets mode ask_me.
7. If a part is missing, ask one short question. Then call schedule_task once.
Reply in one short sentence saying what will happen and when.

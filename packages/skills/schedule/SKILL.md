---
name: Schedule
description: Create, list, change, pause, resume or delete scheduled rules that NovaAgent runs by itself every day, every night, at a set time, or whenever someone messages.
tools: schedule_task, list_rules, change_rule, delete_rule
examples: list my automated rules | pause the weekday morning routine | every night at ten text sam goodnight | remove the rule that sends weather summaries | scedule a daily 8am news brief | show all recurring tasks I saved | whenever dad texts reply busy | turn off my night auto reply rule | delte the monday summary automation | move my morning briefing rule to nine | resume the bedtime check-in rule | automate a nightly battery reminder
search: scheduled rule | repeating task | automation | cron routine | create rule | pause rule | resume rule | move rule time | delete rule | remove automation | whenever contact messages | auto reply rule | scheduld ruls | delte ruel
---
1. To see saved rules ("what rules do I have?"), call list_rules.
2. To create a new rule: a time ("every night at 10", "weekdays at 7") is trigger time with time (24h HH:mm) and days. "When/whenever Mom messages" is trigger message with contact.
   - Same words each time ("send Mom goodnight") is action send_text with text and contact.
   - "Reply that…", "tell her…" when someone messages is action write_reply with note.
   - A brief, news or summary is action agent with request (without the time). Add deliver only if it goes to someone else.
   - "Only at night", "between 10 and 8" sets window_from and window_to.
   - "Remind me to send…" or "ask me first" sets mode ask_me.
   - If a part is missing, ask one short question. Then call schedule_task once.
3. To change, move, pause or resume an existing rule, call change_rule with rule (its name or words from it) and only the fields to change (use enabled false to pause, true to resume).
4. To delete an existing rule, call delete_rule with rule (its name or words from it).
Reply in one short sentence saying what happened or will happen and when.

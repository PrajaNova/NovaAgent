---
name: Calendar
description: Read calendar events, add a new event, or schedule a repeating task.
tools: calendar, schedule_task
examples: put dentist visit on next monday morning | check my agenda for this week | book lunch with priya on friday | what appointments do I have coming up | any booked events on my calender friday | add team standup at 10am monday | schedule dinner with sara saturday night | am I free this thursday afternoon | show events for tomorrow | put doctor apointment on tuesday | block friday morning for deep work | any meetings left today
search: calendar event | agenda view | meeting slot | appointment booking | upcoming meetings | free busy check | weekly agenda | event invite | lunch booking | doctor slot | dentist visit | calender
---
1. To check upcoming events, call calendar with action read and range (today, tomorrow, or week).
2. To add an event, call calendar with action add, title, start (in the user's words, e.g. "tomorrow 9am"), and optional end and location.
3. For a repeating request (every day, weekdays, weekends), call schedule_task with request (without the time), time (24h HH:mm), and days.
Example, user: what's on my calendar today -> call calendar with action=read and range=today.
Reply with the event times and titles, or one short sentence confirming what you added.

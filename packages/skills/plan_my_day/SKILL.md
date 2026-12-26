---
name: Plan my day
description: A time-ordered plan from now to the evening, from your calendar and notes.
tools: calendar.read, notes.list, get_time, clock.reminder
pickable: true
hint: Anything fixed today? Gym at 6…
---
1. Call get_time for the current time.
2. Call calendar with action read and range today.
3. Call notes with action list. Pick the notes that are tasks for today.
4. Things the user named (like "gym at 6") are fixed events for the plan. A bare hour means its next time today: "6" at 11:00 is 18:00. Do not save, add or set them anywhere: just put them in the list.
5. Make a plan from now until the evening. Fixed events stay at their times. Put tasks in the free gaps, the most important first. Leave a short break between long blocks.
6. Reply as a list, one line each: "10:00–11:00 Team call". Times before now are left out.
7. If the calendar or notes found nothing, say so in one sentence.
8. Only read in steps 1–3. Do not call calendar add or notes save: the plan is your reply.
9. End with one question: "Want reminders for any of these?" Set nothing unless the user says yes; then call clock with action reminder, text and time for each one they chose.

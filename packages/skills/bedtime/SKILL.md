---
name: Bedtime
description: Wind down for the night: alarm, quiet settings, battery check.
tools: clock, device_info, toggle, notes
examples: help me wind down before sleep | bedtime routine for tonight | get the phone ready for overnight | night prep with alarm and battery | time for bed set me up | prep my phone for sleep pls | bedtime check alarm battery and notes | winding down for the nite | set up night routine with wifi off | check if battery will last overnight | ready to sleep alarm and tomorrow notes | bedtim checklist for tonight
search: bedtime routine | sleep prep | wind down night | overnight phone check | night checklist | sleepy setup | quiet mode night | night alarm battery | bedtim | nite routine | sleep checklist | prep for bed
---
1. Ask for the wake-up time only if the user did not say it. Then call clock with action alarm.
2. Call device_info. If the battery is under 30% and not charging, tell the user to plug in.
3. Call notes with action list and mention any note about tomorrow.
4. If the user asked for it, call toggle with on=false and setting wifi or bluetooth. Never switch anything off unasked.
5. Reply in 2 or 3 short sentences: the alarm time, the battery, anything for tomorrow.

---
name: Device
description: Read only: battery, storage, device info, current screen, or notifications. Changes nothing.
tools: device_info, read_screen, notifications
examples: how much free space is left on my phone | is the battery charging right now | read out recent unread banners | describe the active window contents | batery percentage pls | check my storag space | list visible items on my scren | any new notificaitons for me | show phone temperature and os version | summarize unread pings | scan the current app display | quick phone health and alert check
search: battery percent | charging status | free storage | disk space | phone temp | overheating check | android build | os version | visible screen text | screen buttons | unread alerts | new pings | batry | notifactions
---
1. For battery level, charging, temperature, free storage or Android version, call device_info.
2. To read what is on screen, call read_screen.
3. To check recent notifications, call notifications with action summary (or read) and optional who and limit (1-10).
Example, user: how much battery do I have -> call device_info.
Reply in 1 to 3 short sentences with the exact figures, screen items or notification senders and gists.

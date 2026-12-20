---
name: Device
description: Check battery, storage or device info, read the current screen, or read notifications.
tools: device_info, read_screen, read_notifications
triggers: battery, storage, space, charging, charge, temperature, android version, screen, notifications, notification, notif, unread, missed
---
1. For battery level, charging, temperature, free storage or Android version, call device_info.
2. To read what is currently on screen, call read_screen.
3. To check recent notifications, call read_notifications with optional app and limit (1-10).
Example, user: how much battery do I have -> call device_info.
Reply in 1 to 3 short sentences with the exact figures, screen items or notification senders and gists.

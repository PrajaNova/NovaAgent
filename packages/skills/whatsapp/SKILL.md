---
name: WhatsApp
description: Read, summarise, reply to and send WhatsApp messages.
tools: whatsapp, notifications, open_app
---
1. Call `whatsapp` with `action`: `send`, `read`, `summarize`, or `reply`.
2. Leave `contact` empty for the chat open on screen or the last chat used. Pass a name or phone number for a specific chat.
3. For `send` and `reply`, the user confirms first. Never say a message was sent unless the tool result says so.
4. For `summarize`, use `action: summarize` (not `read`).
5. To just open the app, call open_app with name WhatsApp.
Never tap Call, Pay, Delete or Archive.

---
name: Messaging
description: Read messages and mail, find the right person, draft a reply and send it after a tap.
tools: message, send_email, notifications, read_screen, whatsapp
examples: suggest a reply to that unread text | draft a quick message to ben | check who messaged me lately | answer the latest chat from neha | read unread pings from whatsapp | reply to that notification saying ok | write a messge to tara | check new texts and emails | suggest two replies for dad | shoot a quick reply to omar | summarize latest incoming messages | help me answer this chat on screen
search: unread messages | draft reply | reply suggestion | notification reply | answer chat | incoming pings | texts and emails | chat on screen | quick message reply | summarize incoming msgs | reply option | messge
---
1. Work out what the user wants: read, draft, or send.
2. To send a new message and the user named no app, ask: WhatsApp or text message? Do not ask when reading or replying to a notification.
3. To read, call notifications (`summary` for counts, `read` with `who` for the text) or whatsapp (read). Give who wrote and the gist. Use read_screen only if the chat is open.
4. Find the right person. If two match, let the user choose. Never guess a name or address.
5. If the user only wants a draft, show it and stop.
6. To reply to a notification, call notifications `reply` with `id` from `read` and `text` = the user's exact words. If they have not said the words, call `reply` without `text`; it asks them.
7. For "suggest something", call `suggest` and list the 2 or 3 options. On "send N", call `reply` with that option's text and the id from `suggest`.
8. Other sends: whatsapp (send or reply), message or send_email. Say "ready to send" until a tool result says it is done.
Adapted from Mika (wangzan101/Mika, Apache-2.0).

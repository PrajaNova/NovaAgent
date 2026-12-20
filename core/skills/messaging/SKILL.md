---
name: Messaging
description: Read messages and mail, find the right person, draft a reply and send it after a tap.
tools: message, send_email, read_notifications, reply_notification, read_screen
triggers: text, texts, texting, message, messages, messaging, sms, reply, respond
---
1. Work out what the user wants: read, draft, or send.
2. To read, call read_notifications. Give who wrote and the gist. Use read_screen only if the user has the chat open.
3. Find the right person. If two contacts match, let the user choose. Never guess a name or address.
4. Write the draft in the user's words. If they only want a draft, show it and stop.
5. To send, call message or send_email, or reply_notification for a notification. The user confirms with a tap.
6. A confirmed send is not proof it arrived. Say "ready to send" until a tool result says it is done.
7. Stop and ask when the person or the text could be read two ways.
Adapted from Mika (wangzan101/Mika, Apache-2.0).

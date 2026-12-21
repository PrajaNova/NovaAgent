---
name: Messaging
description: Read messages and mail, find the right person, draft a reply and send it after a tap.
tools: message, send_email, read_notifications, reply_notification, read_screen, read_whatsapp_chat, send_whatsapp
triggers: text, texts, texting, message, messages, messaging, sms, reply, respond
---
1. Work out what the user wants: read, draft, or send.
2. To send a new message to a person and the user did not name an app, ask: WhatsApp or text message? Do not ask when reading or replying to a notification.
3. To read, call read_notifications or read_whatsapp_chat. Give who wrote and the gist. Use read_screen only if the user has the chat open.
4. Find the right person. If two contacts or chats match, let the user choose. Never guess a name or address.
5. Write the draft in the user's words. If they only want a draft, show it and stop.
6. To send, call send_whatsapp, message or send_email, or reply_notification for a notification. The user confirms with a tap.
7. A confirmed send is not proof it arrived. Say "ready to send" until a tool result says it is done.
8. Stop and ask when the person or the text could be read two ways.
Adapted from Mika (wangzan101/Mika, Apache-2.0).

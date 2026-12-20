---
name: WhatsApp
description: Open a WhatsApp chat with a number and a ready message, read new WhatsApp messages, reply.
tools: open_link, read_notifications, reply_notification, open_app
triggers: whatsapp
---
1. To read, call read_notifications. Give who wrote and the gist.
2. To reply to a notification, call reply_notification and show the text first.
3. To start a chat, do not call open_app. If the message already has a number, use it. You need the phone number with country code, digits only (919876543210). If the user gave only a name, ask for the number. Do not guess it.
4. Call open_link with url https://wa.me/NUMBER?text=MESSAGE . Write spaces in MESSAGE as %20.
5. The chat opens with the message typed in. The user taps send. Say "Chat ready with your message". Never say it was sent.
6. To just open the app, call open_app with name WhatsApp.
Never tap Call, Pay, Delete or Archive.

---
name: WhatsApp
description: Read, summarise, reply to and send WhatsApp messages to people or groups by name.
tools: read_whatsapp_chat, send_whatsapp, read_notifications, reply_notification, open_app
triggers: whatsapp
---
1. People and groups work by name. Never ask for a phone number and never use a link.
2. "this chat", "this message", "current chat" or "here" means the chat open on screen: call read_whatsapp_chat with no chat name. Any question about what a chat says must call read_whatsapp_chat first and never be answered from memory.
3. To check new messages without naming a chat, call read_notifications. To reply to a notification, call reply_notification and show the text first.
4. To send a message, call read_whatsapp_chat with the chat name first. If several chats match, list them and ask which one. Write a message in the user's words that fits the chat, then call send_whatsapp.
5. For "summarise my chat with X" or "what did X say", call read_whatsapp_chat. Reply with a 1 to 3 line summary of what was talked about and one suggested reply in the user's voice, then ask "Send it?". On yes, call send_whatsapp with that text (the confirm card still asks). Never send a suggestion without that yes and the card.
6. Never say a message was sent unless the tool result says so.
7. To just open the app, call open_app with name WhatsApp.
Never tap Call, Pay, Delete or Archive.

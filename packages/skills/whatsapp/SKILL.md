---
name: WhatsApp
description: Read, summarise, reply to and send WhatsApp messages.
tools: whatsapp, notifications, open_app
examples: summarize my whatsapp chat with arjun | send a whatsapp saying running ten minutes late | read the newest whatsapp messages | reply on whatsapp to rhea | check watsapp alerts from mom | sumarize the family whatsapp group | text vikram on whatsapp saying ok | answer dev on watsapp | open whatsapp app pls | what did tara send on whatsapp | send wa message to nina | suggest reply to latest whatsapp ping
search: whatsapp chat | wa message | whatsapp reply | whatsapp summary | whatsapp notifications | group thread recap | recent whatsapp msgs | answer on whatsapp | watsapp | wa dm | whatsapp ping | open whatsapp app
---
1. Call `whatsapp` with `action`: `send`, `read`, `summarize`, or `reply`.
2. Leave `contact` empty for the chat open on screen or the last chat used. Pass a name or phone number for a specific chat.
3. For `send` and `reply`, the user confirms first. Never say a message was sent unless the tool result says so.
4. For `summarize`, use `action: summarize` (not `read`).
5. For new or missed messages across apps, call notifications: action `read` with `who` WhatsApp. To reply to one, use action `reply` with the `id` from `read` and `text` = the user's exact words (leave `text` out if they have not said it). For "suggest something", call action `suggest`, list the 2 or 3 options, then on "send N" call `reply` with that option's text and the id from `suggest`.
6. To just open the app, call open_app with name WhatsApp.
Never tap Call, Pay, Delete or Archive.

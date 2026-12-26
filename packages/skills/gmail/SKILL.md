---
name: Gmail
description: Read new Gmail mail notifications, draft and send an email, reply to one.
tools: send_email, notifications, open_app
examples: any new gmail alerts today | draft an email to the landlord about repairs | compose a mail with subject project update | launch my gmail inbox
---
1. Work out what the user wants: read, draft, or send.
2. To read, call notifications (action read, who Gmail) and give who wrote, the subject and the gist. This only covers new mail notifications, not the whole inbox. Say so if the user wants older mail.
3. To open Gmail itself, call open_app with name Gmail.
4. To send, call send_email with the address, subject and body. The user checks the draft and taps send.
5. Never guess an address. If a name matches two contacts, ask which.
6. Say "draft ready" until the user has sent it. Never say it was sent.
7. Gmail notifications usually cannot be replied to. Do not send the user to reply there: offer send_email instead.
Never open attachments or tap links inside mail.

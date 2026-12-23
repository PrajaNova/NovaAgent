# Feature 10: "What did I miss?"

Status: **partly built**: reading and replying work. Plan rewritten 2026-12-23: hide OTPs and banking first, then a grouped summary made in code.

## Summary
"What did I miss?" gets a short answer: who wrote, in which app, what matters, and no one-time codes or bank alerts. The code groups the notifications, and the model only reads the groups out.

## Built
- `NovaNotificationListener` keeps the last 50 notifications in memory only (`Notices.kt`: title up to 80 characters, text up to 300). It needs Settings > Notification access. Group summaries, ongoing notifications and NovaAgent's own are skipped.
- `read_notifications` (`host/phone/NoticeTools.kt`) returns 5 by default and at most 10, newest first, one line each: id, app, who, text, how long ago, and whether it can be answered.
- `reply_notification` answers through the notification's own Reply action, after a tap-only card that shows the exact words.
- Reading notifications taints the turn in `nova-policy`: every later action in it asks first.
- `search_tools` finds the tool from "missed", "unread", "alerts", "inbox".
- WhatsApp has its own `unread` and `summarize` in the `whatsapp` tool (feature 39).
- Scheduled runs (feature 09) and the morning briefing skill read notifications too.

## Why more is needed
- **OTPs and bank alerts reach the model.** The listener keeps every notification. On the phone model that stays on the phone, but with the hosted model on (feature 28) the text leaves it, and a one-time code must never do that.
- **A 2B model groups badly.** Given 10 raw lines, it repeats them or drops some. Code can count and group exactly.
- **Raw lines don't fit.** A result is capped at 600 characters per 2,048 tokens of window (1,200 at the default 4,096). Ten lines of up to 300 characters don't fit; a grouped summary of all 50 does.

## Plan

### 1. Hide one-time codes and banking (first)
- A notification is **hidden** when its text looks like a one-time code ("OTP", "one-time", "verification code", "security code", "do not share" near a 4 to 8 digit number), or it comes from a banking, payment, password or authenticator app.
- The rule is in the Rust core (`nova-policy`, next to the taint rules), so Android and Mac share it. The app list is package names (banks, UPI and payment apps, password managers, authenticators), and the user can add more in Settings.
- Hidden notifications are not dropped: the result says "1 hidden (one-time code from Messages)", so the user knows something came and can open it themselves. Their text never goes to any model, and `reply_notification` refuses them.
- Check on the S22 first: Android 15 and later may already blank OTP text for listeners like ours ("sensitive notifications"). If it does, the text rule is a second guard, and the app list still matters for bank alerts.

### 2. A grouped summary made in code
- `read_notifications` gets `mode: summary`, for "what did I miss". Code builds it from all kept notifications (up to 50), not just 10:
  - messages first (WhatsApp, SMS, Telegram, mail), grouped by person: `Mom (WhatsApp) 3, newest 10 min ago: "call me when free"`;
  - then other apps as counts: `YouTube 2 · Amazon 1 (delivery today)`;
  - then hidden ones as a count;
  - at most 5 groups with their newest line each, then "and N more".
- The model gets the groups and replies in at most 5 short lines. Asking about one person or app ("what did Mom say") still uses the normal list with `app` and the ids, so replying keeps working.
- "Urgent first" means only what code can see: messages before other apps, and a person who wrote several times before one who wrote once. No learned importance (dropped below).

### 3. Mark notification text as untrusted (with feature 11)
Notification text in chat turns goes inside `<untrusted source="notifications">`, as screen text and scheduled reads already do. Taint already stops actions; this stops the model following instructions written in a message. Built with [11](11-risk-gate-and-untrusted-tags.md).

## Tests on the phone
Reading is silent, so these tests are fine at night. Never tap Allow or Send on a reply card; use Deny.
- Send yourself an SMS with a fake OTP ("123456 is your OTP, do not share"): "what did I miss" says one hidden code and never shows the digits. The same with the hosted model on.
- With 10 or more notifications from 3 or more apps: the reply names the people and apps correctly, in at most 5 lines, with nothing made up.
- "What did Mom say" then "reply to that": still shows the reply card.

## Dropped
Background triage, learning which senders matter, and storing notifications on disk. Staging reply cards from a scheduled run is "Prepare & Ask" in feature 34.

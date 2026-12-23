# Notifications: "What did I miss?"

## Built
- `NovaNotificationListener` keeps the last 50 notifications in memory only (title up to 80 characters, text up to 300). Needs Settings > Notification access.
- `read_notifications` returns 5 by default, at most 10, newest first. `reply_notification` answers through the notification's own Reply action after a tap-only card.
- Reading notifications taints the turn. `search_tools` finds the tool from "missed", "unread", "alerts", "inbox".

## To build

### 1. Hide one-time codes and banking (first)
OTP text reaches the model today, and with the hosted model on it would leave the phone.
- Hidden: text that looks like a one-time code ("OTP", "verification code", "do not share" near a 4 to 8 digit number), and notifications from banking, payment, password and authenticator apps (a package list the user can add to).
- The rule is in `nova-policy`, so Android and Mac share it.
- The result still counts them ("1 hidden: one-time code from Messages"); their text never goes to a model, and `reply_notification` refuses them.
- First check on the S22 whether Android already blanks OTP text for listeners like ours.

### 2. A grouped summary made in code
`read_notifications` gets `mode: summary` for "what did I miss". Code groups all kept notifications: messages first, by person (`Mom (WhatsApp) 3, newest 10 min ago: "call me when free"`), then other apps as counts, then the hidden count; at most 5 groups. The model reads the groups out in at most 5 lines. "What did Mom say" still uses the normal list, so "reply to that" keeps working.

## Phone tests
Silent, so fine at night. Deny every reply card.
- A fake OTP SMS: the reply says one hidden code, never the digits; the same with the hosted model on.
- 10+ notifications from 3+ apps: names and counts right, at most 5 lines.
- "What did Mom say", then "reply to that": the reply card shows.

## Not doing
Learning which senders matter, background triage, storing notifications on disk.

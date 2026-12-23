# Notifications: "What did I miss?"

## Built
- `NovaNotificationListener` keeps the last 50 notifications in memory only (title up to 80 characters, text up to 300). Needs Settings > Notification access.
- One `notifications` tool (`host/apptools/notifications/`) with four actions: `summary` (grouped in the Rust core: "2 on WhatsApp, 3 on Gmail"), `read` (full text, 5 by default, at most 10, newest first; `who` matches app or title), `suggest` (the core builds the chat context and the model writes 2 to 3 options) and `reply` (through the notification's own Reply action, after a tap-only card; no text asks "What should I say to Mom?" and sends nothing).
- `suggest` and `reply` use `id` if given, else the newest notification you can reply to from `who` (person or app), else the newest one you can reply to.
- Reading notifications taints the turn. `search_tools` finds the tool from "missed", "unread", "alerts", "inbox".

## To build

### 1. Hide one-time codes and banking (first)
OTP text reaches the model today, and with the hosted model on it would leave the phone.
- Hidden: text that looks like a one-time code ("OTP", "verification code", "do not share" near a 4 to 8 digit number), and notifications from banking, payment, password and authenticator apps (a package list the user can add to).
- The rule is in `nova-policy`, so Android and Mac share it.
- The result still counts them ("1 hidden: one-time code from Messages"); their text never goes to a model, and `notifications` `reply` refuses them.
- First check on the S22 whether Android already blanks OTP text for listeners like ours.

### 2. A grouped summary made in code (built: `notifications` action `summary`)
For "what did I miss". Code groups all kept notifications: messages first, by person (`Mom (WhatsApp) 3, newest 10 min ago: "call me when free"`), then other apps as counts, then the hidden count; at most 5 groups. The model reads the groups out in at most 5 lines. "What did Mom say" still uses the normal list, so "reply to that" keeps working.

## Phone tests
Silent, so fine at night. Deny every reply card.
- A fake OTP SMS: the reply says one hidden code, never the digits; the same with the hosted model on.
- 10+ notifications from 3+ apps: names and counts right, at most 5 lines.
- "What did Mom say", then "reply to that": the reply card shows.

## Not doing
Learning which senders matter, background triage, storing notifications on disk.

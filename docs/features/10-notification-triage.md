# Feature 10: "What did I miss?"

Status: partly built; narrowed 2026-12-16. Idea from Mika.

## Already built (with feature 03)
`read_notifications` and `reply_notification`. `DracoNotificationListener` keeps the last 50 notifications in memory only, and needs Settings → Notification access.

## Left to build
- Summarise recent notifications in at most 5 lines, grouped by app or person, with urgent ones first.
- `read_notifications` returns at most 10, and its result is cut to 600 characters (`PhoneBrain.MAX_RESULT_CHARS`), so a summary needs more room or grouping in code first.
- Leave out notifications from banking and password apps, and text that looks like an OTP.
- Notification text is untrusted: it already taints the turn; wrapping it is part of [11](11-risk-gate-and-untrusted-tags.md).

## Dropped
Background triage, learning which senders matter, and storing notifications on disk.

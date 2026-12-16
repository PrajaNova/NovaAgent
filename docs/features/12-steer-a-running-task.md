# Feature 12: Correct a running task

Status: idea, after the task loop in [03](03-accessibility-screen-control.md); narrowed 2026-12-16. Idea from Mika.

## Summary
While a screen task runs, the user can say "no, the other one" and the task adapts. Stop already exists.

## Design
- The task loop checks for a new user message between steps and adds it as a user turn before the next model call.
- In Talk mode, speech goes to the running task instead of starting a new turn.
- A correction never approves a confirm card.

## Dropped
Mika's other message types (Redirect, Answer, HandBack). Handing back is [18](18-hand-back-to-user.md).

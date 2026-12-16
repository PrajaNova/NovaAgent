# Feature 12: Talk while it works (steer a running task)

Status: idea, copied from Mika (2026-12-16).
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; Draco runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
While a multi-step task runs, the user can say "stop", "no, the other one", "also add milk" and the task adapts instead of restarting.

## Mika reference
`RunInbox` carries Steer / Redirect / Answer / Confirm / HandBack / Cancel messages into a running task; "Talk while it works" in the README.

## Design
- `TurnInbox` per running turn (a Channel the `PhoneBrain` loop reads between rounds).
- Messages: `Cancel` (exists as Stop), `Steer(text)` appended as a user turn before the next model round, `Answer(text)` when the agent asked a question.
- Voice (Talk mode) routes new utterances to the inbox when a task is running.
- Only meaningful for long tasks (feature 03, picture search); short turns finish before anyone can interject.

## Prerequisites
Feature 03 (long-running screen tasks) makes it worth building.

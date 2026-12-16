# Feature 13: Front desk and task workers

Status: idea, copied from Mika (2026-12-16).
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; Draco runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
A light chat agent talks with the user and hands long jobs to task workers that run in the background with their own step budget, reporting back with a result card.

## Mika reference
`FrontDesk` per conversation dispatches tasks via `dispatch_task`, `add_to_task`, `answer_task`, `cancel_task`, `read_task_result`. Tasks are `TaskRun`s with a `RunSpec` (goal, tools allowed, read-only flag, step budget). Sub-agents (`spawn_agent`, 15 steps) are read-only and can't spawn further.

## Design
- Keep one turn loop for chat; add a `TaskRun` for work that takes more than ~10 s (picture search, screen tasks, briefing).
- A foreground service holds the task (we have `TurnService`); the chat shows a task card with progress and Stop.
- One task per conversation at a time; a queue for scheduled ones.
- Read-only sub-tasks (e.g. check 6 pictures) can run while the chat stays usable, but only one model call at a time (single engine).

## Prerequisites
Feature 12 (steering) and 03 (screen tasks). Don't build it for short turns.

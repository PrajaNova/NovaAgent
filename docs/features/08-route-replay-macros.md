# Feature 8: Named routines

Status: idea, narrowed 2026-12-16 (was "route replay and macros"). Idea from Mika.

## Summary
The user names a set of tool calls ("save this as bedtime") and later runs it by name, without the model.

## Design
- "Save this as bedtime" stores the calls of the last turn that worked, under that name. The name then triggers a `run_macro` tool.
- Every step keeps its confirm card; a routine never skips a tap.
- A routine stops being valid if one of its tools' specs changes (hash of the spec).
- Direct tools only. Screen taps can't be saved.

## Dropped
Automatic replay of earlier requests: recorded taps can hit the wrong button when a screen changes.

## Prerequisites
[17 run records](17-run-records-and-replay-viewer.md) supplies the calls to save.

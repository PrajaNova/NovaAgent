# Feature 8: Route replay and macros (skip the model for repeated tasks)

Status: idea, copied from Mika (2026-12-16).
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; Draco runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
When the same request has worked before, replay its recorded tool calls without calling the model. Also lets the user name a routine ("bedtime") made of several tools.

## Mika reference
`RouteReplay` replays a previously successful route for a similar task and falls back to the model when a step doesn't match.

## Why for Draco
Our turns cost 1-3 s of model time and a small chance of a wrong call. A replay is instant and exactly repeatable ("battery", "play my playlist", "turn on bedtime mode").

## Design
- After a turn where every tool ran OK and the user didn't undo it, store `(normalized request, [ToolCall])` with a use count.
- Exact or near match (normalized words, edit distance) for requests seen >= 2 times: show the same confirm cards, run the stored calls.
- User macros: "save this as bedtime" stores the calls under a name; the name becomes a trigger for a `run_macro` tool.
- Anything with a confirm card keeps its card on replay; replays never skip a tap-guarded step.
- Replay is invalidated if a tool's spec changes (hash of the spec).

## Prerequisites
Skills as files (04) shares the storage idea; macros can be skills with fixed steps.

## Open questions
Parameter slots ("set a timer for N minutes") need extraction, so v1 replays only parameter-free routes.

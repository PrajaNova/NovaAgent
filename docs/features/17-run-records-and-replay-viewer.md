# Feature 17: Run records and a step viewer

Status: idea, copied from Mika (2026-12-16).
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; NovaAgent runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
Keep a short log of what each task did (the model's call, the tool, the result, the time) and show it in a viewer, so a wrong action can be understood and fixed.

## Mika reference
`RunRecordStore` keeps run records for 7 days; the README advertises replayable step logs.

## Design
- Room table `run_step(turnId, round, toolCall, resultHead, ms)`; 7-day retention, 100 turns max.
- Debug builds already log `NovaBrain` and `NovaTiming`; this brings a trimmed version into a Settings viewer.
- Never stores screen text of password fields or file contents, only the first 160 characters of a result.
- Doubles as the data for named routines (08) and as the eval corpus.

## Prerequisites
None. Useful before features 03 and 08.

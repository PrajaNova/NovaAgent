# Feature 14: Evidence and sources under answers

Status: idea, copied from Mika (2026-12-16).
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; Draco runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
Answers that come from files, screens or the web show where they came from, and numbers and names in the answer are checked against the tool results before posting.

## Mika reference
`EvidenceLedger` feeds a system-generated "sources" list under each answer; `Verifier` and `Grounding` exist but final-answer review is off by default, so answers are marked unverified.

## Draco today
`ToolSpec.directReply`: a counted sentence from the tool replaces the model's (the model miscounted 5 files as 3 or 4). Sources are shown as file cards.

## Design
- Generalize `directReply`: tools may return `Evidence(items, summarySentence)`; the chat shows the sentence and source chips.
- Post-check for model-written answers after read tools: any number or file name in the reply must appear in the tool result, else the reply is replaced by the tool's sentence or flagged "unverified".
- For `read_file`, show the file name and the span used.

## Prerequisites
None. Small, high value, extends what exists.

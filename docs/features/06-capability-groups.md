# Feature 6: Capability groups with entry tools

Status: due (2026-12-16): there are now 33 tools, past the ~25 this was waiting for. Idea from Mika.
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; NovaAgent runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
Group tools (phone, files, web, notes, screen) and offer only a group's entry tool at first; calling it adds that group's tools for the rest of the turn. Keeps the prompt small as tools multiply.

## Mika reference
Capabilities (phone / web / sandbox / calls / subagents) are assembled per run by `CapabilityProvider`; only an entry tool is offered and calling it expands the group. One class per tool declares its capability, risk and batching.

## Why for NovaAgent
We offer 3 to 8 tools by keyword today (`AgentTool.triggers`). That works up to roughly 25 tools; after features 03/05/09 we'll pass it, and keyword misses silently hide tools.

## Design
- `AgentTool.group` (e.g. `files`, `screen`, `notes`); `ToolGroup` entry tool with a one-line description of what the group does.
- Round 1 offers core tools plus the entry tools of groups whose triggers match; after the model calls an entry tool, the next round offers that group's tools.
- Keep keyword triggers as the first filter, so most turns stay one round.
- Budget check stays in `PhoneBrain.offeredTools` (counts the schema tokens).

## Prerequisites
None. Do this when the tool count passes ~25 or when a keyword miss is seen in real use.

## Open questions
Does an extra round cost too much latency (~1.2 s)? Measure with the NovaTiming log.

## Update (2026-12-16): AnythingLLM Mobile's way
For small models they cap tools at **4 on device** and, when more apply, rank tools by relevance with a ~20 MB reranker model (`ms-marco-MiniLM-L6-v2`), then unload it. Reranker needs a second model in RAM and a download, so it does not suit our 4 GB budget. Our keyword triggers plus entry tools stay the plan. The 4-tool cap is worth testing: try offering at most 4 tools per turn and see if Qwen3 1.7B picks the right one more often. Loop limits are in [21](21-tool-loop-limits.md).

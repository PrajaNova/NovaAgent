# Feature 21: Tool-loop limits for small models

Status: mostly built; check list below (2026-12-16). Idea source: AnythingLLM Mobile.
Reference: `Mintplex-Labs/anythingllm-mobile`, GPL-3.0, idea only. Read `ToolsManager/index.ts` and `toolLimits.ts` on 2026-12-16.

## Summary
Hard limits that keep a 1.7B model from looping or flooding its own small context with tool output.

## AnythingLLM Mobile reference
- One tool call is run per round.
- `maxToolCalls`: after that many calls, one last round runs with tools switched off so the model must answer.
- `maxToolResultChars`: tool output is cut before it goes back to the model.
- On-device tool limit is 4, cloud 10.

## What we already have
- Result cap: `PhoneBrain.MAX_RESULT_CHARS = 600` and a read cap sized by free memory.
- Skills get 6 rounds (commit 4b54ccb).

## To check and add
- [ ] Is there a final tools-off round when the round limit is hit, or does the turn just stop? If it stops, add the forced answer round.
- [ ] Does one call run per round, or can the model emit several? Keep one for the on-device model.
- [ ] Per-turn total tool-call cap (not only rounds), shown in the DracoTiming log.
- [ ] Tool limit per turn: we offer 3 to 8 by keyword; confirm the prompt budget check still holds after skills added `skill_read`.

## Tests
Round limit reached gives a text answer, not a silent stop. Oversized result is cut with an ellipsis.

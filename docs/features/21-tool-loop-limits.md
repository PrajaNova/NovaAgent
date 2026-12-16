# Feature 21: Tool-loop limits

Status: one item left; build it with the task loop in [03](03-accessibility-screen-control.md). Checked against `PhoneBrain.kt` on 2026-12-16.

## Already in the code
- One tool call per model round.
- `MAX_TOOL_ROUNDS` = 3 calls per turn, 6 once a skill is active; two `skill_read` calls are free.
- Results are cut to 600 characters; `read_file` gets up to 2,000.
- The prompt budget is checked when tools are chosen and when a skill adds tools.

## Left to build
- [ ] At the limit, the turn ends with the fixed `TOO_MANY_STEPS` text. Run one last round with tools off instead, so the model answers from what it has.

## Test
Reaching the limit gives an answer based on the tool results.

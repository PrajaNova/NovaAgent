# Feature 14: Check numbers and names in answers

Status: idea, narrowed 2026-12-16. Idea from Mika.

## Summary
After a read tool, any number or file name in the model's reply must appear in the tool's result. This catches a small model miscounting or inventing names.

## Already built
`ToolSpec.directReply` and `directText`: the tool's own sentence replaces the model's reply. Found files show as cards.

## Left to build
- The check itself, in code. On a mismatch, show the tool's own sentence if it has one, else mark the reply "unverified".
- Replies stream, so decide whether to hold the text until checked or mark it afterwards.

## Dropped
`Evidence` objects and source chips. Web answers already name their URL.

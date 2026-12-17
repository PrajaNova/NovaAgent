# Feature 1: LiteRT-LM built-in tool calling

Status: **DONE** (2026-12-16, commit `97bda00`).
Idea from PokeClaw (`agents-io/PokeClaw`, Apache-2.0), `agent/llm/LocalLlmClient.kt`.

## Summary

The LiteRT-LM engine describes our tools to the model using the model's own chat template, and returns the model's
tool calls as structured data. Every model uses this one path, so any `.litertlm` model whose template supports
tools works without new code. This is why the model registry can add models by link.

## What shipped

- `LlmRequest.tools` carries the tool list to `brain/llm/LiteRtLlm.kt`, which passes it to the engine as
  `OpenApiTool` entries (`brain/llm/NativeTools.kt`) with `automaticToolCalling = false`. The tools never run inside
  the engine; execution stays in the app.
- Structured calls from the engine are normalised to one wire text in `brain/ToolWire.kt`, so `PhoneBrain` has one
  call format for every model.
- `PhoneBrain` still sends every call through `ToolRegistry.validate` and `normalize`, the Confirm and taint rules,
  and `MAX_TOOL_ROUNDS`. Safety stays in our code.
- Tool results go back to the engine as `ToolResponse` messages, not as text we wrap ourselves.
- Markup neutralising stays on history and tool results. The engine path does not remove prompt-injection risk from
  file and note text.

## Removed

- Gemma and Qwen dialects (`brain/dialect/*`), `PromptStyle`, and the per-model prompt-style setting in Settings.
- Tool text written by hand into the system prompt (`brain/Prompts.kt` no longer lists tools).

## Result (S22 Ultra)

| Model | Correct on 20 mixed prompts | Median first token |
|---|---|---|
| Gemma 4 E2B | 20/20 | ~0.9 s |
| Qwen3 1.7B | 20/20 | ~0.9 s |

Gemma 4 E4B was in the original test plan and was not recorded.

## Differences from the original proposal (2026-12-15)

- No fallback to our own parser and no `toolCalling` registry field (`BUILT_IN | QWEN | GEMMA`). Built-in passed for
  every tested model, so the dialects were deleted instead of kept as a fallback.
- Open questions answered: Qwen3's bundled template supports tools, and tool calling works with the 0.20.1 API
  (NovaAgent pins `litertlm-android:0.20.1`; PokeClaw uses 0.10.0).

## Still to watch

- The engine can fail with "Failed to parse tool calls" (PokeClaw hit this). It did not show up in the 20-prompt
  run. If it appears on a new model, add the recovery step PokeClaw uses: read the raw model text out of the
  exception and parse it.
- Behaviour may change between library upgrades. Keep the version pinned and rerun the 20-prompt harness
  (`SpikeReceiver` in the debug source set) as the regression check.

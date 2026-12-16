# Feature 1: LiteRT-LM built-in tool calling

Status: DONE (2026-12-16). Adopted for every model: `LlmRequest.tools` goes to LiteRT-LM, calls come back structured and
are normalised to one wire text (`brain/ToolWire.kt`); results go back as `ToolResponse`. Gemma/Qwen dialects, PromptStyle and the
per-model setting are removed. Measured on the S22 Ultra: 20/20 correct on Gemma 4 E2B and Qwen3 1.7B, median first token ~0.9 s.
Original proposal (2026-12-15): Source of the idea: PokeClaw (`agents-io/PokeClaw`, Apache-2.0),
`app/src/main/java/io/agents/pokeclaw/agent/llm/LocalLlmClient.kt`.

## Summary

Let the LiteRT-LM engine describe our tools to the model and read the model's tool calls back, instead of
writing each model family's tool format by hand. If it works on the phone for Qwen and Gemma 4, it replaces
most of Task 7 ("prompt dialects") in `docs/superpowers/plans/2026-12-15-phone-only-models.md`, and any
`.litertlm` model whose built-in chat template supports tools works without new code.

## Why

- Today every model family needs its own tool block, call syntax, result wrapper and filters. Qwen uses
  `<tool_call>{json}</tool_call>`; Gemma 4 uses `<|tool_call>call:name{k:<|"|>v<|"|>}<tool_call|>`. The model
  registry lets the owner add any model by link, so hand-written formats don't scale.
- The engine already knows each model's format: the `.litertlm` file carries the model's chat template.

## How Draco does it today

- `brain/Prompts.kt` writes the tool list into the system prompt as Qwen-style JSON schemas.
- `brain/ToolCallParser.kt` (`ToolCallFilter`, `ToolCallParser`) finds `<tool_call>` in the streamed text and
  parses the JSON; `brain/ThinkFilter.kt` hides `<think>` and invented `<tool_response>` blocks.
- `brain/PhoneBrain.kt` replays the call as a model turn and sends the result back as a user turn wrapped in
  `<tool_response>`, after neutralising markup (`MARKUP`).
- `brain/llm/LiteRtLlm.kt` opens a `Conversation` with `ConversationConfig(systemInstruction, initialMessages)`
  and streams plain text. It never passes `tools`.

## How PokeClaw does it

```kotlin
val nativeTools = toolSpecs.map { spec ->
    tool(object : OpenApiTool {
        override fun getToolDescriptionJsonString() = json(name, description, parameters)
        override fun execute(params: String) = "{}"   // never called: execution stays in the app
    })
}
ConversationConfig(
    systemInstruction = Contents.of(systemPrompt),
    tools = nativeTools,
    samplerConfig = SamplerConfig(topK = 64, topP = 0.95, temperature = t),
    automaticToolCalling = false,                      // the app runs tools itself
)
```

- The engine renders the tools with the model's template and returns tool calls as structured data.
- Known weakness: the engine sometimes fails with "Failed to parse tool calls". PokeClaw then digs the raw
  model text out of the exception message and parses it itself.
- PokeClaw pins `litertlm-android:0.10.0`; Draco pins `0.20.1` (newer).

## Proposed design

A hybrid, decided by a test on the phone:

1. `LiteRtLlm` gains an optional tool list in `LlmRequest` (`tools: List<ToolSpec>`), passed as `OpenApiTool`
   entries with `automaticToolCalling = false`. Generation then yields either text chunks or a structured
   tool call (`LlmChunk.Text` / `LlmChunk.ToolCall(name, argsJson)`).
2. `PhoneBrain` uses the structured call directly: it still goes through `ToolRegistry.validate`, `normalize`,
   the Confirm/taint rules and `MAX_TOOL_ROUNDS`. Safety stays in our code.
3. Tool results go back as the engine's tool-response message type (whatever the 0.20.1 API offers), not as
   text we wrap ourselves.
4. Fallback: if the engine throws a tool-call parse error, take the raw model text (from the exception, as
   PokeClaw does, or from the streamed text) and parse it with our own parser for that family. If a model's
   template has no tool support, use our own dialect for it (the plan's Task 7 `PromptDialect`), chosen per
   model in the registry: `Tool calling: Built-in | Qwen-style | Gemma-style`.
5. Markup neutralising (`MARKUP`) stays on history and tool results either way; the engine path doesn't
   remove prompt-injection risk from file and note text.

## Feasibility test (runs inside plan Task 1, on the S22 Ultra)

For Qwen3 1.7B, Gemma 4 E2B and Gemma 4 E4B, with the real `ToolRegistry` tools:

| Check | Pass when |
|---|---|
| "set a timer for 2 minutes" (via the model, not the local parser) | a structured `set_timer` call with `seconds = 120` |
| "show my screenshots" | `find_files` with `kind = screenshot` |
| "what's the capital of France" | plain text, no tool call |
| A tool result sent back, then "thanks" | a short text answer, no repeated call |
| 20 mixed prompts | parse failures ≤ 1, and the fallback recovers it |
| First-token time | no worse than today's text path (Qwen warm ~1.85 s) |

Record each model's raw output in the `DracoBrain` log. Built-in wins for a family only if it passes all rows.

## Plan impact

- Task 1 gains this test. Its result decides Task 7's scope: built-in for the families that pass, our own
  dialect only for the rest.
- The registry entry gets a `toolCalling` field (`BUILT_IN`, `QWEN`, `GEMMA`), default `BUILT_IN` for added
  models once the test passes for Gemma.

## Risks

- The 0.20.1 tool API may differ from PokeClaw's 0.10.0 usage; check the API in the AAR first.
- Engine parse failures in the middle of a streamed reply could leave text on screen; the fallback must not
  show raw call markup.
- Opaque behaviour across library upgrades: pin the version and keep the phone test as a regression check.

## Open questions

- Does 0.20.1 stream text while tools are enabled, or only return a whole message?
- Does Qwen3's bundled template in the `.litertlm` support tools, or only Gemma's?

package dev.draco.launcher.brain.dialect

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.brain.ThinkFilter
import dev.draco.launcher.brain.ToolCallFilter
import dev.draco.launcher.brain.models.PromptStyle

/**
 * Per-family tool prompt, call parsing and stream filtering for the phone brain.
 * Implementations are stateless singletons; [callFilter], [thinkFilter] and [fakeResultFilter]
 * return a fresh stateful filter per generation.
 */
interface PromptDialect {
    /** System-prompt section describing [tools] (empty when [tools] is empty). */
    fun toolBlock(tools: List<ToolSpec>): String

    /** Model-turn text representing [call] (used for few-shot prompt examples and call replay). */
    fun formatCall(call: ToolCall): String

    /** User-turn text carrying a tool result back to the model. */
    fun wrapResult(tool: String, text: String): String

    /** Streaming filter that hides call markup and exposes the captured call body. */
    fun callFilter(): ToolCallFilter

    /** Parses the body captured by [callFilter] (without outer tags) into a [ToolCall], or null. */
    fun parseCall(body: String): ToolCall?

    /** Streaming filter that hides model reasoning blocks. */
    fun thinkFilter(): ThinkFilter

    /** Streaming filter that drops hallucinated tool-response blocks. */
    fun fakeResultFilter(): ThinkFilter
}

fun PromptStyle.dialect(): PromptDialect = when (this) {
    PromptStyle.QWEN -> QwenDialect
    PromptStyle.GEMMA -> GemmaDialect
}

private val BARE_NUMBER_RE = Regex("-?(0|[1-9]\\d*)(\\.\\d+)?")

internal fun isBareScalar(v: String): Boolean =
    v == "true" || v == "false" || BARE_NUMBER_RE.matches(v)

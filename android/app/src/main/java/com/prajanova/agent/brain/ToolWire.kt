package com.prajanova.agent.brain

import com.prajanova.agent.agent.ToolCall
import kotlinx.serialization.json.JsonPrimitive

/**
 * The one text form tool calls take inside the app, for every model. LiteRT-LM describes our tools to the model
 * and returns each call as structured data; [callText] writes that call as `<tool_call>{json}</tool_call>`, which
 * [callFilter] hides from the chat and [parseCall] reads (strictly, see [ToolCallParser]). Past calls are replayed
 * to the engine the same way ([parseCallTurn]). No model-specific format lives here.
 */
object ToolWire {
    private val BARE_NUMBER_RE = Regex("-?(0|[1-9]\\d*)(\\.\\d+)?")
    private const val OPEN = "<tool_call>"
    private const val CLOSE = "</tool_call>"

    /** The engine's call as wire text; whole numbers lose a trailing ".0". */
    fun callText(name: String, arguments: Map<String, Any?>): String = formatCall(
        ToolCall(
            name,
            arguments.filterValues { it != null }.mapValues { (_, v) ->
                if (v is Double && v % 1.0 == 0.0) v.toLong().toString() else v.toString()
            },
        ),
    )

    /** [call] as wire text. Numbers and booleans stay bare, everything else is a JSON string. */
    fun formatCall(call: ToolCall): String {
        val args = call.args.entries.joinToString(", ") { (k, v) ->
            "${JsonPrimitive(k)}: ${if (isBareScalar(v)) v else JsonPrimitive(v)}"
        }
        return "$OPEN\n{\"name\": ${JsonPrimitive(call.tool)}, \"arguments\": {$args}}\n$CLOSE"
    }

    /** The call in a replayed model turn, or null when the turn is ordinary text. */
    fun parseCallTurn(text: String): ToolCall? {
        val t = text.trim()
        if (!t.startsWith(OPEN) || !t.endsWith(CLOSE)) return null
        return ToolCallParser.parse(t.substring(OPEN.length, t.length - CLOSE.length))
    }

    fun parseCall(body: String): ToolCall? = ToolCallParser.parse(body)

    fun callFilter(): ToolCallFilter = ToolCallFilter()

    fun thinkFilter(): ThinkFilter = ThinkFilter()

    /** Drops a made-up `<tool_response>` block the model may write itself. */
    fun fakeResultFilter(): ThinkFilter = ThinkFilter.toolResponses()

    private fun isBareScalar(v: String) = v == "true" || v == "false" || BARE_NUMBER_RE.matches(v)
}

package com.prajanova.agent.core


object ToolWire {
    fun callText(name: String, arguments: Map<String, Any?>): String = formatCall(
        ToolCall(
            name,
            arguments.filterValues { it != null }.mapValues { (_, v) ->
                if (v is Double && v % 1.0 == 0.0) v.toLong().toString() else v.toString()
            },
        ),
    )

    fun formatCall(call: ToolCall): String = CoreHolder.formatToolCall(call)

    fun parseCallTurn(text: String): ToolCall? = CoreHolder.parseCallTurn(text)

    fun parseCall(body: String): ToolCall? = ToolCallParser.parse(body)

    fun callFilter(): ToolCallFilter = ToolCallFilter()

    fun thinkFilter(): ThinkFilter = ThinkFilter()

    fun fakeResultFilter(): ThinkFilter = ThinkFilter.toolResponses()
}

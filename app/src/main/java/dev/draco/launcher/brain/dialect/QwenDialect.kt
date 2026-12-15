package dev.draco.launcher.brain.dialect

import dev.draco.launcher.agent.ParamType
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.brain.ThinkFilter
import dev.draco.launcher.brain.ToolCallFilter
import dev.draco.launcher.brain.ToolCallParser
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Prompt dialect for Qwen3 (`<tools>`, `<tool_call>`, `<tool_response>`, `<think>`). */
data object QwenDialect : PromptDialect {
    /** Params whose name alone isn't self-explanatory, so their description is kept in the schema. */
    private val UNCLEAR_PARAMS = setOf("who", "path", "query", "folder")

    override fun toolBlock(tools: List<ToolSpec>): String {
        if (tools.isEmpty()) return ""
        return "# Tools\n\nFunction signatures are within <tools></tools> XML tags:\n<tools>\n" +
            tools.joinToString("\n") { schema(it) } +
            "\n</tools>\n\nTo call a function, return a json object with the function name and arguments " +
            "within <tool_call></tool_call> XML tags:\n<tool_call>\n" +
            "{\"name\": <function-name>, \"arguments\": <args-json-object>}\n</tool_call>"
    }

    /** One tool as compact JSON schema. Param descriptions only where the name alone isn't enough. */
    fun schema(spec: ToolSpec): String {
        val props = spec.params.associate { p ->
            p.name to JsonObject(
                buildMap {
                    // Every value is a string except integers; "type":"string" is left out to save context.
                    if (p.type == ParamType.INT) put("type", JsonPrimitive("integer"))
                    if (p.type == ParamType.TIME_HHMM || p.type == ParamType.DATETIME || p.name in UNCLEAR_PARAMS) {
                        put("description", JsonPrimitive(p.description))
                    }
                    if (p.type == ParamType.ENUM) put("enum", JsonArray(p.enumValues.map { JsonPrimitive(it) }))
                },
            )
        }
        val required = spec.params.filter { it.required }.map { JsonPrimitive(it.name) }
        val params = buildMap {
            put("properties", JsonObject(props))
            if (required.isNotEmpty()) put("required", JsonArray(required))
        }
        return JsonObject(
            mapOf(
                "name" to JsonPrimitive(spec.name),
                "description" to JsonPrimitive(spec.description),
                "parameters" to JsonObject(params),
            ),
        ).toString()
    }

    override fun formatCall(call: ToolCall): String {
        val args = call.args.entries.joinToString(", ") { (k, v) ->
            "${JsonPrimitive(k)}: ${if (isBareScalar(v)) v else JsonPrimitive(v)}"
        }
        return "<tool_call>\n{\"name\": ${JsonPrimitive(call.tool)}, \"arguments\": {$args}}\n</tool_call>"
    }

    override fun wrapResult(tool: String, text: String): String = "<tool_response>\n$text\n</tool_response>"

    override fun callFilter(): ToolCallFilter = ToolCallFilter()

    override fun parseCall(body: String): ToolCall? = ToolCallParser.parse(body)

    override fun thinkFilter(): ThinkFilter = ThinkFilter()

    override fun fakeResultFilter(): ThinkFilter = ThinkFilter.toolResponses()
}

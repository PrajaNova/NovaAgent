package dev.draco.launcher.brain.llm

import dev.draco.launcher.agent.ParamType
import dev.draco.launcher.agent.ToolSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * SPIKE (feature 01, native tool calling): describes our [ToolSpec]s to LiteRT-LM in OpenAPI form and turns
 * the engine's structured calls back into the `<tool_call>{json}</tool_call>` text our parser already reads,
 * so PhoneBrain is unchanged while we measure how well the engine's calls work.
 */

/** The engine's tool description for [this]: `{name, description, parameters: {type: object, ...}}`. */
internal fun ToolSpec.toOpenApiJson(): String = buildJsonObject {
    put("name", name)
    put("description", description)
    put(
        "parameters",
        buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    for (p in params) {
                        put(
                            p.name,
                            buildJsonObject {
                                put("type", if (p.type == ParamType.INT) "integer" else "string")
                                put("description", p.description)
                                if (p.type == ParamType.ENUM) put("enum", JsonArray(p.enumValues.map(::JsonPrimitive)))
                            },
                        )
                    }
                },
            )
            put("required", JsonArray(params.filter { it.required }.map { JsonPrimitive(it.name) }))
        },
    )
}.toString()

/** A structured call as the text our `ToolCallParser` reads; whole numbers lose the trailing ".0". */
internal fun nativeCallText(name: String, arguments: Map<String, Any?>): String {
    val args = JsonObject(
        arguments.filterValues { it != null }.mapValues { (_, v) ->
            val s = when (v) {
                is Double -> if (v % 1.0 == 0.0) v.toLong().toString() else v.toString()
                else -> v.toString()
            }
            JsonPrimitive(s)
        },
    )
    val call = buildJsonObject {
        put("name", name)
        put("arguments", args)
    }
    return "<tool_call>$call</tool_call>"
}

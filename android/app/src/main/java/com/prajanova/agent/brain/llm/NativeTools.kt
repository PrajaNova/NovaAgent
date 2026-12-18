package com.prajanova.agent.brain.llm

import com.prajanova.agent.agent.ParamType
import com.prajanova.agent.agent.ToolSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/* Describes our [ToolSpec]s to LiteRT-LM in OpenAPI form; the engine renders them with each model's own template. */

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

package com.prajanova.agent.agent

import com.prajanova.agent.agent.tools.ALL_TOOLS
import java.time.LocalDateTime
import java.time.format.DateTimeParseException

/** The specs of [ALL_TOOLS], in order. Each tool's file holds its own spec. */
val DEFAULT_TOOLS: List<ToolSpec> = ALL_TOOLS.map { it.spec }

class ToolRegistry(val specs: List<ToolSpec> = DEFAULT_TOOLS) {
    private val byName = specs.associateBy { it.name }

    fun spec(name: String): ToolSpec? = byName[name]

    /** Returns null if the call is valid, otherwise the reason it is not. */
    fun validate(call: ToolCall): String? {
        val spec = byName[call.tool] ?: return "Unknown tool: ${call.tool}"
        val known = spec.params.associateBy { it.name }
        for (key in call.args.keys) {
            if (key !in known) return "Unknown parameter '$key' for ${spec.name}"
        }
        for (p in spec.params) {
            val value = call.args[p.name]
            if (value == null) {
                if (p.required) return "Missing required parameter '${p.name}' for ${spec.name}"
                continue
            }
            checkValue(p, value)?.let { return it }
        }
        return null
    }

    fun normalize(call: ToolCall): ToolCall {
        val spec = byName[call.tool] ?: return call
        val enums = spec.params.filter { it.type == ParamType.ENUM }.map { it.name }.toSet()
        return call.copy(args = call.args.mapValues { (k, v) -> if (k in enums) v.trim().lowercase() else v })
    }

    private fun checkValue(p: ParamSpec, value: String): String? = when (p.type) {
        ParamType.STRING -> if (value.isBlank()) "Parameter '${p.name}' is empty" else null
        ParamType.INT ->
            if (value.isNotEmpty() && value.all { it in '0'..'9' } && value.toIntOrNull() != null) null
            else "Parameter '${p.name}' must be a non-negative integer"
        ParamType.TIME_HHMM -> if (TIME_RE.matches(value)) null else "Parameter '${p.name}' must be HH:mm (00:00-23:59)"
        ParamType.DATETIME ->
            try {
                LocalDateTime.parse(value)
                null
            } catch (_: DateTimeParseException) {
                "Parameter '${p.name}' must be yyyy-MM-ddTHH:mm"
            }
        ParamType.ENUM ->
            if (p.enumValues.any { it.equals(value.trim(), ignoreCase = true) }) null
            else "Parameter '${p.name}' must be one of ${p.enumValues.joinToString()}"
    }

    private companion object {
        val TIME_RE = Regex("([01]\\d|2[0-3]):[0-5]\\d")
    }
}

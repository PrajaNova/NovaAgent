package com.prajanova.agent.core

import com.prajanova.agent.host.phone.ALL_TOOLS

/** The specs of [ALL_TOOLS], in order. */
val DEFAULT_TOOLS: List<ToolSpec> = ALL_TOOLS.map { it.spec }

class ToolRegistry(val specs: List<ToolSpec> = DEFAULT_TOOLS) {
    private val byName = specs.associateBy { it.name }

    fun spec(name: String): ToolSpec? = byName[name]

    /** Returns null if the call is valid, otherwise the reason it is not. */
    fun validate(call: ToolCall): String? = CoreHolder.toolRegistryValidate(specs, call)

    fun normalize(call: ToolCall): ToolCall = CoreHolder.toolRegistryNormalize(specs, call)
}

package com.prajanova.agent.agent

import com.prajanova.agent.apps.AppEntry
import com.prajanova.agent.core.CoreHolder
import java.time.LocalDateTime

class LocalParser(
    private val apps: () -> List<AppEntry>,
    private val registry: ToolRegistry,
) {
    fun parse(input: String, now: LocalDateTime): List<ToolCall>? =
        CoreHolder.localParserParse(input, now.toString(), apps(), registry.specs)
}

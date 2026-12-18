package com.prajanova.agent.core

import com.prajanova.agent.platform.apps.AppEntry
import java.time.LocalDateTime

class LocalParser(
    private val apps: () -> List<AppEntry>,
    private val registry: ToolRegistry,
) {
    fun parse(input: String, now: LocalDateTime): List<ToolCall>? =
        CoreHolder.localParserParse(input, now.toString(), apps(), registry.specs)
}

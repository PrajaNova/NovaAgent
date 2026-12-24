package com.prajanova.agent.host.phone

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.DEFAULT_TOOLS
import com.prajanova.agent.core.ToolCall
import java.time.LocalDateTime

/** Keyword search over tools and skills; runs inside Rust `nova-brain`. */
object SearchTools : AgentTool {
    override val spec = CoreHolder.spec("search_tools")
    override val core = true

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val query = call.args.getValue("query")
        val hits = CoreHolder.searchTools(query, DEFAULT_TOOLS, env.skills.skills)
        val text = if (hits.isEmpty()) "No tool matches. Answer without a tool." else hits.joinToString("\n")
        return PreparedStep.Ready("Search tools for $query") { text }
    }
}

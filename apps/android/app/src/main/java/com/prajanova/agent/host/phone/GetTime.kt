package com.prajanova.agent.host.phone

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Current time and date; answered inside Rust `nova-brain`. */
object GetTime : AgentTool {
    override val spec = CoreHolder.spec("get_time")
    override val core = true

    private val TIME = DateTimeFormatter.ofPattern("HH:mm 'on' EEEE d MMMM yyyy", Locale.ENGLISH)

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep =
        PreparedStep.Ready("Get the time") { "It is ${now.format(TIME)}." }
}

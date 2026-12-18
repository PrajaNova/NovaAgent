package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import java.time.LocalDateTime

/** Returns the steps of a skill from the skills list. Reading changes nothing on the phone. */
object SkillRead : AgentTool {
    override val spec = ToolSpec("skill_read", "Read the steps of a skill from the skills list.", listOf(str("id", "Skill id from the list")))
    override val core = true

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val id = call.args.getValue("id").trim()
        val skill = env.skills.get(id)
        val text = skill?.body ?: "No skill '$id'. Skills: ${env.skills.ids.joinToString(", ")}"
        return PreparedStep.Ready("Read skill $id", needsConfirm = false) { text }
    }
}

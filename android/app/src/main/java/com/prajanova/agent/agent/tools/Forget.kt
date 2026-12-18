package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.Risk
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime

object Forget : AgentTool {
    override val spec = ToolSpec(
        "forget", "Delete something you remember about the user.",
        listOf(str("what", "What to forget, in a few words")),
        Risk.CONFIRM,
    )
    override val triggers = words("forget")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val what = call.args.getValue("what")
        val memory = env.memory?.find(what) ?: return PreparedStep.Unavailable(ToolTexts.noMemory(what))
        return PreparedStep.Ready(ToolTexts.forgetDesc(memory.text), needsConfirm = true) {
            env.memory.forget(memory.key)
            ToolTexts.FORGOTTEN
        }
    }
}

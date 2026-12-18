package com.prajanova.agent.agent.tools

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime

object Forget : AgentTool {
    override val spec = CoreHolder.spec("forget")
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

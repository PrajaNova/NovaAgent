package dev.draco.launcher.agent.tools

import dev.draco.launcher.agent.Risk
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.ToolTexts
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

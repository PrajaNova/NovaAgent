package com.prajanova.agent.chat

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.ToolResult
import com.prajanova.agent.host.phone.ToolTexts
import com.prajanova.agent.host.phone.toggleLabel

/**
 * When a finished tool call gets an Undo button. nova-policy (`undo_for`) decides which actions have a safe inverse
 * and what it is; this only checks that the call really changed the phone: its result is the tool's own "done" text,
 * not an error, a cancel, or "opened Settings so you can switch it".
 */
internal object UndoRule {
    fun after(call: ToolCall, result: ToolResult, undoFor: (ToolCall) -> Pair<String, ToolCall>? = CoreHolder::undoFor): AgentCard.Stream.Undo? {
        if (result.isError || !applied(call, result.text.trim())) return null
        val (label, inverse) = runCatching { undoFor(call) }.getOrNull() ?: return null
        return AgentCard.Stream.Undo(label, inverse)
    }

    private fun applied(call: ToolCall, text: String): Boolean = when (call.tool) {
        "flashlight" -> text == ToolTexts.torch(call.args["state"] == "on")
        "toggle" -> {
            val setting = call.args["setting"].orEmpty()
            setting.isNotEmpty() && text == ToolTexts.toggleDone(toggleLabel(setting), call.args["on"] == "true")
        }
        else -> false
    }
}

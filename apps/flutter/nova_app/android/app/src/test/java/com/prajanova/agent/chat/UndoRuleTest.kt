package com.prajanova.agent.chat

import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UndoRuleTest {
    private val inverse: (ToolCall) -> Pair<String, ToolCall>? = { c ->
        when (c.tool) {
            "flashlight" -> "Undo torch" to ToolCall("flashlight", mapOf("state" to if (c.args["state"] == "on") "off" else "on"))
            "toggle" -> "Undo Wi-Fi" to ToolCall("toggle", mapOf("setting" to "wifi", "on" to "true"))
            else -> null
        }
    }

    @Test
    fun onlyAnActionThatChangedThePhoneGetsUndo() {
        val torch = ToolCall("flashlight", mapOf("state" to "on"))
        assertEquals(
            AgentCard.Stream.Undo("Undo torch", ToolCall("flashlight", mapOf("state" to "off"))),
            UndoRule.after(torch, ToolResult("Flashlight on"), inverse),
        )
        assertNull(UndoRule.after(torch, ToolResult("Couldn't switch the flashlight"), inverse))
        assertNull(UndoRule.after(torch, ToolResult("Flashlight on", isError = true), inverse))
        val wifi = ToolCall("toggle", mapOf("setting" to "wifi", "on" to "false"))
        assertEquals("Undo Wi-Fi", UndoRule.after(wifi, ToolResult("Wi-Fi off"), inverse)?.label)
        // Shizuku missing: Settings opened, nothing switched.
        assertNull(UndoRule.after(wifi, ToolResult("Opened Wi-Fi settings"), inverse))
        assertNull(UndoRule.after(ToolCall("set_alarm", mapOf("time" to "7:00")), ToolResult("Alarm set"), inverse))
    }
}

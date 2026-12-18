package com.prajanova.agent.brain.llm

import com.prajanova.agent.brain.ToolWire
import org.junit.Assert.assertEquals
import org.junit.Test

class NativeToolsTest {
    @Test
    fun structuredCallRoundTripsThroughOurParser() {
        val text = ToolWire.callText("set_timer", mapOf("seconds" to 120.0, "label" to null))
        val call = ToolWire.parseCallTurn(text)!!
        assertEquals("set_timer", call.tool)
        assertEquals(mapOf("seconds" to "120"), call.args)
    }
}

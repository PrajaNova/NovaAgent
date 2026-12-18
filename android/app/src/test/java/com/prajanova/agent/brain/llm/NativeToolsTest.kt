package com.prajanova.agent.brain.llm

import com.prajanova.agent.agent.DEFAULT_TOOLS
import com.prajanova.agent.brain.ToolCallParser
import com.prajanova.agent.brain.ToolWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeToolsTest {
    @Test
    fun describesTimerWithIntegerAndRequiredSeconds() {
        val json = DEFAULT_TOOLS.first { it.name == "set_timer" }.toOpenApiJson()
        assertTrue(json, json.contains("\"seconds\":{\"type\":\"integer\""))
        assertTrue(json, json.contains("\"required\":[\"seconds\"]"))
    }

    @Test
    fun enumValuesAreListed() {
        val json = DEFAULT_TOOLS.first { it.name == "media" }.toOpenApiJson()
        assertTrue(json, json.contains("\"enum\":[\"play\",\"pause\",\"next\",\"previous\"]"))
    }

    @Test
    fun structuredCallRoundTripsThroughOurParser() {
        val text = ToolWire.callText("set_timer", mapOf("seconds" to 120.0, "label" to null))
        val call = ToolWire.parseCallTurn(text)!!
        assertEquals("set_timer", call.tool)
        assertEquals(mapOf("seconds" to "120"), call.args)
    }
}

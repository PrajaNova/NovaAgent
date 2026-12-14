package dev.draco.launcher.agent.nano

import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.ModelReply.Answer
import dev.draco.launcher.agent.ModelReply.Calls
import dev.draco.launcher.agent.ModelReply.Invalid
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NanoPromptTest {
    private val reg = ToolRegistry()

    @Test fun promptListsAllToolsAndDate() {
        val p = NanoPrompt.build(reg, "hi", LocalDateTime.of(2026, 12, 14, 9, 0))
        reg.specs.forEach { assertTrue(it.name in p) }
        assertTrue("2026-12-14" in p && "Monday" in p && "09:00" in p)
        assertTrue("hi" in p)
    }

    @Test fun parsesCalls() {
        val raw = "```json\n{\"calls\":[{\"tool\":\"set_timer\",\"args\":{\"seconds\":600}}]}\n```"
        assertEquals(Calls(listOf(ToolCall("set_timer", mapOf("seconds" to "600")))), NanoPrompt.parse(raw))
    }

    @Test fun booleanArgBecomesString() {
        val r = NanoPrompt.parse("""{"calls":[{"tool":"x","args":{"on":true}}]}""")
        assertEquals(Calls(listOf(ToolCall("x", mapOf("on" to "true")))), r)
    }

    @Test fun missingArgsIsEmpty() {
        assertEquals(Calls(listOf(ToolCall("x", emptyMap()))), NanoPrompt.parse("""{"calls":[{"tool":"x"}]}"""))
    }

    @Test fun nestedArgInvalid() {
        assertTrue(NanoPrompt.parse("""{"calls":[{"tool":"x","args":{"a":{"b":1}}}]}""") is Invalid)
        assertTrue(NanoPrompt.parse("""{"calls":[{"tool":"x","args":{"a":[1]}}]}""") is Invalid)
    }

    @Test fun parsesAnswer() {
        assertEquals(Answer("Lima."), NanoPrompt.parse("""Sure! {"answer":"Lima."}"""))
    }

    @Test fun garbageInvalid() { assertTrue(NanoPrompt.parse("I can't") is Invalid) }

    @Test fun wrongShapeInvalid() { assertTrue(NanoPrompt.parse("""{"foo":1}""") is Invalid) }

    @Test fun emptyCallsInvalid() { assertTrue(NanoPrompt.parse("""{"calls":[]}""") is Invalid) }

    @Test fun nullArgDropped() {
        val r = NanoPrompt.parse("""{"calls":[{"tool":"set_timer","args":{"seconds":"60","label":null}}]}""")
        assertEquals(Calls(listOf(ToolCall("set_timer", mapOf("seconds" to "60")))), r)
    }

    @Test fun bracesInProseIgnored() {
        assertEquals(Answer("Lima."), NanoPrompt.parse("""Sure {ok}. {"answer":"Lima."} Hope that helps {:)}"""))
    }

    @Test fun bracesInsideStringsRespected() {
        assertEquals(Answer("a } b { c"), NanoPrompt.parse("""x {"answer":"a } b { c"} y"""))
    }

    @Test fun promptIncludesHistoryTranscript() {
        val history = listOf(
            ChatTurn(fromUser = true, text = "set timer 1 min"),
            ChatTurn(fromUser = false, text = "Timer set for 1 min"),
        )
        val p = NanoPrompt.build(reg, "make it 10", LocalDateTime.of(2026, 12, 14, 9, 0), history)
        assertTrue("set timer 1 min" in p)
        assertTrue("Timer set for 1 min" in p)
        assertTrue("make it 10" in p)
    }
}

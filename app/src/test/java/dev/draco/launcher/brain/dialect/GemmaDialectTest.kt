package dev.draco.launcher.brain.dialect

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import dev.draco.launcher.brain.models.PromptStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GemmaDialectTest {
    @Test
    fun parsesNativeCall() {
        assertEquals(
            ToolCall("set_timer", mapOf("seconds" to "120")),
            GemmaDialect.parseCall("call:set_timer{seconds:120}"),
        )
        assertEquals(
            ToolCall("find_files", mapOf("kind" to "screenshot")),
            GemmaDialect.parseCall("call:find_files{kind:<|\"|>screenshot<|\"|>}"),
        )
        assertEquals(
            ToolCall("note", mapOf("text" to "buy milk, eggs } now")),
            GemmaDialect.parseCall("call:note{text:<|\"|>buy milk, eggs } now<|\"|>}"),
        )
        assertEquals(
            ToolCall("device_info", emptyMap()),
            GemmaDialect.parseCall("call:device_info{}"),
        )
    }

    @Test
    fun toleratesSlips() {
        assertEquals(
            ToolCall("set_timer", mapOf("seconds" to "120")),
            GemmaDialect.parseCall("""{"name":"set_timer","arguments":{"seconds":120}}"""),
        )
        assertEquals(
            ToolCall("set_timer", mapOf("seconds" to "120")),
            GemmaDialect.parseCall("set_timer{seconds:120}"),
        )
        assertEquals(
            ToolCall("find_files", mapOf("kind" to "screenshot")),
            GemmaDialect.parseCall("find_files{kind:<|\"|>screenshot<|\"|>}"),
        )
        listOf(
            "",
            "just some words",
            "call:set_timer",
            "call:set_timer{seconds}",
            "call:set_timer{seconds:120,}",
            "call:set_timer{seconds:<|\"|>unclosed}",
            "call:set_timer{seconds:120,seconds:60}",
            "call:set_timer{seconds:120} trailing",
            "call:set_timer{nested:{a:1}}",
        ).forEach { assertNull(it, GemmaDialect.parseCall(it)) }
    }

    @Test
    fun filterHidesCallAndKeepsText() {
        val stream = "Sure. <|tool_call>call:set_timer{seconds:60}<tool_call|>"
        // Every single 2-chunk split point.
        for (i in 0..stream.length) {
            val f = GemmaDialect.callFilter()
            val visible = f.feed(stream.substring(0, i)) + f.feed(stream.substring(i)) + f.flush()
            assertEquals("split@$i", "Sure. ", visible)
            assertEquals("split@$i", "call:set_timer{seconds:60}", f.call)
            assertTrue("split@$i", f.sawCall)
        }
        // Char-by-char streaming.
        val f = GemmaDialect.callFilter()
        val visible = stream.map { f.feed(it.toString()) }.joinToString("") + f.flush()
        assertEquals("Sure. ", visible)
        assertEquals("call:set_timer{seconds:60}", f.call)
        assertTrue(f.sawCall)
    }

    @Test
    fun thinkingIsHidden() {
        val f = GemmaDialect.thinkFilter()
        val out = listOf("<|ch", "annel>thought\nLet me check.<ch", "annel|>\nParis.")
            .joinToString("") { f.feed(it) } + f.flush()
        assertEquals("Paris.", out)
    }

    @Test
    fun unclosedThinkingIsDropped() {
        val f = GemmaDialect.thinkFilter()
        val out = f.feed("<|channel>thought\ncut off by token limit") + f.flush()
        assertEquals("", out)

        val f2 = GemmaDialect.thinkFilter()
        val out2 = f2.feed("Answer. <|channel>thought\ntrailing") + f2.flush()
        assertEquals("Answer. ", out2)
    }

    @Test
    fun toolBlockDeclaresEveryParam() {
        val block = GemmaDialect.toolBlock(listOf(ToolRegistry().spec("find_files")!!))
        assertTrue(block, "declaration:find_files{" in block)
        assertTrue(block, "kind:{" in block)
        assertTrue(block, "enum:[" in block)
        assertFalse(block, "required:[<|\"|>query" in block)

        val timer = GemmaDialect.toolBlock(listOf(ToolRegistry().spec("set_timer")!!))
        assertTrue(timer, "type:<|\"|>INTEGER<|\"|>" in timer)
        assertTrue(timer, "required:[<|\"|>seconds<|\"|>]" in timer)
        assertTrue(timer, "type:<|\"|>OBJECT<|\"|>" in timer)
    }

    @Test
    fun formatsCallsWrapsResultsAndFiltersFakeResponses() {
        assertSame(GemmaDialect, PromptStyle.GEMMA.dialect())
        assertEquals(
            "<|tool_call>call:set_timer{seconds:5,label:<|\"|>tea<|\"|>}<tool_call|>",
            GemmaDialect.formatCall(ToolCall("set_timer", mapOf("seconds" to "5", "label" to "tea"))),
        )
        assertEquals(
            "<|tool_response>response:device_info{value:<|\"|>80%<|\"|>}<tool_response|>",
            GemmaDialect.wrapResult("device_info", "80%"),
        )
        val fake = GemmaDialect.fakeResultFilter()
        val out = fake.feed("Ok. <|tool_response>response:a{value:<|\"|>x<|\"|>}<tool_response|> Done.") + fake.flush()
        assertEquals("Ok. Done.", out)
    }
}

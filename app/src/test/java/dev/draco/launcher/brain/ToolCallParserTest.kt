package dev.draco.launcher.brain

import dev.draco.launcher.agent.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCallParserTest {
    @Test
    fun parsesQwenCallWithScalarArgs() {
        assertEquals(
            ToolCall("set_alarm", mapOf("time" to "07:30", "label" to "gym")),
            ToolCallParser.parse("""{"name": "set_alarm", "arguments": {"time": "07:30", "label": "gym"}}"""),
        )
        assertEquals(
            ToolCall("set_timer", mapOf("seconds" to "60", "loud" to "true")),
            ToolCallParser.parse("""{"name":"set_timer","arguments":{"seconds":60,"loud":true}}"""),
        )
        // Null optional args are dropped, like the MCP path.
        assertEquals(ToolCall("list_notes", emptyMap()), ToolCallParser.parse("""{"name":"list_notes","arguments":{"x":null}}"""))
    }

    @Test
    fun rejectsMalformedOrPartialJson() {
        listOf(
            """{"name": "set_alarm", "arguments": {"time": "07:30",}}""", // trailing comma
            """{"name": "set_alarm", "arguments": {"time": "07:30"}""", // unclosed
            """{name: "set_alarm", arguments: {}}""", // unquoted keys (lenient only)
            """{"name": 'set_alarm', "arguments": {}}""",
            """{"name": "set_alarm"}""", // no arguments
            """{"name": "", "arguments": {}}""",
            """{"name": 5, "arguments": {}}""",
            """{"name": "a", "arguments": []}""",
            """{"name": "a", "arguments": {"x": {"y": 1}}}""", // nested
            """{"name": "a", "arguments": {"x": [1]}}""",
            """{"name": "a", "arguments": {}, "extra": 1}""",
            """[{"name": "a", "arguments": {}}]""",
            """{"name": "a", "arguments": {}} trailing""",
            "",
        ).forEach { assertNull(it, ToolCallParser.parse(it)) }
    }

    @Test
    fun rejectsDuplicateKeysAtAnyDepth() {
        assertNull(ToolCallParser.parse("""{"name": "call", "name": "message", "arguments": {}}"""))
        assertNull(ToolCallParser.parse("""{"name": "message", "arguments": {"who": "mom", "who": "boss"}}"""))
        // Escaped spelling of the same key is still a duplicate.
        assertNull(ToolCallParser.parse("""{"name": "call", "arguments": {"who": "a", "who": "b"}}"""))
        assertTrue(ToolCallParser.hasDuplicateKeys("""{"a": [{"b": 1, "b": 2}]}"""))
        assertFalse(ToolCallParser.hasDuplicateKeys("""{"a": {"b": 1}, "b": {"a": 1}, "c": ["a", "a"]}"""))
        assertFalse(ToolCallParser.hasDuplicateKeys("""{"a": "x\"y", "b": "{\"a\":1,\"a\":2}"}"""))
    }

    @Test
    fun rejectsOversizedCalls() {
        val big = "x".repeat(ToolCallParser.MAX_CALL_CHARS)
        assertNull(ToolCallParser.parse("""{"name": "note", "arguments": {"text": "$big"}}"""))
    }

    private fun filter(vararg chunks: String): Pair<String, ToolCallFilter> {
        val f = ToolCallFilter()
        val out = StringBuilder()
        chunks.forEach { out.append(f.feed(it)) }
        out.append(f.flush())
        return out.toString() to f
    }

    @Test
    fun filterHidesCallMarkupSplitAcrossChunks() {
        val (text, f) = filter("Sure. <to", "ol_c", "all>\n{\"name\": \"list_notes\",", " \"arguments\": {}}\n</tool", "_call>")
        assertEquals("Sure. ", text)
        assertEquals("""{"name": "list_notes", "arguments": {}}""", f.call)
        assertTrue(f.sawCall)
    }

    @Test
    fun filterHoldsAPartialOpeningTagThenReleasesItWhenItIsNotATag() {
        val f = ToolCallFilter()
        assertEquals("a ", f.feed("a <tool"))
        assertEquals("<tools are great", f.feed("s are great"))
        assertEquals("", f.flush())
        assertFalse(f.sawCall)
    }

    @Test
    fun filterHidesEverythingAfterACallAndUnclosedCalls() {
        val (after, f1) = filter("<tool_call>{\"name\":\"a\",\"arguments\":{}}</tool_call> Done! Alarm set.")
        assertEquals("", after)
        assertEquals("""{"name":"a","arguments":{}}""", f1.call)

        val (unclosed, f2) = filter("Ok <tool_call>{\"name\": \"a\", \"argu")
        assertEquals("Ok ", unclosed)
        assertNull(f2.call)
        assertTrue(f2.sawCall)

        val (stray, _) = filter("hi</tool_call> there")
        assertEquals("hi there", stray)
    }

    @Test
    fun bareJsonReplyIsACallOnlyWhenItIsTheWholeReply() {
        val (text, f) = filter("  {\"name\": \"list_notes\", ", "\"arguments\": {}}  ")
        assertEquals("", text)
        assertEquals("""{"name": "list_notes", "arguments": {}}""", f.call)

        // JSON-looking but not a call: released as text.
        val (plain, g) = filter("{\"a\": 1} is JSON")
        assertEquals("{\"a\": 1} is JSON", plain)
        assertNull(g.call)

        // A broken bare call is hidden, never shown or executed.
        val (broken, h) = filter("{\"name\": \"call\", \"arguments\": {\"who\": ")
        assertEquals("", broken)
        assertNull(h.call)
        assertTrue(h.sawCall)

        // JSON inside prose is never a call.
        val (prose, p) = filter("Here: {\"name\": \"call\", \"arguments\": {}}")
        assertEquals("Here: {\"name\": \"call\", \"arguments\": {}}", prose)
        assertNull(p.call)
    }
}

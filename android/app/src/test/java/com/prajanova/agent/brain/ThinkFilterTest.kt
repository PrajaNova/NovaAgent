package com.prajanova.agent.brain

import org.junit.Assert.assertEquals
import org.junit.Test

class ThinkFilterTest {
    private fun run(vararg chunks: String): List<String> {
        val f = ThinkFilter()
        return (chunks.map { f.feed(it) } + f.flush()).filter { it.isNotEmpty() }
    }

    @Test
    fun plainTextPassesThrough() {
        assertEquals("Hello world", run("Hello", " world").joinToString(""))
    }

    @Test
    fun dropsThinkBlockSplitAcrossChunksAndTrimsWhitespaceAfterIt() {
        assertEquals("Hello world", run("<thi", "nk>reason", "ing</th", "ink>\n\nHello", " world").joinToString(""))
    }

    @Test
    fun emptyThinkPrefixLeavesOnlyTheAnswer() {
        assertEquals(listOf("Hi"), run("<think>\n\n</think>\n\n", "Hi"))
    }

    @Test
    fun holdsBackAPartialTagPrefixAndReleasesItWhenItIsNotATag() {
        val f = ThinkFilter()
        assertEquals("a ", f.feed("a <"))
        assertEquals("<b", f.feed("b"))
        assertEquals("x", f.feed("x<"))
        assertEquals("<", f.flush())
    }

    @Test
    fun anUnclosedThinkBlockReleasesItsTextAtFlush() {
        assertEquals("Paris is the capital.", run("<think>\n", "Paris is ", "the capital.").joinToString(""))
    }

    @Test
    fun aStrayCloseTagOutsideABlockIsDropped() {
        assertEquals("Hi there", run("Hi</think> there").joinToString(""))
        assertEquals("Hi there", run("Hi</th", "ink> there").joinToString(""))
    }

    @Test
    fun aThinkBlockMidReplyIsDropped() {
        assertEquals("A B", run("A <think>x</think>", "B").joinToString(""))
    }
}

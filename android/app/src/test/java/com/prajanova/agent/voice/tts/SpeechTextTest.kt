package com.prajanova.agent.voice.tts

import org.junit.Assert.assertEquals
import org.junit.Test
import com.prajanova.agent.R

class SpeechTextTest {
    @Test
    fun splitsMixedEnglishAndHindi() {
        val s = SpeechText.sentences("Hello **world**. It costs 3.5 dollars! Really? नमस्ते।\nठीक है")
        assertEquals(listOf("Hello world.", "It costs 3.5 dollars!", "Really?", "नमस्ते।", "ठीक है"), s)
    }

    @Test
    fun keepsDecimalsAndDomainsWhole() {
        assertEquals(listOf("Open example.com at 3.5 percent."), SpeechText.sentences("Open example.com at 3.5 percent."))
    }

    @Test
    fun linksBecomeTheirText() {
        assertEquals(listOf("See the docs now."), SpeechText.sentences("See [the docs](http://x.y/z.html) now."))
    }

    @Test
    fun linkUrlsWithParenthesesLeaveNoStrayBracket() {
        assertEquals(listOf("See wiki now."), SpeechText.sentences("See [wiki](https://en.wikipedia.org/wiki/Foo_(bar)) now."))
    }

    @Test
    fun codeBlocksAreNotSpoken() {
        val md = "Here:\n```kotlin\nval x = 1. y\n```\nDone."
        assertEquals(listOf("Here:", "Done."), SpeechText.sentences(md))
    }

    @Test
    fun unclosedCodeFenceSkipsTheRest() {
        assertEquals(listOf("Here:"), SpeechText.sentences("Here:\n```\nval x = 1"))
    }

    @Test
    fun tablesAreNotSpoken() {
        val md = "Results.\n| a | b |\n|---|---|\n| 1 | 2 |\nEnd."
        assertEquals(listOf("Results.", "End."), SpeechText.sentences(md))
    }

    @Test
    fun onlyFirstListItemIsSpoken() {
        val md = "Options:\n- one\n- two\n- three\nEnd."
        assertEquals(listOf("Options:", "one", "End."), SpeechText.sentences(md))
        assertEquals(listOf("first", "End."), SpeechText.sentences("1. first\n2. second\nEnd."))
    }

    @Test
    fun headingsAndInlineCodeLoseMarkers() {
        assertEquals(listOf("Title", "Run ls now."), SpeechText.sentences("# Title\nRun `ls` now."))
    }

    @Test
    fun punctuationOnlyIsDropped() {
        assertEquals(listOf("Hi."), SpeechText.sentences("Hi. ... ---"))
    }

    @Test
    fun streamingHoldsBackTheUnfinishedSentence() {
        assertEquals(listOf("One."), SpeechText.completed("One. Two is on", false))
        assertEquals(listOf("One."), SpeechText.completed("One. Two", false))
        assertEquals(listOf("One.", "Two!"), SpeechText.completed("One. Two!", false))
        assertEquals(emptyList<String>(), SpeechText.completed("It costs 3.", false))
        assertEquals(emptyList<String>(), SpeechText.completed("It costs 3. ", false))
        assertEquals(listOf("It costs 3."), SpeechText.completed("It costs 3.\n", false))
        assertEquals(listOf("One.", "Two on"), SpeechText.completed("One. Two on", true))
    }

    @Test
    fun abbreviationsDoNotSplit() {
        assertEquals(listOf("Dr. Smith met Mr. Jones and Mrs. Lee."), SpeechText.sentences("Dr. Smith met Mr. Jones and Mrs. Lee."))
        assertEquals(listOf("Ask Ms. Rao at St. Mary vs. the rest."), SpeechText.sentences("Ask Ms. Rao at St. Mary vs. the rest."))
        assertEquals(listOf("Use fruit, e.g. apples, i.e. red ones, etc. today."), SpeechText.sentences("Use fruit, e.g. apples, i.e. red ones, etc. today."))
        assertEquals(listOf("He lives in the U.S. now."), SpeechText.sentences("He lives in the U.S. now."))
        assertEquals(listOf("J. R. Tolkien wrote it.", "Next."), SpeechText.sentences("J. R. Tolkien wrote it. Next."))
        assertEquals(listOf("See No. 5 for approx. 3 items."), SpeechText.sentences("See No. 5 for approx. 3 items."))
    }

    @Test
    fun lowercaseOrDigitAfterPeriodDoesNotSplit() {
        assertEquals(listOf("It ended. and then more"), SpeechText.sentences("It ended. and then more"))
        assertEquals(listOf("Version 2. 3 apples"), SpeechText.sentences("Version 2. 3 apples"))
        assertEquals(listOf("Wow!", "and then Fine."), SpeechText.sentences("Wow! and then Fine."))
    }

    @Test
    fun otherTerminators() {
        assertEquals(listOf("पहला॥", "दूसरा।"), SpeechText.sentences("पहला॥ दूसरा।"))
        assertEquals(listOf("你好。", "再见。"), SpeechText.sentences("你好。再见。"))
        assertEquals(listOf("Well…", "Okay."), SpeechText.sentences("Well… Okay."))
    }

    @Test
    fun urlsQuotesAndEmojiAreCleaned() {
        assertEquals(listOf("Open link now."), SpeechText.sentences("Open https://example.com/a?b=1 now."))
        assertEquals(listOf("Visit link."), SpeechText.sentences("Visit https://example.com/path."))
        assertEquals(listOf("Quoted text."), SpeechText.sentences("> Quoted text."))
        assertEquals(listOf("Nice work."), SpeechText.sentences("Nice work 🎉✨."))
    }

    @Test
    fun wrappedListContinuationsFollowTheirItem() {
        assertEquals(listOf("first item continues here.", "End."), SpeechText.sentences("- first item\n  continues here.\n- second item\n  wraps too.\nEnd."))
    }

    @Test
    fun openFenceDoesNotBlockTheLastSentenceWhileStreaming() {
        assertEquals(listOf("Here is code."), SpeechText.completed("Here is code.\n```kotlin\nval x", false))
        assertEquals(listOf("Here is code."), SpeechText.completed("Here is code.\n```", false))
    }

    @Test
    fun hindiRoutingNeedsHalfDevanagariLetters() {
        assertEquals(true, SpeechText.isHindi("नमस्ते दुनिया।"))
        assertEquals(false, SpeechText.isHindi("Open the Settings app now"))
        assertEquals(false, SpeechText.isHindi("Say नमस्ते to the Hindi speaker today"))
        assertEquals(true, SpeechText.isHindi("यह Wi-Fi सेटिंग है"))
        assertEquals(false, SpeechText.isHindi("12345"))
    }
}

package dev.draco.launcher.voice.tts

import org.junit.Assert.assertEquals
import org.junit.Test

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
        assertEquals(listOf("It costs 3."), SpeechText.completed("It costs 3. ", false))
        assertEquals(listOf("One.", "Two on"), SpeechText.completed("One. Two on", true))
    }
}

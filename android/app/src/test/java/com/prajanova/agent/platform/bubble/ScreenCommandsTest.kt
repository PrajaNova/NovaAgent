package com.prajanova.agent.platform.bubble

import com.prajanova.agent.host.phone.OutlineLine
import com.prajanova.agent.host.phone.ScreenNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenCommandsTest {
    private fun p(said: String) = ScreenCommands.parse(said)

    @Test fun parsesSimpleCommands() {
        val cases = listOf(
            "scroll" to ScreenCommand.Scroll(down = true),
            "  Please, scroll down a bit! " to ScreenCommand.Scroll(down = true),
            "scroll up a little" to ScreenCommand.Scroll(down = false),
            "page down more" to ScreenCommand.Scroll(down = true),
            "page up, please?" to ScreenCommand.Scroll(down = false),
            "go back" to ScreenCommand.Back,
            "Back." to ScreenCommand.Back,
            "go home" to ScreenCommand.Home,
            "home screen" to ScreenCommand.Home,
            "tap Subscribe" to ScreenCommand.Tap("Subscribe"),
            "click on the Settings icon" to ScreenCommand.Tap("Settings"),
            "press the Home tab please" to ScreenCommand.Tap("Home"),
            "select on Play button" to ScreenCommand.Tap("Play"),
            "type Hello World!" to ScreenCommand.Type("Hello World"),
            "write Meeting at 3pm and then send it" to ScreenCommand.Type("Meeting at 3pm and then send it"),
            "search for Lofi Beats" to ScreenCommand.Search("Lofi Beats"),
            "search Jazz" to ScreenCommand.Search("Jazz"),
            "open YouTube" to ScreenCommand.Open("YouTube"),
            "launch The Guardian" to ScreenCommand.Open("The Guardian"),
            "start Spotify" to ScreenCommand.Open("Spotify"),
        )
        for ((said, expected) in cases) assertEquals(said, expected, p(said))
    }

    @Test fun rejectsMultiStep() {
        for (said in listOf(
            "tap Subscribe and then click Bell",
            "search lofi and play",
            "open YouTube and search jazz",
            "search for",
            "please",
            "what is this song",
        )) {
            assertNull(said, p(said))
        }
    }

    @Test fun positionsBecomeNth() {
        assertEquals(ScreenCommand.Nth(1), p("tap the second video"))
        assertEquals(ScreenCommand.Nth(0), p("open first result"))
        assertEquals(ScreenCommand.Nth(-1), p("open the last one"))
        assertEquals(ScreenCommand.Nth(1), p("tap 2nd item"))
    }

    @Test fun resolvesOrdinalsInRange() {
        assertEquals(1, ScreenCommands.ordinal("the second one", 3))
        assertEquals(1, ScreenCommands.ordinal("2", 3))
        assertEquals(1, ScreenCommands.ordinal("number two", 3))
        assertEquals(0, ScreenCommands.ordinal("top", 3))
        assertEquals(2, ScreenCommands.ordinal("bottom", 3))
        assertEquals(2, ScreenCommands.ordinal("last", 3))
        assertEquals(0, ScreenCommands.ordinal("tap the first one", 3))
        assertNull(ScreenCommands.ordinal("4", 3))
        assertNull(ScreenCommands.ordinal("0", 3))
        assertNull(ScreenCommands.ordinal("the second one", 0))
        assertNull(ScreenCommands.ordinal("top news", 3))
    }

    @Test fun matchesTappableUncoveredLinesExactFirstThenWholeWords() {
        val lines = listOf(
            OutlineLine(1, "Subscribe", ScreenNode(text = "Subscribe", clickable = true), name = "Subscribe", tappable = true, covered = false),
            OutlineLine(2, "Subscribe now", ScreenNode(text = "Subscribe now", clickable = true), name = "Subscribe now", tappable = true, covered = false),
            OutlineLine(3, "Subscriber", ScreenNode(text = "Subscriber", clickable = true), name = "Subscriber", tappable = true, covered = false),
            OutlineLine(4, "Subscribe", ScreenNode(text = "Subscribe"), name = "Subscribe", tappable = true, covered = true),
            OutlineLine(5, "Subscribe", ScreenNode(text = "Subscribe"), name = "Subscribe", tappable = false, covered = false),
        )
        assertEquals(listOf(1), ScreenCommands.matches("subscribe!", lines).map { it.id })

        val partialOnly = lines.drop(1)
        assertEquals(listOf(2), ScreenCommands.matches("subscribe", partialOnly).map { it.id })
    }
}

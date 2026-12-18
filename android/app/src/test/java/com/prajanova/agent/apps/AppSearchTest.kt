package com.prajanova.agent.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSearchTest {

    private fun app(label: String, work: Boolean = false, pkg: String = "pkg.${label.lowercase().filter { it.isLetterOrDigit() }}") =
        AppEntry(
            id = "$pkg/Main#${if (work) 10L else 0L}",
            label = label,
            packageName = pkg,
            activityName = "Main",
            userSerial = if (work) 10L else 0L,
            isWork = work,
        )

    private fun labels(query: String, apps: List<AppEntry>) =
        AppSearch.filter(query, apps).map { it.app.label }

    @Test fun idFormat() {
        val e = AppEntry("a.b/a.b.Main#5", "X", "a.b", "a.b.Main", 5L, false)
        assertEquals("a.b/a.b.Main#5", e.id)
        assertEquals("x", e.searchKey)
    }

    @Test fun normalizeRules() {
        assertEquals("cafe coffee", AppSearch.normalize("  Café---Coffee!! "))
        assertEquals("a b", AppSearch.normalize("A    B"))
        assertEquals("", AppSearch.normalize("  !! "))
    }

    @Test fun prefixBeatsContains() {
        val apps = listOf(app("Spotify"), app("Maps"), app("Spark"), app("Wasp"))
        val r = AppSearch.filter("sp", apps)
        assertEquals(listOf("Spark", "Spotify", "Wasp"), r.map { it.app.label })
        assertEquals(listOf(1, 1, 3), r.map { it.tier })
        assertFalse(r.any { it.app.label == "Maps" })
    }

    @Test fun ranksTiers() {
        val apps = listOf(app("Calculator"), app("Google Calendar"), app("Cal AI"), app("Local"))
        val r = AppSearch.filter("cal", apps)
        assertEquals(listOf("Cal AI", "Calculator", "Google Calendar", "Local"), r.map { it.app.label })
        assertEquals(listOf(1, 1, 2, 3), r.map { it.tier })
    }

    @Test fun exactIsTierZero() {
        val r = AppSearch.filter("Maps", listOf(app("Maps Go"), app("Maps")))
        assertEquals(listOf("Maps", "Maps Go"), r.map { it.app.label })
        assertEquals(listOf(0, 1), r.map { it.tier })
    }

    @Test fun subsequenceMatches() {
        val apps = listOf(app("Maps"), app("WhatsApp"))
        val r = AppSearch.filter("wtsp", apps)
        assertEquals("WhatsApp", r.first().app.label)
        assertEquals(4, r.first().tier)
        assertEquals(1, r.size)
    }

    @Test fun accentsIgnored() {
        val apps = listOf(app("Maps"), app("Café Coffee"))
        assertEquals("Café Coffee", AppSearch.filter("cafe", apps).first().app.label)
        assertEquals("Café Coffee", AppSearch.filter("CAFÉ", apps).first().app.label)
    }

    @Test fun duplicateLabelPersonalFirst() {
        val apps = listOf(app("Gmail", work = true, pkg = "com.google.android.gm"), app("Gmail", pkg = "com.google.android.gm"))
        val r = AppSearch.filter("gmail", apps)
        assertEquals(2, r.size)
        assertFalse(r[0].app.isWork)
        assertTrue(r[1].app.isWork)
    }

    @Test fun blankQueryEmpty() {
        val apps = listOf(app("Maps"))
        assertTrue(AppSearch.filter("  ", apps).isEmpty())
        assertTrue(AppSearch.filter("", apps).isEmpty())
        assertTrue(AppSearch.filter("!!", apps).isEmpty())
    }

    @Test fun noMatchEmpty() {
        assertTrue(AppSearch.filter("zzz", listOf(app("Maps"))).isEmpty())
    }

    @Test fun fastWith300Apps() {
        val words = listOf("Photo", "Mail", "Chat", "Music", "Maps", "Clock", "Note", "Game", "Cam", "Pay")
        val apps = (0 until 300).map { app("${words[it % 10]} ${words[(it / 10) % 10]} $it") }
        val queries = listOf("p", "ma", "cha", "musi", "wtsp", "zz", "cl 1", "gme")
        repeat(50) { i -> AppSearch.filter(queries[i % queries.size], apps) }
        val runs = 200
        val start = System.nanoTime()
        var sink = 0
        repeat(runs) { i -> sink += AppSearch.filter(queries[i % queries.size], apps).size }
        val avgMicros = (System.nanoTime() - start) / 1000.0 / runs
        assertTrue("sink=$sink avg=$avgMicros us", avgMicros < 2000)
    }
}

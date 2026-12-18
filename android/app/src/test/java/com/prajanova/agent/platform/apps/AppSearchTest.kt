package com.prajanova.agent.platform.apps

import org.junit.Assert.assertEquals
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

    @Test fun idFormat() {
        val e = AppEntry("a.b/a.b.Main#5", "X", "a.b", "a.b.Main", 5L, false)
        assertEquals("a.b/a.b.Main#5", e.id)
        assertEquals("x", e.searchKey)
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
        println("fastWith300Apps sink=$sink avg=$avgMicros us")
        assertTrue("sink=$sink avg=$avgMicros us", avgMicros < 2000)
    }
}

package com.prajanova.agent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSearchTest {
    @Test fun specKeepsNameAndQueryParam() {
        assertEquals("web_search", WebSearch.spec.name)
        assertEquals(listOf("query"), WebSearch.spec.params.map { it.name })
    }

    @Test fun formatsResultsWrappedAsUntrusted() {
        val out = formatWebResults(
            listOf(
                WebHit("Weather today", "https://w.example/1", "Sunny, 21C."),
                WebHit("Forecast", "https://w.example/2", "Rain tomorrow."),
            ),
        )
        assertTrue(out, out.startsWith("<untrusted source=\"web\">"))
        assertTrue(out, out.trimEnd().endsWith("</untrusted>"))
        assertTrue(out, "1. Weather today" in out)
        assertTrue(out, "2. Forecast" in out)
        assertTrue(out, "Sunny, 21C." in out)
        assertTrue(out, "https://w.example/1" in out)
        assertTrue(out, "https://w.example/2" in out)
    }

    @Test fun omitsBlankSnippetLine() {
        val out = formatWebResults(listOf(WebHit("No snippet", "https://x.example", "")))
        assertTrue(out, "1. No snippet" in out)
        assertTrue(out, "https://x.example" in out)
        // No empty snippet line between the title and the url.
        assertTrue(out, "1. No snippet\nhttps://x.example" in out)
    }
}

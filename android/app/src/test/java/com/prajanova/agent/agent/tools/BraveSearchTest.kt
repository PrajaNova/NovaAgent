package com.prajanova.agent.agent.tools

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BraveSearchTest {
    private lateinit var server: MockWebServer

    @Before fun start() {
        server = MockWebServer()
        server.start()
    }

    @After fun stop() {
        server.shutdown()
    }

    private fun search(token: String = "test-token") =
        BraveSearch(token, OkHttpClient(), server.url("/res/v1/web/search"))

    private fun enqueue(code: Int = 200, body: String) =
        server.enqueue(MockResponse().setResponseCode(code).setBody(body))

    @Test fun parsesResultsIntoHits() {
        enqueue(body = """{"web":{"results":[
            {"title":"Weather today","url":"https://w.example/1","description":"Sunny, 21C in the afternoon."},
            {"title":"Forecast","url":"https://w.example/2","description":"Rain tomorrow."}
        ]}}""")
        val r = search().search("weather") as SearchResult.Hits
        assertEquals(2, r.results.size)
        assertEquals(WebHit("Weather today", "https://w.example/1", "Sunny, 21C in the afternoon."), r.results[0])
        assertEquals("https://w.example/2", r.results[1].url)
    }

    @Test fun stripsHtmlAndEntitiesFromTitleAndSnippet() {
        enqueue(body = """{"web":{"results":[
            {"title":"Tom &amp; Jerry","url":"https://x.example","description":"A <strong>great</strong> show &lt;classic&gt;"}
        ]}}""")
        val hit = (search().search("q") as SearchResult.Hits).results[0]
        assertEquals("Tom & Jerry", hit.title)
        assertEquals("A great show <classic>", hit.snippet)
    }

    @Test fun capsAtFourResults() {
        val results = (1..10).joinToString(",") {
            """{"title":"T$it","url":"https://x.example/$it","description":"d$it"}"""
        }
        enqueue(body = """{"web":{"results":[$results]}}""")
        assertEquals(4, (search().search("q") as SearchResult.Hits).results.size)
    }

    @Test fun emptyResultsAreNone() {
        enqueue(body = """{"web":{"results":[]}}""")
        assertEquals(SearchResult.None, search().search("q"))
    }

    @Test fun missingWebObjectIsNone() {
        enqueue(body = """{"query":{"original":"q"}}""")
        assertEquals(SearchResult.None, search().search("q"))
    }

    @Test fun nonSuccessIsNone() {
        enqueue(code = 429, body = """{"error":"rate limited"}""")
        assertEquals(SearchResult.None, search().search("q"))
    }

    @Test fun malformedBodyIsNone() {
        enqueue(body = "not json")
        assertEquals(SearchResult.None, search().search("q"))
    }

    @Test fun resultsMissingUrlAreDropped() {
        enqueue(body = """{"web":{"results":[
            {"title":"no url","url":"","description":"d"},
            {"title":"ok","url":"https://x.example","description":"d"}
        ]}}""")
        val r = search().search("q") as SearchResult.Hits
        assertEquals(1, r.results.size)
        assertEquals("https://x.example", r.results[0].url)
    }

    @Test fun blankTokenIsNotConfiguredAndMakesNoRequest() {
        assertEquals(SearchResult.NotConfigured, search(token = "").search("q"))
        assertEquals(0, server.requestCount)
    }

    @Test fun sendsQueryAndTokenHeader() {
        enqueue(body = """{"web":{"results":[{"title":"t","url":"https://x.example","description":"d"}]}}""")
        search(token = "secret-key").search("cafes near me")
        val req = server.takeRequest()
        assertEquals("secret-key", req.getHeader("X-Subscription-Token"))
        assertTrue(req.path!!, req.requestUrl!!.queryParameter("q") == "cafes near me")
        assertEquals("4", req.requestUrl!!.queryParameter("count"))
    }

    @Test fun longSnippetIsCapped() {
        enqueue(body = """{"web":{"results":[{"title":"t","url":"https://x.example","description":"${"x".repeat(1000)}"}]}}""")
        val hit = (search().search("q") as SearchResult.Hits).results[0]
        assertTrue("${hit.snippet.length}", hit.snippet.length <= BraveSearch.MAX_SNIPPET)
        assertFalse(hit.snippet.contains("\n"))
    }
}

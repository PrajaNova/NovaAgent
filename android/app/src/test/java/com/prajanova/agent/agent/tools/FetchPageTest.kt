package com.prajanova.agent.agent.tools

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FetchPageTest {
    // ---- SSRF / URL guard ----

    @Test fun allowsNormalPublicHttpUrls() {
        assertNull(urlBlockReason("https://example.com/page"))
        assertNull(urlBlockReason("http://news.example.co.uk/a/b?q=1"))
    }

    @Test fun upgradesHttpToHttps() {
        assertEquals("https://example.com/page?a=1", upgradeToHttps("http://example.com/page?a=1"))
        assertEquals("https://example.com/page", upgradeToHttps("https://example.com/page"))
    }

    @Test fun blocksLocalAndPrivateHosts() {
        for (u in listOf(
            "http://localhost/x",
            "http://127.0.0.1:8080",
            "https://10.0.0.5",
            "http://192.168.1.1",
            "http://172.16.0.1",
            "http://169.254.169.254/latest/meta-data",
            "http://[::1]/",
            "http://box.local",
            "http://intranet",
        )) {
            assertNotNull(u, urlBlockReason(u))
        }
    }

    @Test fun blocksNonHttpSchemesAndGarbage() {
        assertNotNull(urlBlockReason("file:///etc/passwd"))
        assertNotNull(urlBlockReason("ftp://example.com/x"))
        assertNotNull(urlBlockReason("not a url"))
        assertNotNull(urlBlockReason(""))
    }

    // ---- HTML to text ----

    @Test fun stripsScriptStyleAndTags() {
        val html = "<html><head><style>b{color:red}</style></head>" +
            "<body>Hello <b>world</b><script>evil()</script></body></html>"
        assertEquals("Hello world", htmlToText(html))
    }

    @Test fun unescapesEntitiesAndCollapsesWhitespace() {
        assertEquals("a b & c", htmlToText("a&nbsp;b   &amp;\n\n c"))
    }

    // ---- PageFetcher over the wire ----

    private lateinit var server: MockWebServer

    @Before fun start() { server = MockWebServer(); server.start() }
    @After fun stop() { server.shutdown() }

    private fun fetcher() = PageFetcher(OkHttpClient())
    private fun url() = server.url("/page").toString()

    @Test fun returnsTextForAnHtmlPage() {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("<p>Hi there</p>"))
        val r = fetcher().fetch(url()) as FetchResult.Text
        assertTrue(r.content, "Hi there" in r.content)
        assertFalse(r.truncated)
    }

    @Test fun nonHtmlContentIsBlocked() {
        server.enqueue(MockResponse().setHeader("Content-Type", "image/png").setBody("\u0089PNG"))
        assertTrue(fetcher().fetch(url()) is FetchResult.Blocked)
    }

    @Test fun serverErrorIsFailed() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("oops"))
        assertEquals(FetchResult.Failed, fetcher().fetch(url()))
    }

    @Test fun longPageIsTruncated() {
        val body = "<p>" + "word ".repeat(5000) + "</p>"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody(body))
        val r = fetcher().fetch(url()) as FetchResult.Text
        assertTrue("${r.content.length}", r.content.length <= PAGE_LIMIT)
        assertTrue(r.truncated)
    }
}

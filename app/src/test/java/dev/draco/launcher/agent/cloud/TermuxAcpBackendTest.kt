package dev.draco.launcher.agent.cloud

import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.ModelReply
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import java.io.IOException
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TermuxAcpBackendTest {
    private val now = LocalDateTime.of(2026, 12, 14, 18, 0)
    private lateinit var server: MockWebServer
    private lateinit var backend: TermuxAcpBackend

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        backend = TermuxAcpBackend(OkHttpClient(), ToolRegistry(), server.url("/").toString())
    }

    @After fun tearDown() = server.shutdown()

    @Test fun sendsPromptAndParsesPlainAnswer() {
        server.enqueue(MockResponse().setBody("""{"text":"Wi-Fi turned off."}"""))
        val reply = runBlocking {
            backend.complete("turn off wifi", now, listOf(ChatTurn(fromUser = true, text = "prev")))
        }
        assertEquals(Source.TERMUX_AGY, backend.source)
        assertEquals(ModelReply.Answer("Wi-Fi turned off."), reply)

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/prompt", req.path)
        val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals("turn off wifi", body["input"]!!.jsonPrimitive.content)
        assertEquals("2026-12-14T18:00:00", body["now"]!!.jsonPrimitive.content)
        assertEquals(1, body["history"]!!.jsonArray.size)
        assertTrue(body["toolsPrompt"]!!.jsonPrimitive.content.contains("set_timer"))
    }

    @Test fun parsesLauncherToolCallJsonFromBridge() {
        server.enqueue(
            MockResponse().setBody("""{"text":"{\"calls\":[{\"tool\":\"set_alarm\",\"args\":{\"time\":\"07:00\"}}]}"}"""),
        )
        val reply = runBlocking { backend.complete("wake me at 7", now) }
        assertEquals(ModelReply.Calls(listOf(ToolCall("set_alarm", mapOf("time" to "07:00")))), reply)
    }

    @Test fun answerStartingWithBraceFallsBackToPlainText() {
        server.enqueue(MockResponse().setBody("""{"text":"{not valid launcher json}"}"""))
        val reply = runBlocking { backend.complete("read config", now) }
        assertEquals(ModelReply.Answer("{not valid launcher json}"), reply)
    }

    @Test fun healthCheckReadsAgentNameAndErrors() {
        server.enqueue(MockResponse().setBody("""{"ok":true,"agent":{"name":"Antigravity ACP Server"}}"""))
        val ok = runBlocking { backend.healthCheck() }
        assertEquals("Antigravity ACP Server", ok.getOrThrow())

        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"ok":false,"error":"agy not logged in"}"""))
        val err = runBlocking { backend.healthCheck() }
        assertTrue(err.isFailure)
        assertEquals("agy not logged in", err.exceptionOrNull()?.message)
    }

    @Test fun httpErrorThrowsIOException() {
        server.enqueue(MockResponse().setResponseCode(502).setBody("""{"error":"bridge crash"}"""))
        val err = assertThrows(IOException::class.java) {
            runBlocking { backend.complete("find pdf", now) }
        }
        assertEquals("bridge crash", err.message)
    }
}

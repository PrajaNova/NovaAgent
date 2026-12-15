package dev.draco.launcher.agent.cloud

import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.ModelReply
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import java.io.IOException
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GeminiBackendTest {
    private val now = LocalDateTime.of(2026, 12, 14, 9, 30)
    private lateinit var server: MockWebServer
    private lateinit var b: GeminiBackend

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        b = GeminiBackend(OkHttpClient(), "k", ToolRegistry(), baseUrl = server.url("/").toString().removeSuffix("/"))
    }

    @After fun tearDown() = server.shutdown()

    private fun reply(parts: String) = server.enqueue(
        MockResponse().setBody("""{"candidates":[{"content":{"role":"model","parts":$parts},"finishReason":"STOP"}]}"""),
    )

    @Test fun sendsKeyAndTools() {
        reply("""[{"text":"Hello."}]""")
        runBlocking { b.complete("hi", now) }
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("k", req.getHeader("x-goog-api-key"))
        assertEquals("/v1beta/models/gemini-flash-latest:generateContent", req.path)
        assertTrue(req.path!!.endsWith(":generateContent"))
        val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        val decls = body["tools"]!!.jsonArray[0].jsonObject["functionDeclarations"]!!.jsonArray
        assertEquals(20, decls.size)
        val timer = decls.first { it.jsonObject["name"]!!.jsonPrimitive.content == "set_timer" }.jsonObject
        val params = timer["parameters"]!!.jsonObject
        assertEquals("object", params["type"]!!.jsonPrimitive.content)
        assertEquals("integer", params["properties"]!!.jsonObject["seconds"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(listOf("seconds"), params["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        val media = decls.first { it.jsonObject["name"]!!.jsonPrimitive.content == "media" }.jsonObject
        val action = media["parameters"]!!.jsonObject["properties"]!!.jsonObject["action"]!!.jsonObject
        assertEquals("string", action["type"]!!.jsonPrimitive.content)
        assertEquals(listOf("play", "pause", "next", "previous"), action["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
        val content = body["contents"]!!.jsonArray[0].jsonObject
        assertEquals("user", content["role"]!!.jsonPrimitive.content)
        assertEquals("hi", content["parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
        val system = body["systemInstruction"]!!.jsonObject["parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(system.contains("Monday"))
        assertFalse(body.containsKey("toolConfig"))
        assertEquals(Source.CLOUD_GEMINI, b.source)
    }

    @Test fun parsesFunctionCall() {
        reply("""[{"functionCall":{"name":"set_timer","args":{"seconds":600}}}]""")
        val r = runBlocking { b.complete("timer 10 min", now) }
        assertEquals(ModelReply.Calls(listOf(ToolCall("set_timer", mapOf("seconds" to "600")))), r)
    }

    @Test fun stringifiesScalarsAndDropsNulls() {
        reply(
            """[{"text":"ok"},{"functionCall":{"name":"set_timer","args":{"seconds":90.0,"label":null}}},""" +
                """{"functionCall":{"name":"flashlight","args":{"state":true}}}]""",
        )
        val r = runBlocking { b.complete("x", now) }
        assertEquals(
            ModelReply.Calls(
                listOf(
                    ToolCall("set_timer", mapOf("seconds" to "90")),
                    ToolCall("flashlight", mapOf("state" to "true")),
                ),
            ),
            r,
        )
    }

    @Test fun nestedArgIsInvalid() {
        reply("""[{"functionCall":{"name":"note","args":{"text":{"a":1}}}}]""")
        assertTrue(runBlocking { b.complete("x", now) } is ModelReply.Invalid)
    }

    @Test fun parsesText() {
        reply("""[{"text":"Li"},{"text":"ma."}]""")
        assertEquals(ModelReply.Answer("Lima."), runBlocking { b.complete("capital of peru", now) })
    }

    @Test fun http500Throws() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        assertThrows(IOException::class.java) { runBlocking { b.complete("x", now) } }
    }

    @Test fun cancellationCancelsTheHttpCall() {
        val http = OkHttpClient()
        val gb = GeminiBackend(http, "k", ToolRegistry(), baseUrl = server.url("/").toString().removeSuffix("/"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) // never answers
        val started = System.nanoTime()
        val r = runBlocking { withTimeoutOrNull(200) { gb.complete("x", now) } }
        assertNull(r)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (http.dispatcher.runningCallsCount() > 0 && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(0, http.dispatcher.runningCallsCount())
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(3))
        assertEquals(1, server.requestCount)
    }

    @Test fun missingCandidateThrows() {
        server.enqueue(MockResponse().setBody("""{"promptFeedback":{"blockReason":"SAFETY"}}"""))
        assertThrows(IOException::class.java) { runBlocking { b.complete("x", now) } }
    }

    @Test fun noParamToolHasNoParameters() {
        reply("""[{"text":"ok"}]""")
        runBlocking { b.complete("x", now) }
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val decls = body["tools"]!!.jsonArray[0].jsonObject["functionDeclarations"]!!.jsonArray
        val listNotes = decls.first { it.jsonObject["name"]!!.jsonPrimitive.content == "list_notes" } as JsonObject
        assertFalse(listNotes.containsKey("parameters"))
    }

    @Test fun sendsHistoryAsAlternatingContentsAndMergesConsecutiveSameRole() {
        reply("""[{"text":"10 min"}]""")
        val history = listOf(
            ChatTurn(fromUser = false, text = "stale leading model"),
            ChatTurn(fromUser = true, text = "timer 1 min"),
            ChatTurn(fromUser = true, text = "actually wait"),
            ChatTurn(fromUser = false, text = "Timer set"),
            ChatTurn(fromUser = false, text = "Done"),
        )
        runBlocking { b.complete("make it 10 min", now, history) }
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val contents = body["contents"]!!.jsonArray
        assertEquals(3, contents.size)
        assertEquals("user", contents[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("timer 1 min\nactually wait", contents[0].jsonObject["parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("model", contents[1].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("Timer set\nDone", contents[1].jsonObject["parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("user", contents[2].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("make it 10 min", contents[2].jsonObject["parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
    }
}

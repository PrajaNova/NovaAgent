package dev.draco.launcher.agent.cloud

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.ModelReply
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ClaudeBackendTest {
    private val now = LocalDateTime.of(2026, 12, 14, 9, 30)
    private lateinit var server: MockWebServer
    private lateinit var b: ClaudeBackend

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        b = ClaudeBackend(ClaudeBackend.client("k", baseUrl = server.url("/").toString()), ToolRegistry())
    }

    @After fun tearDown() = server.shutdown()

    private fun reply(content: String, stopReason: String) = server.enqueue(
        MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody(
                """{"id":"msg_1","type":"message","role":"assistant","model":"claude-opus-5-5",""" +
                    """"content":$content,"stop_reason":"$stopReason","stop_sequence":null,""" +
                    """"usage":{"input_tokens":1,"output_tokens":1}}""",
            ),
    )

    @Test fun sendsModelEffortFallbacksAndTools() {
        reply("""[{"type":"text","text":"Hi."}]""", "end_turn")
        runBlocking { b.complete("hi", now) }
        val req = server.takeRequest()
        assertTrue(req.path!!.endsWith("/v1/messages"))
        assertTrue(req.getHeader("anthropic-beta")!!.contains("server-side-fallback-2026-07-01"))
        assertEquals("k", req.getHeader("x-api-key") ?: req.getHeader("Authorization")?.removePrefix("Bearer "))
        val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals("claude-opus-5-5", body["model"]!!.jsonPrimitive.content)
        assertEquals("low", body["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertEquals("default", body["fallbacks"]!!.jsonPrimitive.content)
        assertEquals(4096, body["max_tokens"]!!.jsonPrimitive.content.toInt())
        val tools = body["tools"]!!.jsonArray
        assertEquals(20, tools.size)
        val timer = tools.first { it.jsonObject["name"]!!.jsonPrimitive.content == "set_timer" }.jsonObject
        val schema = timer["input_schema"]!!.jsonObject
        assertEquals("integer", schema["properties"]!!.jsonObject["seconds"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(listOf("seconds"), schema["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertFalse(body.containsKey("tool_choice"))
        assertFalse(body.containsKey("thinking"))
        assertTrue(body["system"].toString().contains("Monday"))
        assertEquals("hi", body["messages"]!!.jsonArray[0].jsonObject["content"].let {
            it!!.jsonPrimitive.content
        })
        assertEquals(Source.CLOUD_CLAUDE, b.source)
    }

    @Test fun parsesToolUse() {
        reply(
            """[{"type":"text","text":"Saving."},{"type":"tool_use","id":"t","name":"note","input":{"text":"milk"}}]""",
            "tool_use",
        )
        assertEquals(
            ModelReply.Calls(listOf(ToolCall("note", mapOf("text" to "milk")))),
            runBlocking { b.complete("note milk", now) },
        )
    }

    @Test fun toolUseScalarsAreStringified() {
        reply(
            """[{"type":"tool_use","id":"t","name":"set_timer","input":{"seconds":600,"label":null}},""" +
                """{"type":"tool_use","id":"u","name":"flashlight","input":{"state":true}}]""",
            "tool_use",
        )
        assertEquals(
            ModelReply.Calls(
                listOf(
                    ToolCall("set_timer", mapOf("seconds" to "600")),
                    ToolCall("flashlight", mapOf("state" to "true")),
                ),
            ),
            runBlocking { b.complete("timer", now) },
        )
    }

    @Test fun nestedToolInputIsInvalid() {
        reply("""[{"type":"tool_use","id":"t","name":"note","input":{"text":["a"]}}]""", "tool_use")
        assertTrue(runBlocking { b.complete("x", now) } is ModelReply.Invalid)
    }

    @Test fun parsesText() {
        reply("""[{"type":"text","text":"Lima."}]""", "end_turn")
        assertEquals(ModelReply.Answer("Lima."), runBlocking { b.complete("capital of peru", now) })
    }

    @Test fun refusalIsInvalid() {
        reply("""[{"type":"text","text":"No."}]""", "refusal")
        assertEquals(ModelReply.Invalid("refused"), runBlocking { b.complete("x", now) })
    }

    @Test fun serverErrorIsNotRetried() {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(500).setBody("""{"type":"error"}""")) }
        assertThrows(Exception::class.java) { runBlocking { b.complete("x", now) } }
        assertEquals(1, server.requestCount)
    }

    @Test fun clientIsBuiltLazily() {
        var built = 0
        val lazyBackend = ClaudeBackend(
            {
                built++
                AnthropicOkHttpClient.builder().apiKey("k").baseUrl(server.url("/").toString()).maxRetries(0).build()
            },
            ToolRegistry(),
        )
        assertEquals(0, built)
        reply("""[{"type":"text","text":"Lima."}]""", "end_turn")
        runBlocking { lazyBackend.complete("x", now) }
        reply("""[{"type":"text","text":"Lima."}]""", "end_turn")
        runBlocking { lazyBackend.complete("x", now) }
        assertEquals(1, built)
    }

    @Test fun sendsHistoryAsAlternatingMessagesAndMergesSameRole() {
        reply("""[{"type":"text","text":"10 min."}]""", "end_turn")
        val history = listOf(
            ChatTurn(fromUser = false, text = "orphan"),
            ChatTurn(fromUser = true, text = "hi"),
            ChatTurn(fromUser = true, text = "timer 1 min"),
            ChatTurn(fromUser = false, text = "Timer set"),
            ChatTurn(fromUser = false, text = "Ready"),
        )
        runBlocking { b.complete("make it 10", now, history) }
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val msgs = body["messages"]!!.jsonArray
        assertEquals(3, msgs.size)
        assertEquals("user", msgs[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("hi\ntimer 1 min", msgs[0].jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals("assistant", msgs[1].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("Timer set\nReady", msgs[1].jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals("user", msgs[2].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("make it 10", msgs[2].jsonObject["content"]!!.jsonPrimitive.content)
    }
}

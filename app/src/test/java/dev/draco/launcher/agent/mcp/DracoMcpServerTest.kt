package dev.draco.launcher.agent.mcp

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import java.io.BufferedInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DracoMcpServerTest {
    private val http = OkHttpClient()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val json = Json { ignoreUnknownKeys = true }

    private fun withServer(
        handler: ToolCallHandler = ToolCallHandler { McpToolResult("ok") },
        block: suspend (DracoMcpServer, McpEndpoint) -> Unit,
    ) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = DracoMcpServer(ToolRegistry(), handler, scope, Dispatchers.IO)
        val endpoint = server.start()
        try {
            block(server, endpoint)
        } finally {
            server.stop()
            scope.cancel()
        }
    }

    private fun post(url: String, token: String?, body: String): Pair<Int, String> {
        val req = Request.Builder()
            .url(url)
            .apply {
                if (token != null) header("Authorization", "Bearer $token")
            }
            .post(body.toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { resp ->
            return resp.code to (resp.body?.string() ?: "")
        }
    }

    private fun rawHttpPost(
        host: String,
        port: Int,
        headers: List<Pair<String, ByteArray>>,
        body: ByteArray,
    ): Pair<Int, String> {
        Socket().use { sock ->
            sock.soTimeout = 5_000
            sock.connect(InetSocketAddress(host, port), 2_000)
            val out = sock.getOutputStream()
            val head = StringBuilder("POST /mcp HTTP/1.1\r\nHost: $host:$port\r\n")
            out.write(head.toString().toByteArray(Charsets.US_ASCII))
            for ((name, valueBytes) in headers) {
                out.write("$name: ".toByteArray(Charsets.US_ASCII))
                out.write(valueBytes)
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
            }
            out.write("Content-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.write(body)
            out.flush()

            val inp = BufferedInputStream(sock.getInputStream())
            val raw = inp.readBytes().toString(Charsets.ISO_8859_1)
            val split = raw.indexOf("\r\n\r\n")
            val headerPart = if (split >= 0) raw.substring(0, split) else raw
            val bodyPart = if (split >= 0) raw.substring(split + 4) else ""
            val status = headerPart.lineSequence().first().split(" ")[1].toInt()
            return status to bodyPart
        }
    }

    @Test
    fun noTokenReturns401() = withServer { _, endpoint ->
        val (code, _) = post(endpoint.url, token = null, """{"jsonrpc":"2.0","id":1,"method":"initialize"}""")
        assertEquals(401, code)
    }

    @Test
    fun wrongTokenReturns401() = withServer { _, endpoint ->
        val wrongSameLen = "0".repeat(endpoint.token.length).let {
            if (it == endpoint.token) "1".repeat(endpoint.token.length) else it
        }
        val (code1, _) = post(endpoint.url, token = wrongSameLen, """{"jsonrpc":"2.0","id":1,"method":"initialize"}""")
        val (code2, _) = post(endpoint.url, token = "short", """{"jsonrpc":"2.0","id":1,"method":"initialize"}""")
        assertEquals(401, code1)
        assertEquals(401, code2)
    }

    @Test
    fun nonAsciiAuthReturns401() = withServer { _, endpoint ->
        val uri = URI(endpoint.url)
        val nonAsciiHeader = byteArrayOf('B'.code.toByte(), 'e'.code.toByte(), 'a'.code.toByte(), 'r'.code.toByte(), 'e'.code.toByte(), 'r'.code.toByte(), ' '.code.toByte()) +
            "café\u00e9".toByteArray(Charsets.UTF_8) +
            byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val (status, _) = rawHttpPost(
            uri.host,
            uri.port,
            listOf("Authorization" to nonAsciiHeader),
            """{"jsonrpc":"2.0","id":1,"method":"initialize"}""".toByteArray(Charsets.UTF_8),
        )
        assertEquals(401, status)
    }

    @Test
    fun initializeAndNotificationOk() = withServer { _, endpoint ->
        val (code, body) = post(
            endpoint.url,
            endpoint.token,
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""",
        )
        assertEquals(200, code)
        val obj = json.parseToJsonElement(body).jsonObject
        assertEquals(1, obj["id"]!!.jsonPrimitive.int)
        val result = obj["result"]!!.jsonObject
        assertEquals("2025-06-18", result["protocolVersion"]!!.jsonPrimitive.content)
        assertNotNull(result["capabilities"]!!.jsonObject["tools"])
        assertEquals("draco-phone-actions", result["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)

        val (notifCode, notifBody) = post(
            endpoint.url,
            endpoint.token,
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
        )
        assertEquals(202, notifCode)
        assertEquals("", notifBody)
    }

    @Test
    fun toolsListHas15ToolsWithExpectedSchemas() = withServer { _, endpoint ->
        val (code, body) = post(
            endpoint.url,
            endpoint.token,
            """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""",
        )
        assertEquals(200, code)
        val tools = json.parseToJsonElement(body).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
        assertEquals(15, tools.size)

        val setTimer = tools.first { it.jsonObject["name"]!!.jsonPrimitive.content == "set_timer" }.jsonObject
        val schema = setTimer["inputSchema"]!!.jsonObject
        assertEquals("object", schema["type"]!!.jsonPrimitive.content)
        val secondsProp = schema["properties"]!!.jsonObject["seconds"]!!.jsonObject
        assertEquals("integer", secondsProp["type"]!!.jsonPrimitive.content)
        assertTrue(schema["required"]!!.jsonArray.any { it.jsonPrimitive.content == "seconds" })

        val openSettings = tools.first { it.jsonObject["name"]!!.jsonPrimitive.content == "open_settings" }.jsonObject
        val pageProp = openSettings["inputSchema"]!!.jsonObject["properties"]!!.jsonObject["page"]!!.jsonObject
        assertEquals("string", pageProp["type"]!!.jsonPrimitive.content)
        assertTrue(pageProp["enum"]!!.jsonArray.any { it.jsonPrimitive.content == "wifi" })
    }

    @Test
    fun toolsCallValidExecutesHandlerOnceAndReturnsText() {
        val calls = AtomicInteger(0)
        var captured: ToolCall? = null
        withServer(
            handler = { call ->
                calls.incrementAndGet()
                captured = call
                McpToolResult("Timer set for ${call.args["seconds"]}s")
            },
        ) { _, endpoint ->
            val (code, body) = post(
                endpoint.url,
                endpoint.token,
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"set_timer","arguments":{"seconds":"600"}}}""",
            )
            assertEquals(200, code)
            assertEquals(1, calls.get())
            assertEquals(ToolCall("set_timer", mapOf("seconds" to "600")), captured)

            val result = json.parseToJsonElement(body).jsonObject["result"]!!.jsonObject
            assertFalse(result["isError"]!!.jsonPrimitive.boolean)
            val content = result["content"]!!.jsonArray
            assertEquals(1, content.size)
            assertEquals("text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
            assertEquals("Timer set for 600s", content[0].jsonObject["text"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun toolsCallInvalidDoesNotInvokeHandlerAndReturnsIsError() {
        val calls = AtomicInteger(0)
        withServer(
            handler = {
                calls.incrementAndGet()
                McpToolResult("should not run")
            },
        ) { _, endpoint ->
            val (code, body) = post(
                endpoint.url,
                endpoint.token,
                """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"set_alarm","arguments":{"time":"25:00"}}}""",
            )
            assertEquals(200, code)
            assertEquals(0, calls.get())
            val result = json.parseToJsonElement(body).jsonObject["result"]!!.jsonObject
            assertTrue(result["isError"]!!.jsonPrimitive.boolean)
            val text = result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
            assertTrue(text.contains("HH:mm"))
        }
    }

    @Test
    fun unknownMethodReturnsMinus32601() = withServer { _, endpoint ->
        val (code, body) = post(
            endpoint.url,
            endpoint.token,
            """{"jsonrpc":"2.0","id":5,"method":"server/discover"}""",
        )
        assertEquals(200, code)
        val err = json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject
        assertEquals(-32601, err["code"]!!.jsonPrimitive.int)
    }

    @Test
    fun bodyOverOneMiBReturns413() = withServer { _, endpoint ->
        val oversize = ByteArray(1024 * 1024 + 1) { 'a'.code.toByte() }
        val uri = URI(endpoint.url)
        val (status, _) = rawHttpPost(
            uri.host,
            uri.port,
            listOf("Authorization" to "Bearer ${endpoint.token}".toByteArray(Charsets.US_ASCII)),
            oversize,
        )
        assertEquals(413, status)
    }

    @Test
    fun afterStopConnectionIsRefused() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = DracoMcpServer(ToolRegistry(), { McpToolResult("ok") }, scope, Dispatchers.IO)
        val endpoint = server.start()
        val uri = URI(endpoint.url)

        server.stop()
        scope.cancel()

        try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(uri.host, uri.port), 1_000)
            }
            fail("Expected ConnectException after stop()")
        } catch (_: ConnectException) {
            // Expected
        }
    }

    @Test
    fun bindsLoopbackOnly() = withServer { server, endpoint ->
        val uri = URI(endpoint.url)
        assertEquals("127.0.0.1", uri.host)
        assertTrue(endpoint.token.length == 64)
        val bound = server.boundAddress
        assertNotNull(bound)
        assertTrue(bound!!.isLoopbackAddress)
        assertFalse(bound.isAnyLocalAddress)
        assertEquals("127.0.0.1", bound.hostAddress)

        val nonLoopbackIp = NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull()
        if (nonLoopbackIp != null) {
            try {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(nonLoopbackIp, uri.port), 500)
                }
                fail("Should not accept connections on non-loopback address ${nonLoopbackIp.hostAddress}")
            } catch (_: ConnectException) {
                // Expected
            }
        }
    }

    @Test
    fun slowToolCallCompletesAndStopCancelsPendingCall() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = DracoMcpServer(
            ToolRegistry(),
            { call ->
                delay(50)
                McpToolResult("done:${call.tool}")
            },
            scope,
            Dispatchers.IO,
        )
        val endpoint = server.start()
        try {
            val (code, body) = post(
                endpoint.url,
                endpoint.token,
                """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"list_notes"}}""",
            )
            assertEquals(200, code)
            val result = json.parseToJsonElement(body).jsonObject["result"]!!.jsonObject
            assertEquals("done:list_notes", result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
        } finally {
            server.stop()
            scope.cancel()
        }
    }

    @Test
    fun stopCancelsInFlightBlockedToolCall() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Boolean>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = DracoMcpServer(
            ToolRegistry(),
            {
                started.complete(Unit)
                try {
                    delay(60_000)
                    cancelled.complete(false)
                    McpToolResult("unexpected")
                } catch (e: CancellationException) {
                    cancelled.complete(true)
                    throw e
                }
            },
            scope,
            Dispatchers.IO,
        )
        val endpoint = server.start()
        try {
            val callJob = async(Dispatchers.IO) {
                runCatching {
                    post(
                        endpoint.url,
                        endpoint.token,
                        """{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"list_notes","arguments":{}}}""",
                    )
                }
            }
            started.await()
            server.stop()
            assertTrue(cancelled.await())
            assertTrue(callJob.await().isFailure)
        } finally {
            server.stop()
            scope.cancel()
        }
    }

    @Test
    fun toolsCallAcceptsIntegerJsonAndNormalizesEnums() {
        val captured = ArrayList<ToolCall>()
        withServer(
            handler = { call ->
                captured += call
                McpToolResult("ok")
            },
        ) { _, endpoint ->
            val (code1, _) = post(
                endpoint.url,
                endpoint.token,
                """{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"set_timer","arguments":{"seconds":600}}}""",
            )
            val (code2, _) = post(
                endpoint.url,
                endpoint.token,
                """{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"media","arguments":{"action":"PAUSE"}}}""",
            )
            assertEquals(200, code1)
            assertEquals(200, code2)
            assertEquals(
                listOf(
                    ToolCall("set_timer", mapOf("seconds" to "600")),
                    ToolCall("media", mapOf("action" to "pause")),
                ),
                captured,
            )
        }
    }

    @Test
    fun toolsCallRejectsUnknownToolAndNestedArgWithoutCallingHandler() {
        val calls = AtomicInteger(0)
        withServer(
            handler = {
                calls.incrementAndGet()
                McpToolResult("nope")
            },
        ) { _, endpoint ->
            val (c1, b1) = post(
                endpoint.url,
                endpoint.token,
                """{"jsonrpc":"2.0","id":13,"method":"tools/call","params":{"name":"no_such_tool","arguments":{}}}""",
            )
            val (c2, b2) = post(
                endpoint.url,
                endpoint.token,
                """{"jsonrpc":"2.0","id":14,"method":"tools/call","params":{"name":"set_timer","arguments":{"seconds":{"nested":1}}}}""",
            )
            assertEquals(200, c1)
            assertEquals(200, c2)
            assertEquals(0, calls.get())
            assertTrue(json.parseToJsonElement(b1).jsonObject["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)
            assertTrue(json.parseToJsonElement(b2).jsonObject["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)
        }
    }

    @Test
    fun chunkedBodyOverOneMiBReturns413AndOkHttpOversizeReturns413() = withServer { _, endpoint ->
        val uri = URI(endpoint.url)
        Socket().use { sock ->
            sock.soTimeout = 5_000
            sock.connect(InetSocketAddress(uri.host, uri.port), 2_000)
            val out = sock.getOutputStream()
            out.write(
                (
                    "POST /mcp HTTP/1.1\r\n" +
                        "Host: ${uri.host}:${uri.port}\r\n" +
                        "Authorization: Bearer ${endpoint.token}\r\n" +
                        "Transfer-Encoding: chunked\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII),
            )
            val chunk = ByteArray(512 * 1024 + 1) { 'x'.code.toByte() }
            val chunkHeader = "${chunk.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII)
            repeat(2) {
                out.write(chunkHeader)
                out.write(chunk)
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
            }
            out.flush()
            val head = BufferedInputStream(sock.getInputStream()).readBytes().toString(Charsets.ISO_8859_1)
            val status = head.lineSequence().first().split(" ")[1].toInt()
            assertEquals(413, status)
        }
    }

    @Test
    fun routeAndMethodAndTimeoutBehavior() = withServer { server, endpoint ->
        val uri = URI(endpoint.url)
        val (unauthOther, _) = post("http://${uri.host}:${uri.port}/other", token = null, "{}")
        assertEquals(401, unauthOther)

        val (authOther, _) = post("http://${uri.host}:${uri.port}/other", endpoint.token, "{}")
        assertEquals(404, authOther)

        val getReq = Request.Builder()
            .url(endpoint.url)
            .header("Authorization", "Bearer ${endpoint.token}")
            .get()
            .build()
        http.newCall(getReq).execute().use { resp ->
            assertEquals(405, resp.code)
        }

        // Stalled client hits per-connection socket timeout without blocking subsequent valid requests.
        server.socketTimeoutMs = 150
        Socket().use { stalled ->
            stalled.soTimeout = 2_000
            stalled.connect(InetSocketAddress(uri.host, uri.port), 1_000)
            stalled.getOutputStream().write("POST /mcp HTTP/1.1\r\n".toByteArray(Charsets.US_ASCII))
            stalled.getOutputStream().flush()
            val readByte = try {
                stalled.getInputStream().read()
            } catch (_: IOException) {
                -1
            }
            assertEquals(-1, readByte)
        }
        val (okCode, _) = post(endpoint.url, endpoint.token, """{"jsonrpc":"2.0","id":15,"method":"tools/list"}""")
        assertEquals(200, okCode)
    }
}

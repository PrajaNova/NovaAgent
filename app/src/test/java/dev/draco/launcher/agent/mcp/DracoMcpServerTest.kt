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
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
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

    private fun sendRawRequest(host: String, port: Int, rawBytes: ByteArray): Pair<Int, String> {
        Socket().use { sock ->
            sock.soTimeout = 5_000
            sock.connect(InetSocketAddress(host, port), 2_000)
            val out = sock.getOutputStream()
            out.write(rawBytes)
            out.flush()
            return readHttpResponse(sock)
        }
    }

    private fun readHttpResponse(sock: Socket): Pair<Int, String> {
        val inp = BufferedInputStream(sock.getInputStream())
        val raw = inp.readBytes().toString(Charsets.ISO_8859_1)
        val split = raw.indexOf("\r\n\r\n")
        val headerPart = if (split >= 0) raw.substring(0, split) else raw
        val bodyPart = if (split >= 0) raw.substring(split + 4) else ""
        val status = headerPart.lineSequence().first().split(" ")[1].toInt()
        return status to bodyPart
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
            return readHttpResponse(sock)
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
    fun toolsListHas20ToolsWithExpectedSchemas() = withServer { _, endpoint ->
        val (code, body) = post(
            endpoint.url,
            endpoint.token,
            """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""",
        )
        assertEquals(200, code)
        val tools = json.parseToJsonElement(body).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
        assertEquals(20, tools.size)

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
            } catch (_: SocketTimeoutException) {
                // Also refused in effect: a VPN or firewall drops the SYN instead of resetting it.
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
    fun transferEncodingReturns501AndCloses() = withServer { _, endpoint ->
        val uri = URI(endpoint.url)
        for (te in listOf("chunked", "gzip")) {
            Socket().use { sock ->
                sock.soTimeout = 5_000
                sock.connect(InetSocketAddress(uri.host, uri.port), 2_000)
                val out = sock.getOutputStream()
                out.write(
                    (
                        "POST /mcp HTTP/1.1\r\n" +
                            "Host: ${uri.host}:${uri.port}\r\n" +
                            "Authorization: Bearer ${endpoint.token}\r\n" +
                            "Transfer-Encoding: $te\r\n" +
                            "Connection: close\r\n\r\n" +
                            "5\r\nhello\r\n0\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII),
                )
                out.flush()
                val (status, _) = readHttpResponse(sock)
                assertEquals(501, status)
                assertEquals(-1, sock.getInputStream().read())
            }
        }
    }

    @Test
    fun okHttpBodyOverOneMiBReturns413() = withServer { _, endpoint ->
        val oversize = ByteArray(1024 * 1024 + 1) { 'a'.code.toByte() }
        val req = Request.Builder()
            .url(endpoint.url)
            .header("Authorization", "Bearer ${endpoint.token}")
            .post(oversize.toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { resp ->
            assertEquals(413, resp.code)
        }
    }

    @Test
    fun missingContentLengthOnPostReturns411() = withServer { _, endpoint ->
        val uri = URI(endpoint.url)
        val raw = (
            "POST /mcp HTTP/1.1\r\n" +
                "Host: ${uri.host}:${uri.port}\r\n" +
                "Authorization: Bearer ${endpoint.token}\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val (status, _) = sendRawRequest(uri.host, uri.port, raw)
        assertEquals(411, status)
    }

    @Test
    fun conflictingAndDuplicateHeadersReturn400() = withServer { _, endpoint ->
        val uri = URI(endpoint.url)
        val auth = "Authorization: Bearer ${endpoint.token}"
        val host = "Host: ${uri.host}:${uri.port}"

        val badRequests = listOf(
            // Transfer-Encoding + Content-Length
            "POST /mcp HTTP/1.1\r\n$host\r\n$auth\r\nTransfer-Encoding: chunked\r\nContent-Length: 2\r\n\r\n{}",
            // Duplicate Content-Length (same & differing)
            "POST /mcp HTTP/1.1\r\n$host\r\n$auth\r\nContent-Length: 2\r\nContent-Length: 2\r\n\r\n{}",
            "POST /mcp HTTP/1.1\r\n$host\r\n$auth\r\nContent-Length: 2\r\nContent-Length: 5\r\n\r\n{}",
            // Duplicate Authorization
            "POST /mcp HTTP/1.1\r\n$host\r\n$auth\r\n$auth\r\nContent-Length: 2\r\n\r\n{}",
            // Non-digit Content-Length
            "POST /mcp HTTP/1.1\r\n$host\r\n$auth\r\nContent-Length: +2\r\n\r\n{}",
            "POST /mcp HTTP/1.1\r\n$host\r\n$auth\r\nContent-Length: -1\r\n\r\n",
            "POST /mcp HTTP/1.1\r\n$host\r\n$auth\r\nContent-Length: abc\r\n\r\n",
            "POST /mcp HTTP/1.1\r\n$host\r\n$auth\r\nContent-Length: \r\n\r\n",
            // Missing or duplicate Host on HTTP/1.1
            "POST /mcp HTTP/1.1\r\n$auth\r\nContent-Length: 2\r\n\r\n{}",
            "POST /mcp HTTP/1.1\r\n$host\r\n$host\r\n$auth\r\nContent-Length: 2\r\n\r\n{}",
        )
        for (req in badRequests) {
            val (status, _) = sendRawRequest(uri.host, uri.port, req.toByteArray(Charsets.US_ASCII))
            assertEquals("Expected 400 for:\n$req", 400, status)
        }

        // HTTP/1.0 without Host is accepted.
        val body = """{"jsonrpc":"2.0","id":20,"method":"tools/list"}"""
        val http10 = "POST /mcp HTTP/1.0\r\n$auth\r\nContent-Length: ${body.length}\r\n\r\n$body"
        val (status10, _) = sendRawRequest(uri.host, uri.port, http10.toByteArray(Charsets.US_ASCII))
        assertEquals(200, status10)
    }

    @Test
    fun strictHttpSyntaxAndLimits() = withServer { _, endpoint ->
        val uri = URI(endpoint.url)
        val auth = "Authorization: Bearer ${endpoint.token}"
        val host = "Host: ${uri.host}:${uri.port}"

        val malformed = listOf(
            // Bare LF in request line and header
            "POST /mcp HTTP/1.1\n$host\r\n$auth\r\nContent-Length: 2\r\n\r\n{}",
            "POST /mcp HTTP/1.1\r\n$host\n$auth\r\nContent-Length: 2\r\n\r\n{}",
            // Whitespace before ':' and invalid token char in header name
            "POST /mcp HTTP/1.1\r\n$host\r\n$auth\r\nContent-Length : 2\r\n\r\n{}",
            "POST /mcp HTTP/1.1\r\n$host\r\n$auth\r\nX Bad: 1\r\nContent-Length: 2\r\n\r\n{}",
            // Invalid HTTP version
            "POST /mcp HTTP/1.foo\r\n$host\r\n$auth\r\nContent-Length: 2\r\n\r\n{}",
            "POST /mcp HTTP/2.0\r\n$host\r\n$auth\r\nContent-Length: 2\r\n\r\n{}",
        )
        for (req in malformed) {
            val (status, _) = sendRawRequest(uri.host, uri.port, req.toByteArray(Charsets.US_ASCII))
            assertEquals("Expected 400 for:\n$req", 400, status)
        }

        // 65 headers -> 431; 64 headers -> 200
        val body = """{"jsonrpc":"2.0","id":21,"method":"tools/list"}"""
        val baseHeaders = "$host\r\n$auth\r\nContent-Length: ${body.length}\r\n"
        val extra62 = (1..62).joinToString("") { "X-H$it: v\r\n" } // 3 + 62 = 65 headers
        val overHeaderCount = "POST /mcp HTTP/1.1\r\n$baseHeaders$extra62\r\n$body"
        assertEquals(431, sendRawRequest(uri.host, uri.port, overHeaderCount.toByteArray(Charsets.US_ASCII)).first)

        val extra61 = (1..61).joinToString("") { "X-H$it: v\r\n" } // 3 + 61 = 64 headers
        val atHeaderLimit = "POST /mcp HTTP/1.1\r\n$baseHeaders$extra61\r\n$body"
        assertEquals(200, sendRawRequest(uri.host, uri.port, atHeaderLimit.toByteArray(Charsets.US_ASCII)).first)

        // Header section > 16 KiB -> 431
        val hugeHeaderValue = "x".repeat(16 * 1024)
        val overHeaderBytes = "POST /mcp HTTP/1.1\r\n$baseHeaders" + "X-Big: $hugeHeaderValue\r\n\r\n$body"
        assertEquals(431, sendRawRequest(uri.host, uri.port, overHeaderBytes.toByteArray(Charsets.US_ASCII)).first)
    }

    @Test
    fun concurrentConnectionCapClosesNinthSocket() {
        val entered = AtomicInteger(0)
        val allEightInHandler = CompletableDeferred<Unit>()
        val releaseHandlers = CompletableDeferred<Unit>()
        withServer(
            handler = {
                if (entered.incrementAndGet() == 8) {
                    allEightInHandler.complete(Unit)
                }
                releaseHandlers.await()
                McpToolResult("ok")
            },
        ) { _, endpoint ->
            val uri = URI(endpoint.url)
            val authHeader = listOf("Authorization" to "Bearer ${endpoint.token}".toByteArray(Charsets.US_ASCII))
            val callBody = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_notes","arguments":{}}}"""
                .toByteArray(Charsets.UTF_8)
            coroutineScope {
                val inFlight = (1..8).map {
                    async(Dispatchers.IO) {
                        rawHttpPost(uri.host, uri.port, authHeader, callBody)
                    }
                }
                allEightInHandler.await()

                Socket().use { ninth ->
                    ninth.soTimeout = 1_000
                    ninth.connect(InetSocketAddress(uri.host, uri.port), 1_000)
                    val read = try {
                        ninth.getInputStream().read()
                    } catch (_: IOException) {
                        -1
                    }
                    assertEquals(-1, read)
                }

                releaseHandlers.complete(Unit)
                for (job in inFlight) {
                    assertEquals(200, job.await().first)
                }
            }

            val (afterCode, _) = post(endpoint.url, endpoint.token, """{"jsonrpc":"2.0","id":9,"method":"tools/list"}""")
            assertEquals(200, afterCode)
        }
    }

    @Test
    fun slowTrickleClientCutOffByReadDeadlineIndependentOfSoTimeout() = withServer { server, endpoint ->
        val uri = URI(endpoint.url)
        // Keep socketTimeoutMs high (30s) and override wall-clock read deadline to 200ms.
        server.socketTimeoutMs = 30_000
        server.requestReadTimeoutMs = 200L

        val startNanos = System.nanoTime()
        Socket().use { trickle ->
            trickle.soTimeout = 2_000
            trickle.connect(InetSocketAddress(uri.host, uri.port), 1_000)
            val out = trickle.getOutputStream()
            out.write("POST /mcp HTTP/1.1\r\nHost: ${uri.host}:${uri.port}\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            var cutOff = false
            for (i in 0 until 30) {
                delay(50)
                try {
                    out.write('X'.code)
                    out.flush()
                } catch (_: IOException) {
                    cutOff = true
                    break
                }
                if (trickle.getInputStream().available() == 0 && i >= 10) {
                    // Check if server closed its side
                    try {
                        trickle.soTimeout = 50
                        if (trickle.getInputStream().read() == -1) {
                            cutOff = true
                            break
                        }
                    } catch (_: IOException) {
                        // Timed out waiting for server close, keep trickling
                    }
                }
            }
            if (!cutOff) {
                trickle.soTimeout = 500
                val r = try {
                    trickle.getInputStream().read()
                } catch (_: IOException) {
                    -1
                }
                assertEquals(-1, r)
            }
        }
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue("Expected trickle cutoff well under 5s, took ${elapsedMs}ms", elapsedMs < 5_000L)

        // Also test trickle inside body after valid headers.
        Socket().use { bodyTrickle ->
            bodyTrickle.soTimeout = 2_000
            bodyTrickle.connect(InetSocketAddress(uri.host, uri.port), 1_000)
            val out = bodyTrickle.getOutputStream()
            out.write(
                (
                    "POST /mcp HTTP/1.1\r\n" +
                        "Host: ${uri.host}:${uri.port}\r\n" +
                        "Authorization: Bearer ${endpoint.token}\r\n" +
                        "Content-Length: 200\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII),
            )
            out.flush()
            for (i in 0 until 20) {
                delay(50)
                try {
                    out.write('a'.code)
                    out.flush()
                } catch (_: IOException) {
                    break
                }
            }
            bodyTrickle.soTimeout = 500
            val r = try {
                bodyTrickle.getInputStream().read()
            } catch (_: IOException) {
                -1
            }
            assertEquals(-1, r)
        }

        val (okCode, _) = post(endpoint.url, endpoint.token, """{"jsonrpc":"2.0","id":22,"method":"tools/list"}""")
        assertEquals(200, okCode)
    }

    @Test
    fun drainBrieflyCapsWallTimeAt50Ms() = withServer { _, endpoint ->
        val uri = URI(endpoint.url)
        val startNanos = System.nanoTime()
        Socket().use { sock ->
            sock.soTimeout = 2_000
            sock.connect(InetSocketAddress(uri.host, uri.port), 1_000)
            val out = sock.getOutputStream()
            out.write(
                (
                    "POST /mcp HTTP/1.1\r\n" +
                        "Host: ${uri.host}:${uri.port}\r\n" +
                        "Authorization: Bearer ${endpoint.token}\r\n" +
                        "Content-Length: 2097152\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII),
            )
            out.flush()
            // Trickle 1 byte every 20 ms while reading server response; server's drainBriefly must cap at ~50 ms.
            val trickleJob = coroutineScope {
                val writer = async(Dispatchers.IO) {
                    for (i in 0 until 25) {
                        delay(20)
                        try {
                            out.write('x'.code)
                            out.flush()
                        } catch (_: IOException) {
                            break
                        }
                    }
                }
                val (status, _) = readHttpResponse(sock)
                assertEquals(413, status)
                writer.cancel()
            }
            trickleJob
        }
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue("Expected drainBriefly to close well under 500ms, took ${elapsedMs}ms", elapsedMs < 500L)
    }

    @Test
    fun externalScopeCancellationClearsEndpointAndPreventsDeadStart() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = DracoMcpServer(ToolRegistry(), { McpToolResult("ok") }, scope, Dispatchers.IO)
        val ep = server.start()
        val uri = URI(ep.url)

        scope.cancel()
        scope.coroutineContext[Job]!!.join()

        assertEquals(null, server.boundAddress)
        try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(uri.host, uri.port), 500)
            }
            fail("Expected ConnectException after external scope cancel")
        } catch (_: ConnectException) {
            // Expected
        }

        try {
            server.start()
            fail("Expected CancellationException when starting on cancelled scope")
        } catch (_: CancellationException) {
            // Expected
        }
    }

    @Test
    fun jsonRpcValidationAndHandlerException() {
        withServer(
            handler = { throw IllegalStateException("boom") },
        ) { _, endpoint ->
            val uri = URI(endpoint.url)
            val authHeader = listOf("Authorization" to "Bearer ${endpoint.token}".toByteArray(Charsets.US_ASCII))

            // Missing jsonrpc -> 400, -32600
            val (s1, b1) = post(endpoint.url, endpoint.token, """{"id":1,"method":"tools/list"}""")
            assertEquals(400, s1)
            assertEquals(-32600, json.parseToJsonElement(b1).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)

            // Wrong jsonrpc -> 400, -32600
            val (s2, b2) = post(endpoint.url, endpoint.token, """{"jsonrpc":"1.0","id":2,"method":"tools/list"}""")
            assertEquals(400, s2)
            assertEquals(-32600, json.parseToJsonElement(b2).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)

            // Notification method with id -> 400, -32600 (not 202)
            val (s3, b3) = post(
                endpoint.url,
                endpoint.token,
                """{"jsonrpc":"2.0","id":3,"method":"notifications/initialized"}""",
            )
            assertEquals(400, s3)
            assertEquals(-32600, json.parseToJsonElement(b3).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)

            // Parse error: malformed JSON and invalid UTF-8 -> 400, -32700
            val (s4, b4) = post(endpoint.url, endpoint.token, "{bad json")
            assertEquals(400, s4)
            assertEquals(-32700, json.parseToJsonElement(b4).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)

            val (s5, b5) = rawHttpPost(uri.host, uri.port, authHeader, byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
            assertEquals(400, s5)
            assertEquals(-32700, json.parseToJsonElement(b5).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)

            // Bad params -> 200, -32602
            for (badParamsReq in listOf(
                """{"jsonrpc":"2.0","id":4,"method":"tools/call"}""",
                """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":"nope"}""",
                """{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{}}""",
                """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"list_notes","arguments":"bad"}}""",
            )) {
                val (sp, bp) = post(endpoint.url, endpoint.token, badParamsReq)
                assertEquals(200, sp)
                assertEquals(-32602, json.parseToJsonElement(bp).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
            }

            // Handler exception -> 200, result.isError == true with message
            val (s6, b6) = post(
                endpoint.url,
                endpoint.token,
                """{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"list_notes","arguments":{}}}""",
            )
            assertEquals(200, s6)
            val result = json.parseToJsonElement(b6).jsonObject["result"]!!.jsonObject
            assertTrue(result["isError"]!!.jsonPrimitive.boolean)
            assertEquals("boom", result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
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
            assertEquals("POST", resp.header("Allow"))
        }

        val headReq = Request.Builder()
            .url(endpoint.url)
            .header("Authorization", "Bearer ${endpoint.token}")
            .head()
            .build()
        http.newCall(headReq).execute().use { resp ->
            assertEquals(405, resp.code)
            assertEquals("POST", resp.header("Allow"))
            assertEquals("", resp.body?.string() ?: "")
        }

        // Raw socket check: HEAD must not send any bytes after the headers.
        val rawHead = (
            "HEAD /mcp HTTP/1.1\r\n" +
                "Host: ${uri.host}:${uri.port}\r\n" +
                "Authorization: Bearer ${endpoint.token}\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val (headStatus, headBody) = sendRawRequest(uri.host, uri.port, rawHead)
        assertEquals(405, headStatus)
        assertEquals("", headBody)

        val optionsRaw = (
            "OPTIONS /mcp HTTP/1.1\r\n" +
                "Host: ${uri.host}:${uri.port}\r\n" +
                "Authorization: Bearer ${endpoint.token}\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val optionsReq = Request.Builder()
            .url(endpoint.url)
            .header("Authorization", "Bearer ${endpoint.token}")
            .method("OPTIONS", null)
            .build()
        http.newCall(optionsReq).execute().use { resp ->
            assertEquals(405, resp.code)
            assertEquals("POST", resp.header("Allow"))
        }
        assertEquals(405, sendRawRequest(uri.host, uri.port, optionsRaw).first)

        val rawGetOther = (
            "GET /unknown HTTP/1.1\r\n" +
                "Host: ${uri.host}:${uri.port}\r\n" +
                "Authorization: Bearer ${endpoint.token}\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        assertEquals(404, sendRawRequest(uri.host, uri.port, rawGetOther).first)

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

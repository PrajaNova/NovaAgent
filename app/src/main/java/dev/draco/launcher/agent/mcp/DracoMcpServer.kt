package dev.draco.launcher.agent.mcp

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import dev.draco.launcher.agent.cloud.CloudTools
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.util.concurrent.Semaphore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Executes a validated [ToolCall] on behalf of an MCP client. */
fun interface ToolCallHandler {
    suspend fun handle(call: ToolCall): McpToolResult
}

/** Result of an MCP `tools/call` invocation. */
data class McpToolResult(val text: String, val isError: Boolean = false)

/** Bound loopback URL and fresh bearer token for one [DracoMcpServer] run. */
data class McpEndpoint(val url: String, val token: String)

/**
 * Loopback-only, bearer-authenticated MCP streamable HTTP server exposing [ToolRegistry] actions.
 */
class DracoMcpServer(
    private val registry: ToolRegistry,
    private val handler: ToolCallHandler,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = Any()
    private val random = SecureRandom()
    private val activeSockets = HashSet<Socket>()
    private var stopped = false

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var serverJob: Job? = null

    @Volatile
    private var endpoint: McpEndpoint? = null

    @Volatile
    internal var boundAddress: InetAddress? = null
        private set

    @Volatile
    internal var socketTimeoutMs: Int = SOCKET_TIMEOUT_MS

    @Volatile
    internal var requestReadTimeoutMs: Long = REQUEST_READ_TIMEOUT_MS

    private val toolsJson: JsonArray by lazy { buildToolsJson() }

    /** Starts listening on `127.0.0.1` with an ephemeral port and a fresh 32-byte hex bearer token. */
    fun start(): McpEndpoint {
        synchronized(lock) {
            if (!scope.isActive) {
                throw CancellationException("Server scope is cancelled")
            }
            endpoint?.let { return it }

            val token = generateToken()
            val expectedAuth = "Bearer $token".toByteArray(Charsets.UTF_8)
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val socket = ServerSocket(0, LISTEN_BACKLOG, loopback)
            val created = McpEndpoint(
                url = "http://127.0.0.1:${socket.localPort}/mcp",
                token = token,
            )

            val job = SupervisorJob(scope.coroutineContext[Job])
            val serverScope = CoroutineScope(scope.coroutineContext + job + io)
            val permits = Semaphore(MAX_CONCURRENT_CONNECTIONS)

            stopped = false
            serverSocket = socket
            serverJob = job
            endpoint = created
            boundAddress = socket.inetAddress

            job.invokeOnCompletion { stopRun(expectedJob = job) }
            if (job.isCancelled) {
                throw CancellationException("Server scope is cancelled")
            }

            serverScope.launch {
                try {
                    awaitCancellation()
                } finally {
                    stopRun(expectedJob = job)
                }
            }
            serverScope.launch {
                acceptLoop(socket, job, expectedAuth, serverScope, permits)
            }
            return created
        }
    }

    /** Stops the server, closes the listening socket and active client sockets, and cancels pending calls. */
    fun stop() {
        stopRun(expectedJob = null)
    }

    private fun stopRun(expectedJob: Job?) {
        val ss: ServerSocket?
        val job: Job?
        val socketsToClose: List<Socket>
        synchronized(lock) {
            if (expectedJob != null && serverJob !== expectedJob) return
            stopped = true
            ss = serverSocket
            job = serverJob
            serverSocket = null
            serverJob = null
            endpoint = null
            boundAddress = null
            socketsToClose = activeSockets.toList()
            activeSockets.clear()
        }
        try {
            ss?.close()
        } catch (_: IOException) {
        }
        for (client in socketsToClose) {
            closeQuietly(client)
        }
        if (expectedJob == null) {
            job?.cancel()
        }
    }

    private fun acceptLoop(
        ss: ServerSocket,
        job: Job,
        expectedAuth: ByteArray,
        serverScope: CoroutineScope,
        permits: Semaphore,
    ) {
        while (serverScope.isActive && !ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (_: IOException) {
                break
            }
            if (!permits.tryAcquire()) {
                closeQuietly(client)
                continue
            }
            val accepted = synchronized(lock) {
                if (stopped || serverJob !== job || !serverScope.isActive || ss.isClosed) {
                    false
                } else {
                    activeSockets.add(client)
                    true
                }
            }
            if (!accepted) {
                permits.release()
                closeQuietly(client)
                break
            }
            val launched = serverScope.launch {
                try {
                    handleConnection(client, expectedAuth)
                } finally {
                    synchronized(lock) {
                        activeSockets.remove(client)
                    }
                    closeQuietly(client)
                    permits.release()
                }
            }
            if (launched.isCancelled) {
                synchronized(lock) {
                    activeSockets.remove(client)
                }
                closeQuietly(client)
            }
        }
    }

    private suspend fun handleConnection(client: Socket, expectedAuth: ByteArray) {
        try {
            val readDeadlineNanos = System.nanoTime() + requestReadTimeoutMs * 1_000_000L
            val timedInput = DeadlineInputStream(
                delegate = client.getInputStream(),
                socket = client,
                deadlineNanos = readDeadlineNanos,
                maxSoTimeoutMs = socketTimeoutMs,
            )
            val outcome = try {
                McpHttp.readRequest(timedInput, expectedAuth)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                return
            }

            client.soTimeout = socketTimeoutMs
            val out = client.getOutputStream()
            when (outcome) {
                McpHttp.ReadResult.Eof -> return
                is McpHttp.ReadResult.Failure -> {
                    if (outcome.omitBody) {
                        McpHttp.writeEmpty(out, outcome.status, outcome.reason, outcome.extraHeaders)
                    } else {
                        McpHttp.writeJson(out, outcome.status, outcome.reason, outcome.jsonBody, outcome.extraHeaders)
                    }
                    drainBriefly(client)
                    return
                }
                is McpHttp.ReadResult.Request -> {
                    val reply = dispatchJsonRpc(outcome.body)
                    if (reply.body == null) {
                        McpHttp.writeEmpty(out, reply.status, reply.reason)
                    } else {
                        McpHttp.writeJson(out, reply.status, reply.reason, reply.body)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
        }
    }

    private data class RpcHttpReply(val status: Int, val reason: String, val body: String?)

    private suspend fun dispatchJsonRpc(rawBody: ByteArray): RpcHttpReply {
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(rawBody))
                .toString()
        } catch (_: CharacterCodingException) {
            return RpcHttpReply(400, "Bad Request", jsonRpcError(JsonNull, -32700, "Parse error"))
        }

        val root = try {
            json.parseToJsonElement(text)
        } catch (_: SerializationException) {
            return RpcHttpReply(400, "Bad Request", jsonRpcError(JsonNull, -32700, "Parse error"))
        } catch (_: IllegalArgumentException) {
            return RpcHttpReply(400, "Bad Request", jsonRpcError(JsonNull, -32700, "Parse error"))
        }

        val msg = root as? JsonObject
            ?: return RpcHttpReply(400, "Bad Request", jsonRpcError(JsonNull, -32600, "Invalid Request"))

        val idElem = msg["id"]
        val validId = idElem == null ||
            idElem is JsonNull ||
            (idElem is JsonPrimitive && (idElem.isString || idElem.booleanOrNull == null))
        if (!validId) {
            return RpcHttpReply(400, "Bad Request", jsonRpcError(JsonNull, -32600, "Invalid Request"))
        }
        val errorId = idElem ?: JsonNull

        val jsonrpc = (msg["jsonrpc"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (jsonrpc != "2.0") {
            return RpcHttpReply(400, "Bad Request", jsonRpcError(errorId, -32600, "Invalid Request"))
        }

        val method = (msg["method"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.content
            ?: return RpcHttpReply(400, "Bad Request", jsonRpcError(errorId, -32600, "Invalid Request"))

        if (method.startsWith("notifications/")) {
            if (idElem != null) {
                return RpcHttpReply(400, "Bad Request", jsonRpcError(idElem, -32600, "Notification must not include id"))
            }
            return RpcHttpReply(202, "Accepted", null)
        }

        if (idElem == null) {
            return RpcHttpReply(202, "Accepted", null)
        }

        val paramsElem = msg["params"]
        val body = when (method) {
            "initialize" -> if (paramsElem != null && paramsElem !is JsonNull && paramsElem !is JsonObject) {
                jsonRpcError(idElem, -32602, "Params must be an object")
            } else {
                jsonRpcResult(idElem) {
                    put("protocolVersion", PROTOCOL_VERSION)
                    putJsonObject("capabilities") {
                        putJsonObject("tools") {}
                    }
                    putJsonObject("serverInfo") {
                        put("name", SERVER_NAME)
                        put("version", SERVER_VERSION)
                    }
                }
            }

            "tools/list" -> if (paramsElem != null && paramsElem !is JsonNull && paramsElem !is JsonObject) {
                jsonRpcError(idElem, -32602, "Params must be an object")
            } else {
                jsonRpcResult(idElem) {
                    put("tools", toolsJson)
                }
            }

            "tools/call" -> handleToolCall(idElem, paramsElem)

            else -> jsonRpcError(idElem, -32601, "Method not found: $method")
        }
        return RpcHttpReply(200, "OK", body)
    }

    private suspend fun handleToolCall(id: JsonElement, paramsElem: JsonElement?): String {
        val params = when (paramsElem) {
            null, JsonNull -> return jsonRpcError(id, -32602, "Missing params")
            is JsonObject -> paramsElem
            else -> return jsonRpcError(id, -32602, "Params must be an object")
        }

        val name = (params["name"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
            ?: return jsonRpcError(id, -32602, "Missing tool name")

        val rawArgs = params["arguments"]
        val argsObj = when (rawArgs) {
            null, JsonNull -> JsonObject(emptyMap())
            is JsonObject -> rawArgs
            else -> return jsonRpcError(id, -32602, "Tool arguments must be an object")
        }

        val args = LinkedHashMap<String, String>(argsObj.size)
        for ((k, v) in argsObj) {
            if (v is JsonNull) continue
            val scalar = scalarArg(v)
                ?: return toolResultJson(id, McpToolResult("Parameter '$k' must be a scalar value", isError = true))
            args[k] = scalar
        }

        val call = ToolCall(name, args)
        registry.validate(call)?.let { reason ->
            return toolResultJson(id, McpToolResult(reason, isError = true))
        }

        val normalized = registry.normalize(call)
        val result = try {
            handler.handle(normalized)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            McpToolResult(t.message?.takeIf { it.isNotBlank() } ?: "Tool execution failed", isError = true)
        }
        return toolResultJson(id, result)
    }

    private fun scalarArg(v: JsonElement): String? {
        val p = v as? JsonPrimitive ?: return null
        return when {
            p.isString -> p.content
            p.booleanOrNull != null -> p.content
            else -> CloudTools.plainNumber(p.content)
        }
    }

    private fun buildToolsJson(): JsonArray = buildJsonArray {
        for (spec in registry.specs) {
            add(
                buildJsonObject {
                    put("name", spec.name)
                    put("description", spec.description)
                    putJsonObject("inputSchema") {
                        put("type", "object")
                        putJsonObject("properties") {
                            for (p in spec.params) {
                                put(p.name, toJsonElement(CloudTools.property(p)))
                            }
                        }
                        val required = spec.params.filter { it.required }.map { it.name }
                        if (required.isNotEmpty()) {
                            putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
                        }
                    }
                },
            )
        }
    }

    private fun toJsonElement(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to toJsonElement(v) })
        is List<*> -> JsonArray(value.map(::toJsonElement))
        else -> JsonPrimitive(value.toString())
    }

    private fun toolResultJson(id: JsonElement, result: McpToolResult): String = jsonRpcResult(id) {
        putJsonArray("content") {
            add(
                buildJsonObject {
                    put("type", "text")
                    put("text", result.text)
                },
            )
        }
        put("isError", result.isError)
    }

    private inline fun jsonRpcResult(id: JsonElement, build: JsonObjectBuilder.() -> Unit): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("result", build)
        }.toString()

    private fun jsonRpcError(id: JsonElement, code: Int, message: String): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        }.toString()

    private fun generateToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        random.nextBytes(bytes)
        return buildString(TOKEN_BYTES * 2) {
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
    }

    private fun drainBriefly(socket: Socket) {
        try {
            socket.shutdownOutput()
            val deadlineNanos = System.nanoTime() + DRAIN_TIMEOUT_MS * 1_000_000L
            val inp = socket.getInputStream()
            val buf = ByteArray(8192)
            var remaining = MAX_DRAIN_BYTES
            while (remaining > 0) {
                val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0L) break
                socket.soTimeout = remainingMs.coerceAtLeast(1L).toInt()
                val n = inp.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) break
                remaining -= n
            }
        } catch (_: IOException) {
        }
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    private class DeadlineInputStream(
        private val delegate: InputStream,
        private val socket: Socket,
        private val deadlineNanos: Long,
        private val maxSoTimeoutMs: Int,
    ) : InputStream() {
        override fun read(): Int {
            prepareRead()
            return delegate.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            prepareRead()
            return delegate.read(b, off, len)
        }

        private fun prepareRead() {
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) throw SocketTimeoutException("Request read deadline exceeded")
            socket.soTimeout = minOf(maxSoTimeoutMs.toLong(), remainingMs).coerceAtLeast(1L).toInt()
        }
    }

    private companion object {
        const val PROTOCOL_VERSION = "2025-06-18"
        const val SERVER_NAME = "draco-phone-actions"
        const val SERVER_VERSION = "0.1.0"
        const val TOKEN_BYTES = 32
        const val LISTEN_BACKLOG = 50
        const val MAX_CONCURRENT_CONNECTIONS = 8
        const val REQUEST_READ_TIMEOUT_MS = 10_000L
        const val SOCKET_TIMEOUT_MS = 30_000
        const val DRAIN_TIMEOUT_MS = 50L
        const val MAX_DRAIN_BYTES = 2 * McpHttp.MAX_BODY_BYTES
        const val HEX_CHARS = "0123456789abcdef"
        val json = Json { ignoreUnknownKeys = true }
    }
}

package dev.draco.launcher.agent.acp

import dev.draco.launcher.agent.acp.AcpProtocol.toJson
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * JSON-RPC 2.0 client for the Agent Client Protocol (ACP) over a line-delimited [AcpTransport].
 */
class AcpClient(
    private val transport: AcpTransport,
    scope: CoroutineScope,
    private val warn: (String) -> Unit = { msg -> LOG.warning(msg) },
    /** Debug builds only: receives raw permission-request params and tool_call / tool_call_update JSON. */
    private val debugLog: ((String) -> Unit)? = null,
) {
    private class ActiveTurn(
        val requestId: Long,
        val sessionId: String,
        val channel: Channel<AcpEvent> = Channel(Channel.UNLIMITED),
    )

    private class WriteRequest(
        val line: String,
        val ack: CompletableDeferred<Unit>? = null,
    )

    private val nextId = AtomicLong(1L)
    private val pendingResponses = ConcurrentHashMap<Long, CompletableDeferred<JsonElement>>()
    private val activeTurn = AtomicReference<ActiveTurn?>(null)
    private val outboundChannel = Channel<WriteRequest>(Channel.UNLIMITED)
    private val closed = AtomicBoolean(false)
    private val writerJob: Job = scope.launch { writeLoop() }
    private val readerJob: Job = scope.launch { readLoop() }

    suspend fun initialize(): AgentInfo {
        val params = buildJsonObject {
            put("protocolVersion", 1)
            putJsonObject("clientCapabilities") {
                putJsonObject("fs") {
                    put("readTextFile", false)
                    put("writeTextFile", false)
                }
            }
            putJsonObject("clientInfo") {
                put("name", "draco-launcher")
                put("version", "0.1.0")
            }
        }
        val result = rpc("initialize", params)
        return AcpProtocol.parseAgentInfo(result)
    }

    suspend fun newSession(cwd: String, mcpServers: List<McpServer>): String {
        val params = buildJsonObject {
            put("cwd", cwd)
            putJsonArray("mcpServers") {
                for (server in mcpServers) {
                    add(server.toJson())
                }
            }
        }
        val result = rpc("session/new", params)
        val sessionId = result.str("sessionId")
            ?: throw IOException("ACP session/new reply missing sessionId")

        val options = result["configOptions"] as? JsonArray
        val thoughtLevel = options?.firstNotNullOfOrNull { elem ->
            (elem as? JsonObject)?.takeIf { it.str("id") == "thought_level" }
        }
        if (thoughtLevel != null && thoughtLevel.str("currentValue") != "low") {
            val cfgParams = buildJsonObject {
                put("sessionId", sessionId)
                put("configId", "thought_level")
                put("value", "low")
            }
            try {
                rpc("session/set_config_option", cfgParams)
            } catch (e: AcpException) {
                warn("Ignoring rejected session/set_config_option: ${e.message}")
            }
        }
        return sessionId
    }

    fun prompt(sessionId: String, blocks: List<ContentBlock>): Flow<AcpEvent> = flow {
        if (closed.get()) {
            emit(AcpEvent.Error("agent connection closed"))
            return@flow
        }
        val reqId = nextId.getAndIncrement()
        val turn = ActiveTurn(reqId, sessionId)
        activeTurn.getAndSet(turn)?.let { previous ->
            previous.channel.trySend(AcpEvent.Error("superseded by new prompt"))
            previous.channel.close()
        }
        try {
            val params = buildJsonObject {
                put("sessionId", sessionId)
                putJsonArray("prompt") {
                    for (block in blocks) {
                        add(block.toJson())
                    }
                }
            }
            try {
                sendLine(AcpProtocol.jsonRpcRequest(reqId, "session/prompt", params))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                activeTurn.compareAndSet(turn, null)
                turn.channel.close()
                emit(AcpEvent.Error(t.message?.takeIf { it.isNotBlank() } ?: "agent connection closed"))
                return@flow
            }
            if (closed.get() && activeTurn.compareAndSet(turn, null)) {
                turn.channel.close()
                emit(AcpEvent.Error("agent connection closed"))
                return@flow
            }
            for (event in turn.channel) {
                emit(event)
            }
        } finally {
            activeTurn.compareAndSet(turn, null)
            turn.channel.close()
        }
    }

    suspend fun respondPermission(requestId: JsonElement, optionId: String?) {
        sendLine(AcpProtocol.jsonRpcResult(requestId, permissionOutcomeResult(optionId)))
    }

    suspend fun cancel(sessionId: String) {
        val params = buildJsonObject { put("sessionId", sessionId) }
        sendLine(AcpProtocol.jsonRpcNotification("session/cancel", params))
    }

    fun close() {
        closed.set(true)
        closeOutbound()
        failPending("agent connection closed")
        readerJob.cancel()
        writerJob.cancel()
        transport.close()
    }

    private suspend fun rpc(method: String, params: JsonObject): JsonObject {
        if (closed.get()) throw IOException("agent connection closed")
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonElement>()
        pendingResponses[id] = deferred
        if (closed.get() && pendingResponses.remove(id, deferred)) {
            throw IOException("agent connection closed")
        }
        try {
            sendLine(AcpProtocol.jsonRpcRequest(id, method, params))
            val result = deferred.await()
            return (result as? JsonObject) ?: JsonObject(emptyMap())
        } finally {
            pendingResponses.remove(id, deferred)
        }
    }

    private suspend fun sendLine(line: String) {
        if (closed.get()) throw IOException("agent connection closed")
        val ack = CompletableDeferred<Unit>()
        if (outboundChannel.trySend(WriteRequest(line, ack)).isFailure) {
            throw IOException("agent connection closed")
        }
        ack.await()
    }

    private fun enqueueSend(line: String) {
        if (closed.get()) return
        if (outboundChannel.trySend(WriteRequest(line, ack = null)).isFailure && !closed.get()) {
            warn("Failed enqueuing ACP message: writer channel closed")
        }
    }

    private fun closeOutbound() {
        outboundChannel.close()
        val err = IOException("agent connection closed")
        while (true) {
            val req = outboundChannel.tryReceive().getOrNull() ?: break
            req.ack?.completeExceptionally(err)
        }
    }

    private fun failPending(failureMessage: String) {
        val err = IOException(failureMessage)
        for ((id, deferred) in pendingResponses) {
            if (pendingResponses.remove(id, deferred)) {
                deferred.completeExceptionally(err)
            }
        }
        activeTurn.getAndSet(null)?.let { turn ->
            turn.channel.trySend(AcpEvent.Error(failureMessage))
            turn.channel.close()
        }
    }

    private suspend fun writeLoop() {
        var currentReq: WriteRequest? = null
        try {
            for (req in outboundChannel) {
                currentReq = req
                try {
                    transport.send(req.line)
                    req.ack?.complete(Unit)
                } catch (e: CancellationException) {
                    req.ack?.completeExceptionally(IOException("agent connection closed"))
                    throw e
                } catch (t: Throwable) {
                    if (req.ack != null) {
                        req.ack.completeExceptionally(t)
                    } else {
                        warn("Failed sending ACP message: ${t.message}")
                    }
                } finally {
                    currentReq = null
                }
            }
        } finally {
            currentReq?.ack?.completeExceptionally(IOException("agent connection closed"))
            closeOutbound()
        }
    }

    private suspend fun readLoop() {
        var failureMessage = "agent connection closed"
        try {
            transport.incoming.collect { line ->
                if (line.isBlank()) return@collect
                handleLine(line)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            warn("ACP incoming stream failed: ${t.message}")
            failureMessage = t.message?.takeIf { it.isNotBlank() } ?: "agent connection closed"
        } finally {
            closed.set(true)
            closeOutbound()
            failPending(failureMessage)
        }
    }

    private fun handleLine(line: String) {
        val msg = try {
            AcpProtocol.json.parseToJsonElement(line) as? JsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            warn("Skipping malformed ACP line: ${t.message}")
            return
        }
        if (msg == null) {
            warn("Skipping non-object ACP line")
            return
        }

        val method = msg.str("method")
        val idElem = msg["id"]?.takeUnless { it is JsonNull }

        if (method != null && idElem != null) {
            val duplicateKeys = method == "session/request_permission" && JsonDuplicateKeys.hasDuplicateKeys(line)
            handleServerRequest(idElem, method, msg["params"] as? JsonObject, duplicateKeys)
            return
        }

        if (method != null) {
            if (method == "session/update") {
                handleSessionUpdate(msg["params"] as? JsonObject)
            }
            return
        }

        if (idElem != null) {
            val idNum = (idElem as? JsonPrimitive)?.longOrNull ?: return
            handleResponse(idNum, msg)
            return
        }

        warn("Skipping unrecognized ACP message without method or id")
    }

    private fun handleServerRequest(
        idElem: JsonElement,
        method: String,
        params: JsonObject?,
        duplicateKeys: Boolean,
    ) {
        if (method != "session/request_permission") {
            enqueueSend(AcpProtocol.jsonRpcError(idElem, -32601, "Method not found: $method"))
            return
        }

        debugLog?.invoke(redactAcpLog("session/request_permission params=$params"))
        val req = try {
            AcpProtocol.parsePermissionRequest(idElem, params ?: JsonObject(emptyMap()), duplicateKeys)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            warn("Skipping malformed permission request: ${t.message}")
            safeCancelPermission(idElem)
            return
        }

        val reqSessionId = params?.str("sessionId")
        val turn = activeTurn.get()
        if (turn == null || (reqSessionId != null && reqSessionId != turn.sessionId)) {
            safeCancelPermission(idElem)
            return
        }
        if (!turn.channel.trySend(req).isSuccess) {
            safeCancelPermission(idElem)
        }
    }

    private fun safeCancelPermission(requestId: JsonElement) {
        enqueueSend(AcpProtocol.jsonRpcResult(requestId, permissionOutcomeResult(null)))
    }

    private fun permissionOutcomeResult(optionId: String?): JsonObject = buildJsonObject {
        putJsonObject("outcome") {
            if (optionId != null) {
                put("outcome", "selected")
                put("optionId", optionId)
            } else {
                put("outcome", "cancelled")
            }
        }
    }

    private fun handleSessionUpdate(params: JsonObject?) {
        if (params == null) return
        val turn = activeTurn.get() ?: return
        val sid = params.str("sessionId")
        if (sid != null && sid != turn.sessionId) return
        val update = params["update"] as? JsonObject ?: return
        if (debugLog != null) {
            val kind = update.str("sessionUpdate")
            if (kind == "tool_call" || kind == "tool_call_update") {
                debugLog.invoke(redactAcpLog("$kind update=$update"))
            }
        }
        val event = try {
            AcpProtocol.parseSessionUpdate(update)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            warn("Skipping malformed session/update: ${t.message}")
            return
        }
        if (event != null) {
            turn.channel.trySend(event)
        }
    }

    private fun handleResponse(idNum: Long, msg: JsonObject) {
        val turn = activeTurn.get()
        if (turn != null && turn.requestId == idNum) {
            activeTurn.compareAndSet(turn, null)
            val errorObj = msg["error"] as? JsonObject
            val terminal = if (errorObj != null) {
                AcpEvent.Error(errorObj.str("message") ?: errorObj.toString())
            } else {
                val resultObj = msg["result"] as? JsonObject
                AcpEvent.Finished(resultObj?.str("stopReason") ?: "end_turn")
            }
            turn.channel.trySend(terminal)
            turn.channel.close()
            return
        }

        val deferred = pendingResponses.remove(idNum) ?: return
        val errorObj = msg["error"] as? JsonObject
        if (errorObj != null) {
            val code = errorObj.int("code") ?: -32000
            val message = errorObj.str("message") ?: errorObj.toString()
            deferred.completeExceptionally(AcpException(code, message))
        } else {
            deferred.complete(msg["result"] ?: JsonObject(emptyMap()))
        }
    }

    private companion object {
        val LOG: Logger = Logger.getLogger(AcpClient::class.java.name)
    }
}

private val BEARER_REGEX = Regex("""(?i)\bBearer\s+[^\s"',}\\]+""")
private val AUTH_HEADER_NAME_VALUE_REGEX =
    Regex("""(?i)(\\?"name\\?"\s*:\s*\\?"authorization\\?"\s*,\s*\\?"value\\?"\s*:\s*\\?")([^"\\]*)(\\?")""")
private val PLAIN_SECRET_JSON_FIELD_REGEX =
    Regex("""(?i)("(?:authorization|(?:[a-z0-9_]*_)?token|[a-z0-9]*Token)"\s*:\s*")((?:[^"\\]|\\.)*)(")""")
private val ESCAPED_SECRET_JSON_FIELD_REGEX =
    Regex("""(?i)(\\"(?:authorization|(?:[a-z0-9_]*_)?token|[a-z0-9]*Token)\\"\s*:\s*\\")([^"\\]*)(\\")""")
private val AUTH_HEADER_LINE_REGEX = Regex("""(?i)(\bAuthorization\s*:\s*)([^\r\n"',}\\]+)""")

internal fun redactAcpLog(text: String): String {
    var out = BEARER_REGEX.replace(text, "Bearer [REDACTED]")
    out = AUTH_HEADER_NAME_VALUE_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }
    out = PLAIN_SECRET_JSON_FIELD_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }
    out = ESCAPED_SECRET_JSON_FIELD_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }
    out = AUTH_HEADER_LINE_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
    return out
}

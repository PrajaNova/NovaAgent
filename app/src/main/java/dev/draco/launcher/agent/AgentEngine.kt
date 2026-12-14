package dev.draco.launcher.agent

import dev.draco.launcher.agent.acp.AcpClient
import dev.draco.launcher.agent.acp.AcpEvent
import dev.draco.launcher.agent.acp.AcpTransport
import dev.draco.launcher.agent.acp.ContentBlock
import dev.draco.launcher.agent.acp.HttpHeader
import dev.draco.launcher.agent.acp.McpServer
import dev.draco.launcher.agent.relay.AgentRelay
import dev.draco.launcher.agent.relay.RelayHealth
import dev.draco.launcher.agent.relay.RelayManager
import dev.draco.launcher.settings.Brain
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement

/** One streamed piece of a chat turn, produced by [AgentEngine.run]. Every turn ends with [Done] or [Failed]. */
sealed interface TurnEvent {
    data class Status(val text: String) : TurnEvent
    data class TextDelta(val text: String) : TurnEvent
    data class Thought(val text: String) : TurnEvent
    data class Progress(val id: String, val title: String, val status: String) : TurnEvent

    /** Images, files and other non-text blocks from the agent. */
    data class Media(val block: ContentBlock) : TurnEvent

    /** Needs an answer through [AgentEngine.answerPermission]. Auto-allowed requests are never emitted. */
    data class Permission(val req: AcpEvent.PermissionRequest, val decision: PolicyDecision) : TurnEvent

    /** Local-parser and on-device (Nano/cloud) results, shown with the existing cards. */
    data class LocalOutcome(val outcome: AgentOutcome) : TurnEvent

    data object Done : TurnEvent
    data class Failed(val message: String, val retryable: Boolean) : TurnEvent
}

/**
 * Runs chat turns: the local parser first, then agy over ACP (streaming) or the on-device router.
 *
 * Keeps one warm ACP session per brain. [activeTurns] drives the foreground service.
 */
class AgentEngine(
    private val localParser: LocalParser,
    private val commandRouter: AgentRouter,
    private val relay: AgentRelay,
    private val relayToken: suspend () -> String,
    private val allowList: suspend () -> Set<String>,
    private val rememberAllow: suspend (String) -> Unit,
    private val clock: () -> LocalDateTime,
    private val scope: CoroutineScope,
    private val cwd: String = DEFAULT_CWD,
    private val mcpUrl: String = DEFAULT_MCP_URL,
) {
    private class TrackedTransport(private val inner: AcpTransport) : AcpTransport {
        private val lostFlag = AtomicBoolean(false)
        val lost: Boolean get() = lostFlag.get()

        override val incoming: Flow<String> = inner.incoming.onCompletion { lostFlag.set(true) }

        override suspend fun send(line: String) = inner.send(line)

        override fun close() {
            lostFlag.set(true)
            inner.close()
        }
    }

    private class AgentSession(val client: AcpClient, val sessionId: String, val link: TrackedTransport) {
        val alive: Boolean get() = !link.lost
    }

    private class TurnCtx {
        @Volatile var work: Job? = null
        @Volatile var session: AgentSession? = null
        @Volatile var promptDone = false
        val cancelled = AtomicBoolean(false)
        val agentStopped = AtomicBoolean(false)
        val pending = ConcurrentHashMap<JsonElement, AcpEvent.PermissionRequest>()
    }

    private class AgentUnavailable(message: String) : Exception(message)

    private val sessionMutex = Mutex()
    private val sessions = ConcurrentHashMap<Brain, AgentSession>()
    private val turns = ConcurrentHashMap<Long, TurnCtx>()
    private val _activeTurns = MutableStateFlow<Set<Long>>(emptySet())

    /** Turn ids currently running. */
    val activeTurns: StateFlow<Set<Long>> = _activeTurns.asStateFlow()

    @Volatile private var lastBrain: Brain? = null

    fun run(turnId: Long, input: String, brain: Brain, history: List<ChatTurn>): Flow<TurnEvent> = channelFlow {
        localParser.parse(input, clock())?.let { calls ->
            send(TurnEvent.LocalOutcome(AgentOutcome.Actions(calls, Source.LOCAL)))
            send(TurnEvent.Done)
            return@channelFlow
        }
        val ctx = TurnCtx()
        register(turnId, ctx)
        try {
            val work = launch { runTurn(this@channelFlow, ctx, input, brain, history) }
            ctx.work = work
            if (ctx.cancelled.get()) work.cancel()
            work.join()
            if (ctx.cancelled.get()) {
                send(TurnEvent.Status(STOPPED))
                send(TurnEvent.Done)
            }
        } finally {
            // Collector gone or turn stopped while the agent may still be working: stop it.
            val session = ctx.session
            if (session != null && !ctx.promptDone) {
                withContext(NonCancellable) { stopAgent(ctx, session) }
            }
            unregister(turnId, ctx)
        }
    }

    /** Answers a surfaced [TurnEvent.Permission]. A null [optionId] answers "cancelled". */
    suspend fun answerPermission(
        turnId: Long,
        req: AcpEvent.PermissionRequest,
        optionId: String?,
        rememberKey: String?,
    ) {
        val ctx = turns[turnId] ?: return
        if (ctx.pending.remove(req.requestId) == null) return
        if (rememberKey != null && optionId != null) rememberAllow(rememberKey)
        val session = ctx.session ?: return
        respondQuietly(session, req.requestId, optionId)
    }

    /** Stops a running turn: answers pending permissions "cancelled" and sends `session/cancel`. */
    suspend fun cancel(turnId: Long) {
        val ctx = turns[turnId] ?: return
        if (!ctx.cancelled.compareAndSet(false, true)) return
        val session = ctx.session
        val work = ctx.work
        if (session == null || ctx.promptDone) {
            work?.cancel()
            return
        }
        stopAgent(ctx, session)
        // Let the agent finish its "cancelled" reply so late updates don't leak into the next turn.
        scope.launch {
            if (withTimeoutOrNull(CANCEL_GRACE_MS) { work?.join() } == null) work?.cancel()
        }
    }

    suspend fun cancelAll() {
        turns.keys.toList().forEach { cancel(it) }
    }

    private suspend fun runTurn(
        out: ProducerScope<TurnEvent>,
        ctx: TurnCtx,
        input: String,
        brain: Brain,
        history: List<ChatTurn>,
    ) {
        val effective = when (brain) {
            Brain.AUTO -> if (warmSession() != null || probeReady()) {
                Brain.AGY
            } else {
                out.send(TurnEvent.Status(AGY_STARTING_FALLBACK))
                Brain.ON_DEVICE
            }
            else -> brain
        }
        val switched = lastBrain.let { it != null && it != effective }
        lastBrain = effective
        if (effective == Brain.AGY) {
            runAgy(out, ctx, input, explicit = brain == Brain.AGY, switched = switched, history = history)
        } else {
            runOnDevice(out, input, history)
        }
    }

    private suspend fun runOnDevice(out: ProducerScope<TurnEvent>, input: String, history: List<ChatTurn>) {
        val outcome = try {
            commandRouter.route(input, history) { src ->
                progressLabel(src)?.let { out.trySend(TurnEvent.Status(it)) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            out.send(TurnEvent.Failed(e.message ?: "On-device AI failed.", retryable = true))
            return
        }
        out.send(TurnEvent.LocalOutcome(outcome))
        out.send(TurnEvent.Done)
    }

    private suspend fun runAgy(
        out: ProducerScope<TurnEvent>,
        ctx: TurnCtx,
        input: String,
        explicit: Boolean,
        switched: Boolean,
        history: List<ChatTurn>,
    ) {
        var session = warmSession()
        val fresh = session == null
        if (session == null) {
            if (explicit) out.send(TurnEvent.Status(STARTING_AGY))
            session = try {
                openSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (explicit) {
                    out.send(TurnEvent.Failed("Couldn't reach agy: ${e.message ?: "relay not ready"}", retryable = true))
                } else {
                    out.send(TurnEvent.Status(AGY_STARTING_FALLBACK))
                    lastBrain = Brain.ON_DEVICE
                    runOnDevice(out, input, history)
                }
                return
            }
        }
        ctx.session = session
        if (ctx.cancelled.get()) return

        val carryHistory = switched || fresh
        val text = if (carryHistory && history.isNotEmpty()) contextBlock(history) + input else input
        val titles = HashMap<String, String>()
        val statuses = HashMap<String, String>()
        var terminal = false
        session.client.prompt(session.sessionId, listOf(ContentBlock.Text(text))).collect { ev ->
            when (ev) {
                is AcpEvent.MessageChunk -> when (val block = ev.block) {
                    is ContentBlock.Text -> if (block.text.isNotEmpty()) out.send(TurnEvent.TextDelta(block.text))
                    is ContentBlock.Unknown -> Unit
                    else -> out.send(TurnEvent.Media(block))
                }
                is AcpEvent.ThoughtChunk -> out.send(TurnEvent.Thought(ev.text))
                is AcpEvent.ToolCall -> {
                    titles[ev.id] = ev.title
                    statuses[ev.id] = ev.status
                    out.send(TurnEvent.Progress(ev.id, ev.title, ev.status))
                }
                is AcpEvent.ToolCallUpdate -> {
                    val status = ev.status.ifBlank { statuses[ev.id] ?: "in_progress" }
                    statuses[ev.id] = status
                    out.send(TurnEvent.Progress(ev.id, titles[ev.id] ?: ev.id, status))
                }
                is AcpEvent.Plan -> Unit
                is AcpEvent.PermissionRequest -> onPermission(out, ctx, session, ev)
                is AcpEvent.Finished -> {
                    terminal = true
                    ctx.promptDone = true
                    if (!ctx.cancelled.get()) out.send(TurnEvent.Done)
                }
                is AcpEvent.Error -> {
                    terminal = true
                    ctx.promptDone = true
                    val lost = !session.alive
                    if (lost) dropSession(session)
                    if (!ctx.cancelled.get()) {
                        out.send(TurnEvent.Failed(if (lost) AGY_LOST else ev.message, retryable = true))
                    }
                }
            }
        }
        if (!terminal) {
            ctx.promptDone = true
            if (!session.alive) dropSession(session)
            if (!ctx.cancelled.get()) out.send(TurnEvent.Failed(AGY_LOST, retryable = true))
        }
    }

    private suspend fun onPermission(
        out: ProducerScope<TurnEvent>,
        ctx: TurnCtx,
        session: AgentSession,
        req: AcpEvent.PermissionRequest,
    ) {
        val allowed = try {
            allowList()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptySet()
        }
        val decision = PermissionPolicy.decide(req, allowed)
        if (decision is PolicyDecision.AutoAllow) {
            respondQuietly(session, req.requestId, decision.optionId)
            return
        }
        ctx.pending[req.requestId] = req
        if (ctx.cancelled.get()) {
            if (ctx.pending.remove(req.requestId) != null) respondQuietly(session, req.requestId, null)
            return
        }
        out.send(TurnEvent.Permission(req, decision))
    }

    private suspend fun stopAgent(ctx: TurnCtx, session: AgentSession) {
        if (!ctx.agentStopped.compareAndSet(false, true)) return
        for (id in ctx.pending.keys.toList()) {
            if (ctx.pending.remove(id) != null) respondQuietly(session, id, null)
        }
        try {
            session.client.cancel(session.sessionId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Connection already gone; nothing to stop.
        }
    }

    private suspend fun respondQuietly(session: AgentSession, requestId: JsonElement, optionId: String?) {
        try {
            session.client.respondPermission(requestId, optionId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Connection already gone; the turn reports it.
        }
    }

    private fun warmSession(): AgentSession? = sessions[Brain.AGY]?.takeIf { it.alive }

    private suspend fun probeReady(): Boolean =
        try {
            relay.probe(AGENT, RelayManager.DEFAULT_PROBE_TIMEOUT_MS) == RelayHealth.READY
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    private suspend fun openSession(): AgentSession = sessionMutex.withLock {
        warmSession()?.let { return@withLock it }
        sessions.remove(Brain.AGY)?.client?.close()
        val transport = relay.connect(AGENT, CONNECT_TIMEOUT_MS).getOrElse {
            throw AgentUnavailable(it.message ?: "relay not ready")
        }
        val link = TrackedTransport(transport)
        val client = AcpClient(link, scope)
        try {
            val token = relayToken()
            val sessionId = withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) {
                client.initialize()
                client.newSession(
                    cwd,
                    listOf(
                        McpServer.Http(
                            name = MCP_SERVER_NAME,
                            url = mcpUrl,
                            headers = listOf(HttpHeader("Authorization", "Bearer $token")),
                        ),
                    ),
                )
            } ?: throw AgentUnavailable("agy didn't answer")
            AgentSession(client, sessionId, link).also { sessions[Brain.AGY] = it }
        } catch (e: Throwable) {
            client.close()
            throw e
        }
    }

    private fun dropSession(session: AgentSession) {
        if (sessions.remove(Brain.AGY, session)) session.client.close()
    }

    private fun register(turnId: Long, ctx: TurnCtx) {
        turns[turnId] = ctx
        _activeTurns.update { it + turnId }
    }

    private fun unregister(turnId: Long, ctx: TurnCtx) {
        if (turns.remove(turnId, ctx)) _activeTurns.update { it - turnId }
    }

    private fun contextBlock(history: List<ChatTurn>): String =
        history.takeLast(CONTEXT_TURNS).joinToString(
            separator = "\n",
            prefix = "Earlier in this chat:\n",
            postfix = "\n\n",
        ) { turn -> (if (turn.fromUser) "User: " else "Draco: ") + turn.text }

    private fun progressLabel(source: Source): String? = when (source) {
        Source.NANO -> "Thinking…"
        Source.CLOUD_GEMINI -> "Asking Gemini…"
        Source.CLOUD_CLAUDE -> "Asking Claude…"
        Source.LOCAL, Source.TERMUX_AGY -> null
    }

    companion object {
        const val AGENT = "agy"
        const val DEFAULT_CWD = "/sdcard"
        const val DEFAULT_MCP_URL = "http://127.0.0.1:${RelayManager.DEFAULT_PORT + 1}/mcp"
        const val MCP_SERVER_NAME = "draco-phone"
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val HANDSHAKE_TIMEOUT_MS = 30_000L
        const val CANCEL_GRACE_MS = 2_000L
        const val CONTEXT_TURNS = 6
        const val STARTING_AGY = "Starting agy…"
        const val AGY_STARTING_FALLBACK = "agy is starting… using on-device"
        const val AGY_LOST = "agy stopped unexpectedly"
        const val STOPPED = "Stopped"
    }
}

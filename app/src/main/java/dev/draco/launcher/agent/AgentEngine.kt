package dev.draco.launcher.agent

import dev.draco.launcher.agent.acp.AcpClient
import dev.draco.launcher.agent.acp.AcpEvent
import dev.draco.launcher.agent.acp.AcpTransport
import dev.draco.launcher.agent.acp.ContentBlock
import dev.draco.launcher.agent.acp.HttpHeader
import dev.draco.launcher.agent.acp.McpServer
import dev.draco.launcher.agent.acp.redactAcpLog
import dev.draco.launcher.agent.mcp.DracoMcpServer
import dev.draco.launcher.agent.mcp.McpToolResult
import dev.draco.launcher.agent.mcp.ToolCallHandler
import dev.draco.launcher.agent.relay.AgentRelay
import dev.draco.launcher.agent.relay.RelayHealth
import dev.draco.launcher.agent.relay.RelayManager
import dev.draco.launcher.settings.Brain
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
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

    /** Phone action from Draco's MCP server; the UI must complete [reply] (or cancel). */
    data class ToolRequest(
        val turnId: Long,
        val call: ToolCall,
        val reply: CompletableDeferred<McpToolResult>,
    ) : TurnEvent

    /** Local-parser and on-device (Nano/cloud) results, shown with the existing cards. */
    data class LocalOutcome(val outcome: AgentOutcome) : TurnEvent

    data object Done : TurnEvent
    data class Failed(val message: String, val retryable: Boolean) : TurnEvent
}

/** What the chat needs from [AgentEngine]; a seam for UI tests and the debug fake engine. */
interface TurnEngine {
    /** Streams one turn; ends with exactly one [TurnEvent.Done] or [TurnEvent.Failed]. */
    fun run(turnId: Long, input: String, brain: Brain, history: List<ChatTurn>): Flow<TurnEvent>

    /** Answers a surfaced [TurnEvent.Permission]. A null [optionId] answers "cancelled". */
    suspend fun answerPermission(turnId: Long, req: AcpEvent.PermissionRequest, optionId: String?, rememberKey: String?)

    /** Stops a running turn; its flow then ends with Status("Stopped") and Done. */
    suspend fun cancel(turnId: Long)

    /** Reports whether [turnId] currently shows a tool card waiting for a user tap. */
    fun setToolAwaitingApproval(turnId: Long, awaiting: Boolean) {}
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
    /** Called each time a turn registers; starts the foreground service. */
    private val onTurnStarted: () -> Unit = {},
    private val cwd: String = DEFAULT_CWD,
    private val mcpUrl: String = DEFAULT_MCP_URL,
    private val toolRegistry: ToolRegistry = ToolRegistry(),
    private val mcpIo: CoroutineDispatcher = Dispatchers.IO,
    private val idleTimeoutMs: Long = IDLE_TIMEOUT_MS,
    /** Debug builds only: `(tag, message)` sink for raw ACP JSON ([ACP_LOG_TAG]) and turn timings ([TIMING_LOG_TAG]). */
    private val debugLog: ((String, String) -> Unit)? = null,
    private val nanoTime: () -> Long = System::nanoTime,
    private val toolApprovalTimeoutMs: Long = TOOL_APPROVAL_TIMEOUT_MS,
) : TurnEngine {
    private class TrackedTransport(
        private val inner: AcpTransport,
        private val onClosed: () -> Unit = {},
    ) : AcpTransport {
        private val lostFlag = AtomicBoolean(false)
        private val closeNotified = AtomicBoolean(false)
        val lost: Boolean get() = lostFlag.get()

        override val incoming: Flow<String> = inner.incoming.onCompletion { markLost() }

        override suspend fun send(line: String) = inner.send(line)

        override fun close() {
            markLost()
            inner.close()
        }

        private fun markLost() {
            lostFlag.set(true)
            if (closeNotified.compareAndSet(false, true)) onClosed()
        }
    }

    private class AgentSession(
        val client: AcpClient,
        val sessionId: String,
        val link: TrackedTransport,
        val mcpServer: DracoMcpServer,
        val owner: AtomicReference<TurnCtx?> = AtomicReference(null),
    ) {
        val alive: Boolean get() = !link.lost
        val closed = AtomicBoolean(false)
    }

    private class TurnCtx(val turnId: Long) {
        @Volatile var work: Job? = null
        @Volatile var session: AgentSession? = null
        @Volatile var out: ProducerScope<TurnEvent>? = null
        @Volatile var activity: Channel<Unit>? = null
        @Volatile var promptDone = false
        val cancelled = AtomicBoolean(false)
        val agentStopped = AtomicBoolean(false)
        val terminalSent = AtomicBoolean(false)
        val awaitingToolCard = AtomicBoolean(false)
        val pending = ConcurrentHashMap<JsonElement, AcpEvent.PermissionRequest>()
        val pendingTools = ConcurrentHashMap<CompletableDeferred<McpToolResult>, Unit>()
    }

    private class AgentUnavailable(message: String) : Exception(message)

    private val approvalLock = Any()

    private val sessionMutex = Mutex()
    private val sessions = ConcurrentHashMap<Brain, AgentSession>()
    private val turns = ConcurrentHashMap<Long, TurnCtx>()
    private val _activeTurns = MutableStateFlow<Set<Long>>(emptySet())

    /** Turn ids currently running. */
    val activeTurns: StateFlow<Set<Long>> = _activeTurns.asStateFlow()

    private val _awaitingApproval = MutableStateFlow(false)

    /** True while some running turn waits for the owner to answer a permission request. */
    val awaitingApproval: StateFlow<Boolean> = _awaitingApproval.asStateFlow()

    /** A turn is running or the agy session is warm: a relay warm-up would only add work. */
    val isBusy: Boolean get() = turns.isNotEmpty() || warmSession() != null

    @Volatile private var lastBrain: Brain? = null

    override fun run(turnId: Long, input: String, brain: Brain, history: List<ChatTurn>): Flow<TurnEvent> {
        val turn = runUntimed(turnId, input, brain, history)
        val log = debugLog ?: return turn
        return flow {
            val start = nanoTime()
            val warm = warmSession() != null
            fun ms() = (nanoTime() - start) / 1_000_000
            var firstEvent = -1L
            var firstText = -1L
            turn.collect { ev ->
                if (firstEvent < 0) firstEvent = ms()
                if (firstText < 0 && ev is TurnEvent.TextDelta) firstText = ms()
                if (ev is TurnEvent.Done || ev is TurnEvent.Failed) {
                    log(
                        TIMING_LOG_TAG,
                        "turn=$turnId brain=$brain warm=$warm firstEvent=${firstEvent}ms " +
                            "firstText=${if (firstText < 0) "none" else "${firstText}ms"} " +
                            "${if (ev is TurnEvent.Done) "done" else "failed"}=${ms()}ms",
                    )
                }
                emit(ev)
            }
        }
    }

    private fun runUntimed(turnId: Long, input: String, brain: Brain, history: List<ChatTurn>): Flow<TurnEvent> = channelFlow {
        localParser.parse(input, clock())?.let { calls ->
            send(TurnEvent.LocalOutcome(AgentOutcome.Actions(calls, Source.LOCAL)))
            send(TurnEvent.Done)
            return@channelFlow
        }
        val ctx = TurnCtx(turnId).also { it.out = this@channelFlow }
        register(turnId, ctx)
        try {
            val work = launch { runTurn(this@channelFlow, ctx, input, brain, history) }
            ctx.work = work
            if (ctx.cancelled.get()) work.cancel()
            work.join()
            if (ctx.cancelled.get() && ctx.terminalSent.compareAndSet(false, true)) {
                send(TurnEvent.Status(STOPPED))
                send(TurnEvent.Done)
            }
        } finally {
            // Collector gone or turn stopped while the agent may still be working: stop it.
            val session = ctx.session
            if (session != null && !ctx.promptDone) {
                withContext(NonCancellable) { stopAgent(ctx, session) }
            }
            ctx.promptDone = true
            ctx.out = null
            cancelPendingTools(ctx)
            unregister(turnId, ctx)
        }
    }

    override suspend fun answerPermission(
        turnId: Long,
        req: AcpEvent.PermissionRequest,
        optionId: String?,
        rememberKey: String?,
    ) {
        val ctx = turns[turnId] ?: return
        if (ctx.pending.remove(req.requestId) == null) return
        refreshAwaitingApproval()
        // A pipeline's prompt key names every program; each is remembered on its own.
        if (rememberKey != null && optionId != null) PermissionPolicy.keysOf(rememberKey).forEach { rememberAllow(it) }
        val session = ctx.session ?: return
        respondQuietly(session, req.requestId, optionId)
    }

    /** Stops a running turn: answers pending permissions "cancelled" and sends `session/cancel`. */
    override suspend fun cancel(turnId: Long) {
        cancelCtx(turns[turnId] ?: return)
    }

    override fun setToolAwaitingApproval(turnId: Long, awaiting: Boolean) {
        val ctx = turns[turnId] ?: return
        ctx.awaitingToolCard.set(awaiting)
        refreshAwaitingApproval()
    }

    private suspend fun cancelCtx(ctx: TurnCtx) {
        if (ctx.terminalSent.get()) return // already finished; nothing to stop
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

    /**
     * Drops the warm agy session and its relay connection, e.g. after "Reset agent connection"
     * rotated the token: the next turn reconnects and passes the new MCP bearer token.
     */
    suspend fun resetSessions() {
        sessionMutex.withLock {
            for (session in sessions.values) {
                closeSessionResources(session)
                session.client.close()
            }
            sessions.clear()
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
            runOnDevice(out, ctx, input, history)
        }
    }

    private suspend fun runOnDevice(
        out: ProducerScope<TurnEvent>,
        ctx: TurnCtx,
        input: String,
        history: List<ChatTurn>,
    ) {
        val outcome = try {
            commandRouter.route(input, history) { src ->
                progressLabel(src)?.let { out.trySend(TurnEvent.Status(it)) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            sendTerminal(out, ctx, TurnEvent.Failed(e.message ?: "On-device AI failed.", retryable = true))
            return
        }
        out.send(TurnEvent.LocalOutcome(outcome))
        sendTerminal(out, ctx, TurnEvent.Done)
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
                openSession(if (explicit) EXPLICIT_BUDGET_MS else AUTO_BUDGET_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (explicit) {
                    val reason = e.message ?: "relay not ready"
                    sendTerminal(out, ctx, TurnEvent.Failed("Couldn't reach agy: $reason", retryable = true))
                } else {
                    out.send(TurnEvent.Status(AGY_STARTING_FALLBACK))
                    lastBrain = Brain.ON_DEVICE
                    runOnDevice(out, ctx, input, history)
                }
                return
            }
        }
        ctx.session = session
        if (ctx.cancelled.get()) return
        awaitPreviousTurn(session, ctx)
        if (ctx.cancelled.get()) return

        val carryHistory = switched || fresh
        val text = if (carryHistory && history.isNotEmpty()) contextBlock(history) + input else input
        val titles = HashMap<String, String>()
        val statuses = HashMap<String, String>()
        var terminal = false
        var timedOut = false
        coroutineScope {
            val activity = Channel<Unit>(Channel.CONFLATED)
            ctx.activity = activity
            try {
                val collector = launch {
                    session.client.prompt(session.sessionId, listOf(ContentBlock.Text(text))).collect { ev ->
                        activity.trySend(Unit)
                        onAcpEvent(out, ctx, session, ev, titles, statuses) { terminal = true }
                    }
                }
                // No ACP traffic for IDLE_TIMEOUT_MS (and no permission/tool waiting on the owner): give up.
                val watchdog = launch {
                    while (true) {
                        if (withTimeoutOrNull(idleTimeoutMs) { activity.receive() } != null) continue
                        if (ctx.pending.isNotEmpty() || ctx.pendingTools.isNotEmpty()) continue
                        timedOut = true
                        collector.cancel()
                        return@launch
                    }
                }
                collector.join()
                watchdog.cancel()
            } finally {
                ctx.activity = null
            }
        }
        if (timedOut && !terminal) {
            stopAgent(ctx, session)
            // The agent may be wedged: the next turn starts on a fresh session.
            dropSession(session, lost = false)
            if (!ctx.cancelled.get()) sendTerminal(out, ctx, TurnEvent.Failed(AGY_NO_REPLY, retryable = true))
            return
        }
        if (!terminal) {
            ctx.promptDone = true
            if (!session.alive) dropSession(session, lost = true)
            if (!ctx.cancelled.get()) sendTerminal(out, ctx, TurnEvent.Failed(AGY_LOST, retryable = true))
        }
    }

    private suspend fun onAcpEvent(
        out: ProducerScope<TurnEvent>,
        ctx: TurnCtx,
        session: AgentSession,
        ev: AcpEvent,
        titles: MutableMap<String, String>,
        statuses: MutableMap<String, String>,
        onTerminal: () -> Unit,
    ) {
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
                onTerminal()
                ctx.promptDone = true
                if (!ctx.cancelled.get()) sendTerminal(out, ctx, TurnEvent.Done)
            }
            is AcpEvent.Error -> {
                onTerminal()
                ctx.promptDone = true
                val lost = !session.alive
                if (lost) dropSession(session, lost = true)
                if (!ctx.cancelled.get()) {
                    sendTerminal(out, ctx, TurnEvent.Failed(if (lost) AGY_LOST else ev.message, retryable = true))
                }
            }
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
        refreshAwaitingApproval()
        out.send(TurnEvent.Permission(req, decision))
    }

    /** Marks the turn finished, then emits its final event; a later cancel() then does nothing. */
    private suspend fun sendTerminal(out: ProducerScope<TurnEvent>, ctx: TurnCtx, event: TurnEvent) {
        if (ctx.terminalSent.compareAndSet(false, true)) out.send(event)
    }

    /**
     * ACP routes updates by session id only, so a previous turn on [session] must be fully stopped
     * before this one prompts, or its late output would land in this turn.
     */
    private suspend fun awaitPreviousTurn(session: AgentSession, ctx: TurnCtx) {
        val prev = session.owner.getAndSet(ctx) ?: return
        if (prev === ctx) return
        val prevWork = prev.work ?: return
        if (!prevWork.isActive) return
        cancelCtx(prev)
        if (withTimeoutOrNull(CANCEL_GRACE_MS) { prevWork.join() } == null) prevWork.cancelAndJoin()
    }

    private suspend fun stopAgent(ctx: TurnCtx, session: AgentSession) {
        if (!ctx.agentStopped.compareAndSet(false, true)) return
        for (id in ctx.pending.keys.toList()) {
            if (ctx.pending.remove(id) != null) respondQuietly(session, id, null)
        }
        cancelPendingTools(ctx)
        try {
            session.client.cancel(session.sessionId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Connection already gone; nothing to stop.
        }
    }

    private fun cancelPendingTools(ctx: TurnCtx) {
        for (reply in ctx.pendingTools.keys.toList()) {
            if (ctx.pendingTools.remove(reply) != null) {
                reply.complete(McpToolResult(USER_CANCELLED, isError = true))
            }
        }
        if (ctx.pendingTools.isEmpty()) ctx.awaitingToolCard.set(false)
        refreshAwaitingApproval()
    }

    private fun isToolCallEligible(session: AgentSession?, ctx: TurnCtx?): Boolean =
        session != null &&
            !session.closed.get() &&
            ctx != null &&
            ctx.activity != null &&
            !ctx.cancelled.get() &&
            !ctx.agentStopped.get() &&
            !ctx.promptDone &&
            !ctx.terminalSent.get()

    private suspend fun handleMcpToolCall(
        sessionRef: AtomicReference<AgentSession?>,
        ownerRef: AtomicReference<TurnCtx?>,
        call: ToolCall,
    ): McpToolResult {
        val session = sessionRef.get()
        val ctx = ownerRef.get()
        if (!isToolCallEligible(session, ctx)) {
            return McpToolResult(USER_CANCELLED, isError = true)
        }
        val activeCtx = ctx!!
        val reply = CompletableDeferred<McpToolResult>()
        activeCtx.pendingTools[reply] = Unit
        if (!isToolCallEligible(session, activeCtx)) {
            activeCtx.pendingTools.remove(reply)
            reply.complete(McpToolResult(USER_CANCELLED, isError = true))
            return McpToolResult(USER_CANCELLED, isError = true)
        }
        refreshAwaitingApproval()
        return try {
            val out = activeCtx.out
            if (out == null || !isToolCallEligible(session, activeCtx) || reply.isCompleted) {
                reply.complete(McpToolResult(USER_CANCELLED, isError = true))
                McpToolResult(USER_CANCELLED, isError = true)
            } else {
                out.send(TurnEvent.ToolRequest(activeCtx.turnId, call, reply))
                val timedOut = McpToolResult(TOOL_TIMED_OUT, isError = true)
                withTimeoutOrNull(toolApprovalTimeoutMs) { reply.await() }
                    ?: if (reply.complete(timedOut)) timedOut else reply.await()
            }
        } catch (e: CancellationException) {
            reply.complete(McpToolResult(USER_CANCELLED, isError = true))
            throw e
        } catch (_: Throwable) {
            reply.complete(McpToolResult(USER_CANCELLED, isError = true))
            McpToolResult(USER_CANCELLED, isError = true)
        } finally {
            activeCtx.pendingTools.remove(reply)
            if (activeCtx.pendingTools.isEmpty()) activeCtx.awaitingToolCard.set(false)
            activeCtx.activity?.trySend(Unit)
            refreshAwaitingApproval()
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

    /** Connect + initialize + session/new, all within [budgetMs]. */
    private suspend fun openSession(budgetMs: Long): AgentSession =
        withTimeoutOrNull(budgetMs) { openSessionLocked(budgetMs) }
            ?: throw AgentUnavailable("agy didn't answer in time")

    private suspend fun openSessionLocked(budgetMs: Long): AgentSession = sessionMutex.withLock {
        warmSession()?.let { return@withLock it }
        sessions.remove(Brain.AGY)?.let { stale ->
            closeSessionResources(stale)
            stale.client.close()
        }
        val transport = relay.connect(AGENT, budgetMs).getOrElse {
            throw AgentUnavailable(it.message ?: "relay not ready")
        }
        val sessionRef = AtomicReference<AgentSession?>(null)
        val ownerRef = AtomicReference<TurnCtx?>(null)
        val link = TrackedTransport(transport) {
            sessionRef.get()?.let(::closeSessionResources)
        }
        val client = AcpClient(link, scope, debugLog = debugLog?.let { log -> { msg -> logChunked(log, msg) } })
        val mcpServer = DracoMcpServer(
            registry = toolRegistry,
            handler = ToolCallHandler { call -> handleMcpToolCall(sessionRef, ownerRef, call) },
            scope = scope,
            io = mcpIo,
        )
        try {
            val mcpEndpoint = mcpServer.start()
            val token = relayToken()
            client.initialize()
            val sessionId = client.newSession(
                cwd,
                listOf(
                    McpServer.Http(
                        name = MCP_SERVER_NAME,
                        url = mcpUrl,
                        headers = listOf(HttpHeader("Authorization", "Bearer $token")),
                    ),
                    McpServer.Http(
                        name = DRACO_MCP_SERVER_NAME,
                        url = mcpEndpoint.url,
                        headers = listOf(HttpHeader("Authorization", "Bearer ${mcpEndpoint.token}")),
                    ),
                ),
            )
            AgentSession(client, sessionId, link, mcpServer, ownerRef).also {
                sessionRef.set(it)
                if (link.lost) closeSessionResources(it)
                sessions[Brain.AGY] = it
            }
        } catch (e: Throwable) {
            mcpServer.stop()
            client.close()
            throw e
        }
    }

    /** Logcat truncates long lines; split raw JSON into numbered pieces. */
    internal fun logChunked(log: (String, String) -> Unit, msg: String) {
        val parts = redactAcpLog(msg).chunked(LOG_CHUNK)
        if (parts.size == 1) {
            log(ACP_LOG_TAG, parts[0])
        } else {
            parts.forEachIndexed { i, part -> log(ACP_LOG_TAG, "[${i + 1}/${parts.size}] $part") }
        }
    }

    /** Forgets [session]; [lost] means the relay connection dropped, so relay health goes DOWN. */
    private fun dropSession(session: AgentSession, lost: Boolean) {
        if (sessions.remove(Brain.AGY, session)) {
            closeSessionResources(session)
            session.client.close()
        }
        if (lost) relay.onConnectionLost()
    }

    private fun closeSessionResources(session: AgentSession) {
        session.closed.set(true)
        session.owner.get()?.let { cancelPendingTools(it) }
        session.mcpServer.stop()
    }

    private fun refreshAwaitingApproval() {
        synchronized(approvalLock) {
            _awaitingApproval.update {
                turns.values.any { it.pending.isNotEmpty() || (it.awaitingToolCard.get() && it.pendingTools.isNotEmpty()) }
            }
        }
    }

    private fun register(turnId: Long, ctx: TurnCtx) {
        turns[turnId] = ctx
        _activeTurns.update { it + turnId }
        try {
            onTurnStarted()
        } catch (e: RuntimeException) {
            // The service is best effort; the turn still runs without it.
        }
    }

    private fun unregister(turnId: Long, ctx: TurnCtx) {
        if (turns.remove(turnId, ctx)) _activeTurns.update { it - turnId }
        refreshAwaitingApproval()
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
        Source.LOCAL, Source.AGY -> null
    }

    companion object {
        const val AGENT = "agy"
        const val DEFAULT_CWD = "/sdcard"
        const val DEFAULT_MCP_URL = "http://127.0.0.1:${RelayManager.DEFAULT_PORT + 1}/mcp"
        const val MCP_SERVER_NAME = "draco-phone"
        const val DRACO_MCP_SERVER_NAME = "draco"
        const val USER_CANCELLED = "User cancelled"
        const val TOOL_TIMED_OUT = "Timed out waiting for the user"
        /** Cap server-side MCP tool approval wait below typical MCP client timeouts. */
        const val TOOL_APPROVAL_TIMEOUT_MS = 25_000L
        /** Explicit agy: connect + initialize + session/new, in total (Global Constraint). */
        const val EXPLICIT_BUDGET_MS = 20_000L

        /** AUTO after a READY probe: beyond this, fall back to on-device. */
        const val AUTO_BUDGET_MS = 3_000L
        const val CANCEL_GRACE_MS = 2_000L
        const val CONTEXT_TURNS = 6
        const val STARTING_AGY = "Starting agy…"
        const val AGY_STARTING_FALLBACK = "agy is starting… using on-device"
        const val AGY_LOST = "agy stopped unexpectedly"
        const val AGY_NO_REPLY = "agy didn't respond"

        /** A turn fails when agy sends nothing for this long (a pending permission doesn't count). */
        const val IDLE_TIMEOUT_MS = 10 * 60_000L
        const val STOPPED = "Stopped"
        const val ACP_LOG_TAG = "DracoAcp"
        const val TIMING_LOG_TAG = "DracoTiming"
        private const val LOG_CHUNK = 3_000
    }
}

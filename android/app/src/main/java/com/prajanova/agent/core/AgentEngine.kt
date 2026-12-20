package com.prajanova.agent.core

import com.prajanova.agent.platform.attach.Attachment
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.prajanova.agent.app.TurnService

/** One streamed piece of a chat turn, produced by [AgentEngine.run]. Every turn ends with [Done] or [Failed]. */
sealed interface TurnEvent {
    data class Status(val text: String) : TurnEvent
    data class TextDelta(val text: String) : TurnEvent

    /**
     * Phone action from the phone brain; the UI must complete [reply] (or cancel).
     * [requireConfirm]: always show a Cancel-primary Confirm card, even for a tool that normally runs
     * silently. [accepted], when set, is completed once the user's Confirm tap is accepted (the tool then runs).
     */
    data class ToolRequest(
        val turnId: Long,
        val call: ToolCall,
        val reply: CompletableDeferred<ToolResult>,
        val requireConfirm: Boolean = false,
        val accepted: CompletableDeferred<Unit>? = null,
        /** True when nova-policy already decided [requireConfirm] (phone-brain turns); the UI then follows it as is. */
        val decidedByCore: Boolean = false,
    ) : TurnEvent

    /** Local-parser results (tool calls), shown with the action cards. */
    data class LocalOutcome(val outcome: AgentOutcome) : TurnEvent

    /** Marks the current turn's reply tainted because a read/web/screen tool ran or history was tainted. */
    data object ReplyTainted : TurnEvent

    data object Done : TurnEvent

    /** [action], when set, is a button on the failure card (e.g. open Settings → Phone brain). */
    data class Failed(val message: String, val retryable: Boolean, val action: TurnAction? = null) : TurnEvent
}

/** Something the user can do from a failed turn's card. */
enum class TurnAction { OPEN_PHONE_BRAIN_SETTINGS, USE_DEFAULT_MODEL }

/**
 * Runs one turn on the phone brain ([com.prajanova.agent.core.PhoneBrain]). Cold; cancelling the
 * collector stops generation. Should end with [TurnEvent.Done] or [TurnEvent.Failed].
 */
fun interface PhoneTurns {
    fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent>
    fun run(turnId: Long, input: String, history: List<ChatTurn>, hosted: Boolean, fromVoice: Boolean): Flow<TurnEvent> =
        run(turnId, input, history)
    fun run(
        turnId: Long,
        input: String,
        history: List<ChatTurn>,
        hosted: Boolean,
        fromVoice: Boolean,
        parse: Boolean,
    ): Flow<TurnEvent> = run(turnId, input, history, hosted, fromVoice)
    fun run(
        turnId: Long,
        input: String,
        history: List<ChatTurn>,
        hosted: Boolean,
        fromVoice: Boolean,
        parse: Boolean,
        source: uniffi.nova_ffi.TurnSource?,
    ): Flow<TurnEvent> = run(turnId, input, history, hosted, fromVoice, parse)
}

/** What the chat needs from [AgentEngine]; a seam for UI tests and the debug fake engine. */
interface TurnEngine {
    /** Streams one turn; ends with exactly one [TurnEvent.Done] or [TurnEvent.Failed]. */
    fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent>

    fun run(turnId: Long, input: String, history: List<ChatTurn>, hosted: Boolean, fromVoice: Boolean): Flow<TurnEvent> =
        run(turnId, input, history)

    fun run(
        turnId: Long,
        input: String,
        history: List<ChatTurn>,
        hosted: Boolean,
        fromVoice: Boolean,
        source: uniffi.nova_ffi.TurnSource?,
    ): Flow<TurnEvent> = run(turnId, input, history, hosted, fromVoice)

    /**
     * Like [run], but answers from [attachment]. [isNew]: this message brought it, so it isn't a plain command;
     * later ones still go through the local parser first.
     */
    fun runAttachment(turnId: Long, input: String, history: List<ChatTurn>, attachment: Attachment, isNew: Boolean): Flow<TurnEvent> =
        run(turnId, input, history)

    /** Stops a running turn; its flow then ends with Status("Stopped") and Done. */
    suspend fun cancel(turnId: Long)

    /** Reports whether [turnId] currently shows a tool card waiting for a user tap. */
    fun setToolAwaitingApproval(turnId: Long, awaiting: Boolean) {}
}

/** What the user's tap on a tool card returns to the phone brain. */
data class ToolResult(val text: String, val isError: Boolean = false)

/**
 * Runs chat turns on the phone brain.
 * [activeTurns] drives the foreground service ([TurnService]).
 */
class AgentEngine(
    private val phoneBrain: PhoneTurns,
    private val scope: CoroutineScope,
    /** Called each time a turn registers; starts the foreground service. */
    private val onTurnStarted: () -> Unit = {},
    /** Debug builds only: `(tag, message)` sink for turn timings ([TIMING_LOG_TAG]). */
    private val debugLog: ((String, String) -> Unit)? = null,
    private val nanoTime: () -> Long = System::nanoTime,
    /** Turns that answer from an attachment; see [com.prajanova.agent.platform.attach.AttachmentTurn.about]. */
    private val attachmentTurns: (Attachment) -> PhoneTurns = { phoneBrain },
) : TurnEngine {
    private class TurnCtx(val turnId: Long) {
        @Volatile var work: Job? = null
        val cancelled = AtomicBoolean(false)
        val terminalSent = AtomicBoolean(false)
        val awaitingToolCard = AtomicBoolean(false)
    }

    private val turns = ConcurrentHashMap<Long, TurnCtx>()
    private val _activeTurns = MutableStateFlow<Set<Long>>(emptySet())

    /** Turn ids currently running. */
    val activeTurns: StateFlow<Set<Long>> = _activeTurns.asStateFlow()

    private val _awaitingApproval = MutableStateFlow(false)

    /** True while some running turn shows a tool card waiting for the owner's tap. */
    val awaitingApproval: StateFlow<Boolean> = _awaitingApproval.asStateFlow()

    override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> =
        run(turnId, input, history, hosted = false, fromVoice = false)

    override fun run(
        turnId: Long, input: String, history: List<ChatTurn>, hosted: Boolean, fromVoice: Boolean,
    ): Flow<TurnEvent> = run(turnId, input, history, hosted, fromVoice, source = null)

    override fun run(
        turnId: Long,
        input: String,
        history: List<ChatTurn>,
        hosted: Boolean,
        fromVoice: Boolean,
        source: uniffi.nova_ffi.TurnSource?,
    ): Flow<TurnEvent> =
        timed(turnId, runUntimed(turnId, input, history, phoneBrain, parse = true, hosted = hosted, fromVoice = fromVoice, source = source))

    override fun runAttachment(
        turnId: Long, input: String, history: List<ChatTurn>, attachment: Attachment, isNew: Boolean,
    ): Flow<TurnEvent> = timed(turnId, runUntimed(turnId, input, history, attachmentTurns(attachment), parse = !isNew))

    private fun timed(turnId: Long, turn: Flow<TurnEvent>): Flow<TurnEvent> {
        val log = debugLog ?: return turn
        return flow {
            val start = nanoTime()
            fun ms() = (nanoTime() - start) / 1_000_000
            var firstEvent = -1L
            var firstText = -1L
            turn.collect { ev ->
                if (firstEvent < 0) firstEvent = ms()
                if (firstText < 0 && ev is TurnEvent.TextDelta) firstText = ms()
                if (ev is TurnEvent.Done || ev is TurnEvent.Failed) {
                    log(
                        TIMING_LOG_TAG,
                        "turn=$turnId firstEvent=${firstEvent}ms " +
                            "firstText=${if (firstText < 0) "none" else "${firstText}ms"} " +
                            "${if (ev is TurnEvent.Done) "done" else "failed"}=${ms()}ms",
                    )
                }
                emit(ev)
            }
        }
    }

    private fun runUntimed(
        turnId: Long,
        input: String,
        history: List<ChatTurn>,
        brain: PhoneTurns,
        parse: Boolean,
        hosted: Boolean = false,
        fromVoice: Boolean = false,
        source: uniffi.nova_ffi.TurnSource? = null,
    ): Flow<TurnEvent> = channelFlow {
        val ctx = TurnCtx(turnId)
        register(turnId, ctx)
        try {
            val work = launch { runPhone(this@channelFlow, ctx, input, history, brain, hosted, fromVoice, parse, source) }
            ctx.work = work
            if (ctx.cancelled.get()) work.cancel()
            work.join()
            if (ctx.cancelled.get() && ctx.terminalSent.compareAndSet(false, true)) {
                send(TurnEvent.Status(STOPPED))
                send(TurnEvent.Done)
            }
        } finally {
            unregister(turnId, ctx)
        }
    }

    /** Stops a running turn; its flow then ends with Status("Stopped") and Done. */
    override suspend fun cancel(turnId: Long) {
        val ctx = turns[turnId] ?: return
        if (ctx.terminalSent.get()) return // already finished; nothing to stop
        if (ctx.cancelled.compareAndSet(false, true)) ctx.work?.cancel()
    }

    override fun setToolAwaitingApproval(turnId: Long, awaiting: Boolean) {
        val ctx = turns[turnId] ?: return
        ctx.awaitingToolCard.set(awaiting)
        refreshAwaitingApproval()
    }

    suspend fun cancelAll() {
        turns.keys.toList().forEach { cancel(it) }
    }

    /** Forwards the phone brain's events; its terminal event goes through [sendTerminal] (only the first counts). */
    private suspend fun runPhone(
        out: ProducerScope<TurnEvent>,
        ctx: TurnCtx,
        input: String,
        history: List<ChatTurn>,
        brain: PhoneTurns,
        hosted: Boolean,
        fromVoice: Boolean,
        parse: Boolean,
        source: uniffi.nova_ffi.TurnSource?,
    ) {
        try {
            brain.run(ctx.turnId, input, history, hosted, fromVoice, parse, source).collect { ev ->
                when (ev) {
                    is TurnEvent.Done, is TurnEvent.Failed -> sendTerminal(out, ctx, ev)
                    else -> if (!ctx.terminalSent.get()) out.send(ev)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            sendTerminal(out, ctx, TurnEvent.Failed(PHONE_FAILED, retryable = true))
            return
        }
        sendTerminal(out, ctx, TurnEvent.Done)
    }

    /** Marks the turn finished, then emits its final event; a later cancel() then does nothing. */
    private suspend fun sendTerminal(out: ProducerScope<TurnEvent>, ctx: TurnCtx, event: TurnEvent) {
        if (ctx.terminalSent.compareAndSet(false, true)) out.send(event)
    }

    private fun refreshAwaitingApproval() {
        _awaitingApproval.update { turns.values.any { it.awaitingToolCard.get() } }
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

    companion object {
        const val USER_CANCELLED = "User cancelled"
        const val TOOL_TIMED_OUT = "Timed out waiting for the user"
        /** How long the phone brain waits for a tap on a tool card. */
        const val TOOL_APPROVAL_TIMEOUT_MS = 25_000L
        const val PHONE_FAILED = "The phone brain failed."
        const val STOPPED = "Stopped"
        const val TIMING_LOG_TAG = "NovaTiming"
    }
}

package dev.draco.launcher.brain

import dev.draco.launcher.agent.AgentEngine
import dev.draco.launcher.agent.AgentOutcome
import dev.draco.launcher.agent.AgentRouter
import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.LocalParser
import dev.draco.launcher.agent.PhoneTurns
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import dev.draco.launcher.agent.TurnAction
import dev.draco.launcher.agent.TurnEvent
import dev.draco.launcher.agent.mcp.McpToolResult
import dev.draco.launcher.brain.llm.LiteRtLlm
import dev.draco.launcher.brain.llm.LlmError
import dev.draco.launcher.brain.llm.LlmRequest
import dev.draco.launcher.brain.llm.LlmRole
import dev.draco.launcher.brain.llm.LlmTurn
import dev.draco.launcher.brain.llm.ModelSlot
import dev.draco.launcher.brain.llm.SlotState
import dev.draco.launcher.brain.llm.estimatedPromptTokens
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The phone brain: the local command parser first (instant, no AI), otherwise Qwen3 1.7B on the phone
 * through [slot]. Streams [TurnEvent.TextDelta]s and ends with [TurnEvent.Done] or [TurnEvent.Failed].
 *
 * - Context: the last [HISTORY_TURNS] chat turns, then the oldest are dropped until system + history +
 *   input fit in [contextTokens] minus [maxTokens] (by [estimatedPromptTokens]).
 * - "Loading the phone brain…" ([LOADING]) is shown while the model isn't loaded yet.
 * - A reply with no visible text is retried once, then answered with [NO_ANSWER].
 * - Errors before any text: ContextOverflow → retry once with the older half of history dropped;
 *   GenerationFailed → retry once after a reload. Errors after text keep the text.
 * - Qwen not downloaded (or failed to load): [fallback] (Nano / cloud) when [fallbackAvailable] says so,
 *   otherwise a card pointing at Settings → Phone brain ([TurnAction.OPEN_PHONE_BRAIN_SETTINGS]).
 * - Cancelling the collector (Stop / Home) cancels generation, and any tool card it is waiting on.
 *
 * Tools: every [registry] tool is offered in the system prompt (Qwen3's `<tools>` block). A reply with a
 * `<tool_call>` (or a bare-JSON call; see [ToolCallFilter], [ToolCallParser]) is never shown:
 * - Malformed calls are not run; the reply counts as text (empty → the usual retry once).
 * - Unknown tools or bad args (`ToolRegistry.validate`) are not run: [COULDNT] is shown, and the error is
 *   fed back once so the model can fix the call; a second invalid call ends the turn.
 * - Valid calls are normalized and sent as [TurnEvent.ToolRequest], the agy MCP path: the chat runs
 *   read-only tools directly and shows a tap-guarded Confirm card for the rest. The reply (or
 *   [AgentEngine.TOOL_TIMED_OUT] after [toolTimeoutMs]) goes back to the model as Qwen's tool turn
 *   (`<tool_response>`, capped at [MAX_RESULT_CHARS]), then the model answers.
 * - At most [MAX_TOOL_ROUNDS] calls per turn; a further call ends the turn with [TOO_MANY_STEPS].
 */
class PhoneBrain(
    private val parser: LocalParser,
    private val slot: ModelSlot,
    private val clock: () -> LocalDateTime,
    private val fallback: AgentRouter? = null,
    private val fallbackAvailable: suspend () -> Boolean = { false },
    private val contextTokens: Int = LiteRtLlm.DEFAULT_CONTEXT_TOKENS,
    private val maxTokens: Int = MAX_REPLY_TOKENS,
    private val registry: ToolRegistry = ToolRegistry(),
    private val toolTimeoutMs: Long = AgentEngine.TOOL_APPROVAL_TIMEOUT_MS,
) : PhoneTurns {
    override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> = flow {
        val now = clock()
        parser.parse(input, now)?.let { calls ->
            emit(TurnEvent.LocalOutcome(AgentOutcome.Actions(calls, Source.LOCAL)))
            emit(TurnEvent.Done)
            return@flow
        }
        if (!slot.available()) {
            emitAll(unavailable(input, history, LlmError.NotDownloaded()))
            return@flow
        }
        val system = Prompts.system(now, registry.specs)
        // This turn's tool exchange after the user's message: the model's call, then the result.
        val exchange = ArrayList<LlmTurn>()
        fun request(h: List<LlmTurn>): LlmRequest =
            if (exchange.isEmpty()) {
                LlmRequest(system = system, history = h, user = input, maxTokens = maxTokens)
            } else {
                LlmRequest(
                    system = system,
                    history = h + LlmTurn(LlmRole.USER, input) + exchange.dropLast(1),
                    user = exchange.last().text,
                    maxTokens = maxTokens,
                )
            }
        var turns = fit(window(history), ::request) ?: run {
            emit(TurnEvent.Failed(TOO_LONG, retryable = false))
            return@flow
        }
        var trimmed = false
        var reloading = false
        var retriedEmpty = false
        // Non-blank visible text reached the screen this turn (any round).
        var emitted = false
        var rounds = 0
        var refused = false
        suspend fun say(text: String) {
            emit(TurnEvent.TextDelta(if (emitted) "\n" + text else text))
            emitted = true
        }
        while (true) {
            if (reloading || slot.state.value !is SlotState.Ready) emit(TurnEvent.Status(LOADING))
            // "shown": this attempt put text on screen; hidden <think> or tool-call output and whitespace don't
            // count, so such an attempt can still be retried. Leading whitespace-only chunks are dropped.
            var shown = false
            val think = ThinkFilter()
            val calls = ToolCallFilter()
            suspend fun show(text: String) {
                if (text.isEmpty() || (text.isBlank() && !shown)) return
                // A later round's text starts on its own line.
                emit(TurnEvent.TextDelta(if (!shown && emitted) "\n" + text.trimStart() else text))
                shown = true
                emitted = true
            }
            val error = try {
                slot.generate(request(turns)).collect { chunk -> show(calls.feed(think.feed(chunk))) }
                show(calls.feed(think.flush()))
                show(calls.flush())
                null
            } catch (e: LlmError) {
                e
            }
            if (error == null) {
                val body = calls.call
                val call = body?.let(ToolCallParser::parse)
                if (body != null && call != null) {
                    if (rounds == MAX_TOOL_ROUNDS) {
                        if (!shown) say(TOO_MANY_STEPS)
                        return@flow emit(TurnEvent.Done)
                    }
                    rounds++
                    val invalid = registry.validate(call)
                    val result = if (invalid != null) {
                        if (refused) return@flow emit(TurnEvent.Done)
                        refused = true
                        say(COULDNT)
                        "Error: $invalid"
                    } else {
                        runTool(turnId, registry.normalize(call))
                    }
                    exchange += LlmTurn(LlmRole.MODEL, "<tool_call>\n$body\n</tool_call>")
                    exchange += LlmTurn(LlmRole.USER, "<tool_response>\n${cap(result)}\n</tool_response>")
                    // The exchange grows: drop older chat to keep it in the window (overflow is handled below).
                    turns = fit(turns, ::request) ?: emptyList()
                    retriedEmpty = false
                    continue
                }
                if (shown) return@flow emit(TurnEvent.Done)
                // Nothing visible (empty, whitespace, think-only or a broken call): retry once, then say so,
                // never an empty card.
                if (!retriedEmpty) {
                    retriedEmpty = true
                    continue
                }
                if (!emitted) emit(TurnEvent.TextDelta(NO_ANSWER))
                return@flow emit(TurnEvent.Done)
            }
            if (emitted) {
                // Text is on screen: keep it. A full context mid-answer ends the answer, marked as cut short.
                if (error is LlmError.ContextOverflow) {
                    emit(TurnEvent.TextDelta(CUT_SHORT))
                    return@flow emit(TurnEvent.Done)
                }
                return@flow emit(TurnEvent.Failed(GENERATION_FAILED, retryable = true))
            }
            when (error) {
                is LlmError.ContextOverflow -> {
                    if (trimmed || turns.isEmpty()) {
                        return@flow emit(TurnEvent.Failed(if (turns.isEmpty()) TOO_LONG else TOO_LONG_CHAT, retryable = false))
                    }
                    trimmed = true
                    turns = clean(turns.takeLast(turns.size / 2))
                }
                // A turn may see up to two reloads: ModelSlot's own retry for a wedged engine, then this one.
                is LlmError.GenerationFailed -> {
                    if (reloading) return@flow emit(TurnEvent.Failed(GENERATION_FAILED, retryable = true))
                    reloading = true
                    slot.requestReload()
                }
                is LlmError.NotDownloaded, is LlmError.LoadFailed, is LlmError.OutOfMemory ->
                    // After a tool ran, never re-run the request on another brain (it could repeat the action).
                    if (exchange.isNotEmpty()) {
                        return@flow emit(TurnEvent.Failed(GENERATION_FAILED, retryable = true))
                    } else {
                        return@flow emitAll(unavailable(input, history, error))
                    }
            }
        }
    }

    /**
     * The newest [HISTORY_TURNS] real turns as model turns: status and error texts (never the model's own
     * words) are dropped, adjacent same-role turns merged, and a leading model turn dropped, so the
     * history alternates and starts with the user.
     */
    private fun window(history: List<ChatTurn>): List<LlmTurn> =
        clean(
            history
                .filter { it.text.isNotBlank() && (it.fromUser || it.text.trim() !in NOT_MODEL_OUTPUT) }
                .takeLast(HISTORY_TURNS)
                .map { LlmTurn(if (it.fromUser) LlmRole.USER else LlmRole.MODEL, it.text) },
        )

    private fun clean(turns: List<LlmTurn>): List<LlmTurn> {
        val merged = ArrayList<LlmTurn>()
        for (t in turns) {
            val last = merged.lastOrNull()
            if (last != null && last.role == t.role) {
                merged[merged.size - 1] = last.copy(text = last.text + "\n" + t.text)
            } else {
                merged += t
            }
        }
        while (merged.firstOrNull()?.role == LlmRole.MODEL) merged.removeAt(0)
        return merged
    }

    /**
     * Sends [call] the way agy's MCP calls go ([TurnEvent.ToolRequest]) and waits for the chat's reply.
     * Returns the text for the model. Timeout or cancel closes the reply, so a late tap can't run it.
     */
    private suspend fun FlowCollector<TurnEvent>.runTool(turnId: Long, call: ToolCall): String {
        val reply = CompletableDeferred<McpToolResult>()
        val result = try {
            emit(TurnEvent.ToolRequest(turnId, call, reply))
            withTimeoutOrNull(toolTimeoutMs) { reply.await() }
                ?: McpToolResult(AgentEngine.TOOL_TIMED_OUT, isError = true).let { if (reply.complete(it)) it else reply.await() }
        } catch (e: CancellationException) {
            reply.complete(McpToolResult(AgentEngine.USER_CANCELLED, isError = true))
            throw e
        }
        return if (result.isError) "Error: ${result.text}" else result.text
    }

    private fun cap(text: String) = if (text.length <= MAX_RESULT_CHARS) text else text.take(MAX_RESULT_CHARS) + "…"

    /** Drops the oldest turns until [request] fits; null when it doesn't fit even with no chat history. */
    private fun fit(turns: List<LlmTurn>, request: (List<LlmTurn>) -> LlmRequest): List<LlmTurn>? {
        fun fits(h: List<LlmTurn>) = request(h).estimatedPromptTokens() + maxTokens <= contextTokens
        var h = turns
        while (h.isNotEmpty() && !fits(h)) h = clean(h.drop(1))
        return h.takeIf { fits(it) }
    }

    /** Qwen can't run ([error] is NotDownloaded / LoadFailed / OutOfMemory): Nano if available, else a card. */
    private fun unavailable(input: String, history: List<ChatTurn>, error: LlmError): Flow<TurnEvent> = flow {
        val router = fallback
        if (router != null && isFallbackAvailable()) {
            emitAll(viaFallback(router, input, history))
            return@flow
        }
        emit(
            when (error) {
                is LlmError.NotDownloaded ->
                    TurnEvent.Failed(DOWNLOAD_MESSAGE, retryable = false, action = TurnAction.OPEN_PHONE_BRAIN_SETTINGS)
                is LlmError.OutOfMemory -> TurnEvent.Failed(OUT_OF_MEMORY, retryable = true)
                is LlmError.LoadFailed -> TurnEvent.Failed(LOAD_FAILED, retryable = true)
                // Not routed here by run(); listed so a new error type must be placed deliberately.
                is LlmError.ContextOverflow, is LlmError.GenerationFailed -> TurnEvent.Failed(GENERATION_FAILED, retryable = true)
            },
        )
    }

    private suspend fun isFallbackAvailable(): Boolean =
        try {
            fallbackAvailable()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        } catch (_: LinkageError) {
            false // devices without AICore
        }

    private fun viaFallback(router: AgentRouter, input: String, history: List<ChatTurn>): Flow<TurnEvent> = channelFlow {
        val outcome = router.route(input, history.takeLast(HISTORY_TURNS)) { src ->
            progressLabel(src)?.let { trySend(TurnEvent.Status(it)) }
        }
        send(TurnEvent.LocalOutcome(outcome))
        send(TurnEvent.Done)
    }

    private fun progressLabel(source: Source): String? = when (source) {
        Source.NANO -> "Thinking…"
        Source.CLOUD_GEMINI -> "Asking Gemini…"
        Source.CLOUD_CLAUDE -> "Asking Claude…"
        Source.LOCAL, Source.AGY -> null
    }

    companion object {
        const val HISTORY_TURNS = 6
        /**
         * Reply budget. 256 (~190 words) leaves ~350 tokens of the 2048 window for input, history and a tool
         * exchange after the system prompt (~1.4k estimated tokens with the 15 built-in tools' schema).
         */
        const val MAX_REPLY_TOKENS = 256
        const val LOADING = "Loading the phone brain…"
        const val DOWNLOAD_MESSAGE = "Download the phone brain in Settings → Phone brain"
        const val LOAD_FAILED = "The phone brain couldn't start. Try again."
        const val OUT_OF_MEMORY = "Not enough memory for the phone brain. Close some apps and try again."
        const val GENERATION_FAILED = "The phone brain stopped unexpectedly. Try again."
        const val TOO_LONG = "That message is too long for the phone brain. Try a shorter one."
        const val TOO_LONG_CHAT = "This chat is too long for the phone brain. Start a new chat."
        const val CUT_SHORT = "…"
        const val NO_ANSWER = "I don't have an answer for that."
        const val COULDNT = "I couldn't do that."
        const val TOO_MANY_STEPS = "That needs more steps than I can take. Try a simpler request."
        const val MAX_TOOL_ROUNDS = 3

        /** Tool output fed back to the model is cut here (~240 tokens; the context is only 2048). */
        const val MAX_RESULT_CHARS = 600

        /** Status and error texts that can end up in chat history but were never the model's answer. */
        private val NOT_MODEL_OUTPUT = setOf(
            LOADING, DOWNLOAD_MESSAGE, LOAD_FAILED, OUT_OF_MEMORY, GENERATION_FAILED, TOO_LONG, TOO_LONG_CHAT, COULDNT, TOO_MANY_STEPS,
            AgentEngine.PHONE_FAILED, AgentEngine.STOPPED, "Thinking…", "Asking Gemini…", "Asking Claude…",
        )
    }
}

package dev.draco.launcher.brain

import dev.draco.launcher.agent.AgentEngine
import dev.draco.launcher.agent.AgentOutcome
import dev.draco.launcher.agent.AgentRouter
import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.LocalParser
import dev.draco.launcher.agent.PhoneTurns
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.TurnAction
import dev.draco.launcher.agent.TurnEvent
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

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
 * - Cancelling the collector (Stop / Home) cancels generation.
 */
class PhoneBrain(
    private val parser: LocalParser,
    private val slot: ModelSlot,
    private val clock: () -> LocalDateTime,
    private val fallback: AgentRouter? = null,
    private val fallbackAvailable: suspend () -> Boolean = { false },
    private val contextTokens: Int = LiteRtLlm.DEFAULT_CONTEXT_TOKENS,
    private val maxTokens: Int = MAX_REPLY_TOKENS,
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
        val system = Prompts.system(now)
        var turns = fit(system, window(history), input) ?: run {
            emit(TurnEvent.Failed(TOO_LONG, retryable = false))
            return@flow
        }
        var trimmed = false
        var reloading = false
        var retriedEmpty = false
        while (true) {
            if (reloading || slot.state.value !is SlotState.Ready) emit(TurnEvent.Status(LOADING))
            // "emitted" means non-blank visible text reached the screen; hidden <think> output and
            // whitespace don't count, so such an attempt can still be retried. Leading whitespace is dropped.
            var emitted = false
            val think = ThinkFilter()
            suspend fun show(text: String) {
                if (text.isBlank() && !emitted) return
                if (text.isEmpty()) return
                emitted = true
                emit(TurnEvent.TextDelta(text))
            }
            val error = try {
                slot.generate(LlmRequest(system = system, history = turns, user = input, maxTokens = maxTokens))
                    .collect { chunk -> show(think.feed(chunk)) }
                show(think.flush())
                null
            } catch (e: LlmError) {
                e
            }
            if (error == null) {
                if (emitted) return@flow emit(TurnEvent.Done)
                // Nothing visible (empty, whitespace or think-only): retry once, then say so, never an empty card.
                if (!retriedEmpty) {
                    retriedEmpty = true
                    continue
                }
                emit(TurnEvent.TextDelta(NO_ANSWER))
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
                    return@flow emitAll(unavailable(input, history, error))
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

    /** Drops the oldest turns until the prompt fits; null when even the bare input doesn't. */
    private fun fit(system: String, turns: List<LlmTurn>, input: String): List<LlmTurn>? {
        fun fits(h: List<LlmTurn>) =
            LlmRequest(system = system, history = h, user = input, maxTokens = maxTokens).estimatedPromptTokens() +
                maxTokens <= contextTokens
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
        const val MAX_REPLY_TOKENS = 512
        const val LOADING = "Loading the phone brain…"
        const val DOWNLOAD_MESSAGE = "Download the phone brain in Settings → Phone brain"
        const val LOAD_FAILED = "The phone brain couldn't start. Try again."
        const val OUT_OF_MEMORY = "Not enough memory for the phone brain. Close some apps and try again."
        const val GENERATION_FAILED = "The phone brain stopped unexpectedly. Try again."
        const val TOO_LONG = "That message is too long for the phone brain. Try a shorter one."
        const val TOO_LONG_CHAT = "This chat is too long for the phone brain. Start a new chat."
        const val CUT_SHORT = "…"
        const val NO_ANSWER = "I don't have an answer for that."

        /** Status and error texts that can end up in chat history but were never the model's answer. */
        private val NOT_MODEL_OUTPUT = setOf(
            LOADING, DOWNLOAD_MESSAGE, LOAD_FAILED, OUT_OF_MEMORY, GENERATION_FAILED, TOO_LONG, TOO_LONG_CHAT,
            AgentEngine.PHONE_FAILED, AgentEngine.STOPPED, "Thinking…", "Asking Gemini…", "Asking Claude…",
        )
    }
}

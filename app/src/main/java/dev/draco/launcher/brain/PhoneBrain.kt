package dev.draco.launcher.brain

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
        while (true) {
            if (reloading || slot.state.value !is SlotState.Ready) emit(TurnEvent.Status(LOADING))
            var emitted = false
            val error = try {
                slot.generate(LlmRequest(system = system, history = turns, user = input, maxTokens = maxTokens))
                    .collect { chunk ->
                        emitted = true
                        emit(TurnEvent.TextDelta(chunk))
                    }
                null
            } catch (e: LlmError) {
                e
            }
            when {
                error == null -> return@flow emit(TurnEvent.Done)
                // Text is on screen: keep it. A full context mid-answer just ends the answer.
                emitted -> return@flow emit(
                    if (error is LlmError.ContextOverflow) TurnEvent.Done else TurnEvent.Failed(GENERATION_FAILED, retryable = true),
                )
                error is LlmError.ContextOverflow -> {
                    if (trimmed || turns.isEmpty()) {
                        return@flow emit(TurnEvent.Failed(if (turns.isEmpty()) TOO_LONG else TOO_LONG_CHAT, retryable = false))
                    }
                    trimmed = true
                    turns = turns.takeLast(turns.size / 2)
                }
                error is LlmError.GenerationFailed -> {
                    if (reloading) return@flow emit(TurnEvent.Failed(GENERATION_FAILED, retryable = true))
                    reloading = true
                    slot.requestReload()
                }
                else -> return@flow emitAll(unavailable(input, history, error))
            }
        }
    }

    /** The newest [HISTORY_TURNS] non-blank turns, as model turns. */
    private fun window(history: List<ChatTurn>): List<LlmTurn> =
        history.takeLast(HISTORY_TURNS)
            .filter { it.text.isNotBlank() }
            .map { LlmTurn(if (it.fromUser) LlmRole.USER else LlmRole.MODEL, it.text) }

    /** Drops the oldest turns until the prompt fits; null when even the bare input doesn't. */
    private fun fit(system: String, turns: List<LlmTurn>, input: String): List<LlmTurn>? {
        fun fits(h: List<LlmTurn>) =
            LlmRequest(system = system, history = h, user = input, maxTokens = maxTokens).estimatedPromptTokens() +
                maxTokens <= contextTokens
        var h = turns
        while (h.isNotEmpty() && !fits(h)) h = h.drop(1)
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
                is LlmError.OutOfMemory -> TurnEvent.Failed(OUT_OF_MEMORY, retryable = true)
                is LlmError.LoadFailed -> TurnEvent.Failed(LOAD_FAILED, retryable = true)
                else -> TurnEvent.Failed(DOWNLOAD_MESSAGE, retryable = false, action = TurnAction.OPEN_PHONE_BRAIN_SETTINGS)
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
    }
}

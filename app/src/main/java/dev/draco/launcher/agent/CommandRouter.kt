package dev.draco.launcher.agent

import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

sealed interface AgentOutcome {
    data class Actions(val calls: List<ToolCall>, val source: Source) : AgentOutcome
    data class Answer(val text: String, val source: Source, val canAskCloud: Boolean) : AgentOutcome
    data class Failure(val message: String) : AgentOutcome
}

interface AgentRouter {
    suspend fun route(
        input: String,
        history: List<ChatTurn> = emptyList(),
        onProgress: (Source) -> Unit = {},
    ): AgentOutcome

    suspend fun askCloud(
        input: String,
        history: List<ChatTurn> = emptyList(),
        onProgress: (Source) -> Unit = {},
    ): AgentOutcome
}

class CommandRouter(
    private val parser: LocalParser,
    private val registry: ToolRegistry,
    private val nano: NanoModel?,
    private val cloud: suspend () -> ModelBackend?,
    private val clock: () -> LocalDateTime,
    private val nanoTimeoutMs: Long = 8_000,
    private val cloudTimeoutMs: Long = 15_000,
    private val termuxTimeoutMs: Long = 60_000,
    private val bypassNano: suspend () -> Boolean = { false },
) : AgentRouter {
    override suspend fun route(
        input: String,
        history: List<ChatTurn>,
        onProgress: (Source) -> Unit,
    ): AgentOutcome {
        parser.parse(input, clock())?.let { return AgentOutcome.Actions(it, Source.LOCAL) }

        val recent = history.takeLast(HISTORY_LIMIT)
        val backend = resolveCloud()
        if (backend != null && safeBypassNano()) {
            return viaCloud(backend, input, recent, onProgress, detailedErrors = true)
                ?: AgentOutcome.Failure("I couldn't do that.")
        }
        if (nano != null && nanoStatus(nano) == NanoStatus.AVAILABLE) {
            for (attempt in 1..2) {
                onProgress(Source.NANO)
                val reply = attempt(nano, input, recent, nanoTimeoutMs) ?: break // timeout: no retry
                when (val r = checked(reply)) {
                    is ModelReply.Calls -> return AgentOutcome.Actions(r.calls, Source.NANO)
                    is ModelReply.Answer ->
                        return AgentOutcome.Answer(r.text, Source.NANO, canAskCloud = backend != null)
                    is ModelReply.Invalid -> Unit
                }
            }
        }
        return viaCloud(backend, input, recent, onProgress) ?: AgentOutcome.Failure("I couldn't do that.")
    }

    override suspend fun askCloud(
        input: String,
        history: List<ChatTurn>,
        onProgress: (Source) -> Unit,
    ): AgentOutcome {
        val backend = resolveCloud() ?: return AgentOutcome.Failure("No cloud AI is set up.")
        return viaCloud(backend, input, history.takeLast(HISTORY_LIMIT), onProgress)
            ?: AgentOutcome.Failure("I couldn't do that.")
    }

    private suspend fun resolveCloud(): ModelBackend? =
        try {
            cloud()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } catch (e: LinkageError) {
            null
        }

    private suspend fun nanoStatus(nano: NanoModel): NanoStatus =
        try {
            nano.status()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NanoStatus.UNAVAILABLE
        } catch (e: LinkageError) {
            NanoStatus.UNAVAILABLE
        }

    private suspend fun safeBypassNano(): Boolean =
        try {
            bypassNano()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        } catch (e: LinkageError) {
            false
        }

    private suspend fun viaCloud(
        backend: ModelBackend?,
        input: String,
        history: List<ChatTurn>,
        onProgress: (Source) -> Unit,
        detailedErrors: Boolean = false,
    ): AgentOutcome? {
        if (backend == null) return null
        onProgress(backend.source)
        val timeout = if (backend.source == Source.TERMUX_AGY) termuxTimeoutMs else cloudTimeoutMs
        val reply = attempt(backend, input, history, timeout)
            ?: return if (detailedErrors && backend.source == Source.TERMUX_AGY) {
                AgentOutcome.Failure("Antigravity (Termux) timed out.")
            } else null
        return when (val r = checked(reply)) {
            is ModelReply.Calls -> AgentOutcome.Actions(r.calls, backend.source)
            is ModelReply.Answer -> AgentOutcome.Answer(r.text, backend.source, canAskCloud = false)
            is ModelReply.Invalid -> if (detailedErrors && backend.source == Source.TERMUX_AGY) {
                AgentOutcome.Failure("Antigravity (Termux): ${r.reason}")
            } else null
        }
    }

    /** Null means timeout. Exceptions other than cancellation become Invalid. */
    private suspend fun attempt(
        backend: ModelBackend,
        input: String,
        history: List<ChatTurn>,
        timeoutMs: Long,
    ): ModelReply? =
        try {
            withTimeoutOrNull(timeoutMs) { backend.complete(input, clock(), history) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ModelReply.Invalid(e.message ?: e.javaClass.simpleName)
        } catch (e: LinkageError) {
            ModelReply.Invalid(e.message ?: e.javaClass.simpleName)
        }

    /** Drops blank optional args, validates every call, and normalizes. Any bad call makes the reply Invalid. */
    private fun checked(reply: ModelReply): ModelReply {
        if (reply !is ModelReply.Calls) return reply
        if (reply.calls.isEmpty()) return ModelReply.Invalid("No tool calls")
        val cleaned = reply.calls.map(::dropBlankOptionals)
        cleaned.forEach { registry.validate(it)?.let { reason -> return ModelReply.Invalid(reason) } }
        return ModelReply.Calls(cleaned.map(registry::normalize))
    }

    private fun dropBlankOptionals(call: ToolCall): ToolCall {
        val spec = registry.spec(call.tool) ?: return call
        val optional = spec.params.filter { !it.required }.map { it.name }.toSet()
        return call.copy(args = call.args.filterNot { (k, v) -> k in optional && v.isBlank() })
    }

    private companion object {
        const val HISTORY_LIMIT = 6
    }
}

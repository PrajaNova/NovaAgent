package com.prajanova.agent.core

import java.io.File
import java.util.Locale
import kotlinx.coroutines.CopyableThrowable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile

/**
 * The owner's model settings (Settings → Phone brain). [contextTokens] and [cpu] apply when the model loads;
 * [temperature] and [thinkingTokens] per reply. Thinking is hidden and costs about 1 s per 27 tokens on the S22 Ultra.
 */
data class LlmOptions(
    val contextTokens: Int = DEFAULT_CONTEXT_TOKENS,
    val cpu: Boolean = false,
    val temperature: Double = LlmRequest.DEFAULT_TEMPERATURE,
    val thinkingTokens: Int = 0,
) {
    /** These options within what the model ([maxContext], null when unknown) and the window can take. */
    fun fitting(maxContext: Int?): LlmOptions {
        val context = minOf(contextTokens, maxContext ?: Int.MAX_VALUE)
        return copy(contextTokens = context, thinkingTokens = minOf(thinkingTokens, maxThinking(context)))
    }

    companion object {
        const val MIN_CONTEXT_TOKENS = 1_024
        const val DEFAULT_MAX_CONTEXT_TOKENS = 16_384
        const val MAX_CONTEXT_TOKENS = 32_768
        /** Measured 2026-12-16 on the S22 Ultra with Gemma 4 E2B: 3.6 GB PSS, against 2.9 GB at 2,048. */
        const val DEFAULT_CONTEXT_TOKENS = 8_192
        const val DEFAULT_THINKING_TOKENS = 256
        const val MAX_TEMPERATURE = 1.5

        /** Extra memory per context token, from the same measurement (linear from 2,048 to 32,768). */
        const val BYTES_PER_CONTEXT_TOKEN = 132_000L

        /** Upper bound for context length, capped at [MAX_CONTEXT_TOKENS]. */
        fun maxContext(modelMax: Int?): Int = minOf(modelMax ?: DEFAULT_MAX_CONTEXT_TOKENS, MAX_CONTEXT_TOKENS)

        /** Leaves most of a small window for the prompt. */
        fun maxThinking(contextTokens: Int): Int = contextTokens / 8
    }
}

/** Parses a user-entered token count such as `"8192"`, `"8,192"`, or `"8k"`; returns null if invalid. */
fun parseTokenInput(text: String): Int? {
    val clean = text.trim().replace(",", "")
    if (clean.isEmpty()) return null
    val (numPart, multiplier) = if (clean.endsWith("k", ignoreCase = true)) {
        clean.dropLast(1).trim() to 1_024L
    } else {
        clean to 1L
    }
    if (numPart.isEmpty() || !numPart.all { it.isDigit() }) return null
    val value = numPart.toLongOrNull()?.let { it * multiplier } ?: return null
    return value.takeIf { it <= Int.MAX_VALUE }?.toInt()
}

/** Who said a turn in [LlmRequest.history]. */
enum class LlmRole { USER, MODEL }

/** [tool] is set on a USER turn that carries the result of that tool (sent to the engine as a tool response). */
data class LlmTurn(val role: LlmRole, val text: String, val tool: String? = null)

/**
 * One generation, shaped like LiteRT-LM's Conversation API: the runtime renders the model's own chat
 * template (Qwen3 ChatML), so callers pass structured turns, never a pre-templated prompt string.
 * - [system] → `ConversationConfig.systemInstruction` (with the tool schema when tools are offered).
 * - [history] → `ConversationConfig.initialMessages` (prior user/model turns, oldest first).
 * - [user] → the message sent; the reply streams back.
 * - [maxTokens] → `maxOutputToken`; [stop] is applied by the wrapper (LiteRT-LM has no stop strings).
 * - [temperature] 0 means greedy; otherwise Qwen3's non-thinking sampling (top-k 20, top-p 0.8).
 */
data class LlmRequest(
    val system: String? = null,
    val history: List<LlmTurn> = emptyList(),
    val user: String,
    val maxTokens: Int = DEFAULT_MAX_TOKENS,
    val stop: List<String> = emptyList(),
    val temperature: Double = DEFAULT_TEMPERATURE,
    /** Offered to the model through the engine, which renders them with the model's own chat template. */
    val tools: List<com.prajanova.agent.core.ToolSpec> = emptyList(),
    /** When set, [user] is the result of this tool, sent as a tool response rather than a user message. */
    val userTool: String? = null,
    /** Image files shown to the model with [user] (needs a vision-capable model; see [LlmError.NoVision]). */
    val images: List<String> = emptyList(),
    /** Hidden reasoning allowed before the reply, on top of [maxTokens]; 0 turns thinking off. */
    val thinkingTokens: Int = 0,
) {
    companion object {
        const val DEFAULT_MAX_TOKENS = 512
        const val DEFAULT_TEMPERATURE = 0.7
    }

    /** Half a character (text cut inside an emoji or fancy letter) makes the native engine abort the whole app. */
    internal fun wellFormed() = copy(
        system = system?.wellFormed(),
        history = history.map { it.copy(text = it.text.wellFormed()) },
        user = user.wellFormed(),
    )
}

private val HALF_CHARACTER = Regex("\\p{Cs}")

internal fun String.wellFormed(): String = replace(HALF_CHARACTER, "\uFFFD")

/** An on-device language model runtime. One instance holds at most one loaded model. */
interface LocalLlm {
    val loaded: Boolean

    /** The backend in use ("GPU", "CPU"), or "none" when not loaded. */
    val backend: String

    /** True when the loaded engine can accept images. */
    val sees: Boolean get() = false

    /** Loads [file] (no-op when already loaded). Throws [LlmError]. Native work runs off the caller's thread. */
    suspend fun load(file: File, vision: Boolean = false)

    /**
     * Streams the reply as text chunks. Cold: nothing runs until collected. Cancelling the collector
     * (or the stream ending at a stop string) stops native generation. Throws if not loaded.
     */
    fun generate(request: LlmRequest): Flow<String>

    /**
     * True when the loaded model must be unloaded and reloaded before the next use (e.g. a cancelled
     * generation that native never stopped).
     */
    val needsReload: Boolean get() = false

    /** Frees the model. Callers must not unload while a generation is being collected. */
    fun unload()

    /** Waits for any pending asynchronous [unload] to finish freeing native memory. */
    suspend fun awaitClosed() {}
}

/**
 * Typed failures surfaced to the brain/UI ("Download the phone brain", etc.). Opts out of
 * coroutine stack-trace recovery so callers always get the original instance with its real cause.
 */
@OptIn(ExperimentalCoroutinesApi::class)
sealed class LlmError(message: String, cause: Throwable? = null) :
    Exception(message, cause), CopyableThrowable<LlmError> {
    override fun createCopy(): LlmError? = null

    class NotDownloaded : LlmError("The phone brain model is not downloaded")

    class LoadFailed(val backend: String, cause: Throwable) :
        LlmError("Phone brain failed to load on $backend: ${cause.message}", cause)

    /** [MemoryGate] refused the load: [freeBytes] available, [needBytes] wanted (reserve included). */
    class NotEnoughMemory(val modelName: String, val needBytes: Long, val freeBytes: Long) :
        LlmError(notEnoughMemoryMessage(modelName, needBytes, freeBytes))

    class OutOfMemory(cause: Throwable?) : LlmError("Not enough memory to load the phone brain", cause)

    /** The prompt plus the reply budget doesn't fit the model's context window (estimated or native). */
    class ContextOverflow(val neededTokens: Int?, val limit: Int?, cause: Throwable? = null) :
        LlmError("Conversation too long for the phone brain (needs ~$neededTokens of $limit tokens)", cause)

    /** The request has a picture, but the loaded model can't see: no vision part, or not on the GPU. */
    class NoVision : LlmError("This model can't look at pictures")

    /** The runtime failed while generating (native error mid-stream or conversation setup). */
    /** The engine couldn't parse the model's tool call; [raw] is the model's own text. */
    class ToolCallParse(val raw: String, cause: Throwable) : LlmError("Phone brain wrote a tool call it could not read", cause)

    class GenerationFailed(cause: Throwable) : LlmError("Phone brain failed while answering: ${cause.message}", cause)
}

/**
 * Rough prompt size in tokens, per script: Latin text (≤ U+024F: English, Hinglish, digits, ASCII
 * punctuation) averages ~3.5 characters per token in Qwen3's tokenizer, while Devanagari and other
 * non-Latin scripts get close to one token per code point, and so does every digit. Plus a few template tokens per message.
 * A line containing JSON (`{"`: tool schema lines, tool calls) counts its Latin text at ~2.5 characters
 * per token, since quotes, braces and short keys tokenize densely.
 * ponytail: 2.5 is a planning figure, not measured (no Qwen3 tokenizer off-device; LiteRT-LM 0.20.1 only
 * exposes `Conversation.getTokenCount()` on the phone). Re-measure on the S22 in Task 7.
 */
fun LlmRequest.estimatedPromptTokens(): Int {
    var latin = 0
    var json = 0
    var other = 0
    fun count(text: String) {
        for ((n, line) in text.lineSequence().withIndex()) {
            var l = if (n == 0) 0 else 1 // the newline before it
            var i = 0
            while (i < line.length) {
                val cp = line.codePointAt(i)
                if (cp <= LATIN_MAX_CODE_POINT && cp !in DIGITS) l++ else other++
                i += Character.charCount(cp)
            }
            if (line.contains("{\"")) json += l else latin += l
        }
    }
    system?.let(::count)
    history.forEach { count(it.text) }
    count(user)
    tools.forEach { count(CoreHolder.toOpenApiJson(it)) }
    val messages = history.size + 1 + if (system != null) 1 else 0
    // ceil(latin / 3.5) and ceil(json / 2.5) in integers.
    return (latin * 2 + 6) / 7 + (json * 2 + 4) / 5 + other + messages * TEMPLATE_TOKENS_PER_MESSAGE + images.size * TOKENS_PER_IMAGE
}

/** End of Latin Extended-B; anything above (Devanagari U+0900…, CJK, emoji) counts ~1 token per code point. */
private const val LATIN_MAX_CODE_POINT = 0x024F
private val DIGITS = '0'.code..'9'.code
private const val TEMPLATE_TOKENS_PER_MESSAGE = 4

/** What Gemma 4 spends on a picture by default. */
private const val TOKENS_PER_IMAGE = 280

/** Maps a runtime throwable to a typed [LlmError]; LiteRT-LM reports a full context window by message. */
internal fun Throwable.toGenerationError(): LlmError {
    if (this is LlmError) return this
    val msg = message.orEmpty()
    if (msg.contains("Failed to parse tool calls", ignoreCase = true)) {
        return LlmError.ToolCallParse(msg.substringAfter("full response:", msg).substringBefore("\nerror:").trim(), this)
    }
    return if (CONTEXT_FULL_MARKERS.any { msg.contains(it, ignoreCase = true) }) {
        LlmError.ContextOverflow(neededTokens = null, limit = null, cause = this)
    } else {
        LlmError.GenerationFailed(this)
    }
}

/** Substrings of LiteRT-LM 0.20.1's native context errors (from liblitertlm_jni.so). */
private val CONTEXT_FULL_MARKERS = listOf("context window", "exceeds cache capacity", "input token ids are too long")

private fun notEnoughMemoryMessage(modelName: String, needBytes: Long, freeBytes: Long): String {
    fun gb(bytes: Long) = String.format(Locale.US, "%.1f", bytes / 1_000_000_000.0)
    return "Not enough free memory for $modelName (needs about ${gb(needBytes)} GB, ${gb(freeBytes)} GB free)"
}

/**
 * Ends the stream at the earliest of [stop] (the stop string itself is dropped). Text that could be the
 * start of a stop string is held back until disambiguated, so no partial stop string leaks out. Stopping
 * cancels the upstream, which stops native generation.
 */
fun Flow<String>.stopAt(stop: List<String>): Flow<String> {
    val stops = stop.filter { it.isNotEmpty() }
    if (stops.isEmpty()) return this
    val hold = stops.maxOf { it.length } - 1
    val upstream = this
    return flow {
        val buf = StringBuilder()
        var stopped = false
        emitAll(
            upstream.transformWhile { chunk ->
                buf.append(chunk)
                val at = stops.mapNotNull { s -> buf.indexOf(s).takeIf { it >= 0 } }.minOrNull()
                if (at != null) {
                    if (at > 0) emit(buf.substring(0, at))
                    buf.setLength(0)
                    stopped = true
                    false
                } else {
                    val safe = buf.length - hold
                    if (safe > 0) {
                        emit(buf.substring(0, safe))
                        buf.delete(0, safe)
                    }
                    true
                }
            },
        )
        if (!stopped && buf.isNotEmpty()) emit(buf.toString())
    }
}

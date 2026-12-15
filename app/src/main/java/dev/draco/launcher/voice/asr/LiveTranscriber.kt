package dev.draco.launcher.voice.asr

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Produces live partial text by re-decoding the tail of the rolling utterance audio, then a final
 * decode via [finish]. Call [onAudio], [onSpeechEnding] and [finish] from one coroutine.
 *
 * - Throttle: the next partial may start max([minIntervalMs], 1.5 x last decode duration) after the
 *   previous partial finished, so slow devices never decode back to back.
 * - Partials decode only the last [PARTIAL_WINDOW_SECONDS] s; the final decode keeps the last
 *   [FINAL_CAP_SECONDS] s (Whisper has a 30 s window; the detector caps utterances at 15 s, so
 *   in practice the final cap never truncates).
 * - Native decodes can't be cancelled, so [onSpeechEnding] stops new partials and [finish] reuses
 *   a completed or in-flight decode that covers the same samples instead of decoding again.
 */
class LiveTranscriber(
    private val stt: SpeechToText,
    private val scope: CoroutineScope,
    private val minIntervalMs: Long = 700,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val _partial = MutableStateFlow("")
    val partial: StateFlow<String> = _partial.asStateFlow()

    private var job: Job? = null
    private var inFlightSize = -1
    private var nextAllowedMs = Long.MIN_VALUE
    private var finished = false
    private var ending = false
    private var lastDecodedSize = -1
    private var lastDecodedText = ""
    private var lastDecodedLanguage = ""

    /** [all] is the whole utterance so far; it is copied before decoding. */
    fun onAudio(all: FloatArray) {
        if (finished || ending || all.isEmpty()) return
        if (job?.isActive == true) return
        val now = clockMs()
        if (nextAllowedMs != Long.MIN_VALUE && now < nextAllowedMs) return
        val size = all.size
        val snapshot = all.copyOfRange((size - PARTIAL_WINDOW_SAMPLES).coerceAtLeast(0), size)
        inFlightSize = size
        job = scope.launch {
            val started = clockMs()
            try {
                val t = stt.transcribe(snapshot)
                val done = clockMs()
                nextAllowedMs = done + maxOf(minIntervalMs, ((done - started) * 3) / 2)
                lastDecodedSize = size
                lastDecodedText = t.text
                lastDecodedLanguage = t.language
                if (isActive) _partial.value = t.text
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Partials are best-effort; the final decode reports real failures.
                nextAllowedMs = clockMs() + minIntervalMs
            }
        }
    }

    /** End-of-speech hangover started: schedule no further partials. */
    fun onSpeechEnding() {
        ending = true
    }

    /** Returns the final transcript (blank becomes empty), avoiding redundant decodes when possible. */
    suspend fun finish(all: FloatArray): Transcript {
        finished = true
        val running = job
        if (running?.isActive == true) {
            if (inFlightSize == all.size) running.join() else running.cancelAndJoin()
        }
        job = null
        val result = if (lastDecodedSize == all.size && all.isNotEmpty()) {
            Transcript(lastDecodedText, lastDecodedLanguage)
        } else {
            val capped = all.copyOfRange((all.size - FINAL_CAP_SAMPLES).coerceAtLeast(0), all.size)
            stt.transcribe(capped)
        }
        _partial.value = ""
        val text = result.text.trim()
        return if (text.isEmpty()) Transcript("") else Transcript(text, result.language)
    }

    /** Prepares for a new utterance. */
    fun reset() {
        job?.cancel()
        job = null
        finished = false
        ending = false
        nextAllowedMs = Long.MIN_VALUE
        lastDecodedSize = -1
        lastDecodedText = ""
        lastDecodedLanguage = ""
        _partial.value = ""
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val PARTIAL_WINDOW_SECONDS = 12
        const val FINAL_CAP_SECONDS = 28
        private const val PARTIAL_WINDOW_SAMPLES = PARTIAL_WINDOW_SECONDS * SAMPLE_RATE
        private const val FINAL_CAP_SAMPLES = FINAL_CAP_SECONDS * SAMPLE_RATE
    }
}

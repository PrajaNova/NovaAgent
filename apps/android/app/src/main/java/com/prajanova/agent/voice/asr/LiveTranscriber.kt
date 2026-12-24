package com.prajanova.agent.voice.asr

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
    /** False: no passes while the user talks, only the final one in [finish]. */
    private val partials: Boolean = true,
) {
    private val _partial = MutableStateFlow("")
    val partial: StateFlow<String> = _partial.asStateFlow()

    // The caller drives onAudio/onSpeechEnding/finish/reset from one coroutine, while partial jobs
    // run on [scope] (possibly another thread). Fields shared with jobs are @Volatile and every job
    // write happens under [stateLock] after checking [generation].
    private val stateLock = Any()
    @Volatile private var generation = 0
    @Volatile private var job: Job? = null
    @Volatile private var inFlightSize = -1
    @Volatile private var nextAllowedMs = Long.MIN_VALUE
    @Volatile private var finished = false
    @Volatile private var ending = false
    @Volatile private var lastDecodedSize = -1
    @Volatile private var lastDecodedText = ""
    @Volatile private var lastDecodedLanguage = ""

    /** [all] is the whole utterance so far; it is copied before decoding. */
    fun onAudio(all: FloatArray) {
        if (finished || ending || all.isEmpty()) return
        if (job?.isActive == true) return
        val now = clockMs()
        if (nextAllowedMs != Long.MIN_VALUE && now < nextAllowedMs) return
        val size = all.size
        val gen = generation
        val snapshot = all.copyOfRange((size - PARTIAL_WINDOW_SAMPLES).coerceAtLeast(0), size)
        inFlightSize = size
        job = scope.launch {
            val started = clockMs()
            try {
                val t = stt.transcribe(snapshot)
                val done = clockMs()
                synchronized(stateLock) {
                    if (gen != generation) return@launch // stale: utterance was reset or finished
                    nextAllowedMs = done + maxOf(minIntervalMs, ((done - started) * 3) / 2)
                    // Only a decode of the FULL buffer may be reused as the final transcript.
                    if (size <= PARTIAL_WINDOW_SAMPLES) {
                        lastDecodedSize = size
                        lastDecodedText = t.text
                        lastDecodedLanguage = t.language
                    }
                    if (isActive) _partial.value = t.text
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Partials are best-effort; the final decode reports real failures.
                synchronized(stateLock) {
                    if (gen == generation) nextAllowedMs = clockMs() + minIntervalMs
                }
            }
        }
    }

    /** True when [onAudio] would immediately schedule a new partial decode. */
    fun canSchedulePartial(): Boolean {
        if (!partials || finished || ending) return false
        if (job?.isActive == true) return false
        val next = nextAllowedMs
        return next == Long.MIN_VALUE || clockMs() >= next
    }

    /** Sample count covered by the active or completed partial if it can be reused by [finish]. */
    val reusablePartialSamples: Int
        get() = synchronized(stateLock) {
            when {
                job?.isActive == true && inFlightSize in 1..PARTIAL_WINDOW_SAMPLES -> inFlightSize
                lastDecodedSize > 0 -> lastDecodedSize
                else -> 0
            }
        }

    /** End-of-speech hangover started: schedule no further partials. */
    fun onSpeechEnding() {
        ending = true
    }

    /** Speech resumed during hangover: allow partial scheduling again. */
    fun onSpeechResumed() {
        if (!finished) ending = false
    }

    /** Returns the final transcript (blank becomes empty), avoiding redundant decodes when possible. */
    suspend fun finish(all: FloatArray): Transcript {
        finished = true
        val running = job
        if (running?.isActive == true) {
            if (inFlightSize == all.size) running.join() else running.cancelAndJoin()
        }
        job = null
        synchronized(stateLock) { generation++ } // any still-running native decode is now stale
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
        synchronized(stateLock) {
            generation++
            finished = false
            ending = false
            nextAllowedMs = Long.MIN_VALUE
            lastDecodedSize = -1
            lastDecodedText = ""
            lastDecodedLanguage = ""
            _partial.value = ""
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val PARTIAL_WINDOW_SECONDS = 12
        const val FINAL_CAP_SECONDS = 28
        private const val PARTIAL_WINDOW_SAMPLES = PARTIAL_WINDOW_SECONDS * SAMPLE_RATE
        private const val FINAL_CAP_SAMPLES = FINAL_CAP_SECONDS * SAMPLE_RATE
    }
}

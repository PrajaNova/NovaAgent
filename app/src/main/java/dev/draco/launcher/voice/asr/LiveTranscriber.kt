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
 * Produces live partial text by re-decoding the rolling utterance audio at most every
 * [minIntervalMs], then a final decode via [finish]. Call [onAudio] and [finish] from one coroutine.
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
    private var lastStartMs = Long.MIN_VALUE
    private var finished = false

    /** [all] is the whole utterance so far; it is copied before decoding. */
    fun onAudio(all: FloatArray) {
        if (finished || all.isEmpty()) return
        if (job?.isActive == true) return
        val now = clockMs()
        if (lastStartMs != Long.MIN_VALUE && now - lastStartMs < minIntervalMs) return
        lastStartMs = now
        val snapshot = all.copyOf()
        job = scope.launch {
            try {
                val text = stt.transcribe(snapshot).text
                if (isActive) _partial.value = text
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Partials are best-effort; the final decode reports real failures.
            }
        }
    }

    /** Cancels any in-flight partial and returns the final transcript (blank becomes empty). */
    suspend fun finish(all: FloatArray): Transcript {
        finished = true
        job?.cancelAndJoin()
        job = null
        val t = stt.transcribe(all)
        val text = t.text.trim()
        return if (text.isEmpty()) Transcript("") else Transcript(text, t.language)
    }

    /** Prepares for a new utterance. */
    fun reset() {
        job?.cancel()
        job = null
        finished = false
        lastStartMs = Long.MIN_VALUE
        _partial.value = ""
    }
}

package com.prajanova.agent.voice.vad

import kotlin.math.ceil
import kotlin.math.sqrt
import com.prajanova.agent.voice.audio.MicCapture

/** Frame-level speech detector backend used by [SpeechDetector]. */
interface VadEngine {
    /** Returns `true` when [samples] contains speech. */
    fun accept(samples: FloatArray): Boolean

    /** Clears any internal detector state between utterances. */
    fun reset()
}

/** Events emitted by [SpeechDetector.feed]. */
sealed interface DetectorEvent {
    data object SpeechStart : DetectorEvent

    /** Emitted once when end-of-speech silence hangover begins after speech. */
    data object SpeechEnding : DetectorEvent

    /** Emitted when speech resumes during end-of-speech hangover. */
    data object SpeechResumed : DetectorEvent

    data class SpeechEnd(val audio: FloatArray) : DetectorEvent {
        override fun equals(other: Any?): Boolean =
            this === other || (other is SpeechEnd && audio.contentEquals(other.audio))

        override fun hashCode(): Int = audio.contentHashCode()
    }

    data class Level(val rms: Float) : DetectorEvent
}

/**
 * Segments a stream of fixed-duration audio frames into speech utterances with onset hysteresis,
 * pre-roll retention, end-of-speech silence detection, and a hard maximum utterance cap.
 * Not thread-safe: feed it from one coroutine/thread (the [MicCapture] collector, not its audio thread).
 */
class SpeechDetector(
    private val vad: VadEngine,
    private val frameMs: Int = 32,
    private val startMs: Int = 96,
    private val endSilenceMs: Int = 700,
    private val maxUtteranceMs: Int = 15_000,
    private val preRollMs: Int = 300,
) {
    init {
        require(frameMs > 0) { "frameMs must be positive" }
        require(startMs > 0) { "startMs must be positive" }
        require(endSilenceMs > 0) { "endSilenceMs must be positive" }
        require(maxUtteranceMs > 0) { "maxUtteranceMs must be positive" }
        require(preRollMs >= 0) { "preRollMs must be non-negative" }
    }

    private val startFrames = ceil(startMs.toDouble() / frameMs).toInt().coerceAtLeast(1)
    private val endSilenceFrames = ceil(endSilenceMs.toDouble() / frameMs).toInt().coerceAtLeast(1)
    private val maxUtteranceFrames = ceil(maxUtteranceMs.toDouble() / frameMs).toInt().coerceAtLeast(1)
    private val preRollFrames = ceil(preRollMs.toDouble() / frameMs).toInt().coerceAtLeast(0)

    private val preRoll = ArrayDeque<FloatArray>()
    private val candidate = ArrayList<FloatArray>()
    private val utterance = ArrayList<FloatArray>()

    private var inSpeech = false
    private var activeFrames = 0
    private var silenceFrames = 0
    private var speechSamples = 0
    private var startLeadMs = 0L

    /** Samples accumulated in the active utterance up to the most recent speech frame (excluding trailing silence). */
    val currentSpeechSamples: Int get() = speechSamples

    /** Duration in ms of onset + pre-roll frames captured when the current utterance started. */
    val speechStartLeadMs: Long get() = startLeadMs

    /** True while inside an utterance and counting end-of-speech silence hangover frames. */
    val isInHangover: Boolean get() = inSpeech && silenceFrames > 0

    /** Copy of all audio frames accumulated in the active utterance so far, or empty if idle. */
    fun currentAudio(): FloatArray = if (inSpeech) flatten(utterance) else FloatArray(0)

    /**
     * Processes one frame and returns its events: always a [DetectorEvent.Level] first (so a UI meter
     * moves on every frame), followed by [DetectorEvent.SpeechStart], [DetectorEvent.SpeechEnding]
     * or [DetectorEvent.SpeechEnd] when this frame crosses a boundary. The detector keeps a reference
     * to [samples] (no copy), so the caller must not reuse or mutate the array after feeding it;
     * [MicCapture] allocates a fresh array per frame.
     */
    fun feed(samples: FloatArray): List<DetectorEvent> {
        if (samples.isEmpty()) return emptyList()
        val level = DetectorEvent.Level(rms(samples))
        val isSpeech = vad.accept(samples)

        if (!inSpeech) {
            if (isSpeech) {
                candidate.add(samples)
                if (candidate.size >= startFrames) {
                    inSpeech = true
                    utterance.addAll(preRoll)
                    utterance.addAll(candidate)
                    activeFrames = candidate.size
                    silenceFrames = 0
                    speechSamples = utterance.sumOf { it.size }
                    startLeadMs = utterance.size * frameMs.toLong()
                    preRoll.clear()
                    candidate.clear()
                    return listOf(level, DetectorEvent.SpeechStart)
                }
            } else {
                if (candidate.isNotEmpty()) {
                    candidate.forEach(::pushPreRoll)
                    candidate.clear()
                }
                pushPreRoll(samples)
            }
            return listOf(level)
        }

        utterance.add(samples)
        activeFrames++
        val wasInHangover = silenceFrames > 0
        if (isSpeech) {
            silenceFrames = 0
            speechSamples = utterance.sumOf { it.size }
        } else {
            silenceFrames++
        }

        if (silenceFrames >= endSilenceFrames || activeFrames >= maxUtteranceFrames) {
            val audio = flatten(utterance)
            reset()
            return listOf(level, DetectorEvent.SpeechEnd(audio))
        }

        if (isSpeech && wasInHangover) {
            return listOf(level, DetectorEvent.SpeechResumed)
        }

        if (!isSpeech && silenceFrames == 1) {
            return listOf(level, DetectorEvent.SpeechEnding)
        }

        return listOf(level)
    }

    fun reset() {
        inSpeech = false
        activeFrames = 0
        silenceFrames = 0
        speechSamples = 0
        startLeadMs = 0L
        preRoll.clear()
        candidate.clear()
        utterance.clear()
        vad.reset()
    }

    private fun pushPreRoll(frame: FloatArray) {
        if (preRollFrames <= 0) return
        while (preRoll.size >= preRollFrames) {
            preRoll.removeFirst()
        }
        preRoll.addLast(frame)
    }

    private fun flatten(frames: List<FloatArray>): FloatArray {
        val total = frames.sumOf { it.size }
        val out = FloatArray(total)
        var offset = 0
        for (chunk in frames) {
            System.arraycopy(chunk, 0, out, offset, chunk.size)
            offset += chunk.size
        }
        return out
    }

    private fun rms(samples: FloatArray): Float {
        var sumSq = 0.0
        for (s in samples) {
            sumSq += s * s
        }
        return sqrt(sumSq / samples.size).toFloat()
    }
}

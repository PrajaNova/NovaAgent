package com.prajanova.agent.voice.wake

import com.prajanova.agent.voice.vad.VadEngine
import kotlin.math.ceil
import kotlin.math.sqrt

/** Counters for measuring how often each stage of [WakeGate] runs. */
data class WakeStats(
    var frames: Long = 0L,
    var loudFrames: Long = 0L,
    var vadFrames: Long = 0L,
    var speechFrames: Long = 0L,
    var segments: Long = 0L,
    var kwsFrames: Long = 0L,
    var peakRms: Float = 0f,
    var floor: Float = 0f,
) {
    /** Returns a copy and clears the per-window counters; [floor] stays. */
    fun snapshotAndReset(): WakeStats = copy().also {
        frames = 0L
        loudFrames = 0L
        vadFrames = 0L
        speechFrames = 0L
        segments = 0L
        kwsFrames = 0L
        peakRms = 0f
    }
}

/**
 * Cheap wake-word cascade: RMS loudness gate against an adapting noise floor, then [VadEngine],
 * then [KeywordEngine] with a pre-roll buffer and hangover. Not thread-safe: feed from one thread.
 */
class WakeGate(
    private val vad: VadEngine,
    private val kws: KeywordEngine,
    private val frameSamples: Int = 512,
    private val preRollMs: Int = 300,
    private val sampleRate: Int = 16_000,
    private val minRms: Float = 0.004f,
    private val floorAdapt: Float = 0.02f,
    private val hangoverFrames: Int = 10,
    private val onSegment: ((FloatArray) -> Unit)? = null,
) : AutoCloseable {
    init {
        require(frameSamples > 0) { "frameSamples must be positive" }
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(preRollMs >= 0) { "preRollMs must be non-negative" }
        require(minRms >= 0f) { "minRms must be non-negative" }
        require(floorAdapt in 0f..1f) { "floorAdapt must be in 0..1" }
        require(hangoverFrames >= 0) { "hangoverFrames must be non-negative" }
    }

    val stats: WakeStats = WakeStats()

    var lastSegmentHit: Boolean = false
        private set

    private val frameMs = frameSamples * 1000.0 / sampleRate
    private val preRollFrames = ceil(preRollMs.toDouble() / frameMs).toInt().coerceAtLeast(0)
    private val preRoll = ArrayDeque<FloatArray>()
    private val segmentBuf: FloatArray? = if (onSegment != null) FloatArray(sampleRate * MAX_SEGMENT_SECONDS) else null
    private var segmentSize = 0

    private var floor = 0f
    private var inSpeech = false
    private var hangover = 0

    /** Processes one frame; returns `true` when the keyword is spotted. */
    fun accept(frame: FloatArray): Boolean {
        if (frame.isEmpty()) return false
        stats.frames++
        pushPreRoll(frame)

        val level = rms(frame)
        if (level > stats.peakRms) stats.peakRms = level
        val loud = level > maxOf(minRms, floor * 3f)
        val isSpeech = if (loud) {
            stats.loudFrames++
            stats.vadFrames++
            vad.accept(frame).also { if (it) stats.speechFrames++ }
        } else {
            false
        }

        if (!inSpeech) {
            if (!isSpeech) {
                floor += floorAdapt * (level - floor)
                stats.floor = floor
                return false
            }
            stats.segments++
            inSpeech = true
            hangover = 0
            val hit = if (preRollFrames > 0) {
                preRoll.any(::feedKws)
            } else {
                feedKws(frame)
            }
            if (hit) {
                resetState(hit = true)
                return true
            }
            return false
        }

        if (feedKws(frame)) {
            resetState(hit = true)
            return true
        }
        if (isSpeech) {
            hangover = 0
        } else {
            hangover++
            if (hangover >= hangoverFrames) {
                val hit = kws.finish()
                resetState(hit = hit)
                return hit
            }
        }
        return false
    }

    private fun feedKws(frame: FloatArray): Boolean {
        stats.kwsFrames++
        recordFrame(frame)
        return kws.accept(frame)
    }

    private fun recordFrame(frame: FloatArray) {
        val buf = segmentBuf ?: return
        val remaining = buf.size - segmentSize
        if (remaining <= 0) return
        val toCopy = frame.size.coerceAtMost(remaining)
        System.arraycopy(frame, 0, buf, segmentSize, toCopy)
        segmentSize += toCopy
    }

    private fun pushPreRoll(frame: FloatArray) {
        if (preRollFrames <= 0) return
        while (preRoll.size >= preRollFrames) {
            preRoll.removeFirst()
        }
        preRoll.addLast(frame)
    }

    fun reset() {
        resetState()
    }

    override fun close() {
        var first: Throwable? = null
        try {
            kws.close()
        } catch (t: Throwable) {
            first = t
        }
        try {
            (vad as? AutoCloseable)?.close()
        } catch (t: Throwable) {
            if (first == null) first = t
        }
        if (first != null) throw first
    }

    private fun resetState(hit: Boolean = false) {
        val segment = segmentBuf?.takeIf { segmentSize > 0 }?.let { buf ->
            buf.copyOf(segmentSize).also { segmentSize = 0 }
        }
        lastSegmentHit = hit
        inSpeech = false
        hangover = 0
        preRoll.clear()
        kws.reset()
        vad.reset()
        if (segment != null) onSegment?.invoke(segment)
    }

    private fun rms(samples: FloatArray): Float {
        var sumSq = 0.0
        for (s in samples) {
            sumSq += s * s
        }
        return sqrt(sumSq / samples.size).toFloat()
    }

    companion object {
        private const val MAX_SEGMENT_SECONDS = 5
    }
}

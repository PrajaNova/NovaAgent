package dev.draco.launcher.voice.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack

/**
 * Where synthesized PCM goes. [write], [drain] are called from one dedicated audio thread; [begin], [stop]
 * and [release] from any thread. Lifecycle: [begin] starts a session, [write] adds audio, [drain] waits for it
 * to finish playing, [stop] cuts it. After [stop], writes are dropped until the next [begin].
 */
interface AudioSink {
    /** Starts a playback session (requests audio focus, re-arms writes after a [stop]). */
    fun begin()

    /** Blocks until [samples] (mono float PCM) are queued. Dropped if the session was stopped. */
    fun write(samples: FloatArray, sampleRate: Int)

    /** Blocks until everything written has played (bounded by a deadline) or [stop]; then pauses. */
    fun drain()

    /** Halts playback now and discards queued audio. Safe from any thread. */
    fun stop()

    fun release()
}

/** Seam over [AudioTrack]. */
internal interface PcmTrack {
    fun play()
    fun pause()
    fun flush()
    /** Blocking write; returns samples accepted, or <= 0 on failure. */
    fun write(samples: FloatArray, off: Int, len: Int): Int
    val headPosition: Long
    fun release()
}

/** Seam over audio focus. */
internal interface FocusControl {
    fun request()
    fun abandon()
}

/**
 * [AudioSink] over streaming [AudioTrack]s: float PCM, assistant usage, speech content, transient
 * may-duck audio focus while speaking. When the sample rate changes (Kokoro 24 kHz to the system Hindi
 * voice) the old track is drained to its end, with a deadline, before it is released, so no tail is cut;
 * audio is not resampled.
 */
class AudioTrackSink internal constructor(
    private val factory: (Int) -> PcmTrack,
    private val focus: FocusControl,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) : AudioSink {
    constructor(context: Context) : this(
        { rate -> AndroidTrack(rate) },
        AndroidFocus(context.applicationContext.getSystemService(AudioManager::class.java)),
    )

    private class Cur(val track: PcmTrack, val rate: Int) {
        var written = 0L
        var playing = false
        @Volatile var stale = false
    }

    private val lock = Any()
    private var cur: Cur? = null
    private var stopped = true
    private var epoch = 0
    private var focused = false

    override fun begin() {
        synchronized(lock) {
            epoch++
            stopped = false
            if (!focused) { focused = true; focus.request() }
        }
    }

    override fun write(samples: FloatArray, sampleRate: Int) {
        val e = synchronized(lock) { if (stopped) return; epoch }
        var old = synchronized(lock) { cur?.takeIf { it.stale } }
        if (old != null) {
            old.track.release()
            synchronized(lock) { if (cur === old) cur = null }
        }
        old = synchronized(lock) { cur?.takeIf { it.rate != sampleRate } }
        if (old != null) {
            drainTrack(old, e)
            synchronized(lock) {
                old.track.release()
                if (cur === old) cur = null
            }
        }
        val c = synchronized(lock) {
            if (stopped || epoch != e) return
            val c = cur ?: Cur(factory(sampleRate), sampleRate).also { cur = it }
            if (!c.playing) { c.track.play(); c.playing = true }
            c
        }
        var off = 0
        while (off < samples.size) {
            if (synchronized(lock) { stopped || epoch != e }) return
            val n = c.track.write(samples, off, samples.size - off)
            if (n <= 0) return
            off += n
            synchronized(lock) { c.written += n }
        }
    }

    override fun drain() {
        val (c, e) = synchronized(lock) { cur to epoch }
        if (c != null) drainTrack(c, e)
        synchronized(lock) { releaseFocus() }
    }

    /** Waits until [c] has played everything written (deadline: expected remaining time + 500 ms), then pauses it. */
    private fun drainTrack(c: Cur, e: Int) {
        val (written, remainingFrames) = synchronized(lock) { c.written to (c.written - c.track.headPosition).coerceAtLeast(0) }
        val deadline = nowMs() + remainingFrames * 1000 / c.rate + DRAIN_SLACK_MS
        while (true) {
            if (synchronized(lock) { stopped || epoch != e || c.stale }) return
            if (c.track.headPosition >= written || nowMs() >= deadline) break
            sleeper(POLL_MS)
        }
        synchronized(lock) {
            if (!c.stale) { c.track.pause(); c.playing = false }
        }
    }

    override fun stop() {
        synchronized(lock) {
            stopped = true
            cur?.let {
                try {
                    it.track.pause()
                    it.track.flush()
                } catch (_: IllegalStateException) {
                }
                it.stale = true
                it.playing = false
            }
            releaseFocus()
        }
    }

    override fun release() {
        synchronized(lock) {
            stopped = true
            cur?.track?.release()
            cur = null
            releaseFocus()
        }
    }

    private fun releaseFocus() {
        if (focused) { focused = false; focus.abandon() }
    }

    private companion object {
        const val DRAIN_SLACK_MS = 500L
        const val POLL_MS = 10L
    }
}

private class AndroidTrack(sampleRate: Int) : PcmTrack {
    private val track: AudioTrack
    init {
        val min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(min, sampleRate / 4 * 4))
            .build()
    }

    override fun play() = track.play()
    override fun pause() = track.pause()
    override fun flush() = track.flush()
    override fun write(samples: FloatArray, off: Int, len: Int): Int =
        track.write(samples, off, len, AudioTrack.WRITE_BLOCKING)
    override val headPosition: Long get() = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
    override fun release() = track.release()
}

private class AndroidFocus(private val am: AudioManager) : FocusControl {
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .setWillPauseWhenDucked(false)
        .setOnAudioFocusChangeListener { }
        .build()

    override fun request() { am.requestAudioFocus(request) }
    override fun abandon() { am.abandonAudioFocusRequest(request) }
}

package com.prajanova.agent.voice.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack

/**
 * Where synthesized PCM goes. [write] and [drain] are called from one dedicated audio thread; the rest
 * from any thread. Lifecycle: [begin] starts a session and returns its epoch; [write] adds audio and
 * [drain] waits for it to finish playing; [stop] cuts it. Calls carrying an old epoch, and writes after
 * [stop], are dropped, so a late writer can never revive playback or touch a newer session.
 */
interface AudioSink {
    /** Starts a playback session (requests audio focus) and returns its epoch. */
    fun begin(): Int

    /** Blocks until [samples] (mono float PCM) are queued. Dropped if [epoch] is stale or the session stopped. */
    fun write(epoch: Int, samples: FloatArray, sampleRate: Int)

    /** Blocks until everything written has played (bounded by a deadline) or the session ends; then pauses and releases focus. */
    fun drain(epoch: Int)

    /** Like [drain], but pauses only the track and keeps audio focus for upcoming chunks in the same session. */
    fun drainKeepFocus(epoch: Int) = drain(epoch)

    /** Releases audio focus at the end of a speaking session after a [drainKeepFocus]. */
    fun end(epoch: Int) {}

    /** Halts playback now and discards queued audio, whatever the session. Safe from any thread. */
    fun stop()

    /** Like [stop] but only if [epoch] is still the current session. */
    fun stop(epoch: Int)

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
 * may-duck audio focus while speaking. When the sample rate changes (Pocket 24 kHz to the system Hindi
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

    // Audio focus binder calls are made outside [lock]; state is guarded by [focusLock].
    private val focusLock = Any()
    private var focused = false
    private var focusEpoch = 0

    override fun begin(): Int {
        val e = synchronized(lock) {
            epoch++
            stopped = false
            epoch
        }
        synchronized(focusLock) {
            if (!focused) {
                focus.request()
                focused = true
            }
            if (e > focusEpoch) focusEpoch = e
        }
        return e
    }

    override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {
        val e = epoch
        synchronized(lock) { if (stopped || this.epoch != e) return }
        ensureFocus(e)
        val stale = synchronized(lock) { cur?.takeIf { it.stale } }
        if (stale != null) {
            stale.track.release()
            synchronized(lock) { if (cur === stale) cur = null }
        }
        val old = synchronized(lock) { cur?.takeIf { it.rate != sampleRate } }
        if (old != null) {
            drainTrack(old, e)
            synchronized(lock) {
                old.track.release()
                if (cur === old) cur = null
            }
        }
        val c = synchronized(lock) {
            if (stopped || this.epoch != e) return
            val c = cur ?: Cur(factory(sampleRate), sampleRate).also { cur = it }
            if (!c.playing) { c.track.play(); c.playing = true }
            c
        }
        var off = 0
        while (off < samples.size) {
            if (synchronized(lock) { stopped || this.epoch != e }) return
            val n = c.track.write(samples, off, samples.size - off)
            if (n <= 0) return
            off += n
            synchronized(lock) { c.written += n }
        }
    }

    override fun drain(epoch: Int) {
        drainTrackForEpoch(epoch)
        releaseFocus(epoch)
    }

    override fun drainKeepFocus(epoch: Int) {
        drainTrackForEpoch(epoch)
    }

    override fun end(epoch: Int) {
        releaseFocus(epoch)
    }

    private fun drainTrackForEpoch(epoch: Int) {
        val c = synchronized(lock) { if (this.epoch == epoch) cur else null }
        if (c != null) drainTrack(c, epoch)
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
        val e = synchronized(lock) { stopLocked(); epoch }
        releaseFocus(e)
    }

    override fun stop(epoch: Int) {
        val e = synchronized(lock) {
            if (this.epoch != epoch) return
            stopLocked()
            epoch
        }
        releaseFocus(e)
    }

    private fun stopLocked() {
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
    }

    override fun release() {
        val e = synchronized(lock) {
            stopped = true
            cur?.track?.release()
            cur = null
            epoch
        }
        releaseFocus(e)
    }

    /** Re-acquires audio focus if a mid-stream [drain] released it while the same session [e] is still active. */
    private fun ensureFocus(e: Int) {
        synchronized(focusLock) {
            if (!focused && focusEpoch == e) {
                focus.request()
                focused = true
            }
        }
    }

    /** Abandons focus only if the session [e] still owns it (a newer session may have taken over). */
    private fun releaseFocus(e: Int) {
        synchronized(focusLock) {
            if (focused && focusEpoch == e) { focused = false; focus.abandon() }
        }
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

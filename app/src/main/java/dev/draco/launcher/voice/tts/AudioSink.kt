package dev.draco.launcher.voice.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

/** Where synthesized PCM goes. Methods are called from one dedicated audio thread, except [stop]/[release]. */
interface AudioSink {
    /** Blocks until [samples] (mono float PCM) are queued for playback. */
    fun write(samples: FloatArray, sampleRate: Int)

    /** Blocks until everything written has played, or [stop] was called. */
    fun drain()

    /** Halts playback now and discards queued audio. Safe from any thread; later writes start afresh. */
    fun stop()

    fun release()
}

/** [AudioSink] over a streaming [AudioTrack]: float PCM, assistant usage, speech content. */
class AudioTrackSink : AudioSink {
    private val lock = Any()
    private var track: AudioTrack? = null
    private var trackRate = 0
    private var written = 0L
    @Volatile private var stopped = false

    override fun write(samples: FloatArray, sampleRate: Int) {
        val t = synchronized(lock) {
            if (track == null || trackRate != sampleRate) {
                track?.release()
                track = create(sampleRate).also { trackRate = sampleRate; written = 0 }
                stopped = false
            }
            if (stopped) {
                track!!.flush()
                written = 0
                stopped = false
            }
            track!!.also { if (it.playState != AudioTrack.PLAYSTATE_PLAYING) it.play() }
        }
        var off = 0
        while (off < samples.size && !stopped) {
            val n = t.write(samples, off, samples.size - off, AudioTrack.WRITE_BLOCKING)
            if (n <= 0) break
            off += n
            synchronized(lock) { written += n }
        }
    }

    override fun drain() {
        val t = synchronized(lock) { track } ?: return
        while (!stopped && t.playbackHeadPosition.toLong() and 0xFFFFFFFFL < synchronized(lock) { written }) {
            Thread.sleep(20)
        }
    }

    override fun stop() {
        synchronized(lock) {
            stopped = true
            track?.let {
                try {
                    it.pause()
                    it.flush()
                } catch (_: IllegalStateException) {
                }
            }
        }
    }

    override fun release() {
        synchronized(lock) {
            stopped = true
            track?.release()
            track = null
        }
    }

    private fun create(sampleRate: Int): AudioTrack {
        val min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        return AudioTrack.Builder()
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
}

package com.prajanova.agent.voice.asr

import com.prajanova.agent.core.LlmError
import com.prajanova.agent.voice.MediaSlot
import com.prajanova.agent.voice.VOICE_NEEDS_OMNI
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Speech to text through LFM3-Omni: the utterance is written as a 16-bit WAV in [cacheDir] (`voice-<n>.wav`)
 * and [MediaSlot.transcribe] writes down what was said. [lastWav] is that recording, which the voice turn
 * passes to the model as well; the chat deletes it when the turn ends, and older ones go on the next pass.
 */
class OmniStt(
    private val slot: MediaSlot,
    private val cacheDir: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : SpeechToText {
    @Volatile var lastWav: File? = null
        private set

    override suspend fun transcribe(audio: FloatArray, sampleRate: Int): Transcript {
        val wav = withContext(io) {
            cacheDir.mkdirs()
            // Keep the previous recording: a turn started from it may still be reading it.
            val previous = lastWav
            cacheDir.listFiles { f -> f.name.startsWith(PREFIX) && f.name.endsWith(".wav") && f != previous }
                ?.forEach { it.delete() }
            File(cacheDir, "$PREFIX${counter.incrementAndGet()}.wav").also { writeWav(it, audio, sampleRate) }
        }
        lastWav = wav
        val text = try {
            slot.transcribe(wav.path)
        } catch (_: LlmError.NoVision) {
            throw IllegalStateException(VOICE_NEEDS_OMNI)
        }
        return Transcript(text.trim(), language = "en")
    }

    companion object {
        private const val PREFIX = "voice-"
        private val counter = AtomicLong(System.currentTimeMillis())

        /** Writes [samples] (-1..1) as a mono 16-bit PCM WAV. */
        fun writeWav(file: File, samples: FloatArray, sampleRate: Int) {
            val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (s in samples) data.putShort((s.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(36 + data.capacity()); put("WAVE".toByteArray())
                put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
                putInt(sampleRate); putInt(sampleRate * 2); putShort(2); putShort(16)
                put("data".toByteArray()); putInt(data.capacity())
            }
            RandomAccessFile(file, "rw").use { out ->
                out.setLength(0)
                out.write(header.array())
                out.write(data.array())
            }
        }
    }
}

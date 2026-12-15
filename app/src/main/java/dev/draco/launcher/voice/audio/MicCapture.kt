package dev.draco.launcher.voice.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive

/** Typed failures emitted by [MicCapture.frames]. */
sealed class MicException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class PermissionDenied(cause: Throwable? = null) :
        MicException("Microphone permission denied", cause)

    class MicBusy(cause: Throwable? = null) :
        MicException("Microphone is in use by another app", cause)

    class Unavailable(detail: String, cause: Throwable? = null) :
        MicException(detail, cause)
}

/**
 * Captures 16 kHz mono PCM16 audio via [AudioRecord] ([MediaRecorder.AudioSource.VOICE_RECOGNITION])
 * as normalized 32 ms (`512`-sample) float frames and releases the microphone on cancellation.
 */
class MicCapture(
    context: Context,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val audioInputFactory: () -> AudioInput = { createAudioRecordInput() },
) {
    private val appContext = context.applicationContext

    /** Minimal abstraction over [AudioRecord] for unit testing frame assembly and error mapping. */
    interface AudioInput {
        fun read(buffer: ShortArray, offset: Int, size: Int): Int
        fun stop()
        fun release()
    }

    fun frames(): Flow<FloatArray> = flow {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw MicException.PermissionDenied()
        }

        val input = openInput()
        // Each blocking read() returns within one 32 ms frame, so cancellation is observed at the
        // next isActive check; the finally block always stops and releases the mic.

        val pcm = ShortArray(FRAME_SAMPLES)
        try {
            var zeroReads = 0
            while (currentCoroutineContext().isActive) {
                var filled = 0
                while (filled < FRAME_SAMPLES && currentCoroutineContext().isActive) {
                    val readCount = input.read(pcm, filled, FRAME_SAMPLES - filled)
                    if (readCount < 0) {
                        if (!currentCoroutineContext().isActive) break
                        throw mapReadError(readCount)
                    }
                    if (readCount == 0) {
                        zeroReads++
                        if (zeroReads >= MAX_CONSECUTIVE_ZERO_READS) {
                            throw MicException.MicBusy()
                        }
                        delay(ZERO_READ_BACKOFF_MS)
                        continue
                    }
                    zeroReads = 0
                    filled += readCount
                }

                if (filled == FRAME_SAMPLES && currentCoroutineContext().isActive) {
                    val frame = FloatArray(FRAME_SAMPLES) { i -> pcm[i] / 32768f }
                    emit(frame)
                }
            }
        } finally {
            ignoreError { input.stop() }
            ignoreError { input.release() }
        }
    }.buffer(Channel.RENDEZVOUS).flowOn(io)

    private fun openInput(): AudioInput = try {
        audioInputFactory()
    } catch (e: MicException) {
        throw e
    } catch (e: SecurityException) {
        throw MicException.PermissionDenied(e)
    } catch (e: IllegalStateException) {
        throw MicException.MicBusy(e)
    } catch (e: Exception) {
        throw MicException.Unavailable("Unable to initialize microphone", e)
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_MS = 32
        const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1_000 // 512

        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val ZERO_READ_BACKOFF_MS = 2L
        private const val MAX_CONSECUTIVE_ZERO_READS = 500 // ~1 s stalled HAL

        internal fun mapReadError(code: Int): MicException = when (code) {
            AudioRecord.ERROR_DEAD_OBJECT,
            AudioRecord.ERROR_INVALID_OPERATION,
            -> MicException.MicBusy()

            AudioRecord.ERROR_BAD_VALUE ->
                MicException.Unavailable("Invalid AudioRecord read arguments")

            else -> MicException.Unavailable("AudioRecord read error ($code)")
        }

        internal fun mapMinBufferError(code: Int): MicException =
            MicException.Unavailable("AudioRecord does not support 16 kHz mono PCM16 ($code)")

        @SuppressLint("MissingPermission")
        private fun createAudioRecordInput(): AudioInput {
            val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
            if (minBuffer <= 0) {
                throw mapMinBufferError(minBuffer)
            }
            val bufferBytes = maxOf(minBuffer, FRAME_SAMPLES * Short.SIZE_BYTES * 8)
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferBytes,
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                throw MicException.MicBusy()
            }
            try {
                record.startRecording()
            } catch (e: SecurityException) {
                record.release()
                throw MicException.PermissionDenied(e)
            } catch (e: IllegalStateException) {
                record.release()
                throw MicException.MicBusy(e)
            }
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                ignoreError { record.stop() }
                record.release()
                throw MicException.MicBusy()
            }
            return object : AudioInput {
                override fun read(buffer: ShortArray, offset: Int, size: Int): Int =
                    record.read(buffer, offset, size)

                override fun stop() = record.stop()

                override fun release() = record.release()
            }
        }

        private inline fun ignoreError(block: () -> Unit) {
            try {
                block()
            } catch (_: Throwable) {
            }
        }
    }
}

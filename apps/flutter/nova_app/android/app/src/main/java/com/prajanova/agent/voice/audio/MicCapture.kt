package com.prajanova.agent.voice.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import androidx.core.content.ContextCompat
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/** Typed failures thrown by [MicCapture.frames]. */
sealed class MicException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class PermissionDenied(cause: Throwable? = null) :
        MicException("Microphone permission denied", cause)

    class MicBusy(cause: Throwable? = null) :
        MicException("Microphone is in use by another app", cause)

    /** The system is feeding us silence (another app holds the mic, or privacy toggle/silencing). */
    class Silenced(cause: Throwable? = null) :
        MicException("Microphone is silenced by the system", cause)

    class Unavailable(detail: String, cause: Throwable? = null) :
        MicException(detail, cause)
}

/** Audio frame stream with hardware acoustic echo cancellation status. */
interface MicStream {
    val aecActive: Boolean
    fun frames(): Flow<FloatArray>
}

/**
 * Captures 16 kHz mono PCM16 audio via [AudioRecord] as normalized 32 ms (512-sample) float frames,
 * using [MediaRecorder.AudioSource.VOICE_COMMUNICATION] + [AcousticEchoCanceler] when [echoCancel] is true
 * and [MediaRecorder.AudioSource.VOICE_RECOGNITION] otherwise.
 *
 * Reads run on a dedicated thread at [Process.THREAD_PRIORITY_URGENT_AUDIO] that does nothing but
 * read and convert. Frames reach the collector (where VAD work happens) through a bounded queue of
 * [queueCapacity] frames. If the collector lags, the oldest frames are dropped and counted in
 * [droppedFrames]. The mic is stopped and released when collection ends, fails or is cancelled.
 */
class MicCapture(
    context: Context,
    private val echoCancel: Boolean = false,
    private val noiseReduction: Boolean = true,
    private val framesPerRead: Int = 1,
    private val audioInputFactory: () -> AudioInput = {
        createAudioRecordInput(echoCancel, noiseReduction, framesPerRead)
    },
    private val queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
) : MicStream {
    init {
        require(queueCapacity > 0) { "queueCapacity must be positive" }
        require(framesPerRead > 0) { "framesPerRead must be positive" }
    }

    private val appContext = context.applicationContext
    private val dropped = AtomicLong()
    private val activeAec = AtomicBoolean(false)

    /** Frames dropped (oldest first) because the collector fell behind, across all collections. */
    val droppedFrames: Long get() = dropped.get()

    /** True while capturing with an enabled hardware [AcousticEchoCanceler]. */
    override val aecActive: Boolean get() = activeAec.get()

    internal interface AecHandle {
        val active: Boolean
        fun release()
    }

    /** Minimal abstraction over [AudioRecord] for unit testing frame assembly and error mapping. */
    interface AudioInput {
        /** True while the platform reports this client as silenced (API 29+ recording callback). */
        val isSilenced: Boolean get() = false
        /** True when hardware acoustic echo cancellation is active on this input. */
        val aecActive: Boolean get() = false
        fun read(buffer: ShortArray, offset: Int, size: Int): Int
        fun stop()
        fun release()
    }

    override fun frames(): Flow<FloatArray> = flow {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw MicException.PermissionDenied()
        }

        val queue = Channel<FloatArray>(queueCapacity)
        val audioThread = newAudioThreadDispatcher()
        try {
            coroutineScope {
                val reader = launch(audioThread) {
                    var failure: Throwable? = null
                    try {
                        readLoop(queue)
                    } catch (t: Throwable) {
                        failure = t
                    } finally {
                        // Queued frames are still delivered; the failure is rethrown after them.
                        queue.close(failure)
                    }
                }
                try {
                    for (frame in queue) emit(frame)
                } finally {
                    // Joined by coroutineScope, so the mic is released before frames() completes.
                    reader.cancel()
                }
            }
        } finally {
            audioThread.close()
        }
    }

    private suspend fun readLoop(queue: Channel<FloatArray>) {
        val input = openInput()
        activeAec.set(input.aecActive)
        try {
            val readSamples = FRAME_SAMPLES * framesPerRead
            val pcm = ShortArray(readSamples)
            var zeroReads = 0
            var silentFrames = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                var filled = 0
                while (filled < readSamples) {
                    // Blocking read returns within one chunk, so cancellation is seen promptly.
                    val readCount = input.read(pcm, filled, readSamples - filled)
                    currentCoroutineContext().ensureActive()
                    if (readCount < 0) throw mapReadError(readCount)
                    if (readCount == 0) {
                        if (++zeroReads >= MAX_CONSECUTIVE_ZERO_READS) throw MicException.MicBusy()
                        delay(ZERO_READ_BACKOFF_MS)
                        continue
                    }
                    zeroReads = 0
                    filled += readCount
                }

                if (input.isSilenced) throw MicException.Silenced()
                for (f in 0 until framesPerRead) {
                    val base = f * FRAME_SAMPLES
                    var allZero = true
                    val frame = FloatArray(FRAME_SAMPLES) { i ->
                        val s = pcm[base + i]
                        if (s.toInt() != 0) allZero = false
                        s / 32768f
                    }
                    if (!input.aecActive) {
                        silentFrames = if (allZero) silentFrames + 1 else 0
                        if (silentFrames >= SILENT_FRAME_LIMIT) throw MicException.Silenced()
                    }
                    offerDroppingOldest(queue, frame)
                }
            }
        } finally {
            activeAec.set(false)
            ignoreError { input.stop() }
            ignoreError { input.release() }
        }
    }

    private fun offerDroppingOldest(queue: Channel<FloatArray>, frame: FloatArray) {
        // Single producer: each failed send makes room by discarding the oldest queued frame.
        while (!queue.trySend(frame).isSuccess) {
            if (queue.tryReceive().isSuccess) dropped.incrementAndGet()
        }
    }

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

        /** Consecutive exactly-zero frames (~2 s) treated as a silenced mic; real mics always have noise. */
        const val SILENT_FRAME_LIMIT = 63

        /** ~256 ms of audio buffered between the audio thread and the collector. */
        const val DEFAULT_QUEUE_CAPACITY = 8

        const val AUDIO_THREAD_NAME = "nova-mic"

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

        private fun newAudioThreadDispatcher(): ExecutorCoroutineDispatcher =
            Executors.newSingleThreadExecutor { runnable ->
                Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                    runnable.run()
                }, AUDIO_THREAD_NAME).apply { isDaemon = true }
            }.asCoroutineDispatcher()

        internal fun audioSourceFor(echoCancel: Boolean): Int =
            if (echoCancel) MediaRecorder.AudioSource.VOICE_COMMUNICATION
            else MediaRecorder.AudioSource.VOICE_RECOGNITION

        internal fun attachAec(
            audioSessionId: Int,
            echoCancel: Boolean,
            isAvailable: () -> Boolean = { AcousticEchoCanceler.isAvailable() },
            create: (Int) -> AecHandle? = { id -> createPlatformAec(id) },
        ): AecHandle? {
            if (!echoCancel || !isAvailable()) return null
            val handle = runCatching { create(audioSessionId) }.getOrNull() ?: return null
            if (!handle.active) {
                ignoreError { handle.release() }
                return null
            }
            return handle
        }

        private fun createPlatformAec(sessionId: Int): AecHandle? {
            val effect = AcousticEchoCanceler.create(sessionId) ?: return null
            val enabled = runCatching {
                effect.setEnabled(true) == AudioEffect.SUCCESS && effect.enabled
            }.getOrDefault(false)
            if (!enabled) {
                ignoreError { effect.release() }
                return null
            }
            return object : AecHandle {
                override val active: Boolean = true
                override fun release() = effect.release()
            }
        }

        /** Attach a [NoiseSuppressor] when [enabled] and available; null otherwise. Never throws. */
        internal fun attachNoiseSuppressor(
            audioSessionId: Int,
            enabled: Boolean,
            isAvailable: () -> Boolean = { NoiseSuppressor.isAvailable() },
            create: (Int) -> AecHandle? = { id -> createPlatformEffect(NoiseSuppressor.create(id)) },
        ): AecHandle? = attachEffect(audioSessionId, enabled, isAvailable, create)

        /** Attach an [AutomaticGainControl] when [enabled] and available; null otherwise. Never throws. */
        internal fun attachAgc(
            audioSessionId: Int,
            enabled: Boolean,
            isAvailable: () -> Boolean = { AutomaticGainControl.isAvailable() },
            create: (Int) -> AecHandle? = { id -> createPlatformEffect(AutomaticGainControl.create(id)) },
        ): AecHandle? = attachEffect(audioSessionId, enabled, isAvailable, create)

        private fun attachEffect(
            audioSessionId: Int,
            enabled: Boolean,
            isAvailable: () -> Boolean,
            create: (Int) -> AecHandle?,
        ): AecHandle? {
            if (!enabled || !isAvailable()) return null
            val handle = runCatching { create(audioSessionId) }.getOrNull() ?: return null
            if (!handle.active) {
                ignoreError { handle.release() }
                return null
            }
            return handle
        }

        private fun createPlatformEffect(effect: AudioEffect?): AecHandle? {
            if (effect == null) return null
            val enabled = runCatching {
                effect.setEnabled(true) == AudioEffect.SUCCESS && effect.enabled
            }.getOrDefault(false)
            if (!enabled) {
                ignoreError { effect.release() }
                return null
            }
            return object : AecHandle {
                override val active: Boolean = true
                override fun release() = effect.release()
            }
        }

        @SuppressLint("MissingPermission")
        private fun createAudioRecordInput(
            echoCancel: Boolean,
            noiseReduction: Boolean,
            framesPerRead: Int,
        ): AudioInput {
            val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
            if (minBuffer <= 0) {
                throw mapMinBufferError(minBuffer)
            }
            val bufferBytes = maxOf(
                minBuffer,
                FRAME_SAMPLES * Short.SIZE_BYTES * 8,
                FRAME_SAMPLES * framesPerRead * Short.SIZE_BYTES * 2,
            )
            val record = AudioRecord(
                audioSourceFor(echoCancel),
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferBytes,
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                throw MicException.MicBusy()
            }

            val aec = attachAec(record.audioSessionId, echoCancel)
            val noiseSuppressor = attachNoiseSuppressor(record.audioSessionId, noiseReduction)
            val agc = attachAgc(record.audioSessionId, noiseReduction)
            val silenced = AtomicBoolean(false)
            val callback = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                    val mine = configs.firstOrNull { it.clientAudioSessionId == record.audioSessionId }
                        ?: return
                    silenced.set(mine.isClientSilenced)
                }
            }
            record.registerAudioRecordingCallback(Executor { it.run() }, callback)
            val releaseRecord = {
                ignoreError { record.unregisterAudioRecordingCallback(callback) }
                ignoreError { aec?.release() }
                ignoreError { noiseSuppressor?.release() }
                ignoreError { agc?.release() }
                record.release()
            }

            try {
                record.startRecording()
            } catch (e: SecurityException) {
                releaseRecord()
                throw MicException.PermissionDenied(e)
            } catch (e: IllegalStateException) {
                releaseRecord()
                throw MicException.MicBusy(e)
            }
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                ignoreError { record.stop() }
                releaseRecord()
                throw MicException.MicBusy()
            }
            if (record.activeRecordingConfiguration?.isClientSilenced == true) silenced.set(true)

            return object : AudioInput {
                override val isSilenced: Boolean get() = silenced.get()
                override val aecActive: Boolean get() = aec?.active == true

                override fun read(buffer: ShortArray, offset: Int, size: Int): Int =
                    record.read(buffer, offset, size)

                override fun stop() = record.stop()

                override fun release() = releaseRecord()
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

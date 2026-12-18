package com.prajanova.agent.voice.tts

import android.content.Context
import android.media.AudioFormat
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Callbacks from the platform synthesizer, delivered on its binder threads. */
internal interface SynthListener {
    /** [audioFormat] is an [AudioFormat] ENCODING_PCM_* constant. */
    fun onBegin(sampleRate: Int, channels: Int, audioFormat: Int)
    fun onAudio(pcm16: ByteArray)
    fun onDone()
    fun onError(code: Int)
    /** The engine was stopped (by us or anyone else) before finishing. */
    fun onStopped()
}

internal enum class BackendInit { READY, FAILED, TIMEOUT }

/** What [SystemTts] needs to know about a platform voice. */
internal data class VoiceCandidate(
    val name: String,
    val language: String,
    val country: String,
    val networkRequired: Boolean,
    val notInstalled: Boolean,
    val quality: Int,
)

/** Seam over [TextToSpeech] so [SystemTts] is testable without Android. */
internal interface SystemTtsBackend {
    /** Waits for the engine binding: [BackendInit.TIMEOUT] means it may still come up later. */
    suspend fun awaitReady(timeoutMs: Long): BackendInit
    /** Picks and sets an installed offline Hindi voice; false if there is none. */
    fun selectHindiVoice(): Boolean
    /** Starts synthesis into [file]; false if the engine refused the request. */
    fun synthesizeToFile(text: String, file: File, listener: SynthListener): Boolean
    /** Unregisters [listener] on early stop or timeout so callbacks cannot leak. */
    fun removeListener(listener: SynthListener) {}
    fun stop()
    fun shutdown()
}

private class AndroidBackend(context: Context, speed: Float) : SystemTtsBackend {
    private val ready = CompletableDeferred<Boolean>()
    private val listeners = ConcurrentHashMap<String, SynthListener>()
    private val tts = TextToSpeech(context.applicationContext) { status -> ready.complete(status == TextToSpeech.SUCCESS) }

    init {
        tts.setSpeechRate(speed)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onBeginSynthesis(utteranceId: String?, sampleRateInHz: Int, audioFormat: Int, channelCount: Int) {
                val id = utteranceId ?: return
                listeners[id]?.onBegin(sampleRateInHz, channelCount, audioFormat)
            }

            override fun onAudioAvailable(utteranceId: String?, audio: ByteArray?) {
                val id = utteranceId ?: return
                if (audio != null) listeners[id]?.onAudio(audio)
            }

            override fun onDone(utteranceId: String?) {
                val id = utteranceId ?: return
                listeners.remove(id)?.onDone()
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                val id = utteranceId ?: return
                listeners.remove(id)?.onStopped()
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                val id = utteranceId ?: return
                listeners.remove(id)?.onError(errorCode)
            }

            @Deprecated("Replaced by onError(String, Int)")
            override fun onError(utteranceId: String?) {
                val id = utteranceId ?: return
                listeners.remove(id)?.onError(-1)
            }
        })
    }

    override suspend fun awaitReady(timeoutMs: Long): BackendInit {
        val ok = withTimeoutOrNull(timeoutMs) { ready.await() } ?: return BackendInit.TIMEOUT
        return if (ok) BackendInit.READY else BackendInit.FAILED
    }

    override fun selectHindiVoice(): Boolean {
        val voices = try { tts.voices } catch (_: Exception) { null } ?: return false
        val byName = voices.associateBy { it.name }
        val best = SystemTts.pickHindi(
            voices.map {
                VoiceCandidate(
                    it.name, it.locale.language, it.locale.country, it.isNetworkConnectionRequired,
                    SystemTts.isNotInstalled(it.features), it.quality,
                )
            },
        ) ?: return false
        return tts.setVoice(byName.getValue(best.name)) == TextToSpeech.SUCCESS
    }

    override fun synthesizeToFile(text: String, file: File, listener: SynthListener): Boolean {
        val id = UUID.randomUUID().toString()
        listeners[id] = listener
        val ok = tts.synthesizeToFile(text, Bundle(), file, id) == TextToSpeech.SUCCESS
        if (!ok) listeners.remove(id)
        return ok
    }

    override fun removeListener(listener: SynthListener) {
        listeners.entries.removeIf { it.value === listener }
    }

    override fun stop() {
        // Listeners stay registered: the engine reports onStop/onDone/onError for the stopped utterance.
        tts.stop()
    }

    override fun shutdown() {
        listeners.clear()
        tts.shutdown()
    }
}

/**
 * Hindi voice through Android's built-in [TextToSpeech] (hi-IN). The engine is bound lazily (3 s timeout).
 * Audio is streamed from the platform synthesizer's callbacks as PCM16 and converted to float chunks;
 * if the engine never calls them, the finished WAV file is read instead. A missing hi-IN voice raises
 * [TtsLanguageUnavailableException] so the caller can show the text only. Reports its own [sampleRate]
 * once synthesis begins; [AudioSink] handles the rate change against Pocket.
 */
class SystemTts internal constructor(
    private val cacheDir: File,
    private val speed: Float,
    private val dispatcher: CoroutineDispatcher,
    private val initTimeoutMs: Long,
    private val eventTimeoutMs: Long,
    private val backendFactory: () -> SystemTtsBackend,
) : TtsEngine {
    constructor(context: Context, speed: Float = 1.0f, dispatcher: CoroutineDispatcher = Dispatchers.Default) :
        this(context.cacheDir, speed, dispatcher, INIT_TIMEOUT_MS, EVENT_TIMEOUT_MS, { AndroidBackend(context, speed) })

    private sealed interface Event {
        data class Begin(val rate: Int, val channels: Int, val format: Int) : Event
        class Audio(val pcm: ByteArray) : Event
        data object Done : Event
        data class Error(val code: Int) : Event
        data object Stopped : Event
    }

    private val lock = Mutex()
    @Volatile private var backend: SystemTtsBackend? = null
    private var pending: SystemTtsBackend? = null
    private var hindiReady = false
    @Volatile private var closed = false
    @Volatile private var rate = 22050

    override val sampleRate: Int get() = rate

    /** Asks the platform engine to stop talking. Safe from any thread. */
    fun stop() {
        backend?.stop()
    }

    init {
        // Orphans from a crash or kill mid-synthesis.
        cacheDir.listFiles { f -> f.name.startsWith("tts-") && f.name.endsWith(".wav") }?.forEach { it.delete() }
    }

    private suspend fun ensureBackend(): SystemTtsBackend {
        backend?.let { return it }
        val b = pending ?: try {
            backendFactory().also { pending = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw TtsUnavailableException("System speech is not available: ${e.message}", e)
        }
        when (b.awaitReady(initTimeoutMs)) {
            BackendInit.READY -> {
                pending = null
                backend = b
                return b
            }
            // Keep the pending engine: binding can finish later and the next call keeps waiting.
            BackendInit.TIMEOUT -> throw TtsUnavailableException("System speech is still starting", null)
            BackendInit.FAILED -> {
                pending = null
                b.shutdown()
                throw TtsUnavailableException("System speech did not start", null)
            }
        }
    }

    override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
        if (text.isBlank()) return
        lock.withLock {
            if (closed) throw TtsClosedException()
            withContext(dispatcher) {
                val b = ensureBackend()
                if (closed) throw TtsClosedException()
                if (!hindiReady) {
                    if (!b.selectHindiVoice()) throw TtsLanguageUnavailableException("hi-IN")
                    hindiReady = true
                }
                val file = File.createTempFile("tts-", ".wav", cacheDir)
                val events = Channel<Event>(Channel.UNLIMITED)
                val listener = object : SynthListener {
                    override fun onBegin(sampleRate: Int, channels: Int, audioFormat: Int) {
                        events.trySend(Event.Begin(sampleRate, channels, audioFormat))
                    }
                    override fun onAudio(pcm16: ByteArray) { events.trySend(Event.Audio(pcm16)) }
                    override fun onDone() { events.trySend(Event.Done) }
                    override fun onError(code: Int) { events.trySend(Event.Error(code)) }
                    override fun onStopped() { events.trySend(Event.Stopped) }
                }
                var finished = false
                var serviceError = false
                try {
                    if (!b.synthesizeToFile(text, file, listener)) {
                        serviceError = true
                        throw TtsUnavailableException("System voice refused the request", null)
                    }
                    var channels = 1
                    var format = AudioFormat.ENCODING_PCM_16BIT
                    var gotAudio = false
                    var carry = ByteArray(0)
                    while (true) {
                        val ev = withTimeoutOrNull(eventTimeoutMs) { events.receive() }
                            ?: run {
                                serviceError = true
                                throw TtsUnavailableException("System voice timed out", null)
                            }
                        when (ev) {
                            is Event.Begin -> {
                                if (bytesPerSample(ev.format) == 0) {
                                    throw TtsUnavailableException("Unsupported system voice audio format ${ev.format}", null)
                                }
                                rate = ev.rate
                                channels = ev.channels.coerceAtLeast(1)
                                format = ev.format
                            }
                            is Event.Audio -> {
                                gotAudio = true
                                val data = carry + ev.pcm
                                val frameBytes = bytesPerSample(format) * channels
                                val usable = data.size - data.size % frameBytes
                                carry = data.copyOfRange(usable, data.size)
                                if (usable > 0 && !onChunk(toFloats(data, usable, channels, format))) {
                                    b.stop()
                                    finished = true
                                    return@withContext
                                }
                            }
                            Event.Done -> {
                                if (!gotAudio) readWav(file, onChunk)
                                finished = true
                                return@withContext
                            }
                            is Event.Error -> {
                                serviceError = true
                                throw TtsUnavailableException("System voice error ${ev.code}", null)
                            }
                            Event.Stopped -> throw if (closed) TtsClosedException() else TtsUnavailableException("System voice was interrupted", null)
                        }
                    }
                } finally {
                    b.removeListener(listener)
                    if (!finished) b.stop()
                    if (serviceError) dropBackend(b)
                    file.delete()
                }
            }
        }
    }

    /** Fallback: the engine wrote a WAV but never streamed callbacks. */
    private fun readWav(file: File, onChunk: (FloatArray) -> Boolean) {
        val bytes = if (file.isFile) file.readBytes() else ByteArray(0)
        if (bytes.size < 44 || String(bytes, 0, 4) != "RIFF" || String(bytes, 8, 4) != "WAVE") {
            throw TtsUnavailableException("System voice produced no audio", null)
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var channels = 0
        var wavRate = 0
        var bits = 0
        var dataStart = -1
        var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val size = bb.getInt(pos + 4)
            val body = pos + 8
            if (id == "fmt " && body + 16 <= bytes.size) {
                channels = bb.getShort(body + 2).toInt()
                wavRate = bb.getInt(body + 4)
                bits = bb.getShort(body + 14).toInt()
            } else if (id == "data") {
                dataStart = body
                // Streaming writers leave the size at 0 or -1: the data runs to the end of the file.
                dataLen = if (size <= 0 || body + size > bytes.size) bytes.size - body else size
                break
            }
            if (size < 0) break
            pos = body + size + (size and 1)
        }
        if (channels <= 0 || wavRate <= 0 || bits != 16 || dataStart < 0) {
            throw TtsUnavailableException("System voice produced an unreadable WAV", null)
        }
        rate = wavRate
        val frameBytes = 2 * channels
        val step = CHUNK_FRAMES * frameBytes
        var off = 0
        while (off < dataLen) {
            val n = minOf(step, dataLen - off)
            val usable = n - n % frameBytes
            if (usable <= 0) break
            if (!onChunk(toFloats(bytes.copyOfRange(dataStart + off, dataStart + off + usable), usable, channels, AudioFormat.ENCODING_PCM_16BIT))) return
            off += usable
        }
    }

    private fun bytesPerSample(format: Int): Int = when (format) {
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }

    /** Little-endian PCM (16-bit, unsigned 8-bit or 32-bit float), [channels] interleaved, to mono float. */
    private fun toFloats(data: ByteArray, length: Int, channels: Int, format: Int): FloatArray {
        val bb = ByteBuffer.wrap(data, 0, length).order(ByteOrder.LITTLE_ENDIAN)
        val frames = length / (bytesPerSample(format) * channels)
        return FloatArray(frames) {
            var sum = 0f
            repeat(channels) {
                sum += when (format) {
                    AudioFormat.ENCODING_PCM_8BIT -> ((bb.get().toInt() and 0xFF) - 128) / 128f
                    AudioFormat.ENCODING_PCM_FLOAT -> bb.getFloat()
                    else -> bb.getShort() / 32768f
                }
            }
            sum / channels
        }
    }

    private fun dropBackend(b: SystemTtsBackend) {
        if (backend === b) backend = null
        hindiReady = false
        b.shutdown()
    }

    /** Shuts the platform engine down after any in-flight synthesis ends. Idempotent. */
    suspend fun release() {
        closed = true
        backend?.stop() // ends an in-flight synthesis now instead of at its event timeout
        lock.withLock {
            backend?.shutdown()
            backend = null
            pending?.shutdown()
            pending = null
            hindiReady = false
        }
    }

    internal companion object {
        fun isNotInstalled(features: Set<String>?): Boolean =
            features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true

        /** The best installed, offline hi voice (prefers hi-IN, then higher quality), or null. */
        fun pickHindi(voices: List<VoiceCandidate>): VoiceCandidate? =
            voices.filter { it.language == "hi" && !it.networkRequired && !it.notInstalled }
                .sortedWith(compareByDescending<VoiceCandidate> { it.country == "IN" }.thenByDescending { it.quality })
                .firstOrNull()

        private const val INIT_TIMEOUT_MS = 3000L
        private const val EVENT_TIMEOUT_MS = 15000L
        private const val CHUNK_FRAMES = 4096
    }
}

package dev.draco.launcher.voice.tts

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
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
    fun onBegin(sampleRate: Int, channels: Int)
    fun onAudio(pcm16: ByteArray)
    fun onDone()
    fun onError(code: Int)
}

/** Seam over [TextToSpeech] so [SystemTts] is testable without Android. */
internal interface SystemTtsBackend {
    /** Waits for the engine binding; false on failure or timeout. */
    suspend fun awaitReady(timeoutMs: Long): Boolean
    fun isHindiAvailable(): Boolean
    /** Starts synthesis into [file]; false if the engine refused the request. */
    fun synthesizeToFile(text: String, file: File, listener: SynthListener): Boolean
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
                listeners[utteranceId]?.onBegin(sampleRateInHz, channelCount)
            }

            override fun onAudioAvailable(utteranceId: String?, audio: ByteArray?) {
                if (audio != null) listeners[utteranceId]?.onAudio(audio)
            }

            override fun onDone(utteranceId: String?) {
                listeners.remove(utteranceId)?.onDone()
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                listeners.remove(utteranceId)?.onError(errorCode)
            }

            @Deprecated("Replaced by onError(String, Int)")
            override fun onError(utteranceId: String?) {
                listeners.remove(utteranceId)?.onError(-1)
            }
        })
    }

    override suspend fun awaitReady(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) { ready.await() } ?: false

    override fun isHindiAvailable(): Boolean {
        val r = tts.isLanguageAvailable(HINDI)
        if (r < TextToSpeech.LANG_AVAILABLE) return false
        return tts.setLanguage(HINDI) >= TextToSpeech.LANG_AVAILABLE
    }

    override fun synthesizeToFile(text: String, file: File, listener: SynthListener): Boolean {
        val id = UUID.randomUUID().toString()
        listeners[id] = listener
        val ok = tts.synthesizeToFile(text, Bundle(), file, id) == TextToSpeech.SUCCESS
        if (!ok) listeners.remove(id)
        return ok
    }

    override fun stop() {
        tts.stop()
        listeners.clear()
    }

    override fun shutdown() {
        listeners.clear()
        tts.shutdown()
    }

    companion object {
        val HINDI: Locale = Locale.Builder().setLanguage("hi").setRegion("IN").build()
    }
}

/**
 * Hindi voice through Android's built-in [TextToSpeech] (hi-IN). The engine is bound lazily (3 s timeout).
 * Audio is streamed from the platform synthesizer's callbacks as PCM16 and converted to float chunks;
 * if the engine never calls them, the finished WAV file is read instead. A missing hi-IN voice raises
 * [TtsLanguageUnavailableException] so the caller can show the text only. Reports its own [sampleRate]
 * once synthesis begins; [AudioSink] handles the rate change against Kokoro.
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
        data class Begin(val rate: Int, val channels: Int) : Event
        class Audio(val pcm: ByteArray) : Event
        data object Done : Event
        data class Error(val code: Int) : Event
    }

    private val lock = Mutex()
    private var backend: SystemTtsBackend? = null
    @Volatile private var closed = false
    @Volatile private var rate = 22050

    override val sampleRate: Int get() = rate

    /** Asks the platform engine to stop talking. Safe from any thread. */
    fun stop() {
        backend?.stop()
    }

    private suspend fun ensureBackend(): SystemTtsBackend {
        backend?.let { return it }
        val b = try {
            backendFactory()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw TtsUnavailableException("System speech is not available: ${e.message}", e)
        }
        if (!b.awaitReady(initTimeoutMs)) {
            b.shutdown()
            throw TtsUnavailableException("System speech did not start", null)
        }
        backend = b
        return b
    }

    override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
        if (text.isBlank()) return
        lock.withLock {
            if (closed) throw TtsClosedException()
            withContext(dispatcher) {
                val b = ensureBackend()
                if (!b.isHindiAvailable()) throw TtsLanguageUnavailableException("hi-IN")
                val file = File.createTempFile("tts-", ".wav", cacheDir)
                val events = Channel<Event>(Channel.UNLIMITED)
                val listener = object : SynthListener {
                    override fun onBegin(sampleRate: Int, channels: Int) { events.trySend(Event.Begin(sampleRate, channels)) }
                    override fun onAudio(pcm16: ByteArray) { events.trySend(Event.Audio(pcm16)) }
                    override fun onDone() { events.trySend(Event.Done) }
                    override fun onError(code: Int) { events.trySend(Event.Error(code)) }
                }
                var finished = false
                try {
                    if (!b.synthesizeToFile(text, file, listener)) {
                        throw TtsUnavailableException("System voice refused the request", null)
                    }
                    var channels = 1
                    var gotAudio = false
                    var carry = ByteArray(0)
                    while (true) {
                        val ev = withTimeoutOrNull(eventTimeoutMs) { events.receive() }
                            ?: throw TtsUnavailableException("System voice timed out", null)
                        when (ev) {
                            is Event.Begin -> { rate = ev.rate; channels = ev.channels.coerceAtLeast(1) }
                            is Event.Audio -> {
                                gotAudio = true
                                val data = carry + ev.pcm
                                val frameBytes = 2 * channels
                                val usable = data.size - data.size % frameBytes
                                carry = data.copyOfRange(usable, data.size)
                                if (usable > 0 && !onChunk(toFloats(data, usable, channels))) {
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
                            is Event.Error -> throw TtsUnavailableException("System voice error ${ev.code}", null)
                        }
                    }
                } finally {
                    if (!finished) b.stop()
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
                dataLen = if (size < 0 || body + size > bytes.size) bytes.size - body else size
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
            if (!onChunk(toFloats(bytes.copyOfRange(dataStart + off, dataStart + off + usable), usable, channels))) return
            off += usable
        }
    }

    /** PCM16 little-endian, [channels] interleaved, to mono float (channels averaged). */
    private fun toFloats(data: ByteArray, length: Int, channels: Int): FloatArray {
        val bb = ByteBuffer.wrap(data, 0, length).order(ByteOrder.LITTLE_ENDIAN)
        val frames = length / (2 * channels)
        return FloatArray(frames) {
            var sum = 0f
            repeat(channels) { sum += bb.getShort() / 32768f }
            sum / channels
        }
    }

    /** Shuts the platform engine down after any in-flight synthesis ends. Idempotent. */
    suspend fun release() {
        backend?.stop()
        lock.withLock {
            closed = true
            backend?.shutdown()
            backend = null
        }
    }

    private companion object {
        const val INIT_TIMEOUT_MS = 3000L
        const val EVENT_TIMEOUT_MS = 15000L
        const val CHUNK_FRAMES = 4096
    }
}

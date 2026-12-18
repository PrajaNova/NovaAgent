package com.prajanova.agent.voice.tts

import com.google.mediapipe.tasks.audio.texttospeech.SynthesisOptions
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeech
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeechOptions
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModels
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Base type for speech synthesis failures. */
open class TtsException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The synthesizer could not be created. Transient causes (OOM, native load) are retried on the next call. */
open class TtsUnavailableException(message: String, cause: Throwable?) : TtsException(message, cause)

/** Model files are missing or the config is invalid. Permanent for this instance; rebuild it after a download. */
class TtsModelException(message: String, cause: Throwable?) : TtsUnavailableException(message, cause)

/** The device has no voice for this language (e.g. Hindi in the system TTS). Show the text only. */
class TtsLanguageUnavailableException(val locale: String) :
    TtsUnavailableException("No system voice installed for $locale", null)

/** [TtsEngine.release] was called; the instance can no longer synthesize. */
class TtsClosedException : TtsException("Speech synthesizer was released")

/** Which voice a sentence is spoken with. */
enum class SpeechLang { EN, HI }

/** An on-device synthesizer producing PCM float chunks. */
interface TtsEngine {
    /** Output rate in Hz. Exact once the model has loaded (after the first [synth]); a default before that. */
    val sampleRate: Int

    /** Synthesizes [text], calling [onChunk] per audio chunk; return false from it to stop generation early. */
    suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean)
}

/** Seam over the native synthesizer so [PocketTts] logic is testable without JNI. */
internal interface TtsGenerator {
    val sampleRate: Int
    fun generate(text: String, speakerId: Int, speed: Float, onChunk: (FloatArray) -> Boolean)
    fun release()
}

/** English voices packed in the Pocket TTS bundle. The index is the stored speaker id; the first is the default. */
object PocketVoices {
    val ids = listOf("alba", "marius", "javert", "jean", "fantine", "cosette", "eponine", "azelma")

    fun byId(id: Int): String = ids.getOrElse(id) { ids.first() }

    fun label(voice: String): String = voice.replaceFirstChar { it.uppercase() }
}

/**
 * Joins the first chunks until [minSamples] are ready, then passes chunks straight through. Pocket's first chunk is
 * 80 ms, and AudioTrack does not start until its 250 ms buffer is full. Call [flush] at the end.
 */
internal class StartBuffer(private val minSamples: Int, private val onChunk: (FloatArray) -> Boolean) {
    private var held: FloatArray? = FloatArray(0)

    fun add(samples: FloatArray): Boolean {
        val joined = (held ?: return onChunk(samples)) + samples
        held = joined
        return joined.size < minSamples || flush()
    }

    fun flush(): Boolean {
        val rest = held ?: return true
        held = null
        return rest.isEmpty() || onChunk(rest)
    }
}

private class PocketGenerator(private val model: File) : TtsGenerator {
    private var speed = 1.0f
    private var tts = create(speed)
    override val sampleRate: Int = tts.listVoices().first().sampleRateHz

    // CPU: Pocket is built for XNNPACK. The weight cache sits beside the model so deleting the model removes it.
    private fun create(speed: Float) = TextToSpeech.create(
        TextToSpeechOptions(
            baseOptions = BaseOptions.builder().setModelAssetPath(model.absolutePath).setDelegate(Delegate.CPU).build(),
            speakingRate = speed,
            cacheDir = model.absoluteFile.parentFile!!.path,
        ),
    )

    override fun generate(text: String, speakerId: Int, speed: Float, onChunk: (FloatArray) -> Boolean) {
        if (speed != this.speed) {
            // The rate is fixed when the engine is created; a reload is about 0.2 s.
            val next = create(speed)
            tts.close()
            tts = next
            this.speed = speed
        }
        val options = SynthesisOptions(voiceId = PocketVoices.byId(speakerId))
        val out = StartBuffer(sampleRate * 3 / 10, onChunk)
        runBlocking { tts.synthesizeStream(text, options).takeWhile { out.add(it.samples) }.collect() }
        out.flush()
    }

    override fun release() = tts.close()
}

/**
 * English voice: Pocket TTS (int8, CPU), created lazily. Creation and use are serialized; a missing-file/config failure is
 * cached as [TtsModelException] (see [failure], [isUsable]) while transient failures are not. The owner
 * recreates the engine when the model changes. Call [release] to free native memory.
 */
class PocketTts internal constructor(
    private val dir: File,
    speakerId: Int,
    speed: Float,
    private val dispatcher: CoroutineDispatcher,
    private val factory: (File) -> TtsGenerator,
) : TtsEngine {
    constructor(dir: File, speakerId: Int = 0, speed: Float = 1.0f) :
        this(dir, speakerId, speed, Dispatchers.Default, { PocketGenerator(resolveModel(it)) })

    private val lock = Mutex()
    private var generator: TtsGenerator? = null
    // Voice and speed are passed to the synthesizer on every call, so changing them never needs a model reload.
    @Volatile private var speakerId = speakerId
    @Volatile private var speed = speed
    @Volatile private var cachedFailure: TtsModelException? = null
    @Volatile private var closed = false
    @Volatile private var rate = 24_000

    override val sampleRate: Int get() = rate

    val failure: TtsException? get() = cachedFailure

    /**
     * Switches voice and speed for later [synth] calls without reloading the model (a speed
     * change reopens the engine, about 0.2 s). A synthesis already running keeps the values it started with.
     */
    fun configure(speakerId: Int, speed: Float) {
        this.speakerId = speakerId
        this.speed = speed
    }

    /** The speaker and speed new [synth] calls will use. */
    val currentSpeakerId: Int get() = speakerId
    val currentSpeed: Float get() = speed

    /** False once released or after a permanent model failure; the owner should rebuild the instance. */
    val isUsable: Boolean get() = !closed && cachedFailure == null

    override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
        if (text.isBlank()) return
        lock.withLock {
            if (closed) throw TtsClosedException()
            cachedFailure?.let { throw it }
            withContext(dispatcher) {
                val gen = generator ?: loadGenerator()
                gen.generate(text, speakerId, speed, onChunk)
            }
        }
    }

    /** Loads the native model. Call with [lock] held, on [dispatcher]. */
    private fun loadGenerator(): TtsGenerator = try {
        factory(dir).also { generator = it; rate = it.sampleRate }
    } catch (e: CancellationException) {
        throw e
    } catch (e: TtsModelException) {
        cachedFailure = e
        throw e
    } catch (e: Throwable) {
        throw TtsUnavailableException("Could not load voice: ${e.message}", e)
    }

    /**
     * Loads the model now, so the first [synth] does not pay for it (about a second). Best effort:
     * a failure is not thrown (a permanent one is cached and shows up in [isUsable] and on the next [synth]).
     */
    suspend fun warmUp() {
        try {
            lock.withLock {
                if (closed || cachedFailure != null || generator != null) return
                withContext(dispatcher) { loadGenerator() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }

    /** Frees the native synthesizer after any in-flight synthesis finishes. Idempotent. */
    suspend fun release() {
        lock.withLock {
            closed = true
            cachedFailure = null
            generator?.release()
            generator = null
        }
    }

    internal companion object {
        fun resolveModel(dir: File): File = File(dir, VoiceModels[VoiceModelId.TTS_POCKET_EN].fileName).takeIf { it.isFile }
            ?: throw TtsModelException("Voice model not found in ${dir.path}", null)
    }
}

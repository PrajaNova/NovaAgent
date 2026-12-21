package com.prajanova.agent.voice.tts

import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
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

/** [SupertonicTts.release] was called; the instance can no longer synthesize. */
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

/** Seam over the native synthesizer so [SupertonicTts] logic is testable without JNI. */
internal interface TtsGenerator {
    val sampleRate: Int
    val numSpeakers: Int
    fun generate(text: String, speakerId: Int, speed: Float, onChunk: (FloatArray) -> Boolean)
    fun release()
}

/** English voices packed in Supertonic 3. The index is the stored speaker id; the first is the default. */
object SupertonicVoices {
    const val COUNT = 10
    val indices: List<Int> = (0 until COUNT).toList()

    fun clamp(id: Int, count: Int = COUNT): Int =
        id.coerceIn(0, (count - 1).coerceAtLeast(0))

    fun label(id: Int): String = "Voice ${clamp(id) + 1}"
}

private class SupertonicGenerator(dir: File, threads: Int) : TtsGenerator {
    private val tts = OfflineTts(assetManager = null, config = SupertonicTts.buildConfig(dir, threads))
    override val sampleRate: Int = tts.sampleRate()
    override val numSpeakers: Int = tts.numSpeakers().coerceAtLeast(1)

    override fun generate(text: String, speakerId: Int, speed: Float, onChunk: (FloatArray) -> Boolean) {
        val sid = speakerId.coerceIn(0, (numSpeakers - 1).coerceAtLeast(0))
        val cfg = GenerationConfig(
            sid = sid,
            speed = speed,
            numSteps = SupertonicTts.NUM_STEPS,
            extra = mapOf("lang" to "en"),
        )
        tts.generateWithConfigAndCallback(text, cfg) { samples ->
            if (onChunk(samples)) 1 else 0
        }
    }

    override fun release() = tts.release()
}

/**
 * English voice: Supertonic 3 (int8, CPU via sherpa-onnx), created lazily. Creation and use are serialized;
 * a missing-file/config failure is cached as [TtsModelException] (see [failure], [isUsable]) while transient
 * failures are not. The owner recreates the engine when the model changes. Call [release] to free native memory.
 */
class SupertonicTts internal constructor(
    private val dir: File,
    speakerId: Int,
    speed: Float,
    private val dispatcher: CoroutineDispatcher,
    private val factory: (File) -> TtsGenerator,
) : TtsEngine {
    constructor(dir: File, speakerId: Int = 0, speed: Float = 1.0f, threads: Int = 4) :
        this(dir, speakerId, speed, Dispatchers.Default, { SupertonicGenerator(it, threads) })

    private val lock = Mutex()
    private var generator: TtsGenerator? = null
    // Voice and speed are passed per call, so changing them never reloads the model.
    @Volatile private var speakerId = speakerId
    @Volatile private var speed = speed
    @Volatile private var cachedFailure: TtsModelException? = null
    @Volatile private var closed = false
    @Volatile private var rate = 44_100

    override val sampleRate: Int get() = rate

    val failure: TtsException? get() = cachedFailure

    /** Switches voice and speed for later [synth] calls without reloading the model. */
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
                val clamped = speakerId.coerceIn(0, (gen.numSpeakers - 1).coerceAtLeast(0))
                gen.generate(text, clamped, speed, onChunk)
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

    /** Loads the model now so the first [synth] does not pay for it. Best effort. */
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
        const val NUM_STEPS = 4
        const val DURATION_PREDICTOR = "duration_predictor.int8.onnx"
        const val TEXT_ENCODER = "text_encoder.int8.onnx"
        const val VECTOR_ESTIMATOR = "vector_estimator.int8.onnx"
        const val VOCODER = "vocoder.int8.onnx"
        const val TTS_JSON = "tts.json"
        const val UNICODE_INDEXER = "unicode_indexer.bin"
        const val VOICE_STYLE = "voice.bin"

        fun resolveFiles(dir: File): SupertonicFiles {
            fun find(name: String): File =
                File(dir, name).takeIf { it.isFile }
                    ?: throw TtsModelException("Supertonic voice file $name not found in ${dir.path}", null)
            return SupertonicFiles(
                durationPredictor = find(DURATION_PREDICTOR),
                textEncoder = find(TEXT_ENCODER),
                vectorEstimator = find(VECTOR_ESTIMATOR),
                vocoder = find(VOCODER),
                ttsJson = find(TTS_JSON),
                unicodeIndexer = find(UNICODE_INDEXER),
                voiceStyle = find(VOICE_STYLE),
            )
        }

        fun buildConfig(dir: File, threads: Int = 4): OfflineTtsConfig {
            val f = resolveFiles(dir)
            return OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    supertonic = OfflineTtsSupertonicModelConfig(
                        durationPredictor = f.durationPredictor.absolutePath,
                        textEncoder = f.textEncoder.absolutePath,
                        vectorEstimator = f.vectorEstimator.absolutePath,
                        vocoder = f.vocoder.absolutePath,
                        ttsJson = f.ttsJson.absolutePath,
                        unicodeIndexer = f.unicodeIndexer.absolutePath,
                        voiceStyle = f.voiceStyle.absolutePath,
                    ),
                    numThreads = threads,
                    debug = false,
                    provider = "cpu",
                ),
            )
        }
    }
}

internal data class SupertonicFiles(
    val durationPredictor: File,
    val textEncoder: File,
    val vectorEstimator: File,
    val vocoder: File,
    val ttsJson: File,
    val unicodeIndexer: File,
    val voiceStyle: File,
)

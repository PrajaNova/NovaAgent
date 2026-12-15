package dev.draco.launcher.voice.tts

import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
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

/** Seam over the native synthesizer so [SherpaTtsEngine] logic is testable without JNI. */
internal interface TtsGenerator {
    val sampleRate: Int
    fun generate(text: String, speakerId: Int, speed: Float, onChunk: (FloatArray) -> Boolean)
    fun release()
}

private class SherpaGenerator(private val tts: OfflineTts) : TtsGenerator {
    override val sampleRate: Int = tts.sampleRate()

    override fun generate(text: String, speakerId: Int, speed: Float, onChunk: (FloatArray) -> Boolean) {
        // The callback returns 1 to continue and 0 to stop generation.
        tts.generateWithCallback(text, speakerId, speed) { samples -> if (onChunk(samples)) 1 else 0 }
    }

    override fun release() = tts.release()
}

/**
 * Lazily created sherpa-onnx synthesizer. Creation and use are serialized; a missing-file/config failure is
 * cached as [TtsModelException] (see [failure], [isUsable]) while transient failures are not. The owner
 * recreates the engine when the model changes. Call [release] to free native memory.
 */
abstract class SherpaTtsEngine internal constructor(
    private val dir: File,
    private val speakerId: Int,
    private val speed: Float,
    private val dispatcher: CoroutineDispatcher,
    private val factory: (File, Int) -> TtsGenerator,
    defaultRate: Int,
) : TtsEngine {
    private val lock = Mutex()
    private var generator: TtsGenerator? = null
    @Volatile private var cachedFailure: TtsModelException? = null
    @Volatile private var closed = false
    @Volatile private var rate = defaultRate

    override val sampleRate: Int get() = rate

    val failure: TtsException? get() = cachedFailure

    /** False once released or after a permanent model failure; the owner should rebuild the instance. */
    val isUsable: Boolean get() = !closed && cachedFailure == null

    override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
        if (text.isBlank()) return
        lock.withLock {
            if (closed) throw TtsClosedException()
            cachedFailure?.let { throw it }
            withContext(dispatcher) {
                val gen = generator ?: try {
                    factory(dir, THREADS).also { generator = it; rate = it.sampleRate }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TtsModelException) {
                    cachedFailure = e
                    throw e
                } catch (e: Throwable) {
                    throw TtsUnavailableException("Could not load voice: ${e.message}", e)
                }
                gen.generate(text, speakerId, speed, onChunk)
            }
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
        const val THREADS = 4

        fun missing(what: String, dir: File): Nothing =
            throw TtsModelException("Voice file $what not found in ${dir.path}", null)

        fun espeakDir(dir: File): File? = File(dir, "espeak-ng-data").takeIf { it.isDirectory }
    }
}

internal data class KokoroFiles(val model: File, val voices: File, val tokens: File, val lexicon: File, val espeakDir: File?)

/** English voice: Kokoro int8 multi-lang v1_0. [speakerId] 0 is the first American-female (af_*) voice. */
class KokoroTts internal constructor(
    dir: File,
    speakerId: Int,
    speed: Float,
    dispatcher: CoroutineDispatcher,
    factory: (File, Int) -> TtsGenerator,
) : SherpaTtsEngine(dir, speakerId, speed, dispatcher, factory, 24000) {
    constructor(
        dir: File,
        speakerId: Int = 0,
        speed: Float = 1.0f,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ) : this(dir, speakerId, speed, dispatcher, { d, n ->
        SherpaGenerator(OfflineTts(assetManager = null, config = buildConfig(d, n)))
    })

    internal companion object {
        fun resolveFiles(dir: File): KokoroFiles {
            fun need(name: String) = File(dir, name).takeIf { it.isFile } ?: missing(name, dir)
            val model = File(dir, "model.int8.onnx").takeIf { it.isFile } ?: need("model.onnx")
            return KokoroFiles(model, need("voices.bin"), need("tokens.txt"), need("lexicon-us-en.txt"), espeakDir(dir))
        }

        fun buildConfig(dir: File, threads: Int): OfflineTtsConfig {
            val f = resolveFiles(dir)
            val espeak = f.espeakDir
            return OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    kokoro = OfflineTtsKokoroModelConfig(
                        model = f.model.absolutePath,
                        voices = f.voices.absolutePath,
                        tokens = f.tokens.absolutePath,
                        lexicon = f.lexicon.absolutePath,
                        dataDir = espeak?.absolutePath ?: "",
                        lang = if (espeak != null) "en-us" else "",
                    ),
                    numThreads = threads,
                    provider = "cpu",
                    debug = false,
                ),
            )
        }
    }
}

internal data class PiperFiles(val model: File, val tokens: File, val espeakDir: File?)

/** Piper/VITS voice (Hindi pratham, or the light English voice). */
class PiperTts internal constructor(
    dir: File,
    speakerId: Int,
    speed: Float,
    dispatcher: CoroutineDispatcher,
    factory: (File, Int) -> TtsGenerator,
) : SherpaTtsEngine(dir, speakerId, speed, dispatcher, factory, 22050) {
    constructor(
        dir: File,
        speakerId: Int = 0,
        speed: Float = 1.0f,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ) : this(dir, speakerId, speed, dispatcher, { d, n ->
        SherpaGenerator(OfflineTts(assetManager = null, config = buildConfig(d, n)))
    })

    internal companion object {
        fun resolveFiles(dir: File): PiperFiles {
            val model = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".onnx") }?.minByOrNull { it.name }
                ?: missing("*.onnx", dir)
            val tokens = File(dir, "tokens.txt").takeIf { it.isFile } ?: missing("tokens.txt", dir)
            return PiperFiles(model, tokens, espeakDir(dir))
        }

        fun buildConfig(dir: File, threads: Int): OfflineTtsConfig {
            val f = resolveFiles(dir)
            return OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = f.model.absolutePath,
                        tokens = f.tokens.absolutePath,
                        dataDir = f.espeakDir?.absolutePath ?: "",
                    ),
                    numThreads = threads,
                    provider = "cpu",
                    debug = false,
                ),
            )
        }
    }
}

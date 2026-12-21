package com.prajanova.agent.voice.asr

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Base type for speech recognition failures. */
open class SttException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The recognizer could not be created. Transient causes (OOM, native load) are retried on the next call. */
open class SttUnavailableException(message: String, cause: Throwable?) : SttException(message, cause)

/** Model files are missing or the config is invalid. Permanent for this instance; rebuild it after a download. */
class SttModelException(message: String, cause: Throwable?) : SttUnavailableException(message, cause)

/** [MoonshineStt.release] was called; the instance can no longer decode. */
class SttClosedException : SttException("Speech recognizer was released")

internal class RawResult(val text: String, val lang: String)

/** Seam over the native recognizer so [MoonshineStt] logic is testable without JNI. */
internal interface AsrDecoder {
    fun decode(audio: FloatArray, sampleRate: Int): RawResult
    fun release()
}

private class SherpaMoonshineDecoder(private val rec: OfflineRecognizer) : AsrDecoder {
    override fun decode(audio: FloatArray, sampleRate: Int): RawResult {
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(audio, sampleRate)
            rec.decode(stream)
            val r = rec.getResult(stream)
            return RawResult(r.text, "en")
        } finally {
            stream.release()
        }
    }

    override fun release() = rec.release()
}

/**
 * [SpeechToText] backed by sherpa-onnx offline Moonshine v2 base (English).
 * The recognizer is created lazily on first use and decodes are serialized. A missing-file/config
 * failure is cached as [SttModelException] (see [failure], [isUsable]); transient creation failures
 * are not cached. Call [release] to free native memory.
 */
class MoonshineStt internal constructor(
    private val modelDir: File,
    private val threads: Int,
    private val dispatcher: CoroutineDispatcher,
    private val factory: (File, Int) -> AsrDecoder,
) : SpeechToText {

    constructor(
        modelDir: File,
        threads: Int = 4,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ) : this(modelDir, threads, dispatcher, { dir, n ->
        SherpaMoonshineDecoder(OfflineRecognizer(assetManager = null, config = buildConfig(dir, n)))
    })

    private val lock = Mutex()
    private var decoder: AsrDecoder? = null
    @Volatile private var cachedFailure: SttModelException? = null
    @Volatile private var closed = false

    /** The cached permanent failure, if any. */
    val failure: SttException? get() = cachedFailure

    /** False once released or after a permanent model failure; the owner should rebuild the instance. */
    val isUsable: Boolean get() = !closed && cachedFailure == null

    override suspend fun transcribe(audio: FloatArray, sampleRate: Int): Transcript {
        if (audio.isEmpty()) return Transcript("")
        return lock.withLock {
            if (closed) throw SttClosedException()
            cachedFailure?.let { throw it }
            withContext(dispatcher) {
                val dec = decoder ?: try {
                    factory(modelDir, threads).also { decoder = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SttModelException) {
                    cachedFailure = e
                    throw e
                } catch (e: Throwable) {
                    throw SttUnavailableException("Could not load Moonshine model: ${e.message}", e)
                }
                val r = dec.decode(audio, sampleRate)
                Transcript(dropNoiseLabel(r.text.trim()), "en")
            }
        }
    }

    /** Frees the native recognizer after any in-flight decode finishes. Idempotent; call on model delete. */
    suspend fun release() {
        lock.withLock {
            closed = true
            cachedFailure = null
            decoder?.release()
            decoder = null
        }
    }

    internal companion object {
        private val NOISE_LABELS = Regex("""(?:\[[^\]]*]|\([^)]*\)|[♪*.\s])+""")

        /** A transcript of only sound labels like "[Bell]" or "(music)" is empty, so noise never becomes a request. */
        fun dropNoiseLabel(text: String): String = if (NOISE_LABELS.matches(text)) "" else text

        const val ENCODER_NAME = "encoder_model.ort"
        const val DECODER_NAME = "decoder_model_merged.ort"
        const val TOKENS_NAME = "tokens.txt"

        /** Locates the Moonshine v2 encoder, merged decoder, and tokens files in [dir]. */
        fun resolveFiles(dir: File): MoonshineFiles {
            fun find(name: String): File =
                File(dir, name).takeIf { it.isFile }
                    ?: throw SttModelException("Moonshine model file $name not found in ${dir.path}", null)
            return MoonshineFiles(find(ENCODER_NAME), find(DECODER_NAME), find(TOKENS_NAME))
        }

        fun buildConfig(dir: File, threads: Int): OfflineRecognizerConfig {
            val f = resolveFiles(dir)
            return OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    moonshine = OfflineMoonshineModelConfig(
                        encoder = f.encoder.absolutePath,
                        mergedDecoder = f.mergedDecoder.absolutePath,
                    ),
                    tokens = f.tokens.absolutePath,
                    numThreads = threads,
                    provider = "cpu",
                    debug = false,
                ),
                decodingMethod = "greedy_search",
            )
        }
    }
}

internal data class MoonshineFiles(val encoder: File, val mergedDecoder: File, val tokens: File)

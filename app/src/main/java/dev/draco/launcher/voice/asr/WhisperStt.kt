package dev.draco.launcher.voice.asr

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Base type for speech recognition failures. */
open class SttException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The recognizer could not be created (cached; retry by creating a new [WhisperStt]). */
class SttUnavailableException(message: String, cause: Throwable?) : SttException(message, cause)

/** [WhisperStt.release] was called; the instance can no longer decode. */
class SttClosedException : SttException("Speech recognizer was released")

internal class RawResult(val text: String, val lang: String)

/** Seam over the native recognizer so [WhisperStt] logic is testable without JNI. */
internal interface AsrDecoder {
    fun decode(audio: FloatArray, sampleRate: Int): RawResult
    fun release()
}

private class SherpaDecoder(private val rec: OfflineRecognizer) : AsrDecoder {
    override fun decode(audio: FloatArray, sampleRate: Int): RawResult {
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(audio, sampleRate)
            rec.decode(stream)
            val r = rec.getResult(stream)
            return RawResult(r.text, r.lang)
        } finally {
            stream.release()
        }
    }

    override fun release() = rec.release()
}

/**
 * [SpeechToText] backed by sherpa-onnx offline Whisper (int8 encoder/decoder). Language is
 * auto-detected (English and Hindi), task is transcribe. The recognizer is created lazily on first
 * use and decodes are serialized; a creation failure is cached as [SttUnavailableException]. Call
 * [release] (e.g. when the model is deleted) to free native memory.
 */
class WhisperStt internal constructor(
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
        SherpaDecoder(OfflineRecognizer(assetManager = null, config = buildConfig(dir, n)))
    })

    private val lock = Mutex()
    private var decoder: AsrDecoder? = null
    private var failure: SttUnavailableException? = null
    private var closed = false

    override suspend fun transcribe(audio: FloatArray, sampleRate: Int): Transcript {
        if (audio.isEmpty()) return Transcript("")
        return lock.withLock {
            if (closed) throw SttClosedException()
            failure?.let { throw it }
            withContext(dispatcher) {
                val dec = decoder ?: try {
                    factory(modelDir, threads).also { decoder = it }
                } catch (e: Exception) {
                    val f = SttUnavailableException("Could not load Whisper model: ${e.message}", e)
                    failure = f
                    throw f
                }
                val r = dec.decode(audio, sampleRate)
                Transcript(r.text.trim(), normalizeLanguage(r.lang))
            }
        }
    }

    /** Frees the native recognizer after any in-flight decode finishes. Idempotent; call on model delete. */
    suspend fun release() {
        lock.withLock {
            closed = true
            failure = null
            decoder?.release()
            decoder = null
        }
    }

    internal companion object {
        /** "<|hi|>" -> "hi". */
        fun normalizeLanguage(raw: String): String =
            raw.trim().removePrefix("<|").removeSuffix("|>").trim()

        const val ENCODER_SUFFIX = "-encoder.int8.onnx"
        const val DECODER_SUFFIX = "-decoder.int8.onnx"
        const val TOKENS_SUFFIX = "-tokens.txt"

        /** Locates the Whisper int8 encoder, decoder and tokens files in [dir]. */
        fun resolveFiles(dir: File): WhisperFiles {
            val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
            fun find(suffix: String): File =
                files.filter { it.name.endsWith(suffix) }.minByOrNull { it.name }
                    ?: throw IllegalStateException("Whisper model file *$suffix not found in ${dir.path}")
            return WhisperFiles(find(ENCODER_SUFFIX), find(DECODER_SUFFIX), find(TOKENS_SUFFIX))
        }

        fun buildConfig(dir: File, threads: Int): OfflineRecognizerConfig {
            val f = resolveFiles(dir)
            return OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = f.encoder.absolutePath,
                        decoder = f.decoder.absolutePath,
                        language = "",
                        task = "transcribe",
                    ),
                    tokens = f.tokens.absolutePath,
                    numThreads = threads,
                    provider = "cpu",
                    modelType = "whisper",
                    debug = false,
                ),
                decodingMethod = "greedy_search",
            )
        }
    }
}

internal data class WhisperFiles(val encoder: File, val decoder: File, val tokens: File)

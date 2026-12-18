package com.prajanova.agent.voice.asr

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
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
 * use and decodes are serialized. A missing-file/config failure is cached as [SttModelException]
 * (see [failure], [isUsable]); transient creation failures are not cached. The owner recreates
 * WhisperStt when the model changes (download, delete, switch base/small). Call [release] first to
 * free native memory.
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
        englishOnly: Boolean = false,
    ) : this(modelDir, threads, dispatcher, { dir, n ->
        SherpaDecoder(OfflineRecognizer(assetManager = null, config = buildConfig(dir, n, englishOnly)))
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
                    throw SttUnavailableException("Could not load Whisper model: ${e.message}", e)
                }
                val r = dec.decode(audio, sampleRate)
                Transcript(dropNoiseLabel(r.text.trim()), normalizeLanguage(r.lang))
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

        /** Whisper describes sound without speech as "[Bell]" or "(music)"; a transcript of only that is empty. */
        fun dropNoiseLabel(text: String): String = if (NOISE_LABELS.matches(text)) "" else text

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
                    ?: throw SttModelException("Whisper model file *$suffix not found in ${dir.path}", null)
            return WhisperFiles(find(ENCODER_SUFFIX), find(DECODER_SUFFIX), find(TOKENS_SUFFIX))
        }

        fun buildConfig(dir: File, threads: Int, englishOnly: Boolean = false): OfflineRecognizerConfig {
            val f = resolveFiles(dir)
            return OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = f.encoder.absolutePath,
                        decoder = f.decoder.absolutePath,
                        language = if (englishOnly) "en" else "",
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

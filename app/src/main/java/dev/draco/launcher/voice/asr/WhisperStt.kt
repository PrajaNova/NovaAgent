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

/**
 * [SpeechToText] backed by sherpa-onnx offline Whisper (int8 encoder/decoder). Language is
 * auto-detected (English and Hindi), task is transcribe. The recognizer is created lazily on first
 * use and decodes are serialized; call [release] (e.g. when the model is deleted) to free native memory.
 */
class WhisperStt(
    private val modelDir: File,
    private val threads: Int = 4,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : SpeechToText {

    private val lock = Mutex()
    private var recognizer: OfflineRecognizer? = null
    private var closed = false

    override suspend fun transcribe(audio: FloatArray, sampleRate: Int): Transcript {
        if (audio.isEmpty()) return Transcript("")
        return lock.withLock {
            withContext(dispatcher) {
                check(!closed) { "WhisperStt is closed" }
                val rec = recognizer ?: OfflineRecognizer(
                    assetManager = null,
                    config = buildConfig(modelDir, threads),
                ).also { recognizer = it }
                val stream = rec.createStream()
                try {
                    stream.acceptWaveform(audio, sampleRate)
                    rec.decode(stream)
                    val result = rec.getResult(stream)
                    Transcript(result.text.trim(), result.lang.trim())
                } finally {
                    stream.release()
                }
            }
        }
    }

    /** Frees the native recognizer after any in-flight decode finishes. Idempotent; call on model delete. */
    suspend fun release() {
        lock.withLock {
            closed = true
            recognizer?.release()
            recognizer = null
        }
    }

    internal companion object {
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

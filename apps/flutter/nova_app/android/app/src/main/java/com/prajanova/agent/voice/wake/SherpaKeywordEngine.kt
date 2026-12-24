package com.prajanova.agent.voice.wake

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/**
 * [KeywordEngine] backed by sherpa-onnx's streaming zipformer [KeywordSpotter].
 *
 * Not thread-safe: [accept], [finish], [reset] and [close] must be called from one thread, and
 * never after [close]. Construction loads the native sherpa-onnx library.
 */
class SherpaKeywordEngine(
    modelDir: File,
    keywordsFile: File,
    threshold: Float = 0.25f,
    score: Float = 1.5f,
) : KeywordEngine {

    private val spotter: KeywordSpotter
    private val stream: OnlineStream

    init {
        val config = buildConfig(modelDir, keywordsFile, threshold, score)
        spotter = KeywordSpotter(assetManager = null, config = config)
        stream = spotter.createStream()
    }

    override fun accept(samples: FloatArray): Boolean {
        stream.acceptWaveform(samples, SAMPLE_RATE)
        while (spotter.isReady(stream)) {
            spotter.decode(stream)
            if (spotter.getResult(stream).keyword.isNotEmpty()) {
                return true
            }
        }
        return false
    }

    override fun finish(): Boolean = accept(FloatArray(TAIL_PADDING_SAMPLES))

    override fun reset() {
        spotter.reset(stream)
    }

    override fun close() {
        stream.release()
        spotter.release()
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val TAIL_PADDING_SAMPLES = 8_000
        const val FEATURE_DIM = 80
        const val ENCODER_FILE = "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
        const val DECODER_FILE = "decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
        const val JOINER_FILE = "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
        const val TOKENS_FILE = "tokens.txt"

        private fun requireFile(dir: File, name: String): File =
            File(dir, name).also {
                require(it.isFile) { "KWS model file $name not found in ${dir.absolutePath}" }
            }

        internal fun buildConfig(
            modelDir: File,
            keywordsFile: File,
            threshold: Float,
            score: Float,
        ): KeywordSpotterConfig {
            require(keywordsFile.isFile) { "Keywords file not found: ${keywordsFile.absolutePath}" }
            val encoder = requireFile(modelDir, ENCODER_FILE)
            val decoder = requireFile(modelDir, DECODER_FILE)
            val joiner = requireFile(modelDir, JOINER_FILE)
            val tokens = requireFile(modelDir, TOKENS_FILE)
            return KeywordSpotterConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = FEATURE_DIM),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = encoder.absolutePath,
                        decoder = decoder.absolutePath,
                        joiner = joiner.absolutePath,
                    ),
                    tokens = tokens.absolutePath,
                    numThreads = 1,
                    provider = "cpu",
                    debug = false,
                ),
                keywordsFile = keywordsFile.absolutePath,
                keywordsScore = score,
                keywordsThreshold = threshold,
            )
        }
    }
}

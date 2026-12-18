package com.prajanova.agent.voice.vad

import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import com.prajanova.agent.voice.models.ModelManager

/**
 * [VadEngine] backed by sherpa-onnx's Silero VAD model on 16 kHz mono 512-sample (32 ms) frames.
 * Uses `Vad.compute` for raw frame probability so [SpeechDetector] owns onset/hangover timing.
 *
 * Not thread-safe: the underlying native Silero state is recurrent, so [accept], [reset] and [close]
 * must all be called from a single thread (the same one feeding [SpeechDetector]), and never after
 * [close]. Construction loads the native sherpa-onnx library.
 */
class SileroVad(
    modelDir: File,
    private val threshold: Float = 0.5f,
) : VadEngine, AutoCloseable {

    private val vad: Vad

    init {
        val modelFile = resolveModelFile(modelDir)
        val config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = modelFile.absolutePath,
                threshold = threshold,
                minSilenceDuration = 0.25f,
                minSpeechDuration = 0.25f,
                windowSize = WINDOW_SIZE,
            ),
            sampleRate = SAMPLE_RATE,
            numThreads = 1,
            provider = "cpu",
            debug = false,
        )
        vad = Vad(assetManager = null, config = config)
    }

    override fun accept(samples: FloatArray): Boolean {
        require(samples.size == WINDOW_SIZE) {
            "SileroVad requires $WINDOW_SIZE-sample frames at $SAMPLE_RATE Hz, got ${samples.size}"
        }
        return vad.compute(samples) >= threshold
    }

    override fun reset() {
        vad.reset()
    }

    override fun close() {
        vad.release()
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val WINDOW_SIZE = 512

        /** Accepted model filenames, in preference order (ModelManager installs the int8 one). */
        val MODEL_FILES = listOf("silero_vad.int8.onnx", "silero_vad.onnx")

        /** Returns the Silero model in [modelDir]; other .onnx files are never accepted. */
        internal fun resolveModelFile(modelDir: File): File {
            val model = MODEL_FILES.map { File(modelDir, it) }.firstOrNull { it.isFile }
            return requireNotNull(model) {
                "No Silero VAD model (${MODEL_FILES.joinToString(" or ")}) in ${modelDir.absolutePath}"
            }
        }
    }
}

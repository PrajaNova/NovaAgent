package dev.draco.launcher.voice.vad

import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File

/**
 * [VadEngine] backed by sherpa-onnx's Silero VAD model on 16 kHz mono 512-sample (32 ms) frames.
 * Uses `Vad.compute` for raw frame probability so [SpeechDetector] owns onset/hangover timing.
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

    private fun resolveModelFile(modelDir: File): File {
        val preferred = listOf("silero_vad.int8.onnx", "silero_vad.onnx")
            .map { File(modelDir, it) }
            .firstOrNull { it.isFile }
        val fallback = preferred ?: modelDir.listFiles()
            ?.firstOrNull { it.isFile && it.extension.equals("onnx", ignoreCase = true) }
        return requireNotNull(fallback) {
            "No Silero VAD .onnx model found in ${modelDir.absolutePath}"
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val WINDOW_SIZE = 512
    }
}

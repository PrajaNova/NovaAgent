package dev.draco.launcher.voice.asr

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WhisperSttTest {
    private fun dir(vararg names: String): File =
        Files.createTempDirectory("whisper").toFile().also { d ->
            names.forEach { File(d, it).writeText("x") }
            d.deleteOnExit()
        }

    @Test
    fun resolvesInt8FilesAndIgnoresFp32() {
        val d = dir("base-encoder.int8.onnx", "base-decoder.int8.onnx", "base-encoder.onnx", "base-tokens.txt", ".verified")
        val f = WhisperStt.resolveFiles(d)
        assertEquals("base-encoder.int8.onnx", f.encoder.name)
        assertEquals("base-decoder.int8.onnx", f.decoder.name)
        assertEquals("base-tokens.txt", f.tokens.name)
    }

    @Test
    fun missingFileFails() {
        val d = dir("base-encoder.int8.onnx", "base-tokens.txt")
        assertThrows(IllegalStateException::class.java) { WhisperStt.resolveFiles(d) }
    }

    @Test
    fun configIsAutoLanguageTranscribeWithThreads() {
        val d = dir("small-encoder.int8.onnx", "small-decoder.int8.onnx", "small-tokens.txt")
        val c = WhisperStt.buildConfig(d, 4)
        val w = c.modelConfig.whisper
        assertEquals("", w.language)
        assertEquals("transcribe", w.task)
        assertEquals(1000, w.tailPaddings)
        assertEquals(4, c.modelConfig.numThreads)
        assertEquals("whisper", c.modelConfig.modelType)
        assertEquals(File(d, "small-tokens.txt").absolutePath, c.modelConfig.tokens)
        assertEquals(File(d, "small-encoder.int8.onnx").absolutePath, w.encoder)
    }
}

package dev.draco.launcher.voice.tts

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsEngineTest {
    private fun dir(vararg names: String): File =
        Files.createTempDirectory("tts").toFile().also { d ->
            names.forEach { n -> File(d, n).also { it.parentFile!!.mkdirs() }.writeText("x") }
            d.deleteOnExit()
        }

    @Test
    fun kokoroResolvesFilesAndPrefersInt8() {
        val d = dir("model.int8.onnx", "model.onnx", "voices.bin", "tokens.txt", "lexicon-us-en.txt", "lexicon-zh.txt", "espeak-ng-data/phontab")
        val f = KokoroTts.resolveFiles(d)
        assertEquals("model.int8.onnx", f.model.name)
        assertEquals("lexicon-us-en.txt", f.lexicon.name)
        assertEquals("espeak-ng-data", f.espeakDir?.name)
    }

    @Test
    fun kokoroMissingFileFails() {
        assertThrows(TtsModelException::class.java) { KokoroTts.resolveFiles(dir("model.int8.onnx", "tokens.txt")) }
    }

    @Test
    fun piperResolvesOnnxTokensAndEspeak() {
        val d = dir("hi_IN-pratham-medium.onnx", "tokens.txt", "espeak-ng-data/phontab")
        val f = PiperTts.resolveFiles(d)
        assertEquals("hi_IN-pratham-medium.onnx", f.model.name)
        assertEquals("espeak-ng-data", f.espeakDir?.name)
        assertThrows(TtsModelException::class.java) { PiperTts.resolveFiles(dir("tokens.txt")) }
    }

    private class FakeGen : TtsGenerator {
        override val sampleRate = 24000
        var released = false
        override fun generate(text: String, speakerId: Int, speed: Float, onChunk: (FloatArray) -> Boolean) {
            if (!onChunk(floatArrayOf(1f))) return
        }
        override fun release() { released = true }
    }

    @Test
    fun missingModelIsCachedButTransientFailureIsNot() = runBlocking<Unit> {
        var calls = 0
        val tts = KokoroTts(dir(), 0, 1f, Dispatchers.Default) { _, _ -> calls++; throw OutOfMemoryError("x") }
        repeat(2) { assertThrows(TtsUnavailableException::class.java) { runBlocking { tts.synth("hi") { true } } } }
        assertEquals(2, calls)
        assertTrue(tts.isUsable)

        val missing = KokoroTts(dir(), 0, 1f, Dispatchers.Default) { _, _ -> throw TtsModelException("nope", null) }
        repeat(2) { assertThrows(TtsModelException::class.java) { runBlocking { missing.synth("hi") { true } } } }
        assertFalse(missing.isUsable)
    }

    @Test
    fun synthStreamsChunksAndReleaseClosesIt() = runBlocking<Unit> {
        val gen = FakeGen()
        val tts = KokoroTts(dir(), 0, 1f, Dispatchers.Default) { _, _ -> gen }
        var n = 0
        tts.synth("hi") { n++; true }
        assertEquals(1, n)
        assertEquals(24000, tts.sampleRate)
        tts.release()
        assertTrue(gen.released)
        assertThrows(TtsClosedException::class.java) { runBlocking { tts.synth("hi") { true } } }
    }
}

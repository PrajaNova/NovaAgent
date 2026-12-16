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
        val d = dir("model.int8.onnx", "model.onnx", "voices.bin", "tokens.txt", "lexicon-us-en.txt", "lexicon-zh.txt")
        val f = KokoroTts.resolveFiles(d)
        assertEquals("model.int8.onnx", f.model.name)
        assertEquals("lexicon-us-en.txt", f.lexicon.name)
    }

    @Test
    fun kokoroConfigUsesLexiconOnly() {
        val d = dir("model.int8.onnx", "voices.bin", "tokens.txt", "lexicon-us-en.txt")
        val k = KokoroTts.buildConfig(d, 2).model.kokoro
        assertEquals(File(d, "lexicon-us-en.txt").absolutePath, k.lexicon)
        assertEquals("", k.dataDir)
        assertEquals("", k.lang)
    }

    @Test
    fun kokoroMissingFileFails() {
        assertThrows(TtsModelException::class.java) { KokoroTts.resolveFiles(dir("model.int8.onnx", "tokens.txt")) }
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
    fun changingVoiceAndSpeedReusesTheLoadedModelInsteadOfReloadingIt() = runBlocking<Unit> {
        val used = mutableListOf<Pair<Int, Float>>()
        var loads = 0
        val gen = object : TtsGenerator {
            override val sampleRate = 24000
            override fun generate(text: String, speakerId: Int, speed: Float, onChunk: (FloatArray) -> Boolean) {
                used += speakerId to speed
                onChunk(floatArrayOf(1f))
            }
            override fun release() {}
        }
        val tts = KokoroTts(dir(), 3, 1.0f, Dispatchers.Default) { _, _ -> loads++; gen }

        tts.synth("one") { true }
        tts.configure(speakerId = 18, speed = 1.2f)
        tts.synth("two") { true }

        assertEquals(1, loads)
        assertEquals(listOf(3 to 1.0f, 18 to 1.2f), used)
    }

    @Test
    fun warmUpLoadsTheModelOnceSoTheFirstSynthDoesNotPayForIt() = runBlocking<Unit> {
        var loads = 0
        val gen = FakeGen()
        val tts = KokoroTts(dir(), 0, 1f, Dispatchers.Default) { _, _ -> loads++; gen }

        tts.warmUp()
        tts.warmUp()
        assertEquals(1, loads)
        assertEquals(24000, tts.sampleRate)

        tts.synth("hi") { true }
        assertEquals(1, loads)
    }

    @Test
    fun warmUpFailureIsSwallowedAndSynthReportsIt() = runBlocking<Unit> {
        val tts = KokoroTts(dir(), 0, 1f, Dispatchers.Default) { _, _ -> throw TtsModelException("nope", null) }
        tts.warmUp() // must not throw: warming is best-effort
        assertFalse(tts.isUsable)
        assertThrows(TtsModelException::class.java) { runBlocking { tts.synth("hi") { true } } }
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

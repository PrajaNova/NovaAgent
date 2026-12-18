package com.prajanova.agent.voice.tts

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
    fun resolvesTheModelFileAndFailsWhenMissing() {
        assertEquals("pocket_tts_en_int8.litertlm", PocketTts.resolveModel(dir("pocket_tts_en_int8.litertlm")).name)
        assertThrows(TtsModelException::class.java) { PocketTts.resolveModel(dir("model.int8.onnx")) }
    }

    @Test
    fun unknownVoiceIdFallsBackToTheDefault() {
        assertEquals("marius", PocketVoices.byId(1))
        assertEquals("alba", PocketVoices.byId(27))
    }

    @Test
    fun startBufferHoldsTheFirstChunksAndFlushesShortSpeech() {
        val sizes = mutableListOf<Int>()
        val long = StartBuffer(300) { sizes += it.size; true }
        listOf(80, 80, 160, 50).forEach { long.add(FloatArray(it)) }
        long.flush()
        assertEquals(listOf(320, 50), sizes)

        sizes.clear()
        StartBuffer(300) { sizes += it.size; true }.run { add(FloatArray(80)); flush() }
        assertEquals(listOf(80), sizes)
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
        val tts = PocketTts(dir(), 3, 1.0f, Dispatchers.Default) { _ -> loads++; gen }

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
        val tts = PocketTts(dir(), 0, 1f, Dispatchers.Default) { _ -> loads++; gen }

        tts.warmUp()
        tts.warmUp()
        assertEquals(1, loads)
        assertEquals(24000, tts.sampleRate)

        tts.synth("hi") { true }
        assertEquals(1, loads)
    }

    @Test
    fun warmUpFailureIsSwallowedAndSynthReportsIt() = runBlocking<Unit> {
        val tts = PocketTts(dir(), 0, 1f, Dispatchers.Default) { _ -> throw TtsModelException("nope", null) }
        tts.warmUp() // must not throw: warming is best-effort
        assertFalse(tts.isUsable)
        assertThrows(TtsModelException::class.java) { runBlocking { tts.synth("hi") { true } } }
    }

    @Test
    fun missingModelIsCachedButTransientFailureIsNot() = runBlocking<Unit> {
        var calls = 0
        val tts = PocketTts(dir(), 0, 1f, Dispatchers.Default) { _ -> calls++; throw OutOfMemoryError("x") }
        repeat(2) { assertThrows(TtsUnavailableException::class.java) { runBlocking { tts.synth("hi") { true } } } }
        assertEquals(2, calls)
        assertTrue(tts.isUsable)

        val missing = PocketTts(dir(), 0, 1f, Dispatchers.Default) { _ -> throw TtsModelException("nope", null) }
        repeat(2) { assertThrows(TtsModelException::class.java) { runBlocking { missing.synth("hi") { true } } } }
        assertFalse(missing.isUsable)
    }

    @Test
    fun synthStreamsChunksAndReleaseClosesIt() = runBlocking<Unit> {
        val gen = FakeGen()
        val tts = PocketTts(dir(), 0, 1f, Dispatchers.Default) { _ -> gen }
        var n = 0
        tts.synth("hi") { n++; true }
        assertEquals(1, n)
        assertEquals(24000, tts.sampleRate)
        tts.release()
        assertTrue(gen.released)
        assertThrows(TtsClosedException::class.java) { runBlocking { tts.synth("hi") { true } } }
    }
}

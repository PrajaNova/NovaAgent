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
    fun resolvesSupertonicModelFilesAndFailsWhenMissing() {
        val full = dir(
            "duration_predictor.int8.onnx",
            "text_encoder.int8.onnx",
            "vector_estimator.int8.onnx",
            "vocoder.int8.onnx",
            "tts.json",
            "unicode_indexer.bin",
            "voice.bin",
        )
        val files = SupertonicTts.resolveFiles(full)
        assertEquals("duration_predictor.int8.onnx", files.durationPredictor.name)
        assertEquals("vocoder.int8.onnx", files.vocoder.name)
        assertEquals("voice.bin", files.voiceStyle.name)

        assertThrows(TtsModelException::class.java) {
            SupertonicTts.resolveFiles(dir("duration_predictor.int8.onnx", "tts.json"))
        }
    }

    @Test
    fun savedPocketSpeakerIdsAndOutOfRangeIdsClampCleanly() {
        for (oldPocketId in 0..7) {
            val clamped = SupertonicVoices.clamp(oldPocketId)
            assertTrue(clamped in 0 until SupertonicVoices.COUNT)
        }
        assertEquals(0, SupertonicVoices.clamp(-3))
        assertEquals(SupertonicVoices.COUNT - 1, SupertonicVoices.clamp(99))
        assertEquals("Voice 1", SupertonicVoices.label(0))
        assertEquals("Voice 10", SupertonicVoices.label(99))
    }

    private class FakeGen(override val numSpeakers: Int = 10) : TtsGenerator {
        override val sampleRate = 24000
        var released = false
        override fun generate(text: String, speakerId: Int, speed: Float, onChunk: (FloatArray) -> Boolean) {
            if (!onChunk(floatArrayOf(1f))) return
        }
        override fun release() { released = true }
    }

    @Test
    fun changingVoiceAndSpeedReusesTheLoadedModelAndClampsSpeaker() = runBlocking<Unit> {
        val used = mutableListOf<Pair<Int, Float>>()
        var loads = 0
        val gen = object : TtsGenerator {
            override val sampleRate = 24000
            override val numSpeakers = 10
            override fun generate(text: String, speakerId: Int, speed: Float, onChunk: (FloatArray) -> Boolean) {
                used += speakerId to speed
                onChunk(floatArrayOf(1f))
            }
            override fun release() {}
        }
        val tts = SupertonicTts(dir(), 3, 1.0f, Dispatchers.Default) { _ -> loads++; gen }

        tts.synth("one") { true }
        tts.configure(speakerId = 18, speed = 1.2f)
        tts.synth("two") { true }

        assertEquals(1, loads)
        assertEquals(listOf(3 to 1.0f, 9 to 1.2f), used)
    }

    @Test
    fun warmUpLoadsTheModelOnceSoTheFirstSynthDoesNotPayForIt() = runBlocking<Unit> {
        var loads = 0
        val gen = FakeGen()
        val tts = SupertonicTts(dir(), 0, 1f, Dispatchers.Default) { _ -> loads++; gen }

        tts.warmUp()
        tts.warmUp()
        assertEquals(1, loads)
        assertEquals(24000, tts.sampleRate)

        tts.synth("hi") { true }
        assertEquals(1, loads)
    }

    @Test
    fun warmUpFailureIsSwallowedAndSynthReportsIt() = runBlocking<Unit> {
        val tts = SupertonicTts(dir(), 0, 1f, Dispatchers.Default) { _ -> throw TtsModelException("nope", null) }
        tts.warmUp() // must not throw: warming is best-effort
        assertFalse(tts.isUsable)
        assertThrows(TtsModelException::class.java) { runBlocking { tts.synth("hi") { true } } }
    }

    @Test
    fun missingModelIsCachedButTransientFailureIsNot() = runBlocking<Unit> {
        var calls = 0
        val tts = SupertonicTts(dir(), 0, 1f, Dispatchers.Default) { _ -> calls++; throw OutOfMemoryError("x") }
        repeat(2) { assertThrows(TtsUnavailableException::class.java) { runBlocking { tts.synth("hi") { true } } } }
        assertEquals(2, calls)
        assertTrue(tts.isUsable)

        val missing = SupertonicTts(dir(), 0, 1f, Dispatchers.Default) { _ -> throw TtsModelException("nope", null) }
        repeat(2) { assertThrows(TtsModelException::class.java) { runBlocking { missing.synth("hi") { true } } } }
        assertFalse(missing.isUsable)
    }

    @Test
    fun synthStreamsChunksAndReleaseClosesIt() = runBlocking<Unit> {
        val gen = FakeGen()
        val tts = SupertonicTts(dir(), 0, 1f, Dispatchers.Default) { _ -> gen }
        var n = 0
        tts.synth("hi") { n++; true }
        assertEquals(1, n)
        assertEquals(24000, tts.sampleRate)
        tts.release()
        assertTrue(gen.released)
        assertThrows(TtsClosedException::class.java) { runBlocking { tts.synth("hi") { true } } }
    }
}

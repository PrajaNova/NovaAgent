package com.prajanova.agent.voice.asr

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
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
        assertThrows(SttModelException::class.java) { WhisperStt.resolveFiles(d) }
    }

    @Test
    fun configIsAutoLanguageTranscribeWithThreads() {
        val d = dir("small-encoder.int8.onnx", "small-decoder.int8.onnx", "small-tokens.txt")
        val c = WhisperStt.buildConfig(d, 4)
        val w = c.modelConfig.whisper
        assertEquals("", w.language)
        assertEquals("transcribe", w.task)
        assertEquals(4, c.modelConfig.numThreads)
        assertEquals("whisper", c.modelConfig.modelType)
        assertEquals(File(d, "small-tokens.txt").absolutePath, c.modelConfig.tokens)
        assertEquals(File(d, "small-encoder.int8.onnx").absolutePath, w.encoder)
    }

    @Test
    fun englishOnlyConfigForcesEnglish() {
        val d = dir("small-encoder.int8.onnx", "small-decoder.int8.onnx", "small-tokens.txt")
        assertEquals("en", WhisperStt.buildConfig(d, 4, englishOnly = true).modelConfig.whisper.language)
    }

    private class FakeDecoder : AsrDecoder {
        @Volatile var active = 0
        @Volatile var maxActive = 0
        @Volatile var released = false
        override fun decode(audio: FloatArray, sampleRate: Int): RawResult {
            synchronized(this) { active++; maxActive = maxOf(maxActive, active) }
            Thread.sleep(15)
            synchronized(this) { active-- }
            return RawResult(" hi ", "<|hi|>")
        }
        override fun release() { released = true }
    }

    private fun stt(factory: (File, Int) -> AsrDecoder) =
        WhisperStt(File("."), 4, Dispatchers.Default, factory)

    @Test
    fun decodesAreSerializedAndLanguageNormalised() = runBlocking {
        val dec = FakeDecoder()
        val s = stt { _, _ -> dec }
        val r = (1..6).map { async { s.transcribe(FloatArray(10)) } }.awaitAll()
        assertEquals(1, dec.maxActive)
        assertEquals(Transcript("hi", "hi"), r[0])
    }

    @Test
    fun missingModelFailureIsCachedAndExposed() = runBlocking {
        var attempts = 0
        val s = stt { _, _ -> attempts++; throw SttModelException("no files", null) }
        val e1 = runCatching { s.transcribe(FloatArray(10)) }.exceptionOrNull()
        val e2 = runCatching { s.transcribe(FloatArray(10)) }.exceptionOrNull()
        assertTrue(e1 is SttModelException)
        assertTrue(e2 is SttModelException)
        assertEquals(1, attempts)
        assertTrue(!s.isUsable)
        assertTrue(s.failure is SttModelException)
    }

    @Test
    fun transientFailureIsNotCached() = runBlocking {
        var attempts = 0
        val dec = FakeDecoder()
        val s = stt { _, _ -> if (attempts++ == 0) throw OutOfMemoryError("oom") else dec }
        val e1 = runCatching { s.transcribe(FloatArray(10)) }.exceptionOrNull()
        assertTrue(e1 is SttUnavailableException && e1 !is SttModelException)
        assertTrue(s.isUsable)
        assertEquals("hi", s.transcribe(FloatArray(10)).text)
        assertEquals(2, attempts)
    }

    @Test
    fun useAfterReleaseIsTypedErrorAndFreesNative() = runBlocking {
        val dec = FakeDecoder()
        val s = stt { _, _ -> dec }
        s.transcribe(FloatArray(10))
        s.release()
        assertTrue(dec.released)
        val e = runCatching { s.transcribe(FloatArray(10)) }.exceptionOrNull()
        assertTrue(e is SttClosedException)
    }

    @Test
    fun normalisesLanguageTags() {
        assertEquals("hi", WhisperStt.normalizeLanguage("<|hi|>"))
        assertEquals("en", WhisperStt.normalizeLanguage(" en "))
        assertEquals("", WhisperStt.normalizeLanguage(""))
    }

    @Test
    fun transcriptsThatOnlyDescribeNoiseAreEmpty() {
        for (t in listOf("[Bell]", "[no audio]", "(music)", "[BLANK_AUDIO] [Bell].")) {
            assertEquals("", WhisperStt.dropNoiseLabel(t))
        }
        for (t in listOf("Call mum (home)", "yes", "नमस्ते")) assertEquals(t, WhisperStt.dropNoiseLabel(t))
    }
}

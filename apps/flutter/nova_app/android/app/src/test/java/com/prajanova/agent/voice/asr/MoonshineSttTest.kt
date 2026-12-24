package com.prajanova.agent.voice.asr

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MoonshineSttTest {
    private fun dir(vararg names: String): File =
        Files.createTempDirectory("moonshine").toFile().also { d ->
            names.forEach { File(d, it).writeText("x") }
            d.deleteOnExit()
        }

    @Test
    fun resolvesMoonshineV2Files() {
        val d = dir("encoder_model.ort", "decoder_model_merged.ort", "tokens.txt", ".verified")
        val f = MoonshineStt.resolveFiles(d)
        assertEquals("encoder_model.ort", f.encoder.name)
        assertEquals("decoder_model_merged.ort", f.mergedDecoder.name)
        assertEquals("tokens.txt", f.tokens.name)
    }

    @Test
    fun missingFileFails() {
        val d = dir("encoder_model.ort", "tokens.txt")
        assertThrows(SttModelException::class.java) { MoonshineStt.resolveFiles(d) }
    }

    @Test
    fun configSetsMoonshinePathsAndThreads() {
        val d = dir("encoder_model.ort", "decoder_model_merged.ort", "tokens.txt")
        val c = MoonshineStt.buildConfig(d, 4)
        val m = c.modelConfig.moonshine
        assertEquals(4, c.modelConfig.numThreads)
        assertEquals(File(d, "tokens.txt").absolutePath, c.modelConfig.tokens)
        assertEquals(File(d, "encoder_model.ort").absolutePath, m.encoder)
        assertEquals(File(d, "decoder_model_merged.ort").absolutePath, m.mergedDecoder)
    }

    private class FakeDecoder : AsrDecoder {
        @Volatile var active = 0
        @Volatile var maxActive = 0
        @Volatile var released = false
        override fun decode(audio: FloatArray, sampleRate: Int): RawResult {
            synchronized(this) { active++; maxActive = maxOf(maxActive, active) }
            Thread.sleep(15)
            synchronized(this) { active-- }
            return RawResult(" hello world ", "en")
        }
        override fun release() { released = true }
    }

    private fun stt(factory: (File, Int) -> AsrDecoder) =
        MoonshineStt(File("."), 4, Dispatchers.Default, factory)

    @Test
    fun decodesAreSerializedAndTrimmed() = runBlocking {
        val dec = FakeDecoder()
        val s = stt { _, _ -> dec }
        val r = (1..6).map { async { s.transcribe(FloatArray(10)) } }.awaitAll()
        assertEquals(1, dec.maxActive)
        assertEquals(Transcript("hello world", "en"), r[0])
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
        assertEquals("hello world", s.transcribe(FloatArray(10)).text)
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
    fun transcriptsThatOnlyDescribeNoiseAreEmpty() {
        for (t in listOf("[Bell]", "[no audio]", "(music)", "[BLANK_AUDIO] [Bell].")) {
            assertEquals("", MoonshineStt.dropNoiseLabel(t))
        }
        for (t in listOf("Call mum (home)", "yes")) assertEquals(t, MoonshineStt.dropNoiseLabel(t))
    }
}

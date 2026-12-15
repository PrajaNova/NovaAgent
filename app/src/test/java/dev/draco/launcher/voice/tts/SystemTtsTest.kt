package dev.draco.launcher.voice.tts

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeBackend(
    val ready: Boolean = true,
    val hindi: Boolean = true,
    val script: (File, SynthListener) -> Unit = { _, l -> l.onBegin(16000, 1); l.onAudio(pcm(16384, -16384)); l.onDone() },
    val hang: Boolean = false,
) : SystemTtsBackend {
    var stops = 0
    var shutdowns = 0
    var lastFile: File? = null
    override suspend fun awaitReady(timeoutMs: Long): Boolean { if (!ready) delay(timeoutMs / 10); return ready }
    override fun isHindiAvailable() = hindi
    override fun synthesizeToFile(text: String, file: File, listener: SynthListener): Boolean {
        lastFile = file
        if (!hang) script(file, listener)
        return true
    }
    override fun stop() { stops++ }
    override fun shutdown() { shutdowns++ }
}

private fun pcm(vararg v: Int): ByteArray {
    val b = ByteBuffer.allocate(v.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    v.forEach { b.putShort(it.toShort()) }
    return b.array()
}

private fun wav(rate: Int, channels: Int, data: ByteArray): ByteArray {
    val o = ByteBuffer.allocate(44 + data.size).order(ByteOrder.LITTLE_ENDIAN)
    o.put("RIFF".toByteArray()).putInt(36 + data.size).put("WAVE".toByteArray())
    o.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate)
        .putInt(rate * channels * 2).putShort((channels * 2).toShort()).putShort(16)
    o.put("data".toByteArray()).putInt(data.size).put(data)
    return o.array()
}

class SystemTtsTest {
    private val cache: File = Files.createTempDirectory("sys-tts").toFile()

    private fun tts(b: FakeBackend, initTimeout: Long = 3000, eventTimeout: Long = 1000) =
        SystemTts(cache, 1f, Dispatchers.Default, initTimeout, eventTimeout) { b }

    private fun collect(t: SystemTts, text: String = "नमस्ते"): List<FloatArray> {
        val out = ArrayList<FloatArray>()
        runBlocking { t.synth(text) { out.add(it); true } }
        return out
    }

    @Test
    fun streamsPcm16AsFloatChunksAndReportsRate() {
        val b = FakeBackend()
        val t = tts(b)
        val chunks = collect(t)
        assertEquals(1, chunks.size)
        assertArrayEquals(floatArrayOf(0.5f, -0.5f), chunks[0], 0.0001f)
        assertEquals(16000, t.sampleRate)
        assertFalse(b.lastFile!!.exists())
    }

    @Test
    fun missingHindiThrowsTypedException() {
        val t = tts(FakeBackend(hindi = false))
        assertThrows(TtsLanguageUnavailableException::class.java) { collect(t) }
    }

    @Test
    fun initFailureIsUnavailableAndShutsDownTheBackend() {
        val b = FakeBackend(ready = false)
        val t = tts(b, initTimeout = 100)
        assertThrows(TtsUnavailableException::class.java) { collect(t) }
        assertEquals(1, b.shutdowns)
    }

    @Test
    fun stereoIsDownmixed() {
        val b = FakeBackend(script = { _, l -> l.onBegin(8000, 2); l.onAudio(pcm(16384, 0, 0, -16384)); l.onDone() })
        val c = collect(tts(b))
        assertArrayEquals(floatArrayOf(0.25f, -0.25f), c.single(), 0.0001f)
    }

    @Test
    fun fallsBackToTheWavFileWhenNoAudioCallbacksArrive() {
        val b = FakeBackend(script = { f, l -> f.writeBytes(wav(22050, 1, pcm(8192, -8192, 0))); l.onDone() })
        val t = tts(b)
        val chunks = collect(t)
        assertArrayEquals(floatArrayOf(0.25f, -0.25f, 0f), chunks.flatMap { it.toList() }.toFloatArray(), 0.0001f)
        assertEquals(22050, t.sampleRate)
        assertFalse(b.lastFile!!.exists())
    }

    @Test
    fun invalidWavFallbackIsAnError() {
        val b = FakeBackend(script = { f, l -> f.writeBytes(ByteArray(10)); l.onDone() })
        assertThrows(TtsUnavailableException::class.java) { collect(tts(b)) }
    }

    @Test
    fun consumerStoppingHaltsTheSystemEngine() {
        val b = FakeBackend(script = { _, l -> l.onBegin(16000, 1); repeat(5) { l.onAudio(pcm(1, 2)) }; l.onDone() })
        val t = tts(b)
        var n = 0
        runBlocking { t.synth("x") { n++; false } }
        assertEquals(1, n)
        assertTrue(b.stops >= 1)
        assertFalse(b.lastFile!!.exists())
    }

    @Test
    fun engineErrorIsUnavailable() {
        val b = FakeBackend(script = { _, l -> l.onError(-1) })
        assertThrows(TtsUnavailableException::class.java) { collect(tts(b)) }
    }

    @Test
    fun silentEngineTimesOut() {
        val b = FakeBackend(hang = true)
        assertThrows(TtsUnavailableException::class.java) { collect(tts(b, eventTimeout = 100)) }
        assertTrue(b.stops >= 1)
    }

    @Test
    fun releaseShutsDown() {
        val b = FakeBackend()
        val t = tts(b)
        collect(t)
        runBlocking { t.release() }
        assertEquals(1, b.shutdowns)
        assertThrows(TtsClosedException::class.java) { collect(t) }
    }
}

package com.prajanova.agent.voice.tts

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private const val PCM16 = 2
private const val PCM8 = 3
private const val PCMF = 4

private class FakeBackend(
    @Volatile var init: BackendInit = BackendInit.READY,
    val hindi: Boolean = true,
    val script: (File, SynthListener) -> Unit = { _, l -> l.onBegin(16000, 1, PCM16); l.onAudio(pcm(16384, -16384)); l.onDone() },
    val hang: Boolean = false,
) : SystemTtsBackend {
    @Volatile var stops = 0
    @Volatile var shutdowns = 0
    @Volatile var selects = 0
    @Volatile var removedListeners = 0
    @Volatile var lastFile: File? = null
    @Volatile var lastListener: SynthListener? = null
    override suspend fun awaitReady(timeoutMs: Long): BackendInit {
        if (init != BackendInit.READY) delay(timeoutMs / 10)
        return init
    }
    override fun selectHindiVoice(): Boolean { selects++; return hindi }
    override fun synthesizeToFile(text: String, file: File, listener: SynthListener): Boolean {
        lastFile = file
        lastListener = listener
        if (!hang) script(file, listener)
        return true
    }
    override fun removeListener(listener: SynthListener) {
        if (lastListener === listener) removedListeners++
    }
    override fun stop() { stops++; lastListener?.onStopped() }
    override fun shutdown() { shutdowns++ }
}

private fun pcm(vararg v: Int): ByteArray {
    val b = ByteBuffer.allocate(v.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    v.forEach { b.putShort(it.toShort()) }
    return b.array()
}

private fun wav(rate: Int, channels: Int, data: ByteArray, declaredSize: Int = data.size): ByteArray {
    val o = ByteBuffer.allocate(44 + data.size).order(ByteOrder.LITTLE_ENDIAN)
    o.put("RIFF".toByteArray()).putInt(36 + data.size).put("WAVE".toByteArray())
    o.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate)
        .putInt(rate * channels * 2).putShort((channels * 2).toShort()).putShort(16)
    o.put("data".toByteArray()).putInt(declaredSize).put(data)
    return o.array()
}

class SystemTtsTest {
    private val cache: File = Files.createTempDirectory("sys-tts").toFile()

    private fun tts(b: FakeBackend, initTimeout: Long = 3000, eventTimeout: Long = 1000, factory: () -> SystemTtsBackend = { b }) =
        SystemTts(cache, 1f, Dispatchers.Default, initTimeout, eventTimeout, factory)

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
    fun pcm8UnsignedIsConverted() {
        val b = FakeBackend(script = { _, l -> l.onBegin(8000, 1, PCM8); l.onAudio(byteArrayOf(0x80.toByte(), 0xC0.toByte(), 0x00)); l.onDone() })
        assertArrayEquals(floatArrayOf(0f, 0.5f, -1f), collect(tts(b)).single(), 0.0001f)
    }

    @Test
    fun pcmFloatIsPassedThrough() {
        val bytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.5f).putFloat(-0.25f).array()
        val b = FakeBackend(script = { _, l -> l.onBegin(24000, 1, PCMF); l.onAudio(bytes); l.onDone() })
        assertArrayEquals(floatArrayOf(0.5f, -0.25f), collect(tts(b)).single(), 0.0001f)
    }

    @Test
    fun unsupportedFormatIsATypedError() {
        val b = FakeBackend(script = { _, l -> l.onBegin(24000, 1, 99); l.onAudio(ByteArray(8)); l.onDone() })
        assertThrows(TtsUnavailableException::class.java) { collect(tts(b)) }
    }

    @Test
    fun missingHindiThrowsTypedException() {
        val t = tts(FakeBackend(hindi = false))
        assertThrows(TtsLanguageUnavailableException::class.java) { collect(t) }
    }

    @Test
    fun voiceSelectionIsCachedAcrossSentences() {
        val b = FakeBackend()
        val t = tts(b)
        collect(t); collect(t); collect(t)
        assertEquals(1, b.selects)
    }

    @Test
    fun pickHindiPrefersInstalledOfflineHindi() {
        fun v(name: String, lang: String = "hi", country: String = "IN", net: Boolean = false, missing: Boolean = false, q: Int = 300) =
            VoiceCandidate(name, lang, country, net, missing, q)
        assertNull(SystemTts.pickHindi(listOf(v("en", lang = "en"), v("net", net = true), v("gone", missing = true))))
        assertEquals("ok", SystemTts.pickHindi(listOf(v("net", net = true), v("gone", missing = true), v("ok"), v("en", lang = "en")))?.name)
        assertEquals("best", SystemTts.pickHindi(listOf(v("low", q = 200), v("best", q = 400), v("noc", country = "", q = 500)))?.name)
    }

    @Test
    fun initFailureShutsDownAndTheNextCallRebuilds() {
        val made = AtomicInteger()
        val backends = ArrayList<FakeBackend>()
        val t = tts(FakeBackend(), initTimeout = 100) {
            made.incrementAndGet()
            FakeBackend(init = if (made.get() == 1) BackendInit.FAILED else BackendInit.READY).also { backends.add(it) }
        }
        assertThrows(TtsUnavailableException::class.java) { collect(t) }
        assertEquals(1, backends[0].shutdowns)
        collect(t)
        assertEquals(2, made.get())
    }

    @Test
    fun initTimeoutKeepsThePendingBackend() {
        val made = AtomicInteger()
        val slow = FakeBackend(init = BackendInit.TIMEOUT)
        val t = tts(slow, initTimeout = 100) { made.incrementAndGet(); slow }
        assertThrows(TtsUnavailableException::class.java) { collect(t) }
        assertEquals(0, slow.shutdowns)
        slow.init = BackendInit.READY
        collect(t)
        assertEquals(1, made.get())
        assertEquals(0, slow.shutdowns)
    }

    @Test
    fun stereoIsDownmixed() {
        val b = FakeBackend(script = { _, l -> l.onBegin(8000, 2, PCM16); l.onAudio(pcm(16384, 0, 0, -16384)); l.onDone() })
        assertArrayEquals(floatArrayOf(0.25f, -0.25f), collect(tts(b)).single(), 0.0001f)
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
    fun wavWithZeroDataSizeReadsToEndOfFile() {
        val b = FakeBackend(script = { f, l -> f.writeBytes(wav(16000, 1, pcm(8192, -8192), declaredSize = 0)); l.onDone() })
        assertArrayEquals(floatArrayOf(0.25f, -0.25f), collect(tts(b)).flatMap { it.toList() }.toFloatArray(), 0.0001f)
    }

    @Test
    fun invalidWavFallbackIsAnError() {
        val b = FakeBackend(script = { f, l -> f.writeBytes(ByteArray(10)); l.onDone() })
        assertThrows(TtsUnavailableException::class.java) { collect(tts(b)) }
    }

    @Test
    fun consumerStoppingHaltsTheSystemEngine() {
        val b = FakeBackend(script = { _, l -> l.onBegin(16000, 1, PCM16); repeat(5) { l.onAudio(pcm(1, 2)) }; l.onDone() })
        var n = 0
        runBlocking { tts(b).synth("x") { n++; false } }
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
    fun releaseWhileSynthesizingEndsItPromptly() = runBlocking<Unit> {
        val b = FakeBackend(hang = true)
        val t = tts(b, eventTimeout = 10_000)
        val job = async(Dispatchers.Default) { runCatching { t.synth("x") { true } }.exceptionOrNull() }
        while (b.lastListener == null) delay(5)
        val t0 = System.nanoTime()
        t.release()
        val err = job.await()
        assertTrue("took ${(System.nanoTime() - t0) / 1_000_000} ms", (System.nanoTime() - t0) / 1_000_000 < 1500)
        assertTrue(err is TtsException)
        assertEquals(1, b.shutdowns)
    }

    @Test
    fun releaseShutsDownAndBlocksFurtherUse() {
        val b = FakeBackend()
        val t = tts(b)
        collect(t)
        runBlocking { t.release() }
        assertEquals(1, b.shutdowns)
        assertThrows(TtsClosedException::class.java) { collect(t) }
    }

    @Test
    fun orphanTempFilesAreSweptAtConstruction() {
        val orphan = File(cache, "tts-123.wav").apply { writeText("x") }
        val other = File(cache, "keep.txt").apply { writeText("x") }
        tts(FakeBackend())
        assertFalse(orphan.exists())
        assertTrue(other.exists())
    }

    @Test
    fun reChecksClosedAfterEnsureBackend() = runBlocking<Unit> {
        val gate = kotlinx.coroutines.CompletableDeferred<BackendInit>()
        val b = object : SystemTtsBackend {
            var selects = 0
            var synthCalls = 0
            var shutdowns = 0
            override suspend fun awaitReady(timeoutMs: Long) = gate.await()
            override fun selectHindiVoice(): Boolean { selects++; return true }
            override fun synthesizeToFile(text: String, file: File, listener: SynthListener): Boolean { synthCalls++; return true }
            override fun stop() {}
            override fun shutdown() { shutdowns++ }
        }
        val t = SystemTts(cache, 1f, Dispatchers.Default, 3000, 1000) { b }
        val job = async(Dispatchers.Default) { runCatching { t.synth("नमस्ते") { true } }.exceptionOrNull() }
        delay(20)
        val releaseJob = async(Dispatchers.Default) { t.release() }
        delay(20)
        gate.complete(BackendInit.READY)
        val err = job.await()
        releaseJob.await()
        assertTrue("Expected TtsClosedException, got $err", err is TtsClosedException)
        assertEquals(0, b.selects)
        assertEquals(0, b.synthCalls)
        assertEquals(1, b.shutdowns)
    }

    @Test
    fun removesListenerOnEarlyStop() {
        val b = FakeBackend(script = { _, l -> l.onBegin(16000, 1, PCM16); repeat(5) { l.onAudio(pcm(1, 2)) } })
        runBlocking { tts(b).synth("x") { false } }
        assertTrue("Expected listener removed on early stop", b.removedListeners >= 1)
    }

    @Test
    fun dropsBackendAndHindiReadyOnServiceError() {
        val created = mutableListOf<FakeBackend>()
        val t = tts(FakeBackend(), initTimeout = 100) {
            val n = created.size
            FakeBackend(
                script = { _, l ->
                    if (n == 0) l.onError(-4)
                    else { l.onBegin(16000, 1, PCM16); l.onAudio(pcm(16384)); l.onDone() }
                },
            ).also { created += it }
        }
        assertThrows(TtsUnavailableException::class.java) { collect(t) }
        assertEquals(1, created[0].shutdowns)
        collect(t)
        assertEquals(2, created.size)
        assertEquals(1, created[1].selects)
    }

    @Test
    fun nullVoiceFeaturesAreTreatedAsInstalled() {
        assertFalse(SystemTts.isNotInstalled(null))
        assertFalse(SystemTts.isNotInstalled(emptySet()))
        assertTrue(SystemTts.isNotInstalled(setOf(android.speech.tts.TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)))
    }
}

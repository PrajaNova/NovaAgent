package dev.draco.launcher.voice.tts

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeSink : AudioSink {
    val writes = CopyOnWriteArrayList<Pair<Float, Int>>() // first sample (sentence tag) and size
    val firstWrite = CompletableDeferred<Unit>()
    @Volatile var stopAt = 0L
    @Volatile var released = false
    override fun write(samples: FloatArray, sampleRate: Int) {
        writes.add(samples[0] to samples.size)
        firstWrite.complete(Unit)
    }
    override fun stop() { stopAt = System.nanoTime() }
    override fun drain() {}
    override fun release() { released = true }
}

/** Emits each sentence as [chunks] chunks of [chunkSize] samples tagged with the sentence's number. */
private open class FakeEngine(
    override val sampleRate: Int = 1000,
    val chunks: Int = 2,
    val chunkSize: Int = 100,
) : TtsEngine {
    val spoken = CopyOnWriteArrayList<String>()
    override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
        spoken.add(text)
        val tag = spoken.size.toFloat()
        for (i in 0 until chunks) if (!onChunk(FloatArray(chunkSize) { tag })) return
    }
}

class SpeechPlayerTest {
    private val sink = FakeSink()
    private var player: SpeechPlayer? = null

    @After fun tearDown() { player?.release() }

    private fun make(
        en: TtsEngine = FakeEngine(),
        hi: TtsEngine = FakeEngine(),
        maxSentences: Int = 2,
        maxSeconds: Float = 20f,
        langs: MutableList<SpeechLang>? = null,
    ) = SpeechPlayer(
        engines = { l -> langs?.add(l); if (l == SpeechLang.HI) hi else en },
        sink = sink,
        maxSentences = maxSentences,
        maxSeconds = maxSeconds,
    ).also { player = it }

    private fun <T> run(block: suspend kotlinx.coroutines.CoroutineScope.() -> T): T = runBlocking(Dispatchers.Default) { withTimeout(5000) { block() } }
    private fun text(s: String): Flow<String> = flowOf(s)

    @Test
    fun routesDevanagariToHindiAndOthersToEnglish() {
        val en = FakeEngine(); val hi = FakeEngine()
        val p = make(en, hi)
        run { p.speakStreaming(text("Hello there. नमस्ते दुनिया।")) }
        assertEquals(listOf("Hello there."), en.spoken)
        assertEquals(listOf("नमस्ते दुनिया।"), hi.spoken)
    }

    @Test
    fun stopsAfterTwoSentencesAndReportsMore() {
        val en = FakeEngine()
        val more = run { make(en).speakStreaming(text("One. Two. Three. Four.")) }
        assertEquals(listOf("One.", "Two."), en.spoken)
        assertTrue(more)
    }

    @Test
    fun exactlyTwoSentencesLeavesNothingMore() {
        val en = FakeEngine()
        assertFalse(run { make(en).speakStreaming(text("One. Two.")) })
        assertEquals(2, en.spoken.size)
    }

    @Test
    fun streamedDeltasSpeakCompleteSentencesAsTheyArrive() {
        val en = FakeEngine()
        val deltas = kotlinx.coroutines.flow.flow { listOf("Hel", "lo the", "re. How ", "are you?").forEach { emit(it) } }
        assertFalse(run { make(en).speakStreaming(deltas) })
        assertEquals(listOf("Hello there.", "How are you?"), en.spoken)
    }

    @Test
    fun twentySecondCapCutsAudioAndReportsMore() {
        // 1000 Hz, 5 chunks of 5000 samples = 5 s each: 25 s per sentence, cap 20 s.
        val en = FakeEngine(sampleRate = 1000, chunks = 5, chunkSize = 5000)
        val more = run { make(en, maxSentences = 5).speakStreaming(text("One. Two. Three.")) }
        val samples = sink.writes.sumOf { it.second }
        assertEquals(20_000, samples)
        assertEquals(listOf("One."), en.spoken)
        assertTrue(more)
    }

    @Test
    fun speakingFlagTracksPlayback() {
        val p = make()
        assertFalse(p.speaking.value)
        run {
            val job = async { p.speakStreaming(text("One.")) }
            sink.firstWrite.await()
            job.await()
        }
        assertFalse(p.speaking.value)
    }

    @Test
    fun firstAudioPlaysBeforeSecondSentenceIsSynthesised() {
        val playedFirst = AtomicBoolean(false)
        val engine = object : FakeEngine() {
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                if (text == "Two.") {
                    // Sentence 2 must not finish synthesis until sentence 1's audio reached the sink.
                    withTimeout(2000) { sink.firstWrite.await() }
                    playedFirst.set(sink.writes.isNotEmpty())
                }
                super.synth(text, onChunk)
            }
        }
        run { make(engine).speakStreaming(text("One. Two.")) }
        assertTrue(playedFirst.get())
        assertEquals(4, sink.writes.size)
    }

    @Test
    fun stopMidSentenceHaltsSinkAndSynthWithin150ms() {
        val synthStopped = AtomicLong(0)
        val endless = object : FakeEngine() {
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                try {
                    while (onChunk(FloatArray(10) { 1f })) delay(5)
                } finally {
                    synthStopped.set(System.nanoTime())
                }
            }
        }
        val p = make(endless)
        run {
            val job = async { p.speakStreaming(text("A very long sentence without end")) }
            sink.firstWrite.await()
            assertTrue(p.speaking.value)
            val t0 = System.nanoTime()
            p.stop()
            job.await()
            val sinkMs = (sink.stopAt - t0) / 1_000_000
            assertTrue("sink stopped after ${sinkMs}ms", sink.stopAt >= t0 && sinkMs < 150)
            assertTrue("synth not halted", synthStopped.get() >= t0 && (synthStopped.get() - t0) / 1_000_000 < 150)
            assertFalse(p.speaking.value)
        }
    }

    @Test
    fun releaseReleasesSink() {
        val p = make()
        p.release()
        assertTrue(sink.released)
    }
}

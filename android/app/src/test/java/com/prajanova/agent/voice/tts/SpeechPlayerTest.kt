package com.prajanova.agent.voice.tts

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
    @Volatile var begins = 0
    val stopEpochs = CopyOnWriteArrayList<Int>()
    override fun begin(): Int = ++begins
    override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {
        writes.add(samples[0] to samples.size)
        firstWrite.complete(Unit)
    }
    override fun stop() { stopAt = System.nanoTime() }
    override fun stop(epoch: Int) { stopEpochs.add(epoch); stopAt = System.nanoTime() }
    override fun drain(epoch: Int) {}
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
        gapMs: Int = 0,
        langs: MutableList<SpeechLang>? = null,
    ) = SpeechPlayer(
        engines = { l -> langs?.add(l); if (l == SpeechLang.HI) hi else en },
        sink = sink,
        maxSentences = maxSentences,
        maxSeconds = maxSeconds,
        gapMs = gapMs,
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
    fun insertsSilenceBetweenSentences() {
        val en = FakeEngine(sampleRate = 1000, chunks = 1, chunkSize = 100)
        run { make(en, gapMs = 200).speakStreaming(text("One. Two.")) }
        // sentence-1 chunk (tag 1f), 200-sample silent gap (0f), sentence-2 chunk (tag 2f)
        assertEquals(listOf(1f, 0f, 2f), sink.writes.map { it.first })
        assertEquals(listOf(100, 200, 100), sink.writes.map { it.second })
    }

    @Test
    fun outputPeakCoversTheWholeChunkNotJustItsStart() {
        val seen = CopyOnWriteArrayList<Float>()
        lateinit var p: SpeechPlayer
        val sink = object : AudioSink by sink {
            override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) { seen += p.outputPeak }
        }
        val en = object : TtsEngine {
            override val sampleRate = 1000
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                onChunk(FloatArray(300) { if (it >= 200) 0.5f else 0f }) // silent start, loud end
            }
        }
        p = SpeechPlayer(engines = { en }, sink = sink, gapMs = 0).also { player = it }
        run { p.speakStreaming(text("One.")) }
        assertEquals(listOf(0.5f), seen.toList())
        assertEquals(0f, p.outputPeak)
    }

    @Test
    fun aShortWaitForTheNextChunkDoesNotPausePlayback() {
        val drains = AtomicLong(0)
        val sink = object : AudioSink by sink {
            override fun drainKeepFocus(epoch: Int) { drains.incrementAndGet() }
        }
        val en = object : TtsEngine {
            override val sampleRate = 1000
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                repeat(3) { onChunk(FloatArray(100) { 1f }); delay(40) }
            }
        }
        val p = SpeechPlayer(engines = { en }, sink = sink, gapMs = 0).also { player = it }
        run { p.speakStreaming(text("One.")) }
        assertEquals(3, this.sink.writes.size)
        assertTrue("paused ${drains.get()} times", drains.get() <= 1) // only the one at the end
    }

    @Test
    fun noGapWhenGapMsZero() {
        val en = FakeEngine(sampleRate = 1000, chunks = 1, chunkSize = 100)
        run { make(en, gapMs = 0).speakStreaming(text("One. Two.")) }
        assertEquals(listOf(1f, 2f), sink.writes.map { it.first })
    }

    @Test
    fun stopsAfterTwoSentencesAndReportsMore() {
        val en = FakeEngine()
        val more = run { make(en).speakStreaming(text("One. Two. Three. Four.")).moreOnScreen }
        assertEquals(listOf("One.", "Two."), en.spoken)
        assertTrue(more)
    }

    @Test
    fun exactlyTwoSentencesLeavesNothingMore() {
        val en = FakeEngine()
        assertFalse(run { make(en).speakStreaming(text("One. Two.")).moreOnScreen })
        assertEquals(2, en.spoken.size)
    }

    @Test
    fun streamedDeltasSpeakCompleteSentencesAsTheyArrive() {
        val en = FakeEngine()
        val deltas = kotlinx.coroutines.flow.flow { listOf("Hel", "lo the", "re. How ", "are you?").forEach { emit(it) } }
        assertFalse(run { make(en).speakStreaming(deltas).moreOnScreen })
        assertEquals(listOf("Hello there.", "How are you?"), en.spoken)
    }

    @Test
    fun twentySecondCapCutsAudioAndReportsMore() {
        // 1000 Hz, 5 chunks of 5000 samples = 5 s each: 25 s per sentence, cap 20 s.
        val en = FakeEngine(sampleRate = 1000, chunks = 5, chunkSize = 5000)
        val more = run { make(en, maxSentences = 5).speakStreaming(text("One. Two. Three.")).moreOnScreen }
        val samples = sink.writes.sumOf { it.second }
        assertEquals(20_000, samples)
        assertEquals(listOf("One."), en.spoken)
        assertTrue(more)
    }

    @Test
    fun capIsEnforcedInsideOneLongChunk() {
        // One 25 s chunk at 1000 Hz must be truncated to exactly 20 s.
        val en = FakeEngine(sampleRate = 1000, chunks = 1, chunkSize = 25_000)
        val r = run { make(en, maxSentences = 5).speakStreaming(text("One. Two.")) }
        assertEquals(listOf(20_000), sink.writes.map { it.second })
        assertEquals(listOf("One."), en.spoken)
        assertTrue(r.moreOnScreen)
    }

    @Test
    fun elapsedTimeIsTrackedPerEngineRate() {
        // 10 s at 1000 Hz (English) then Hindi at 4000 Hz: 10 s more fits, an extra chunk does not.
        val en = FakeEngine(sampleRate = 1000, chunks = 1, chunkSize = 10_000)
        val hi = FakeEngine(sampleRate = 4000, chunks = 2, chunkSize = 40_000)
        val r = run { make(en, hi, maxSentences = 5).speakStreaming(text("Hello there. नमस्ते दुनिया।")) }
        assertEquals(listOf(10_000, 40_000), sink.writes.map { it.second })
        assertTrue(r.moreOnScreen)
    }

    @Test
    fun exactFitIsNotMore() {
        val en = FakeEngine(sampleRate = 1000, chunks = 2, chunkSize = 10_000)
        assertFalse(run { make(en).speakStreaming(text("One.")) }.moreOnScreen)
        assertEquals(20_000, sink.writes.sumOf { it.second })
    }

    @Test
    fun engineFailureIsReportedNotThrown() {
        val hi = object : FakeEngine() {
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                throw TtsLanguageUnavailableException("hi-IN")
            }
        }
        val r = run { make(hi = hi).speakStreaming(text("Hello. नमस्ते दुनिया।")) }
        assertTrue(r.error is TtsLanguageUnavailableException)
        assertTrue(r.moreOnScreen)
        assertEquals(2, sink.writes.size) // English sentence still spoken
    }

    @Test
    fun beginsSinkEachSession() {
        val p = make()
        run { p.speakStreaming(text("One.")); p.speakStreaming(text("Two.")) }
        assertEquals(2, sink.begins)
    }

    @Test
    fun stopBeforeJobStartsStillCancelsTheFlow() {
        val p = make()
        val flow = kotlinx.coroutines.flow.flow {
            emit("One.\n")
            delay(5000)
            emit("Two. ")
        }
        run {
            val job = async { p.speakStreaming(flow) }
            sink.firstWrite.await()
            p.stop()
            val t0 = System.nanoTime()
            job.await()
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 500)
        }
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
    fun playingDropsToFalseAfterDrainWhileWaitingForTextAndRestartsOnMoreText() {
        val firstDrainStarted = CompletableDeferred<Unit>()
        val releaseFirstDrain = CompletableDeferred<Unit>()
        val secondDrainStarted = CompletableDeferred<Unit>()
        val releaseSecondDrain = CompletableDeferred<Unit>()
        var drainCount = 0
        val gatingSink = object : AudioSink {
            var begins = 0
            override fun begin(): Int = ++begins
            override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {}
            override fun drain(epoch: Int) {
                when (++drainCount) {
                    1 -> {
                        firstDrainStarted.complete(Unit)
                        runBlocking { releaseFirstDrain.await() }
                    }
                    2 -> {
                        secondDrainStarted.complete(Unit)
                        runBlocking { releaseSecondDrain.await() }
                    }
                }
            }
            override fun stop() {
                releaseFirstDrain.complete(Unit)
                releaseSecondDrain.complete(Unit)
            }
            override fun stop(epoch: Int) = stop()
            override fun release() {}
        }
        val p = SpeechPlayer({ FakeEngine() }, gatingSink).also { player = it }
        val textCh = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        run {
            val job = async { p.speakStreaming(kotlinx.coroutines.flow.flow { for (s in textCh) emit(s) }) }
            textCh.trySend("First sentence.\n")
            firstDrainStarted.await()
            assertTrue(p.playing.value)
            assertTrue(p.speaking.value)

            // Finish draining while text flow stays open (waiting for more text / card)
            releaseFirstDrain.complete(Unit)
            withTimeout(1000) {
                while (p.playing.value) delay(5)
            }
            assertFalse(p.playing.value)
            assertTrue(p.speaking.value)

            // More text arrives -> playing becomes true again, then false after drain
            textCh.trySend("Second sentence.\n")
            secondDrainStarted.await()
            assertTrue(p.playing.value)
            releaseSecondDrain.complete(Unit)
            textCh.close()
            job.await()
            assertFalse(p.playing.value)
            assertFalse(p.speaking.value)
        }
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
    fun callerCancellationStopsTheSink() {
        val endless = object : FakeEngine() {
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                while (onChunk(FloatArray(10) { 1f })) delay(5)
            }
        }
        val p = make(endless)
        run {
            val job = async { p.speakStreaming(text("A long sentence")) }
            sink.firstWrite.await()
            job.cancel()
            job.join()
            assertEquals(listOf(1), sink.stopEpochs)
        }
    }

    @Test
    fun normalCompletionDoesNotStopTheSink() {
        run { make().speakStreaming(text("One.")) }
        assertTrue(sink.stopEpochs.isEmpty())
    }

    @Test
    fun stopBetweenRegistrationAndBeginSkipsBegin() {
        val p = make()
        p.afterRegister = { p.stop() }
        val r = run { p.speakStreaming(text("One. Two.")) }
        assertEquals(0, sink.begins)
        assertTrue(r.moreOnScreen)
        assertTrue(sink.writes.isEmpty())
        assertFalse(p.speaking.value)
    }

    @Test
    fun releaseReleasesSink() {
        val p = make()
        p.release()
        assertTrue(sink.released)
    }

    @Test
    fun concurrentSpeakStreamingCallsAreSerialized() {
        val activeSessions = java.util.concurrent.atomic.AtomicInteger(0)
        val maxConcurrent = java.util.concurrent.atomic.AtomicInteger(0)
        val firstInSynth = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val serializedSink = object : AudioSink {
            val begins = java.util.concurrent.atomic.AtomicInteger(0)
            override fun begin(): Int {
                val cur = activeSessions.incrementAndGet()
                maxConcurrent.accumulateAndGet(cur, ::maxOf)
                return begins.incrementAndGet()
            }
            override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {}
            override fun drain(epoch: Int) { activeSessions.decrementAndGet() }
            override fun stop() {}
            override fun stop(epoch: Int) { activeSessions.decrementAndGet() }
            override fun release() {}
        }
        val slowEngine = object : TtsEngine {
            override val sampleRate = 1000
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                if (text.startsWith("First")) {
                    firstInSynth.complete(Unit)
                    try {
                        releaseFirst.await()
                    } finally {
                        // Ensure cleanup takes a moment so unserialized caller would overlap.
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { delay(40) }
                    }
                }
                if (!onChunk(FloatArray(10) { 1f })) return
            }
        }
        val p = SpeechPlayer({ slowEngine }, serializedSink)
        player = p
        run {
            val j1 = async { p.speakStreaming(text("First sentence.")) }
            firstInSynth.await()
            val j2 = async { p.speakStreaming(text("Second sentence.")) }
            j1.await()
            j2.await()
            assertEquals(1, maxConcurrent.get())
            assertEquals(2, serializedSink.begins.get())
        }
    }

    @Test
    fun externalStopWhileQueuedOnMutexPreventsPlayback() {
        val firstInSynth = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val serializedSink = FakeSink()
        val engine = object : TtsEngine {
            override val sampleRate = 1000
            val spoken = CopyOnWriteArrayList<String>()
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                spoken += text
                if (text.startsWith("First")) {
                    firstInSynth.complete(Unit)
                    try {
                        releaseFirst.await()
                    } finally {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { delay(50) }
                    }
                }
                if (!onChunk(FloatArray(10) { 1f })) return
            }
        }
        val p = SpeechPlayer({ engine }, serializedSink)
        player = p
        run {
            val j1 = async { p.speakStreaming(text("First sentence.")) }
            firstInSynth.await()
            // Queue j2 while j1 is cleaning up inside NonCancellable, then call external stop()
            val j2 = async { p.speakStreaming(text("Second sentence.")) }
            delay(10)
            p.stop()
            val r1 = j1.await()
            val r2 = j2.await()
            assertTrue(r1.moreOnScreen)
            assertTrue(r2.moreOnScreen)
            assertFalse(engine.spoken.contains("Second sentence."))
        }
    }

    @Test
    fun midStreamDrainKeepsFocusUntilSpeakingSessionEnds() {
        val events = CopyOnWriteArrayList<String>()
        val firstDrain = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val focusSink = object : AudioSink {
            @Volatile var begins = 0
            override fun begin(): Int {
                events.add("focus+")
                return ++begins
            }
            override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {}
            override fun drain(epoch: Int) {
                events.add("drain")
                events.add("focus-")
            }
            override fun drainKeepFocus(epoch: Int) {
                events.add("drainKeepFocus")
                if (firstDrain.complete(Unit)) runBlocking { releaseFirst.await() }
            }
            override fun end(epoch: Int) {
                events.add("focus-")
            }
            override fun stop() {
                if (begins > 0) {
                    releaseFirst.complete(Unit)
                    events.add("focus-")
                }
            }
            override fun stop(epoch: Int) {
                if (begins > 0) {
                    releaseFirst.complete(Unit)
                    events.add("focus-")
                }
            }
            override fun release() {}
        }
        val p = SpeechPlayer({ FakeEngine() }, focusSink).also { player = it }
        val ch = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        run {
            val job = async { p.speakStreaming(kotlinx.coroutines.flow.flow { for (s in ch) emit(s) }) }
            ch.trySend("First.\n")
            firstDrain.await()
            assertEquals(listOf("focus+", "drainKeepFocus"), events.toList())
            releaseFirst.complete(Unit)
            withTimeout(1000) { while (p.playing.value) delay(5) }
            // Still waiting on open flow: focus must still be held (no "focus-")
            assertFalse(events.contains("focus-"))

            ch.trySend("Second.\n")
            ch.close()
            job.await()
            assertEquals("focus-", events.last())
            assertEquals(1, events.count { it == "focus+" })
            assertEquals(1, events.count { it == "focus-" })
        }
    }

    @Test
    fun talkModeCapsAllowUpTo6SentencesAnd45Seconds() {
        val en = FakeEngine(sampleRate = 1000, chunks = 1, chunkSize = 10_000) // 10 s per sentence
        val p = make(en)
        // 6 sentences at 10s each = 60s -> hits 45s cap after 45_000 samples (during sentence 5)
        val seven = "One. Two. Three. Four. Five. Six. Seven."
        val r45 = run { p.speakStreaming(text(seven), maxSentences = 6, maxSeconds = 45f) }
        assertEquals(45_000, sink.writes.sumOf { it.second })
        assertTrue(r45.moreOnScreen)

        // Short sentences: 7 sentences -> speaks 6, stops, moreOnScreen = true
        val shortEn = FakeEngine(sampleRate = 1000, chunks = 1, chunkSize = 100)
        val p2 = SpeechPlayer({ shortEn }, sink).also { player = it }
        val r6 = run { p2.speakStreaming(text(seven), maxSentences = 6, maxSeconds = 45f) }
        assertEquals(listOf("One.", "Two.", "Three.", "Four.", "Five.", "Six."), shortEn.spoken)
        assertTrue(r6.moreOnScreen)
    }

    @Test
    fun outputLevelReflectsPlayingAudioAndResetsWhenDone() {
        val gate = CompletableDeferred<Unit>()
        val gatedSink = object : AudioSink {
            @Volatile var begun = false
            override fun begin(): Int {
                begun = true
                return 1
            }
            override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {
                runBlocking { gate.await() }
            }
            override fun drain(epoch: Int) {}
            override fun drainKeepFocus(epoch: Int) {}
            override fun end(epoch: Int) {}
            override fun stop() { if (begun) gate.complete(Unit) }
            override fun stop(epoch: Int) { if (begun) gate.complete(Unit) }
            override fun release() {}
        }
        val engine = object : TtsEngine {
            override val sampleRate = 1000
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                if (!onChunk(FloatArray(100) { 0.5f })) return
            }
        }
        val p = SpeechPlayer({ engine }, gatedSink).also { player = it }
        run {
            val job = async { p.speakStreaming(text("Hello.")) }
            withTimeout(1000) { while (p.level.value <= 0f) delay(5) }
            assertTrue(p.level.value > 0.1f)
            gate.complete(Unit)
            job.await()
            assertEquals(0f, p.level.value, 0.001f)
        }
    }

    @Test
    fun levelUpdatesPer50msWindowAndDecaysDuringDrain() {
        val writeEntered = CompletableDeferred<Unit>()
        val writeRelease = CompletableDeferred<Unit>()
        val drainEntered = CompletableDeferred<Unit>()
        val drainRelease = CompletableDeferred<Unit>()
        val gatedSink = object : AudioSink {
            @Volatile var begun = false
            override fun begin(): Int {
                begun = true
                return 1
            }
            override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {
                writeEntered.complete(Unit)
                runBlocking { writeRelease.await() }
            }
            override fun drain(epoch: Int) {
                drainEntered.complete(Unit)
                runBlocking { drainRelease.await() }
            }
            override fun drainKeepFocus(epoch: Int) = drain(epoch)
            override fun end(epoch: Int) {}
            override fun stop() {
                if (begun) {
                    writeRelease.complete(Unit)
                    drainRelease.complete(Unit)
                }
            }
            override fun stop(epoch: Int) = stop()
            override fun release() {}
        }
        // Single 200 ms chunk at 1000 Hz: four 50 ms windows with distinct amplitudes.
        val chunk = FloatArray(200) { i ->
            when (i / 50) {
                0 -> 0.1f
                1 -> 0.8f
                2 -> 0.2f
                else -> 0.9f
            }
        }
        val engine = object : TtsEngine {
            override val sampleRate = 1000
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                if (!onChunk(chunk)) return
            }
        }
        val p = SpeechPlayer({ engine }, gatedSink).also { player = it }
        run {
            val job = async { p.speakStreaming(text("One long chunk.")) }
            try {
                writeEntered.await()
                // Wait long enough for later 50 ms windows (> 0.1f) to be observed while write is still active.
                withTimeout(1000) { while (p.level.value < 0.7f) delay(5) }
                val peakDuringWrite = p.level.value
                assertTrue("Expected > 0.7f window level during write, got $peakDuringWrite", peakDuringWrite > 0.7f)
                writeRelease.complete(Unit)

                drainEntered.await()
                // Wait slightly so decay step runs while drain is active, without snapping directly to 0f first.
                val samplesDuringDrain = mutableListOf<Float>()
                repeat(5) {
                    delay(20)
                    samplesDuringDrain += p.level.value
                }
                assertTrue("Expected non-zero decaying level during drain, got $samplesDuringDrain", samplesDuringDrain.any { it > 0.01f })
                assertTrue("Expected level to decay below $peakDuringWrite, got $samplesDuringDrain", samplesDuringDrain.last() < peakDuringWrite)
                drainRelease.complete(Unit)
                job.await()
                assertEquals(0f, p.level.value, 0.001f)
            } finally {
                writeRelease.complete(Unit)
                drainRelease.complete(Unit)
            }
        }
    }
}

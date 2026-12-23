package com.prajanova.agent.voice.wake

import com.prajanova.agent.voice.vad.VadEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeGateTest {

    private class FakeVadEngine(
        private val speech: (frame: FloatArray) -> Boolean = { false },
    ) : VadEngine {
        var calls = 0
            private set
        var resets = 0
            private set

        override fun accept(samples: FloatArray): Boolean {
            calls++
            return speech(samples)
        }

        override fun reset() {
            resets++
        }
    }

    private class FakeKeywordEngine(
        private val finishHit: () -> Boolean = { false },
        private val hit: (callIndex: Int, samples: FloatArray) -> Boolean = { _, _ -> false },
    ) : KeywordEngine {
        val seen = mutableListOf<FloatArray>()
        var finishes = 0
            private set
        var resets = 0
            private set

        override fun accept(samples: FloatArray): Boolean {
            val index = seen.size
            seen += samples
            return hit(index, samples)
        }

        override fun finish(): Boolean {
            finishes++
            return finishHit()
        }

        override fun reset() {
            resets++
        }

        override fun close() = Unit
    }

    private fun frame(rms: Float, size: Int = 512): FloatArray = FloatArray(size) { rms }

    @Test
    fun silenceNeverCallsVadOrKws() {
        val vad = FakeVadEngine { true }
        val kws = FakeKeywordEngine()
        val gate = WakeGate(vad, kws)

        repeat(200) {
            assertFalse(gate.accept(frame(0f)))
        }

        assertEquals(200L, gate.stats.frames)
        assertEquals(0L, gate.stats.vadFrames)
        assertEquals(0L, gate.stats.kwsFrames)
        assertEquals(0, vad.calls)
        assertTrue(kws.seen.isEmpty())
    }

    @Test
    fun loudNonSpeechCallsVadButNotKws() {
        val vad = FakeVadEngine { false }
        val kws = FakeKeywordEngine()
        val gate = WakeGate(vad, kws)

        repeat(15) {
            assertFalse(gate.accept(frame(0.1f)))
        }

        assertEquals(15L, gate.stats.frames)
        assertEquals(15L, gate.stats.vadFrames)
        assertEquals(0L, gate.stats.kwsFrames)
        assertTrue(kws.seen.isEmpty())
    }

    @Test
    fun speechFeedsPreRollThenFrames() {
        val buffered = (0 until 12).map { i -> FloatArray(512) { 0.001f + i * 0.0001f } }
        val onset = frame(0.2f)
        val live = (0 until 3).map { i -> frame(0.21f + i * 0.01f) }

        val vad = FakeVadEngine { it === onset || it in live }
        val kws = FakeKeywordEngine()
        val gate = WakeGate(vad, kws)

        buffered.forEach { assertFalse(gate.accept(it)) }
        assertTrue(kws.seen.isEmpty())

        assertFalse(gate.accept(onset))
        // ceil(300 / 32) = 10 pre-roll frames, ending with the onset frame
        assertEquals(10, kws.seen.size)
        for (i in 0 until 9) {
            assertSame("pre-roll index $i", buffered[buffered.size - 9 + i], kws.seen[i])
        }
        assertSame(onset, kws.seen[9])

        live.forEach { assertFalse(gate.accept(it)) }
        assertEquals(13, kws.seen.size)
        assertSame(live[0], kws.seen[10])
        assertSame(live[1], kws.seen[11])
        assertSame(live[2], kws.seen[12])
        assertEquals(13L, gate.stats.kwsFrames)
    }

    @Test
    fun hitReturnsTrueAndResets() {
        val vad = FakeVadEngine { true }
        val kws = FakeKeywordEngine { index, _ -> index == 2 }
        val gate = WakeGate(vad, kws)

        assertFalse(gate.accept(frame(0.001f)))
        assertFalse(gate.accept(frame(0.001f)))
        assertTrue(gate.accept(frame(0.2f)))
        assertEquals(1, kws.resets)
        assertEquals(1, vad.resets)
    }

    @Test
    fun noHitResetsKwsAfterHangover() {
        val speechFrame = frame(0.2f)
        val quietFrame = frame(0f)
        val vad = FakeVadEngine { it === speechFrame }
        val kws = FakeKeywordEngine()
        val gate = WakeGate(vad, kws, hangoverFrames = 10)

        assertFalse(gate.accept(speechFrame))
        assertEquals(0, kws.resets)
        assertEquals(0, vad.resets)

        repeat(9) {
            assertFalse(gate.accept(quietFrame))
            assertEquals("before hangover ends at frame ${it + 1}", 0, kws.resets)
            assertEquals("before hangover ends at frame ${it + 1}", 0, vad.resets)
        }

        assertFalse(gate.accept(quietFrame))
        assertEquals(1, kws.resets)
        assertEquals(1, vad.resets)
        // 1 onset frame + 10 hangover frames
        assertEquals(11, kws.seen.size)
    }

    @Test
    fun floorAdaptsToSteadyNoise() {
        val vad = FakeVadEngine { false }
        val kws = FakeKeywordEngine()
        val gate = WakeGate(vad, kws)

        repeat(300) {
            assertFalse(gate.accept(frame(0.02f)))
        }

        val vadCallsBefore = gate.stats.vadFrames
        assertTrue("expected initial noise frames to hit VAD", vadCallsBefore > 0L)

        repeat(20) {
            assertFalse(gate.accept(frame(0.02f)))
        }

        assertEquals(vadCallsBefore, gate.stats.vadFrames)
        assertEquals(0L, gate.stats.kwsFrames)
    }

    @Test
    fun statsCountAndSnapshotResetsCountersButKeepsFloor() {
        val noise = frame(0.002f)
        val loudNonSpeech = frame(0.05f)
        val speech1 = frame(0.2f)
        val speech2 = frame(0.15f)
        val vad = FakeVadEngine { it === speech1 || it === speech2 }
        val kws = FakeKeywordEngine()
        val gate = WakeGate(vad, kws)

        // 2 quiet frames adapt the floor upward without crossing minRms
        assertFalse(gate.accept(noise))
        assertFalse(gate.accept(noise))
        // 1 loud non-speech frame hits VAD only
        assertFalse(gate.accept(loudNonSpeech))
        // 2 speech frames form 1 segment; pre-roll has 3 prior frames + onset = 4, plus speech2 = 5
        assertFalse(gate.accept(speech1))
        assertFalse(gate.accept(speech2))

        val snap = gate.stats.snapshotAndReset()
        assertEquals(5L, snap.frames)
        assertEquals(3L, snap.loudFrames)
        assertEquals(3L, snap.vadFrames)
        assertEquals(2L, snap.speechFrames)
        assertEquals(1L, snap.segments)
        assertEquals(5L, snap.kwsFrames)
        assertEquals(0.2f, snap.peakRms, 1e-5f)
        assertTrue("expected non-zero noise floor", snap.floor > 0f)

        // Counters and peakRms reset; floor stays
        assertEquals(0L, gate.stats.frames)
        assertEquals(0L, gate.stats.loudFrames)
        assertEquals(0L, gate.stats.vadFrames)
        assertEquals(0L, gate.stats.speechFrames)
        assertEquals(0L, gate.stats.segments)
        assertEquals(0L, gate.stats.kwsFrames)
        assertEquals(0f, gate.stats.peakRms, 0f)
        assertEquals(snap.floor, gate.stats.floor, 0f)
    }

    @Test
    fun onSegmentReceivesExactKwsFramesOncePerSegment() {
        var nextTag = 1
        fun tagged(size: Int = 4): FloatArray {
            val base = (nextTag++).toFloat()
            return FloatArray(size) { i -> base + i * 0.01f }
        }
        fun flatten(frames: List<FloatArray>): FloatArray {
            val out = FloatArray(frames.sumOf { it.size })
            var pos = 0
            for (f in frames) {
                System.arraycopy(f, 0, out, pos, f.size)
                pos += f.size
            }
            return out
        }

        val speechFrames = HashSet<FloatArray>()
        var hitOn: FloatArray? = null
        val emitted = mutableListOf<Pair<FloatArray, Boolean>>()
        val vad = FakeVadEngine { it in speechFrames }
        val kws = FakeKeywordEngine { _, samples -> samples === hitOn }
        lateinit var gate: WakeGate
        gate = WakeGate(
            vad = vad,
            kws = kws,
            frameSamples = 4,
            preRollMs = 300,
            sampleRate = 1_000,
            minRms = 0.01f,
            floorAdapt = 0f,
            hangoverFrames = 2,
            onSegment = { emitted += it to gate.lastSegmentHit },
        )

        // Segment 1: ends by hangover (pre-roll included).
        val pre1 = tagged()
        val pre2 = tagged()
        val s1a = tagged().also { speechFrames += it }
        val s1b = tagged().also { speechFrames += it }
        val h1 = FloatArray(4)
        val h2 = FloatArray(4)
        assertFalse(gate.accept(pre1))
        assertFalse(gate.accept(pre2))
        assertFalse(gate.accept(s1a))
        assertFalse(gate.accept(s1b))
        assertTrue(emitted.isEmpty())
        assertFalse(gate.accept(h1))
        assertTrue(emitted.isEmpty())
        assertFalse(gate.accept(h2))
        assertEquals(1, emitted.size)
        assertArrayEquals(flatten(kws.seen), emitted[0].first, 0f)
        assertFalse(emitted[0].second)
        kws.seen.clear()

        // Segment 2: ends by hit.
        val pre3 = tagged()
        val s2a = tagged().also { speechFrames += it }
        val s2b = tagged().also { speechFrames += it; hitOn = it }
        assertFalse(gate.accept(pre3))
        assertFalse(gate.accept(s2a))
        assertTrue(gate.accept(s2b))
        assertEquals(2, emitted.size)
        assertArrayEquals(flatten(kws.seen), emitted[1].first, 0f)
        assertTrue(emitted[1].second)
        kws.seen.clear()
        hitOn = null

        // Segment 3: ends by explicit reset; repeated reset emits nothing.
        val pre4 = tagged()
        val s3a = tagged().also { speechFrames += it }
        assertFalse(gate.accept(pre4))
        assertFalse(gate.accept(s3a))
        assertEquals(2, emitted.size)
        gate.reset()
        gate.reset()
        assertEquals(3, emitted.size)
        assertArrayEquals(flatten(kws.seen), emitted[2].first, 0f)
        assertFalse(emitted[2].second)
    }

    @Test
    fun hitOnlyOnFinishIsReported() {
        val speechFrame = frame(0.2f)
        val quietFrame = frame(0f)
        val emitted = mutableListOf<Boolean>()
        val vad = FakeVadEngine { it === speechFrame }
        val kws = FakeKeywordEngine(finishHit = { true })
        lateinit var gate: WakeGate
        gate = WakeGate(
            vad = vad,
            kws = kws,
            hangoverFrames = 3,
            onSegment = { emitted += gate.lastSegmentHit },
        )

        val results = mutableListOf<Boolean>()
        results += gate.accept(speechFrame)
        results += gate.accept(quietFrame)
        results += gate.accept(quietFrame)
        assertEquals(0, kws.finishes)
        results += gate.accept(quietFrame)

        assertEquals(listOf(false, false, false, true), results)
        assertEquals(1, kws.finishes)
        assertEquals(1, kws.resets)
        assertEquals(listOf(true), emitted)
        assertTrue(gate.lastSegmentHit)
    }

    @Test
    fun finishNotCalledAfterHit() {
        val vad = FakeVadEngine { true }
        val kws = FakeKeywordEngine { index, _ -> index == 1 }
        val gate = WakeGate(vad, kws, hangoverFrames = 3)

        assertFalse(gate.accept(frame(0.2f)))
        assertTrue(gate.accept(frame(0.2f)))
        assertEquals(0, kws.finishes)
        assertEquals(1, kws.resets)

        // Trailing silence after hit and explicit reset/close must not call finish()
        repeat(5) { assertFalse(gate.accept(frame(0f))) }
        gate.reset()
        gate.close()
        assertEquals(0, kws.finishes)
    }
}

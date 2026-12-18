package com.prajanova.agent.voice.vad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechDetectorTest {

    private class FakeVadEngine(
        private val speechPattern: (frameIndex: Int) -> Boolean = { false },
    ) : VadEngine {
        var callCount = 0
            private set
        var resetCount = 0
            private set
        val seen = mutableListOf<FloatArray>()

        override fun accept(samples: FloatArray): Boolean {
            seen += samples
            return speechPattern(callCount++)
        }

        override fun reset() {
            resetCount++
        }
    }

    private fun frame(value: Float = 0f, size: Int = 512): FloatArray = FloatArray(size) { value }

    private fun List<DetectorEvent>.boundaries() =
        filter { it is DetectorEvent.SpeechStart || it is DetectorEvent.SpeechEnd }

    @Test
    fun silenceEmitsOnlyLevels() {
        val detector = SpeechDetector(FakeVadEngine { false })

        repeat(50) { i ->
            val value = if (i % 2 == 0) 0f else 0.002f
            val events = detector.feed(frame(value))
            assertEquals("frame $i", 1, events.size)
            assertEquals(value, (events.single() as DetectorEvent.Level).rms, 1e-6f)
        }
    }

    @Test
    fun levelIsEmittedOnIdleCandidateAndStartFrames() {
        // idle, idle, candidate, candidate, start (3rd speech frame = 96 ms)
        val detector = SpeechDetector(FakeVadEngine { idx -> idx >= 2 })
        val values = listOf(0.01f, 0.02f, 0.3f, 0.4f, 0.5f)

        val perFrame = values.map { detector.feed(frame(it)) }

        values.forEachIndexed { i, v ->
            val level = perFrame[i].first()
            assertTrue("frame $i starts with Level", level is DetectorEvent.Level)
            assertEquals(v, (level as DetectorEvent.Level).rms, 1e-5f)
        }
        assertTrue(perFrame.take(4).all { it.size == 1 })
        assertEquals(2, perFrame[4].size)
        assertSame(DetectorEvent.SpeechStart, perFrame[4][1])
    }

    @Test
    fun speech200msEmitsSpeechStart() {
        val detector = SpeechDetector(FakeVadEngine { true })

        // 7 * 32 ms = 224 ms (~200 ms speech)
        val events = (0 until 7).flatMap { detector.feed(frame(0.25f)) }

        assertEquals(listOf(DetectorEvent.SpeechStart), events.boundaries())
        val levels = events.filterIsInstance<DetectorEvent.Level>()
        assertEquals(7, levels.size)
        levels.forEach { assertEquals(0.25f, it.rms, 1e-4f) }
    }

    @Test
    fun silenceAfterSpeechEmitsSpeechEndWithPreRollAndAllAudio() {
        // 20 frames (640 ms) silence, 7 frames (~224 ms) speech, 22 frames (704 ms) silence
        val preCount = 20
        val speechCount = 7
        val trailingCount = 22

        val detector = SpeechDetector(FakeVadEngine { idx -> idx in preCount until (preCount + speechCount) })

        val events = mutableListOf<DetectorEvent>()
        for (i in 0 until preCount) events += detector.feed(frame((i + 1) * 0.001f))
        for (i in 0 until speechCount) events += detector.feed(frame(0.5f))
        // First 21 silent frames = 672 ms (< 700 ms) must NOT end speech yet
        for (i in 0 until trailingCount - 1) events += detector.feed(frame(0f))
        assertEquals(listOf(DetectorEvent.SpeechStart), events.boundaries())

        // Frame 22 = 704 ms >= 700 ms -> Level + SpeechEnd
        val endEvents = detector.feed(frame(0f))
        assertTrue(endEvents.first() is DetectorEvent.Level)
        val audio = endEvents.filterIsInstance<DetectorEvent.SpeechEnd>().single().audio

        // Pre-roll keeps 300 ms before start => ceil(300 / 32) = 10 frames (320 ms)
        val expectedPreRollFrames = 10
        assertEquals((expectedPreRollFrames + speechCount + trailingCount) * 512, audio.size)

        // Frames 0..9 dropped, frames 10..19 kept
        assertEquals((preCount - expectedPreRollFrames + 1) * 0.001f, audio[0], 1e-6f)
        assertEquals(preCount * 0.001f, audio[expectedPreRollFrames * 512 - 1], 1e-6f)
        // Speech follows pre-roll
        assertEquals(0.5f, audio[expectedPreRollFrames * 512], 1e-6f)
    }

    @Test
    fun utteranceLongerThan15SecondsForcesSpeechEnd() {
        val preCount = 5
        val detector = SpeechDetector(FakeVadEngine { idx -> idx >= preCount })

        repeat(preCount) {
            assertTrue(detector.feed(frame(0.001f)).boundaries().isEmpty())
        }

        // ceil(15_000 / 32.0) = 469 frames (15_008 ms > 15 s)
        var startCount = 0
        var endEvent: DetectorEvent.SpeechEnd? = null
        for (i in 1..470) {
            val events = detector.feed(frame(0.4f))
            startCount += events.count { it is DetectorEvent.SpeechStart }
            endEvent = events.filterIsInstance<DetectorEvent.SpeechEnd>().firstOrNull()
            if (endEvent != null) break
        }

        assertEquals(1, startCount)
        assertNotNull("Expected forced SpeechEnd after 15 s", endEvent)
        assertEquals((preCount + 469) * 512, endEvent!!.audio.size)
    }

    @Test
    fun shortClickUnder96msDoesNotStartSpeech() {
        // 2 frames (64 ms < 96 ms) speech, 1 frame silence, 2 frames speech, then silence
        val detector = SpeechDetector(FakeVadEngine { idx -> idx in 0..1 || idx in 3..4 })

        val events = (0 until 15).flatMap { detector.feed(frame(0.6f)) }
        assertTrue("Short clicks must not emit SpeechStart or SpeechEnd", events.boundaries().isEmpty())
        assertEquals(15, events.count { it is DetectorEvent.Level })
    }

    @Test
    fun resetClearsBufferedSpeechAndResetsVad() {
        val vad = FakeVadEngine { true }
        val detector = SpeechDetector(vad)

        // Two speech frames (64 ms), then reset before reaching 96 ms
        assertTrue(detector.feed(frame(0.3f)).boundaries().isEmpty())
        assertTrue(detector.feed(frame(0.3f)).boundaries().isEmpty())
        detector.reset()

        assertEquals(1, vad.resetCount)
        // Requires a full 3 frames (96 ms) again after reset
        assertTrue(detector.feed(frame(0.3f)).boundaries().isEmpty())
        assertTrue(detector.feed(frame(0.3f)).boundaries().isEmpty())
        assertEquals(listOf(DetectorEvent.SpeechStart), detector.feed(frame(0.3f)).boundaries())
    }

    @Test
    fun framesAreNotCopiedBeforeTheVad() {
        val vad = FakeVadEngine { false }
        val detector = SpeechDetector(vad)
        val input = frame(0.1f)

        detector.feed(input)

        assertSame(input, vad.seen.single())
    }

    @Test
    fun hangoverStartEmitsSpeechEndingOnceAndResumingReEmitsOnNextSilence() {
        // 3 speech (96 ms -> SpeechStart), 2 silence (hangover -> 1 SpeechEnding),
        // 2 speech (resume), 22 silence (hangover -> 1 SpeechEnding, then SpeechEnd)
        val detector = SpeechDetector(
            FakeVadEngine { idx ->
                idx in 0..2 || idx in 5..6
            },
        )
        val perFrame = (0 until 29).map { detector.feed(frame(if (it in 0..2 || it in 5..6) 0.4f else 0f)) }

        assertEquals(listOf(DetectorEvent.SpeechStart), perFrame[2].boundaries())
        assertTrue(DetectorEvent.SpeechEnding in perFrame[3])
        assertFalse(DetectorEvent.SpeechEnding in perFrame[4])
        // Speech resumed on 5..6, then silence starts again on 7
        assertTrue(DetectorEvent.SpeechEnding in perFrame[7])
        assertFalse(DetectorEvent.SpeechEnding in perFrame[8])
        assertTrue(perFrame[28].any { it is DetectorEvent.SpeechEnd })
    }
}

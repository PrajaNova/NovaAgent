package dev.draco.launcher.voice.vad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

        override fun accept(samples: FloatArray): Boolean {
            return speechPattern(callCount++)
        }

        override fun reset() {
            resetCount++
        }
    }

    private fun frame(value: Float = 0f, size: Int = 512): FloatArray = FloatArray(size) { value }

    @Test
    fun silenceEmitsNothing() {
        val vad = FakeVadEngine { false }
        val detector = SpeechDetector(vad)

        repeat(50) { i ->
            val value = if (i % 2 == 0) 0f else 0.002f
            assertNull("Expected no event on silent frame $i", detector.feed(frame(value)))
        }
    }

    @Test
    fun speech200msEmitsSpeechStart() {
        val vad = FakeVadEngine { true }
        val detector = SpeechDetector(vad)

        // 7 * 32 ms = 224 ms (~200 ms speech)
        val events = (0 until 7).mapNotNull { detector.feed(frame(0.25f)) }

        assertEquals(1, events.count { it is DetectorEvent.SpeechStart })
        assertTrue(events.first() is DetectorEvent.SpeechStart)
        val levels = events.filterIsInstance<DetectorEvent.Level>()
        assertEquals(4, levels.size)
        levels.forEach { assertEquals(0.25f, it.rms, 1e-4f) }
    }

    @Test
    fun silenceAfterSpeechEmitsSpeechEndWithPreRollAndAllAudio() {
        // 20 frames (640 ms) tagged silence, 7 frames (~224 ms) speech, 22 frames (704 ms) silence
        val preCount = 20
        val speechCount = 7
        val trailingCount = 22

        val vad = FakeVadEngine { idx -> idx in preCount until (preCount + speechCount) }
        val detector = SpeechDetector(vad)

        val events = mutableListOf<DetectorEvent>()
        for (i in 0 until preCount) {
            detector.feed(frame((i + 1) * 0.001f))?.let(events::add)
        }
        for (i in 0 until speechCount) {
            detector.feed(frame(0.5f))?.let(events::add)
        }
        // First 21 silent frames = 672 ms (< 700 ms) must NOT end speech yet
        for (i in 0 until trailingCount - 1) {
            detector.feed(frame(0f))?.let(events::add)
        }
        assertTrue(
            "Expected no SpeechEnd before 700 ms silence",
            events.none { it is DetectorEvent.SpeechEnd },
        )

        // Frame 22 = 704 ms >= 700 ms -> SpeechEnd
        val endEvent = detector.feed(frame(0f))
        assertTrue(endEvent is DetectorEvent.SpeechEnd)
        val audio = (endEvent as DetectorEvent.SpeechEnd).audio

        // Pre-roll keeps 300 ms before start => ceil(300 / 32) = 10 frames (320 ms)
        val expectedPreRollFrames = 10
        val expectedTotalFrames = expectedPreRollFrames + speechCount + trailingCount
        assertEquals(expectedTotalFrames * 512, audio.size)

        // Verify earliest frames (0..9) were dropped and frames 10..19 are preserved
        val firstKeptPreRollValue = (preCount - expectedPreRollFrames + 1) * 0.001f
        assertEquals(firstKeptPreRollValue, audio[0], 1e-6f)

        val lastPreRollSampleIdx = expectedPreRollFrames * 512 - 1
        assertEquals(preCount * 0.001f, audio[lastPreRollSampleIdx], 1e-6f)

        // Verify speech samples follow pre-roll
        val firstSpeechSampleIdx = expectedPreRollFrames * 512
        assertEquals(0.5f, audio[firstSpeechSampleIdx], 1e-6f)
    }

    @Test
    fun utteranceLongerThan15SecondsForcesSpeechEnd() {
        val preCount = 5
        val vad = FakeVadEngine { idx -> idx >= preCount }
        val detector = SpeechDetector(vad)

        repeat(preCount) {
            assertNull(detector.feed(frame(0.001f)))
        }

        // ceil(15_000 / 32.0) = 469 frames (15_008 ms > 15 s)
        var startCount = 0
        var endEvent: DetectorEvent.SpeechEnd? = null
        for (i in 1..470) {
            when (val ev = detector.feed(frame(0.4f))) {
                is DetectorEvent.SpeechStart -> startCount++
                is DetectorEvent.SpeechEnd -> {
                    endEvent = ev
                    break
                }
                else -> Unit
            }
        }

        assertEquals(1, startCount)
        assertNotNull("Expected forced SpeechEnd after 15 s", endEvent)
        assertEquals((preCount + 469) * 512, endEvent!!.audio.size)
    }

    @Test
    fun shortClickUnder96msDoesNotStartSpeech() {
        // 2 frames (64 ms < 96 ms) speech, 1 frame silence, 2 frames speech, then silence
        val vad = FakeVadEngine { idx -> idx in 0..1 || idx in 3..4 }
        val detector = SpeechDetector(vad)

        val events = (0 until 15).mapNotNull { detector.feed(frame(0.6f)) }
        assertTrue("Short clicks must not emit SpeechStart or SpeechEnd", events.isEmpty())
    }

    @Test
    fun resetClearsBufferedSpeechAndResetsVad() {
        val vad = FakeVadEngine { true }
        val detector = SpeechDetector(vad)

        // Two speech frames (64 ms), then reset before reaching 96 ms
        assertNull(detector.feed(frame(0.3f)))
        assertNull(detector.feed(frame(0.3f)))
        detector.reset()

        assertEquals(1, vad.resetCount)
        // Requires a full 3 frames (96 ms) again after reset
        assertNull(detector.feed(frame(0.3f)))
        assertNull(detector.feed(frame(0.3f)))
        assertTrue(detector.feed(frame(0.3f)) is DetectorEvent.SpeechStart)
    }
}

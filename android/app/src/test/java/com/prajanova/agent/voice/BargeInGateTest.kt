package com.prajanova.agent.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BargeInGateTest {
    private fun gate() = BargeInGate(graceMs = 1000, minRms = 0.04f, ratio = 1.5f, framesNeeded = 5)

    /** Feeds [n] identical frames starting at [startMs], 32 ms apart; returns whether any of them interrupted. */
    private fun BargeInGate.feed(n: Int, startMs: Long, vad: Boolean, mic: Float, out: Float): Boolean {
        var hit = false
        repeat(n) { i -> if (onFrame(startMs + i * 32L, vad, mic, out)) hit = true }
        return hit
    }

    @Test
    fun theAssistantHearingItselfDoesNotInterruptIt() {
        // The measured case on the S22 Ultra: mic 0.102 while the assistant plays at 0.086.
        assertFalse(gate().feed(n = 200, startMs = 1500, vad = true, mic = 0.102f, out = 0.086f))
    }

    @Test
    fun speechInTheFirstMomentsOfPlaybackIsIgnored() {
        assertFalse(gate().feed(n = 20, startMs = 0, vad = true, mic = 0.5f, out = 0.086f)) // 0..608 ms < grace
    }

    @Test
    fun clearlyLouderSustainedSpeechInterrupts() {
        assertTrue(gate().feed(n = 5, startMs = 1500, vad = true, mic = 0.30f, out = 0.086f))
    }

    @Test
    fun aBriefBlipIsNotEnough() {
        val g = gate()
        assertFalse(g.feed(n = 4, startMs = 1500, vad = true, mic = 0.30f, out = 0.086f))
    }

    @Test
    fun aQuietFrameResetsTheCount() {
        val g = gate()
        assertFalse(g.feed(n = 4, startMs = 1500, vad = true, mic = 0.30f, out = 0.086f))
        assertFalse(g.feed(n = 1, startMs = 1700, vad = false, mic = 0.30f, out = 0.086f))
        assertFalse(g.feed(n = 4, startMs = 1800, vad = true, mic = 0.30f, out = 0.086f))
    }

    @Test
    fun whenTheAssistantIsQuietAnAbsoluteFloorStillApplies() {
        assertFalse(gate().feed(n = 10, startMs = 1500, vad = true, mic = 0.03f, out = 0.0f))
        assertTrue(gate().feed(n = 5, startMs = 1500, vad = true, mic = 0.06f, out = 0.0f))
    }

    @Test
    fun noSpeechDetectedMeansNoInterruptHoweverLoud() {
        assertFalse(gate().feed(n = 50, startMs = 1500, vad = false, mic = 0.9f, out = 0.086f))
    }

    @Test
    fun echoTrailsTheOutputSoItIsComparedWithTheRecentPeakNotTheInstant() {
        val g = gate()
        g.feed(n = 40, startMs = 0, vad = true, mic = 0.1f, out = 0.086f)
        // A gap between words: the output level reads 0 but the echo is still in the mic.
        assertFalse(g.feed(n = 10, startMs = 1300, vad = true, mic = 0.1f, out = 0.0f))
    }

    @Test
    fun onceTheAssistantHasBeenQuietForAWhileTheAbsoluteFloorAppliesAgain() {
        val g = gate()
        g.feed(n = 40, startMs = 0, vad = false, mic = 0f, out = 0.086f)
        assertTrue(g.feed(n = BargeInGate.HOLD_FRAMES + 10, startMs = 1300, vad = true, mic = 0.1f, out = 0.0f))
    }

    // Measured on the S22 Ultra at full assistant volume: the mic hears about 3x the output level.
    @Test
    fun theEchoIsLearntFromTheStartOfPlayback() {
        val g = gate()
        g.feed(n = 30, startMs = 0, vad = true, mic = 0.28f, out = 0.1f) // echo at 2.8x
        assertFalse(g.feed(n = 50, startMs = 1000, vad = true, mic = 0.30f, out = 0.1f))
        assertTrue(g.feed(n = 5, startMs = 2700, vad = true, mic = 0.50f, out = 0.1f))
    }
}

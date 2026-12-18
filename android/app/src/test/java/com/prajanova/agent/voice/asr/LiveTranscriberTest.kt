package com.prajanova.agent.voice.asr

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveTranscriberTest {

    private class FakeStt(
        private val delayMs: Long = 0,
        private val nonCancellable: Boolean = false,
        private val reply: (Int) -> String,
    ) : SpeechToText {
        val calls = mutableListOf<Int>()
        val firstSamples = mutableListOf<Float>()
        var completed = 0
        override suspend fun transcribe(audio: FloatArray, sampleRate: Int): Transcript {
            calls += audio.size
            firstSamples += audio.firstOrNull() ?: 0f
            if (delayMs > 0) {
                if (nonCancellable) withContext(NonCancellable) { delay(delayMs) } else delay(delayMs)
            }
            completed++
            return Transcript(reply(audio.size), "en")
        }
    }

    private fun TestScope.make(stt: SpeechToText) = LiveTranscriber(stt, this, clockMs = { currentTime })

    private fun ramp(n: Int) = FloatArray(n) { it.toFloat() }

    @Test
    fun partialsAreThrottledToAtLeast700MsApart() = runTest {
        val stt = FakeStt { "n$it" }
        val lt = make(stt)
        lt.onAudio(FloatArray(1)); runCurrent()
        advanceTimeBy(300); lt.onAudio(FloatArray(2)); runCurrent()
        advanceTimeBy(300); lt.onAudio(FloatArray(3)); runCurrent()
        assertEquals(listOf(1), stt.calls)
        assertEquals("n1", lt.partial.value)
        advanceTimeBy(101); lt.onAudio(FloatArray(4)); runCurrent()
        assertEquals(listOf(1, 4), stt.calls)
        assertEquals("n4", lt.partial.value)
    }

    @Test
    fun throttleStartsFromDecodeCompletionAndScalesWithDecodeTime() = runTest {
        val stt = FakeStt(delayMs = 1000) { "x" }
        val lt = make(stt)
        lt.onAudio(FloatArray(1)); runCurrent()
        advanceTimeBy(1000); runCurrent() // decode finished at t=1000
        lt.onAudio(FloatArray(2)); runCurrent() // back-to-back: must be refused
        assertEquals(listOf(1), stt.calls)
        advanceTimeBy(1400) // t=2400 < 1000 + 1.5 * 1000
        lt.onAudio(FloatArray(3)); runCurrent()
        assertEquals(listOf(1), stt.calls)
        advanceTimeBy(101) // t=2501
        lt.onAudio(FloatArray(4)); runCurrent()
        assertEquals(listOf(1, 4), stt.calls)
    }

    @Test
    fun noOverlappingPartialDecodes() = runTest {
        val stt = FakeStt(delayMs = 2000) { "x" }
        val lt = make(stt)
        lt.onAudio(FloatArray(1)); runCurrent()
        advanceTimeBy(1000); lt.onAudio(FloatArray(2)); runCurrent()
        assertEquals(listOf(1), stt.calls)
    }

    @Test
    fun partialsDecodeOnlyLast12Seconds() = runTest {
        val stt = FakeStt { "x" }
        val lt = make(stt)
        lt.onAudio(ramp(20 * 16000)); runCurrent()
        assertEquals(listOf(12 * 16000), stt.calls)
        assertEquals((8 * 16000).toFloat(), stt.firstSamples.single(), 0f)
    }

    @Test
    fun finalDecodeKeepsLast28Seconds() = runTest {
        val stt = FakeStt { "x" }
        val lt = make(stt)
        lt.finish(ramp(40 * 16000))
        assertEquals(listOf(28 * 16000), stt.calls)
        assertEquals((12 * 16000).toFloat(), stt.firstSamples.single(), 0f)
    }

    @Test
    fun finishCancelsInFlightPartialAndReturnsFinal() = runTest {
        val stt = FakeStt(delayMs = 5000) { if (it == 99) "final text" else "stale partial" }
        val lt = make(stt)
        lt.onAudio(FloatArray(1)); runCurrent()
        val result = lt.finish(FloatArray(99))
        assertEquals(Transcript("final text", "en"), result)
        assertEquals("", lt.partial.value)
        assertEquals(1, stt.completed)
        assertEquals(listOf(1, 99), stt.calls)
    }

    @Test
    fun finishClearsPartial() = runTest {
        val stt = FakeStt { "t$it" }
        val lt = make(stt)
        lt.onAudio(FloatArray(1)); runCurrent()
        assertEquals("t1", lt.partial.value)
        lt.finish(FloatArray(2))
        assertEquals("", lt.partial.value)
    }

    @Test
    fun onSpeechEndingStopsSchedulingPartials() = runTest {
        val stt = FakeStt { "x" }
        val lt = make(stt)
        lt.onSpeechEnding()
        lt.onAudio(FloatArray(5)); runCurrent()
        assertTrue(stt.calls.isEmpty())
    }

    @Test
    fun finishAfterSpeechEndingReusesInFlightSameSizeDecodeWithoutExtraDecode() = runTest {
        val stt = FakeStt(delayMs = 2000, nonCancellable = true) { "hello $it" }
        val lt = make(stt)
        lt.onAudio(FloatArray(1000)); runCurrent()
        advanceTimeBy(500)
        lt.onSpeechEnding()
        val result = async { lt.finish(FloatArray(1000)) }
        advanceUntilIdle()
        assertEquals(Transcript("hello 1000", "en"), result.await())
        assertEquals(listOf(1000), stt.calls)
        assertEquals(2000L, currentTime) // waited only for the one decode, no second one
    }

    @Test
    fun finishReturnsCompletedPartialWhenSameSizeWithoutDecoding() = runTest {
        val stt = FakeStt { "done $it" }
        val lt = make(stt)
        lt.onAudio(FloatArray(1000)); runCurrent()
        lt.onSpeechEnding()
        assertEquals(Transcript("done 1000", "en"), lt.finish(FloatArray(1000)))
        assertEquals(listOf(1000), stt.calls)
    }

    @Test
    fun blankFinalBecomesEmptyTranscript() = runTest {
        val lt = make(FakeStt { "   \n " })
        assertEquals(Transcript(""), lt.finish(FloatArray(10)))
    }

    @Test
    fun resetAllowsNewUtterance() = runTest {
        val stt = FakeStt { "t$it" }
        val lt = make(stt)
        lt.onAudio(FloatArray(1)); runCurrent()
        lt.finish(FloatArray(2))
        lt.reset()
        lt.onAudio(FloatArray(3)); runCurrent()
        assertEquals("t3", lt.partial.value)
    }

    @Test
    fun finishDecodesFullAudioWhenPartialOnlyCoveredWindow() = runTest {
        val stt = FakeStt { "r$it" }
        val lt = make(stt)
        lt.onAudio(ramp(13 * 16000)); runCurrent()
        lt.onSpeechEnding()
        val r = lt.finish(ramp(13 * 16000))
        assertEquals(listOf(12 * 16000, 13 * 16000), stt.calls)
        assertEquals("r${13 * 16000}", r.text)
    }

    @Test
    fun lateNativeDecodeAfterResetDoesNotLeakIntoNextUtterance() = runTest {
        var n = 0
        val stt = FakeStt(delayMs = 2000, nonCancellable = true) { if (n++ == 0) "old" else "new" }
        val lt = make(stt)
        lt.onAudio(FloatArray(1000)); runCurrent()
        advanceTimeBy(500)
        lt.reset()
        advanceTimeBy(2000); runCurrent() // old decode finishes after reset
        assertEquals("", lt.partial.value)
        val r = async { lt.finish(FloatArray(1000)) }
        advanceUntilIdle()
        assertEquals("new", r.await().text)
        assertEquals(listOf(1000, 1000), stt.calls)
    }

    @Test
    fun lateDecodeAfterResetDoesNotDelayNextUtterancePartials() = runTest {
        val stt = FakeStt(delayMs = 2000, nonCancellable = true) { "x" }
        val lt = make(stt)
        lt.onAudio(FloatArray(10)); runCurrent()
        advanceTimeBy(500)
        lt.reset()
        advanceTimeBy(1500); runCurrent() // old finished at t=2000, would set nextAllowed ~5000
        lt.onAudio(FloatArray(20)); runCurrent()
        assertEquals(listOf(10, 20), stt.calls)
    }
}

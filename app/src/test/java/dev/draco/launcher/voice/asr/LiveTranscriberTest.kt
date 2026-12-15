package dev.draco.launcher.voice.asr

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveTranscriberTest {

    private class FakeStt(private val delayMs: Long = 0, private val reply: (Int) -> String) : SpeechToText {
        val calls = mutableListOf<Int>()
        var completed = 0
        override suspend fun transcribe(audio: FloatArray, sampleRate: Int): Transcript {
            calls += audio.size
            if (delayMs > 0) delay(delayMs)
            completed++
            return Transcript(reply(audio.size), "en")
        }
    }

    private fun TestScope.make(stt: SpeechToText) = LiveTranscriber(stt, this, clockMs = { currentTime })

    @Test
    fun partialsAreThrottledToSeven00Ms() = runTest {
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
    fun noOverlappingPartialDecodes() = runTest {
        val stt = FakeStt(delayMs = 2000) { "x" }
        val lt = make(stt)
        lt.onAudio(FloatArray(1)); runCurrent()
        advanceTimeBy(1000); lt.onAudio(FloatArray(2)); runCurrent()
        assertEquals(listOf(1), stt.calls)
    }

    @Test
    fun finishCancelsInFlightPartialAndReturnsFinal() = runTest {
        val stt = FakeStt(delayMs = 5000) { if (it == 99) "final text" else "stale partial" }
        val lt = make(stt)
        lt.onAudio(FloatArray(1)); runCurrent()
        val result = lt.finish(FloatArray(99))
        assertEquals(Transcript("final text", "en"), result)
        assertEquals("", lt.partial.value)
        assertEquals(1, stt.completed) // only the final completed
        assertTrue(stt.calls == listOf(1, 99))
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
}

package com.prajanova.agent.brain.llm

import org.junit.Assert.assertEquals
import org.junit.Test

class GenTimingTest {
    private var now = 0L
    private fun ms(n: Long) = n * 1_000_000L

    @Test
    fun reportsFirstTokenAndDecodeRate() {
        val t = GenTiming(clock = { now }, backend = "GPU", promptTokens = 120)
        now = ms(0)
        t.start()
        now = ms(600)
        t.onChunk("Hel")
        now = ms(1100)
        repeat(20) { t.onChunk("lo") } // 21 chunks total, 41 chars... 3 + 40
        assertEquals(
            "gen backend=GPU promptTok~120 ttft=600ms total=1100ms chunks=21 chars=43 " +
                "decode=40.0chunks/s outcome=done",
            t.summary("done"),
        )
    }

    @Test
    fun noOutputHasNoFirstTokenAndNoRate() {
        val t = GenTiming(clock = { now }, backend = "CPU", promptTokens = 5)
        now = 0
        t.start()
        now = ms(250)
        assertEquals(
            "gen backend=CPU promptTok~5 ttft=- total=250ms chunks=0 chars=0 decode=- outcome=error",
            t.summary("error"),
        )
    }

    @Test
    fun singleChunkHasNoDecodeRate() {
        val t = GenTiming(clock = { now }, backend = "GPU", promptTokens = 1)
        t.start()
        now = ms(300)
        t.onChunk("hi")
        assertEquals(
            "gen backend=GPU promptTok~1 ttft=300ms total=300ms chunks=1 chars=2 decode=- outcome=done",
            t.summary("done"),
        )
    }
}

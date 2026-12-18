package com.prajanova.agent.brain.llm

import com.prajanova.agent.brain.models.BuiltInModels
import com.prajanova.agent.brain.models.LlmModel
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MemoryGateTest {
    @get:Rule val tmp = TemporaryFolder()

    private val gemma = LlmModel(id = "g", name = "Gemma 4 E4B", url = "https://x/g.litertlm")
    private val gb = 1_000_000_000L

    private fun file(): File = tmp.newFile("m.litertlm").apply { writeBytes(ByteArray(10)) }

    @Test fun needPrefersMeasuredThenPinnedThenFileSize() {
        val gate = MemoryGate(availBytes = { 0 }, totalBytes = { 0 })
        assertEquals(1_500L, gate.need(gemma, 1_000))
        assertEquals(3 * gb, gate.need(gemma.copy(memoryBytes = 3 * gb), 1_000))
        assertEquals(2 * gb, gate.need(gemma.copy(memoryBytes = 3 * gb, measuredPeakBytes = 2 * gb), 1_000))
        assertEquals(3_300_000_000L, gate.need(BuiltInModels.QWEN, 977_184_032L))
    }

    @Test fun refusesWhenShort() {
        val model = gemma.copy(memoryBytes = 7 * gb)
        val gate = MemoryGate(availBytes = { 7 * gb }, totalBytes = { 12 * gb })
        val refusal = gate.check(model, file())!!
        assertEquals("Gemma 4 E4B", refusal.modelName)
        assertEquals(7 * gb + MemoryGate.RESERVE_BYTES, refusal.needBytes)
        assertEquals(7 * gb, refusal.freeBytes)
    }

    @Test fun allowsWhenEnough() {
        val model = gemma.copy(memoryBytes = 3 * gb)
        val gate = MemoryGate(availBytes = { 3 * gb + MemoryGate.RESERVE_BYTES }, totalBytes = { 12 * gb })
        assertNull(gate.check(model, file()))
    }

    @Test fun likelyTooBigUsesTotal() {
        val gate = MemoryGate(availBytes = { 0 }, totalBytes = { 12 * gb })
        assertFalse(gate.likelyTooBig(gemma.copy(memoryBytes = 6 * gb), 1))
        assertTrue(gate.likelyTooBig(gemma.copy(memoryBytes = 6 * gb + 1), 1))
        assertTrue(gate.likelyTooBig(gemma, 5 * gb)) // 7.5 GB estimated from the file
    }

    @Test fun belowMinRamWarnsEvenWhenSmall() {
        val small = gemma.copy(minTotalRamGb = 8)
        assertTrue(MemoryGate(availBytes = { 0 }, totalBytes = { 5_400_000_000L }).likelyTooBig(small, 1))
        // an 8 GB phone reports about 7.4 GB: still counts as 8
        assertFalse(MemoryGate(availBytes = { 0 }, totalBytes = { 7_400_000_000L }).belowMinRam(small))
        assertFalse(MemoryGate(availBytes = { 0 }, totalBytes = { 1 }).belowMinRam(gemma)) // unknown minimum
    }

    @Test
    fun aLongerContextAddsToEstimatesButNotToMeasuredPeaks() {
        val gate = MemoryGate(availBytes = { 0 }, totalBytes = { 0 })
        val m = com.prajanova.agent.brain.models.LlmModel(id = "m", name = "M", url = "u", memoryBytes = 3_000_000_000L)
        assertEquals(3_000_000_000L + 6_144 * LlmOptions.BYTES_PER_CONTEXT_TOKEN, gate.need(m, 1, 8_192))
        assertEquals(5L, gate.need(m.copy(measuredPeakBytes = 5L), 1, 8_192))
    }

    @Test
    fun visionNeedUsesVisionPeakOrFallsBackToEstimateNotTextPeak() {
        val gate = MemoryGate(availBytes = { 0 }, totalBytes = { 0 })
        val m = gemma.copy(memoryBytes = 3 * gb, measuredPeakBytes = 2 * gb)
        assertEquals(2 * gb, gate.need(m, 1_000, vision = false))
        assertEquals(3 * gb, gate.need(m, 1_000, vision = true))
        assertEquals(4 * gb, gate.need(m.copy(measuredVisionPeakBytes = 4 * gb), 1_000, vision = true))
    }
}

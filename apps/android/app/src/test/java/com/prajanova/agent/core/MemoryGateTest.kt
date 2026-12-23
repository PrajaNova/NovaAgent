package com.prajanova.agent.core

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

    private val gemma = LlmModel(id = "g", name = "Gemma 4 E4B", url = "https://x/g.gguf")
    private val gb = 1_000_000_000L

    private fun file(): File = tmp.newFile("m.gguf").apply { writeBytes(ByteArray(10)) }

    @Test fun needPrefersMeasuredThenPinnedThenFileSize() {
        val gate = MemoryGate(availBytes = { 0 }, totalBytes = { 0 })
        assertEquals(1_500L, gate.need(gemma, 1_000))
        assertEquals(3 * gb, gate.need(gemma.copy(memoryBytes = 3 * gb), 1_000))
        assertEquals(2 * gb, gate.need(gemma.copy(memoryBytes = 3 * gb, measuredPeakBytes = 2 * gb), 1_000))
        assertEquals(3_900_000_000L, gate.need(BuiltInModels.QWEN35_4B, 2_583_221_408L))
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
        val m = com.prajanova.agent.core.LlmModel(id = "m", name = "M", url = "u", memoryBytes = 3_000_000_000L)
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

    @Test
    fun qwen35_need_uses_measured_peak() {
        val gate = MemoryGate(availBytes = { 0 }, totalBytes = { 12 * gb })
        val qwen = BuiltInModels.QWEN35_4B
        assertEquals(3_900_000_000L, gate.need(qwen, qwen.sizeBytes!!))
        assertTrue(gate.need(qwen, qwen.sizeBytes!!, contextTokens = 4_096) < 4_500_000_000L)
        assertTrue(MemoryGate(availBytes = { 0 }, totalBytes = { 5_400_000_000L }).belowMinRam(qwen))
        assertFalse(MemoryGate(availBytes = { 0 }, totalBytes = { 7_400_000_000L }).belowMinRam(qwen))
    }

    @Test
    fun maxParametersForRamMatchesDeviceSize() {
        val gate12 = MemoryGate(availBytes = { 0 }, totalBytes = { 11_473_784L * 1024L })
        val gate8 = MemoryGate(availBytes = { 0 }, totalBytes = { 7_400_000_000L })
        val p12 = gate12.maxParametersForRam()
        val p8 = gate8.maxParametersForRam()
        assertTrue("expected 4B..6B for 12 GB, got $p12", p12 in 4_000_000_000L..6_000_000_000L)
        assertTrue("expected 8 GB < 12 GB, got $p8 vs $p12", p8 in 1L until p12)
        assertEquals(0L, gate12.maxParametersForRam(0L))
    }

    @Test
    fun maxRecommendedParametersForRamUsesQuarterRamBudget() {
        val gate12 = MemoryGate(availBytes = { 0 }, totalBytes = { 11_473_784L * 1024L })
        val gate8 = MemoryGate(availBytes = { 0 }, totalBytes = { 8_000_000_000L })
        val gate16 = MemoryGate(availBytes = { 0 }, totalBytes = { 16_000_000_000L })
        val r12 = gate12.maxRecommendedParametersForRam()
        val r8 = gate8.maxRecommendedParametersForRam()
        val r16 = gate16.maxRecommendedParametersForRam()
        assertTrue("expected ~3.48B for S22 Ultra, got $r12", r12 in 3_400_000_000L..3_500_000_000L)
        assertTrue("expected 8 GB < 12 GB < 16 GB, got $r8 / $r12 / $r16", r8 in 1L until r12 && r12 < r16)
        assertEquals(0L, gate12.maxRecommendedParametersForRam(0L))
    }

    @Test
    fun recommendedFileDelegatesToRustRule() {
        val gate12 = MemoryGate(availBytes = { 0 }, totalBytes = { 11_473_784L * 1024L })
        assertEquals(
            "Qwen3.5-2B-Q4_0.gguf",
            gate12.recommendedFile(
                architecture = "qwen35",
                parameterCount = 2_200_000_000L,
                files = listOf("Qwen3.5-2B-Q4_K_M.gguf", "Qwen3.5-2B-Q4_0.gguf"),
            ),
        )
        assertNull(
            gate12.recommendedFile(
                architecture = "qwen35",
                parameterCount = 4_200_000_000L,
                files = listOf("Qwen3.5-4B-Q4_K_M.gguf"),
            ),
        )
        assertEquals(
            "Llama-3.2-3B-Q4_K_M.gguf",
            gate12.recommendedFile(
                architecture = "llama",
                parameterCount = 3_200_000_000L,
                files = listOf("Llama-3.2-3B-Q4_K_M.gguf"),
            ),
        )
    }
}

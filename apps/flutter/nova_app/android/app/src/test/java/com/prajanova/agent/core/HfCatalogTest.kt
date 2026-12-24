package com.prajanova.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HfCatalogTest {
    @Test
    fun minTotalRamGbMapsFileSizeBuckets() {
        assertNull(minTotalRamGbForSize(null))
        assertEquals(4, minTotalRamGbForSize(1_499_999_999L))
        assertEquals(6, minTotalRamGbForSize(1_500_000_000L))
        assertEquals(6, minTotalRamGbForSize(2_583_221_408L))
        assertEquals(8, minTotalRamGbForSize(3_000_000_000L))
        assertEquals(8, minTotalRamGbForSize(4_499_999_999L))
        assertEquals(12, minTotalRamGbForSize(4_500_000_000L))
        assertEquals(12, minTotalRamGbForSize(6_999_999_999L))
        assertNull(minTotalRamGbForSize(7_000_000_000L))
    }

    @Test
    fun toLlmModelKeepsVisionFalseAndSetsMinRamAndTools() {
        val entry = HfCatalogEntry(
            id = "unsloth/Qwen3.5-4B-GGUF",
            name = "Qwen3.5-4B-GGUF",
            sha = "e87f176479d0855a907a41277aca2f8ee7a09523",
            fileName = "Qwen3.5-4B-Q4_0.gguf",
            downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/e87f176479d0855a907a41277aca2f8ee7a09523/Qwen3.5-4B-Q4_0.gguf",
            downloads = 2_164_037L,
            likes = 670L,
            lastModified = "2026-12-01T10:00:00.000Z",
            tags = listOf("gguf", "image-text-to-text"),
            vision = true,
            audioInput = false,
            reasoning = true,
            tools = true,
            longContext = false,
            moe = false,
            quantization = "Q4_0",
            contextWindow = 262_144,
            languages = listOf("en"),
            needsSignIn = false,
            sizeBytes = 2_583_221_408L,
            sha256 = "298fcb5fe7a77ccc79745ae24751560c5ac56874caff4bb39b1f2055bd72b8bb",
        )

        val model = entry.toLlmModel()
        assertFalse(model.vision)
        assertTrue(model.tools)
        assertEquals(6, model.minTotalRamGb)
        assertNull(model.memoryBytes)
        assertNull(model.measuredPeakBytes)
        assertEquals(2_583_221_408L, model.sizeBytes)
        assertEquals(262_144, model.maxContextTokens)
    }

    @Test
    fun queryDefaultsToPlainUnfilteredSearch() {
        val plain = HfQuery()
        val recommended = HfQuery(maxParameters = 5_930_784_995L, recommendedOnly = true)
        assertTrue(plain.isDefault)
        assertFalse(recommended.isDefault)
        assertNull(HfQuery(maxParameters = 0L).normalized().maxParameters)
    }
}

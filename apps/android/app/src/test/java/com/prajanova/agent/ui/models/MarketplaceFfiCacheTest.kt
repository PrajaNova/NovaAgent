package com.prajanova.agent.ui.models

import com.prajanova.agent.core.LlmModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarketplaceFfiCacheTest {
    @Test
    fun cachesLikelyTooBigByEntryFileAndSize() {
        var calls = 0
        val cache = MarketplaceFfiCache(
            likelyTooBigFn = { _, size ->
                calls++
                size > 4_000_000_000L
            },
            recommendedFileFn = { _, _, _ -> null },
            quantLabelFn = { null },
        )
        val model = LlmModel(id = "repo/m", name = "M", url = "https://example.com/m.gguf")

        assertFalse(cache.likelyTooBig("repo/m", "q4.gguf", 2_000_000_000L) { model })
        assertFalse(cache.likelyTooBig("repo/m", "q4.gguf", 2_000_000_000L) { model })
        assertEquals(1, calls)

        assertTrue(cache.likelyTooBig("repo/m", "q8.gguf", 5_000_000_000L) { model })
        assertTrue(cache.likelyTooBig("repo/m", "q4.gguf", 5_000_000_000L) { model })
        assertEquals(3, calls)
    }

    @Test
    fun cachesRecommendedFileByEntryAndShaIncludingNull() {
        var calls = 0
        val cache = MarketplaceFfiCache(
            likelyTooBigFn = { _, _ -> false },
            recommendedFileFn = { arch, _, files ->
                calls++
                if (arch == "qwen35") files.firstOrNull() else null
            },
            quantLabelFn = { null },
        )

        assertEquals("a.gguf", cache.recommendedFile("repo/a", "sha1", "qwen35", 2_000_000_000L, listOf("a.gguf")))
        assertEquals("a.gguf", cache.recommendedFile("repo/a", "sha1", "qwen35", 2_000_000_000L, listOf("a.gguf")))
        assertEquals("a.gguf", cache.peekRecommended("repo/a", "sha1"))
        assertEquals(1, calls)

        assertNull(cache.recommendedFile("repo/b", "sha1", "other", 2_000_000_000L, listOf("b.gguf")))
        assertNull(cache.recommendedFile("repo/b", "sha1", "other", 2_000_000_000L, listOf("b.gguf")))
        assertEquals(2, calls)

        assertEquals("a2.gguf", cache.recommendedFile("repo/a", "sha2", "qwen35", 2_000_000_000L, listOf("a2.gguf")))
        assertEquals(3, calls)
    }

    @Test
    fun cachesQuantLabelIncludingNull() {
        var calls = 0
        val cache = MarketplaceFfiCache(
            likelyTooBigFn = { _, _ -> false },
            recommendedFileFn = { _, _, _ -> null },
            quantLabelFn = { file ->
                calls++
                if (file.contains("Q4_0")) "Q4_0" else null
            },
        )

        assertEquals("Q4_0", cache.quantLabel("model-Q4_0.gguf"))
        assertEquals("Q4_0", cache.quantLabel("model-Q4_0.gguf"))
        assertNull(cache.quantLabel("model.gguf"))
        assertNull(cache.quantLabel("model.gguf"))
        assertEquals(2, calls)
    }
}

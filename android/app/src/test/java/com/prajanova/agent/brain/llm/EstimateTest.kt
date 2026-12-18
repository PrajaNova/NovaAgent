package com.prajanova.agent.brain.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EstimateTest {
    @Test
    fun devanagariCountsAboutOneTokenPerCodePoint() {
        // 6 code points + 4 template tokens.
        assertEquals(10, LlmRequest(user = "नमस्ते").estimatedPromptTokens())
    }

    @Test
    fun latinCountsAboutOneTokenPerThreeAndAHalfChars() {
        // ceil(14 / 3.5) = 4, + 4 template tokens.
        assertEquals(8, LlmRequest(user = "hello world!!!").estimatedPromptTokens())
    }

    @Test
    fun hindiCostsFarMoreThanEnglishOfTheSameLength() {
        val hindi = LlmRequest(user = "म".repeat(350)).estimatedPromptTokens()
        val english = LlmRequest(user = "m".repeat(350)).estimatedPromptTokens()
        assertEquals(354, hindi)
        assertEquals(104, english)
        assertTrue(hindi > 3 * english)
    }

    @Test
    fun systemAndHistoryCountWithPerMessageOverhead() {
        val req = LlmRequest(
            system = "s".repeat(7),
            history = listOf(LlmTurn(LlmRole.USER, "u".repeat(7)), LlmTurn(LlmRole.MODEL, "म")),
            user = "x".repeat(7),
        )
        // Latin 21 chars → 6; Devanagari 1; 4 messages × 4.
        assertEquals(6 + 1 + 16, req.estimatedPromptTokens())
    }
}

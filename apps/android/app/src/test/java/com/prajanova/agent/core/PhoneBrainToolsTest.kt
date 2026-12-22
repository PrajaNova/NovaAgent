package com.prajanova.agent.core

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure Kotlin prompt-estimate checks remaining after the turn loop moved into Rust
 * (`core/crates/nova-brain/src/turn/`) and the Kotlin model-engine callback was removed.
 */
class PhoneBrainToolsTest {
    @Test
    fun jsonIsEstimatedDenserThanProse() {
        val json = "{\"name\":\"set_alarm\",\"arguments\":{\"time\":\"07:30\"}}".repeat(10)
        val prose = "a".repeat(json.length)
        val j = LlmRequest(user = json).estimatedPromptTokens()
        val p = LlmRequest(user = prose).estimatedPromptTokens()
        assertTrue("$j > $p", j > p)
        // ~2.5 chars per token for JSON.
        assertTrue(j >= json.length * 2 / 5)
    }
}

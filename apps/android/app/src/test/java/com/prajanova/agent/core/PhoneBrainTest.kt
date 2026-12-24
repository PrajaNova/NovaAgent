package com.prajanova.agent.core

import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Host tests for [PhoneBrain] over the real Rust `TurnBrain` and `ModelSlot` (without a Kotlin engine callback).
 * Scripted turn-loop, routing, tool-call, and cancellation tests live in Rust (`packages/nova-brain/src/turn/`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneBrainTest {
    private val now = LocalDateTime.parse("2026-12-15T09:30")
    private val modelFile = File("/models/qwen.gguf")

    private fun TestScope.brain(
        file: File? = modelFile,
        gate: suspend (File, Boolean) -> LlmError? = { _, _ -> null },
        modelId: suspend () -> String = { BuiltInModels.DEFAULT.id },
    ): PhoneBrain {
        val slot = ModelSlot(
            modelFile = { file },
            scope = backgroundScope,
            foreground = true,
            io = StandardTestDispatcher(testScheduler),
            gate = gate,
        )
        return PhoneBrain(
            slot = slot,
            clock = { now },
            registry = ToolRegistry(emptyList()),
            modelId = modelId,
        )
    }

    @Test
    fun noModelSaysDownloadThePhoneBrain() = runTest {
        val events = brain(file = null).run(1L, "hello", emptyList()).toList()

        assertEquals(
            listOf(
                TurnEvent.Failed("Download the phone brain", retryable = false, action = TurnAction.OPEN_PHONE_BRAIN_SETTINGS),
            ),
            events,
        )
    }

    @Test
    fun notEnoughMemoryOffersDefaultModel() = runTest {
        val refusal = LlmError.NotEnoughMemory("Large Model", 7_520_000_000L, 3_880_000_000L)
        val events = brain(gate = { _, _ -> refusal }, modelId = { "large" }).run(1L, "hello", emptyList()).toList()

        assertEquals(
            TurnEvent.Failed(
                "Not enough free memory for Large Model (needs about 7.5 GB, 3.9 GB free)",
                retryable = true,
                action = TurnAction.USE_DEFAULT_MODEL,
            ),
            events.last(),
        )
    }

    @Test
    fun lightestModelShortOfMemoryHasNoSwitchButton() = runTest {
        val refusal = LlmError.NotEnoughMemory("LFM3 1.7B", 2_000_000_000L, 1_500_000_000L)
        val events = brain(gate = { _, _ -> refusal }, modelId = { "lfm3_1_7b" }).run(1L, "hello", emptyList()).toList()

        assertEquals(
            TurnEvent.Failed(
                "Not enough free memory for LFM3 1.7B (needs about 2.0 GB, 1.5 GB free)",
                retryable = true,
                action = null,
            ),
            events.last(),
        )
    }

    @Test
    fun omniShortOfMemoryOffersTheLightestModel() = runTest {
        val refusal = LlmError.NotEnoughMemory("LFM3 Omni 2B", 3_200_000_000L, 2_500_000_000L)
        val events = brain(gate = { _, _ -> refusal }, modelId = { "lfm3_omni_2b" }).run(1L, "hello", emptyList()).toList()

        assertEquals(TurnAction.USE_DEFAULT_MODEL, (events.last() as TurnEvent.Failed).action)
        assertEquals("LFM3 1.7B", BuiltInModels.LIGHTEST.name)
    }

    @Test
    fun contextTokensClampedToActiveModelLimit() {
        val saved = LlmOptions(contextTokens = 8_192, temperature = 0.7, thinkingTokens = 1_024)
        val ffi = toFfiOptions(saved, maxContextTokens = 4_096)
        assertEquals(4_096, ffi.contextTokens)
        assertEquals(512, ffi.thinkingTokens)
        assertEquals(0.7, ffi.temperature, 0.0)
        assertEquals(8_192, toFfiOptions(saved, maxContextTokens = null).contextTokens)
    }
}

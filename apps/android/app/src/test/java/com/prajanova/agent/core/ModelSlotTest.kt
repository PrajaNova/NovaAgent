package com.prajanova.agent.core

import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Exercises Kotlin's thin [ModelSlot] adapter against the real Rust `nova-brain::llm::ModelSlot`
 * (backed by `runtime-fake` on the JVM host). Scripted generation, cancellation, and GPU fallback
 * tests live in Rust (`nova-brain`, `runtime-llamacpp`) and the phone test (Task 10).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModelSlotTest {
    private val modelFile = File("/models/qwen.gguf")
    private val ask = LlmRequest(user = "hi")

    private fun TestScope.slot(
        file: File? = modelFile,
        foreground: Boolean = true,
        gate: suspend (File, Boolean) -> LlmError? = { _, _ -> null },
        afterFirstReply: suspend (File, Boolean) -> Unit = { _, _ -> },
    ) = ModelSlot(
        modelFile = { file },
        scope = backgroundScope,
        foreground = foreground,
        io = StandardTestDispatcher(testScheduler),
        gate = gate,
        afterFirstReply = afterFirstReply,
    )

    @Test
    fun nothingLoadsUntilFirstUse() = runTest {
        val slot = slot()
        advanceUntilIdle()

        assertEquals(SlotState.Unloaded, slot.state.value)
    }

    @Test
    fun slotLoadsAndGeneratesThroughRust() = runTest {
        val slot = slot()

        val chunks = slot.generate(ask).toList()

        // Host build compiles nova-ffi without runtime-llamacpp, selecting FakeRuntime ("fake").
        assertEquals(emptyList<String>(), chunks)
        assertEquals(SlotState.Ready("fake"), slot.state.value)
    }

    @Test
    fun notDownloadedIsTypedAndNeverLoads() = runTest {
        val slot = slot(file = null)

        try {
            slot.generate(ask).toList()
            fail("expected NotDownloaded")
        } catch (_: LlmError.NotDownloaded) {
        }
        assertTrue(slot.state.value is SlotState.Failed)
        assertTrue((slot.state.value as SlotState.Failed).error is LlmError.NotDownloaded)
    }

    @Test
    fun gateRefusalFailsWithoutLoading() = runTest {
        val refusal = LlmError.NotEnoughMemory("Qwen3.5 4B", 4_500_000_000L, 2_000_000_000L)
        var gated: File? = null
        var allow = false
        val slot = slot(gate = { file, _ -> gated = file; if (allow) null else refusal })

        try {
            slot.warmUp()
            fail("expected NotEnoughMemory")
        } catch (e: LlmError.NotEnoughMemory) {
            assertSame(refusal, e)
        }
        assertEquals(modelFile, gated)
        assertEquals(SlotState.Failed(refusal), slot.state.value)

        allow = true
        slot.warmUp()
        assertEquals(SlotState.Ready("fake"), slot.state.value)
    }

    @Test
    fun imagesAreRefusedWithNoVision() = runTest {
        val slot = slot()

        try {
            slot.generate(LlmRequest(user = "what is this", images = listOf("/a.jpg"))).toList()
            fail("expected NoVision")
        } catch (_: LlmError.NoVision) {
        }
    }

    @Test
    fun availableReflectsTheModelFile() = runTest {
        assertTrue(slot().available())
        assertFalse(slot(file = null).available())
    }

    @Test
    fun modelFileIsLookedUpOnTheIoDispatcher() = runTest {
        val io = StandardTestDispatcher(testScheduler, name = "io")
        val seen = mutableListOf<kotlin.coroutines.ContinuationInterceptor?>()
        val slot = ModelSlot(
            modelFile = {
                seen += kotlinx.coroutines.currentCoroutineContext()[kotlin.coroutines.ContinuationInterceptor]
                modelFile
            },
            scope = backgroundScope,
            foreground = true,
            io = io,
        )

        assertTrue(slot.available())
        slot.warmUp()

        assertEquals(2, seen.size)
        seen.forEach { assertSame(io, it) }
    }

    @Test
    fun unloadsTwoMinutesAfterGoingToBackground() = runTest {
        val slot = slot()
        slot.warmUp()
        assertEquals(SlotState.Ready("fake"), slot.state.value)

        slot.onBackground()
        advanceTimeBy(ModelSlot.BACKGROUND_UNLOAD_MS - 1)
        runCurrent()
        assertEquals(SlotState.Ready("fake"), slot.state.value)

        advanceTimeBy(2)
        runCurrent()
        assertEquals(SlotState.Unloaded, slot.state.value)
    }

    @Test
    fun evictWithNothingLoadedRunsBlockAndSlotWorksAfter() = runTest {
        val slot = slot()
        var ran = false
        slot.evict(ModelSlot.EvictReason.DELETE) { ran = true }
        assertTrue(ran)
        slot.warmUp()
        assertEquals(SlotState.Ready("fake"), slot.state.value)
    }

    @Test
    fun firstReplyAfterEachLoadIsReported() = runTest {
        val reported = mutableListOf<File>()
        val slot = slot(afterFirstReply = { file, _ -> reported += file })

        slot.warmUp()
        runCurrent()
        assertEquals(emptyList<File>(), reported)
        slot.generate(ask).toList()
        slot.generate(ask).toList()
        runCurrent()
        assertEquals(listOf(modelFile), reported)

        slot.evict(ModelSlot.EvictReason.DELETE) {}
        slot.generate(ask).toList()
        runCurrent()
        assertEquals(listOf(modelFile, modelFile), reported)
    }
}

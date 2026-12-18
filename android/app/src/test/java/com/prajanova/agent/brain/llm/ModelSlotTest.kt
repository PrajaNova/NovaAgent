package com.prajanova.agent.brain.llm

import com.prajanova.agent.agent.ParamSpec
import com.prajanova.agent.agent.ParamType
import com.prajanova.agent.agent.ToolSpec
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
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

@OptIn(ExperimentalCoroutinesApi::class)
class ModelSlotTest {
    private val modelFile = File("/models/qwen.litertlm")

    private fun TestScope.slot(
        llm: FakeLlm,
        file: File? = modelFile,
        foreground: Boolean = true,
    ) = ModelSlot(
        modelFile = { file },
        llm = llm,
        scope = backgroundScope,
        foreground = foreground,
        io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
    )

    private val ask = LlmRequest(user = "hi")

    @Test
    fun nothingLoadsUntilFirstUse() = runTest {
        val llm = FakeLlm()
        val slot = slot(llm)
        advanceUntilIdle()

        assertEquals(0, llm.loads)
        assertEquals(SlotState.Unloaded, slot.state.value)
    }

    @Test
    fun concurrentCallersShareOneLoad() = runTest {
        val llm = FakeLlm()
        val slot = slot(llm)

        val replies = (1..5).map { async { slot.generate(ask).toList().joinToString("") } }.awaitAll()

        assertEquals(1, llm.loads)
        assertEquals(modelFile, llm.loadedFile)
        assertEquals(List(5) { "Hi there" }, replies)
        assertEquals(SlotState.Ready("GPU"), slot.state.value)
    }

    @Test
    fun showsLoadingWhileTheModelLoads() = runTest {
        val llm = FakeLlm(loadMs = 6_000)
        val slot = slot(llm)

        val job = launch { slot.warmUp() }
        advanceTimeBy(100)
        assertEquals(SlotState.Loading, slot.state.value)
        job.join()
        assertEquals(SlotState.Ready("GPU"), slot.state.value)
    }

    @Test
    fun staysLoadedWhileInForeground() = runTest {
        val llm = FakeLlm()
        val slot = slot(llm)
        slot.generate(ask).toList()

        advanceTimeBy(60 * 60 * 1_000L)

        assertTrue(llm.loaded)
        assertEquals(0, llm.unloads)
    }

    @Test
    fun unloadsTwoMinutesAfterGoingToBackground() = runTest {
        val llm = FakeLlm()
        val slot = slot(llm)
        slot.generate(ask).toList()

        slot.onBackground()
        advanceTimeBy(ModelSlot.BACKGROUND_UNLOAD_MS - 1)
        runCurrent()
        assertTrue(llm.loaded)

        advanceTimeBy(2)
        runCurrent()
        assertFalse(llm.loaded)
        assertEquals(1, llm.unloads)
        assertEquals(SlotState.Unloaded, slot.state.value)
    }

    @Test
    fun comingBackToForegroundCancelsThePendingUnload() = runTest {
        val llm = FakeLlm()
        val slot = slot(llm)
        slot.generate(ask).toList()

        slot.onBackground()
        advanceTimeBy(60_000)
        slot.onForeground()
        advanceTimeBy(10 * 60_000L)
        runCurrent()

        assertTrue(llm.loaded)
        assertEquals(0, llm.unloads)
    }

    @Test
    fun backgroundWithNothingLoadedDoesNothing() = runTest {
        val llm = FakeLlm()
        val slot = slot(llm)

        slot.onBackground()
        advanceTimeBy(10 * 60_000L)
        runCurrent()

        assertEquals(0, llm.loads)
        assertEquals(0, llm.unloads)
    }

    @Test
    fun useAfterUnloadReloads() = runTest {
        val llm = FakeLlm()
        val slot = slot(llm)
        slot.generate(ask).toList()
        slot.onBackground()
        advanceTimeBy(ModelSlot.BACKGROUND_UNLOAD_MS + 1)
        runCurrent()
        slot.onForeground()

        assertEquals("Hi there", slot.generate(ask).toList().joinToString(""))
        assertEquals(2, llm.loads)
        assertTrue(llm.loaded)
    }

    @Test
    fun doesNotUnloadMidGenerationAndRestartsTheTimerAfterward() = runTest {
        val llm = FakeLlm(script = { TokenScript(List(30) { "t" }, gapMs = 10_000) }) // 5 minutes of tokens
        val slot = slot(llm)
        val gen = launch { slot.generate(ask).toList() }
        advanceTimeBy(2_000) // loaded, generating
        slot.onBackground()

        advanceTimeBy(4 * 60_000L)
        runCurrent()
        assertTrue("must not unload mid-generation", llm.loaded)

        gen.join() // generation done at ~5 min
        advanceTimeBy(ModelSlot.BACKGROUND_UNLOAD_MS - 1_000)
        runCurrent()
        assertTrue(llm.loaded)
        advanceTimeBy(2_000)
        runCurrent()
        assertFalse(llm.loaded)
    }

    @Test
    fun useWhileBackgroundedUnloadsTwoMinutesAfterTheLastUse() = runTest {
        val llm = FakeLlm()
        val slot = slot(llm, foreground = false)

        slot.generate(ask).toList() // e.g. a voice turn from the service
        advanceTimeBy(ModelSlot.BACKGROUND_UNLOAD_MS - 1)
        runCurrent()
        assertTrue(llm.loaded)
        advanceTimeBy(2)
        runCurrent()
        assertFalse(llm.loaded)
    }

    @Test
    fun cancellingTheTokenFlowStopsGenerationAndReleasesTheModel() = runTest {
        val llm = FakeLlm(script = { TokenScript(listOf("t"), endless = true) })
        val slot = slot(llm)
        val got = mutableListOf<String>()
        val job = launch { slot.generate(ask).collect { got += it } }
        advanceTimeBy(1_000 + 35)
        runCurrent()

        job.cancel()
        runCurrent()
        val script = llm.lastScript!!
        val count = got.size
        advanceTimeBy(1_000)
        runCurrent()

        assertTrue(script.cancelled)
        assertEquals(count, got.size)
        assertEquals(3, count)

        // The lease was released, so going to background unloads on schedule.
        slot.onBackground()
        advanceTimeBy(ModelSlot.BACKGROUND_UNLOAD_MS + 1)
        runCurrent()
        assertFalse(llm.loaded)
    }

    @Test
    fun notDownloadedIsTypedAndNeverLoads() = runTest {
        val llm = FakeLlm()
        val slot = slot(llm, file = null)

        try {
            slot.generate(ask).toList()
            fail("expected NotDownloaded")
        } catch (_: LlmError.NotDownloaded) {
        }
        assertEquals(0, llm.loads)
        assertTrue(slot.state.value is SlotState.Failed)
        assertTrue((slot.state.value as SlotState.Failed).error is LlmError.NotDownloaded)
    }

    @Test
    fun runtimeLoadErrorBecomesLoadFailedAndNextUseRetries() = runTest {
        val boom = RuntimeException("engine init failed")
        val llm = FakeLlm(loadError = boom)
        val slot = slot(llm)

        try {
            slot.generate(ask).toList()
            fail("expected LoadFailed")
        } catch (e: LlmError.LoadFailed) {
            assertSame(boom, e.cause)
        }
        assertTrue((slot.state.value as SlotState.Failed).error is LlmError.LoadFailed)

        llm.loadError = null
        assertEquals("Hi there", slot.generate(ask).toList().joinToString(""))
        assertEquals(2, llm.loads)
    }

    @Test
    fun typedRuntimeErrorsPassThrough() = runTest {
        val typed = LlmError.LoadFailed("CPU", IllegalStateException("bad"))
        val slot = slot(FakeLlm(loadError = typed))
        try {
            slot.generate(ask).toList()
            fail("expected LoadFailed")
        } catch (e: LlmError.LoadFailed) {
            assertSame(typed, e)
            assertEquals("CPU", e.backend)
        }
    }

    @Test
    fun outOfMemoryDuringLoadIsTyped() = runTest {
        val slot = slot(FakeLlm(loadError = OutOfMemoryError("no ram")))
        try {
            slot.generate(ask).toList()
            fail("expected OutOfMemory")
        } catch (e: LlmError.OutOfMemory) {
            assertTrue(e.cause is OutOfMemoryError)
        }
    }

    @Test
    fun concurrentCallersAllSeeTheSameLoadFailure() = runTest {
        val llm = FakeLlm(loadError = RuntimeException("x"))
        val slot = slot(llm)

        val results = (1..3).map { async { runCatching { slot.generate(ask).toList() }.exceptionOrNull() } }.awaitAll()

        assertEquals(1, llm.loads)
        assertTrue(results.all { it is LlmError.LoadFailed })
    }

    @Test
    fun aCancelledCallerDoesNotAbortTheSharedLoad() = runTest {
        val llm = FakeLlm(loadMs = 5_000)
        val slot = slot(llm)

        val first = launch { slot.generate(ask).toList() }
        advanceTimeBy(1_000)
        val second = async { slot.generate(ask).toList().joinToString("") }
        first.cancel()

        assertEquals("Hi there", second.await())
        assertEquals(1, llm.loads)
    }

    @Test
    fun modelLookupFailureBecomesLoadFailedNotStuckLoading() = runTest {
        val llm = FakeLlm()
        var fail = true
        val slot = ModelSlot(
            modelFile = { if (fail) throw java.io.IOException("disk error") else modelFile },
            llm = llm,
            scope = backgroundScope,
            foreground = true,
        )

        try {
            slot.generate(ask).toList()
            fail("expected LoadFailed")
        } catch (e: LlmError.LoadFailed) {
            assertTrue(e.cause is java.io.IOException)
        }
        assertTrue((slot.state.value as SlotState.Failed).error is LlmError.LoadFailed)
        assertEquals(0, llm.loads)

        fail = false
        assertEquals("Hi there", slot.generate(ask).toList().joinToString(""))
    }

    @Test
    fun aWedgedModelIsReloadedBeforeTheNextUse() = runTest {
        val llm = FakeLlm()
        val slot = slot(llm)
        slot.generate(ask).toList()

        llm.needsReload = true // e.g. a cancelled generation that native never stopped
        assertEquals("Hi there", slot.generate(ask).toList().joinToString(""))

        assertEquals(1, llm.unloads)
        assertEquals(2, llm.loads)
        assertFalse(llm.needsReload)
    }

    @Test
    fun aGenerationThatFindsTheModelWedgedBeforeAnyTextReloadsAndRetriesOnce() = runTest {
        // Real race: a lease taken while the previous cancelled generation was still in its grace window;
        // the engine is marked wedged by the time this generate runs, so it fails before emitting.
        var calls = 0
        val llm = FakeLlm()
        llm.script = {
            calls++
            if (calls == 1) {
                llm.needsReload = true
                TokenScript(emptyList(), failWith = LlmError.GenerationFailed(IllegalStateException("did not stop")))
            } else {
                TokenScript(listOf("ok"))
            }
        }
        val slot = slot(llm)

        assertEquals(listOf("ok"), slot.generate(ask).toList())
        assertEquals(1, llm.unloads)
        assertEquals(2, llm.loads)
    }

    @Test
    fun aWedgedFailureIsRetriedOnlyOnce() = runTest {
        val llm = FakeLlm()
        llm.script = {
            llm.needsReload = true
            TokenScript(emptyList(), failWith = LlmError.GenerationFailed(IllegalStateException("did not stop")))
        }
        val slot = slot(llm)

        try {
            slot.generate(ask).toList()
            fail("expected GenerationFailed")
        } catch (_: LlmError.GenerationFailed) {
        }
        assertEquals(2, llm.requests.size)
    }

    @Test
    fun aPlainGenerationFailureIsNotRetriedBySlot() = runTest {
        val llm = FakeLlm()
        llm.script = { TokenScript(emptyList(), failWith = LlmError.GenerationFailed(RuntimeException("native"))) }
        val slot = slot(llm)

        try {
            slot.generate(ask).toList()
            fail("expected GenerationFailed")
        } catch (_: LlmError.GenerationFailed) {
        }
        assertEquals(1, llm.requests.size)
        assertEquals(1, llm.loads)
    }

    @Test
    fun requestReloadSwapsTheModelBeforeTheNextUse() = runTest {
        val llm = FakeLlm()
        val slot = slot(llm)
        slot.generate(ask).toList()

        slot.requestReload()
        assertEquals("Hi there", slot.generate(ask).toList().joinToString(""))
        assertEquals(1, llm.unloads)
        assertEquals(2, llm.loads)

        slot.generate(ask).toList()
        assertEquals(2, llm.loads)
    }

    @Test
    fun availableReflectsTheModelFile() = runTest {
        assertTrue(slot(FakeLlm()).available())
        assertFalse(slot(FakeLlm(), file = null).available())
    }

    @Test
    fun modelFileIsLookedUpOnTheIoDispatcher() = runTest {
        val io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler, name = "io")
        val seen = mutableListOf<kotlin.coroutines.ContinuationInterceptor?>()
        val slot = ModelSlot(
            modelFile = {
                seen += kotlinx.coroutines.currentCoroutineContext()[kotlin.coroutines.ContinuationInterceptor]
                modelFile
            },
            llm = FakeLlm(),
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
    fun evictCancelsTheRunningGenerationAndUnloadsBeforeTheBlockRuns() = runTest {
        val llm = FakeLlm(script = { TokenScript(listOf("t"), endless = true) })
        var file: File? = modelFile
        val slot = ModelSlot(
            modelFile = { file },
            llm = llm,
            scope = backgroundScope,
            foreground = true,
            io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
        )
        var genError: Throwable? = null
        val gen = launch {
            try {
                slot.generate(ask).collect {}
            } catch (e: LlmError) {
                genError = e
            }
        }
        advanceTimeBy(1_000 + 35)
        runCurrent()
        assertTrue(llm.loaded)

        var loadedDuringBlock: Boolean? = null
        slot.evict(ModelSlot.EvictReason.DELETE) {
            loadedDuringBlock = llm.loaded
            // A use while the model is being removed never loads it again.
            try {
                slot.generate(ask).toList()
                fail("expected NotDownloaded")
            } catch (_: LlmError.NotDownloaded) {
            }
            file = null // the block deletes the model
        }
        gen.join()

        assertEquals(false, loadedDuringBlock)
        assertTrue(llm.lastScript!!.cancelled)
        // The caller's turn isn't cancelled; it gets a typed error it can show.
        assertTrue(genError is LlmError.GenerationFailed)
        assertEquals(1, llm.unloads)
        assertEquals(1, llm.loads)
        assertEquals(SlotState.Unloaded, slot.state.value)
        assertFalse(slot.available())
    }

    @Test
    fun evictWaitsForALoadInProgressThenUnloads() = runTest {
        val llm = FakeLlm(loadMs = 6_000)
        val slot = slot(llm)
        val warm = launch { runCatching { slot.warmUp() } }
        advanceTimeBy(100)
        assertEquals(SlotState.Loading, slot.state.value)

        var ran = false
        slot.evict(ModelSlot.EvictReason.DELETE) { ran = !llm.loaded }
        warm.join()

        assertTrue(ran)
        assertFalse(llm.loaded)
        assertEquals(SlotState.Unloaded, slot.state.value)
    }

    @Test
    fun evictWithNothingLoadedJustRunsTheBlockAndTheSlotWorksAfter() = runTest {
        val llm = FakeLlm()
        val slot = slot(llm)
        var ran = false
        slot.evict(ModelSlot.EvictReason.DELETE) { ran = true }
        assertTrue(ran)
        assertEquals(0, llm.unloads)
        assertEquals("Hi there", slot.generate(ask).toList().joinToString(""))
    }

    @Test
    fun takingTheFirstTokenIsNotMistakenForEviction() = runTest {
        val slot = slot(FakeLlm())
        assertEquals("Hi", slot.generate(ask).first())
    }

    @Test
    fun evictFromFailedStateResetsToUnloaded() = runTest {
        val llm = FakeLlm(loadError = RuntimeException("boom"))
        val slot = slot(llm)
        try {
            slot.warmUp()
            fail("expected LoadFailed")
        } catch (_: LlmError.LoadFailed) {
        }
        assertTrue(slot.state.value is SlotState.Failed)

        var ran = false
        slot.evict(ModelSlot.EvictReason.DELETE) { ran = true }

        assertTrue(ran)
        assertEquals(SlotState.Unloaded, slot.state.value)
    }

    @Test
    fun gateRefusalFailsWithoutLoading() = runTest {
        val llm = FakeLlm()
        val refusal = LlmError.NotEnoughMemory("Gemma 4 E4B", 7_500_000_000L, 3_900_000_000L)
        var gated: File? = null
        var allow = false
        val slot = ModelSlot(
            modelFile = { modelFile },
            llm = llm,
            scope = backgroundScope,
            foreground = true,
            io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
            gate = { file, _ -> gated = file; if (allow) null else refusal },
        )

        try {
            slot.warmUp()
            fail("expected NotEnoughMemory")
        } catch (e: LlmError.NotEnoughMemory) {
            assertSame(refusal, e)
        }
        assertEquals(modelFile, gated)
        assertEquals(0, llm.loads)
        assertEquals(SlotState.Failed(refusal), slot.state.value)

        allow = true // the next use checks again
        slot.warmUp()
        assertEquals(1, llm.loads)
    }

    @Test
    fun switchWhileGeneratingUnloadsFirst() = runTest {
        val llm = FakeLlm(script = { TokenScript(listOf("t"), endless = true) })
        val newFile = File("/models/gemma.litertlm")
        var active = modelFile
        val order = mutableListOf<String>()
        val slot = ModelSlot(
            modelFile = { active },
            llm = llm,
            scope = backgroundScope,
            foreground = true,
            io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
            gate = { file, _ -> order += "load ${file.name}"; null },
        )
        var genError: Throwable? = null
        val gen = launch {
            try {
                slot.generate(ask).collect {}
            } catch (e: LlmError) {
                genError = e
            }
        }
        advanceTimeBy(1_000 + 35)
        runCurrent()
        assertTrue(llm.loaded)

        slot.evict(ModelSlot.EvictReason.SWITCH) {
            order += "unloaded=${!llm.loaded}"
            active = newFile // registry.setActive(id)
        }
        gen.join()
        assertTrue(genError is LlmError.GenerationFailed)

        llm.script = { TokenScript(listOf("ok")) }
        assertEquals("ok", slot.generate(ask).toList().joinToString(""))
        assertEquals(listOf("load qwen.litertlm", "unloaded=true", "load gemma.litertlm"), order)
        assertEquals(newFile, llm.loadedFile)
        assertEquals(1, llm.unloads)
    }

    @Test
    fun aLeaseTakenDuringASwitchFailsRetryablyInsteadOfLoadingTheNewModel() = runTest {
        val llm = FakeLlm(script = { TokenScript(listOf("ok")) })
        var active = modelFile
        val slot = ModelSlot(
            modelFile = { active },
            llm = llm,
            scope = backgroundScope,
            foreground = true,
            io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
            gate = { _, _ -> null },
        )
        val switchGate = CompletableDeferred<Unit>()
        val switching = launch { slot.evict(ModelSlot.EvictReason.SWITCH) { switchGate.await(); active = File("/models/gemma.litertlm") } }
        runCurrent()
        // The caller built its request for the old model, so it must not run on the new one.
        val error = runCatching { slot.generate(ask).toList() }.exceptionOrNull()
        assertTrue(error is LlmError.GenerationFailed)
        assertEquals(ModelSlot.EvictReason.SWITCH, ((error as LlmError.GenerationFailed).cause as ModelSlot.Evicted).reason)
        assertEquals(0, llm.loads)
        switchGate.complete(Unit)
        switching.join()
    }

    @Test
    fun firstReplyAfterEachLoadIsReported() = runTest {
        val llm = FakeLlm()
        val reported = mutableListOf<File>()
        val slot = ModelSlot(
            modelFile = { modelFile },
            llm = llm,
            scope = backgroundScope,
            foreground = true,
            io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
            afterFirstReply = { file, _ -> reported += file },
        )
        slot.warmUp()
        runCurrent()
        assertEquals(emptyList<File>(), reported) // loaded, but no reply yet
        slot.generate(ask).toList()
        slot.generate(ask).toList()
        runCurrent()
        assertEquals(listOf(modelFile), reported)

        slot.evict(ModelSlot.EvictReason.DELETE) {}
        slot.generate(ask).toList()
        runCurrent()
        assertEquals(listOf(modelFile, modelFile), reported)
    }

    @Test
    fun textLoadsWithoutVisionAndImageReloadsWithVisionUntilIdleUnload() = runTest {
        val llm = FakeLlm()
        val gatedVisions = mutableListOf<Boolean>()
        val slot = ModelSlot(
            modelFile = { modelFile },
            llm = llm,
            scope = backgroundScope,
            foreground = true,
            io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
            gate = { _, vision -> gatedVisions += vision; null },
        )

        slot.generate(ask).toList()
        assertEquals(listOf(false), llm.loadVisions)
        assertEquals(listOf(false), gatedVisions)

        val see = LlmRequest(user = "what is this", images = listOf("/a.jpg"))
        assertEquals(listOf("Hi", " there"), slot.generate(see).toList())
        assertEquals(1, llm.unloads)
        assertEquals(listOf(false, true), llm.loadVisions)
        assertEquals(listOf(false, true), gatedVisions)

        // Stays in vision mode for subsequent requests until idle unload.
        slot.generate(ask).toList()
        assertEquals(2, llm.loads)

        slot.onBackground()
        advanceTimeBy(ModelSlot.BACKGROUND_UNLOAD_MS + 1)
        runCurrent()
        assertFalse(llm.loaded)

        // Next load after idle unload is text-only again.
        slot.generate(ask).toList()
        assertEquals(listOf(false, true, false), llm.loadVisions)
    }

    @Test
    fun modelWithoutVisionStillFailsWithNoVisionAfterOneReloadAttempt() = runTest {
        val llm = FakeLlm(supportsVision = false)
        val slot = slot(llm)

        slot.generate(ask).toList()
        assertEquals(listOf(false), llm.loadVisions)

        val see = LlmRequest(user = "what is this", images = listOf("/a.jpg"))
        val error = runCatching { slot.generate(see).toList() }.exceptionOrNull()
        assertTrue("$error", error is LlmError.NoVision)
        assertEquals(listOf(false, true), llm.loadVisions)

        // Already tried vision on this load; a second image request does not reload again.
        val secondError = runCatching { slot.generate(see).toList() }.exceptionOrNull()
        assertTrue("$secondError", secondError is LlmError.NoVision)
        assertEquals(listOf(false, true), llm.loadVisions)
    }

    @Test
    fun gateWaitsForPendingCloseBeforeReloadingWithVision() = runTest {
        val llm = FakeLlm()
        var gateSawClosing: Boolean? = null
        val slot = ModelSlot(
            modelFile = { modelFile },
            llm = llm,
            scope = backgroundScope,
            foreground = true,
            io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
            gate = { _, vision ->
                if (vision) gateSawClosing = llm.closing
                null
            },
        )

        slot.generate(ask).toList()

        val closeGate = CompletableDeferred<Unit>()
        llm.closeGate = closeGate
        val see = LlmRequest(user = "what is this", images = listOf("/a.jpg"))
        val job = launch { slot.generate(see).toList() }
        runCurrent()

        assertEquals(1, llm.unloads)
        assertTrue(llm.closing)
        assertEquals(null, gateSawClosing)

        closeGate.complete(Unit)
        job.join()

        assertEquals(false, gateSawClosing)
        assertFalse(llm.closing)
        assertEquals(listOf(false, true), llm.loadVisions)
    }

    @Test
    fun generateForwardsEveryLlmRequestFieldUnchanged() = runTest {
        val llm = FakeLlm()
        val slot = slot(llm)
        val full = LlmRequest(
            system = "You are NovaAgent.",
            history = listOf(
                LlmTurn(LlmRole.USER, "Check Wi-Fi"),
                LlmTurn(LlmRole.MODEL, """{"name":"toggle","arguments":{"setting":"wifi"}}"""),
                LlmTurn(LlmRole.USER, "Wi-Fi is on", tool = "toggle"),
            ),
            user = "Set a 2m timer and check photo",
            maxTokens = 333,
            stop = listOf("<end>", "\n\n"),
            temperature = 0.15,
            tools = listOf(
                ToolSpec(
                    name = "toggle",
                    description = "Turn a setting on or off.",
                    params = listOf(
                        ParamSpec("setting", ParamType.ENUM, "Setting name", required = true, enumValues = listOf("wifi", "bluetooth")),
                        ParamSpec("count", ParamType.INT, "Repeat count", required = false),
                    ),
                    directReply = true,
                    directText = false,
                ),
                ToolSpec(
                    name = "set_alarm",
                    description = "Set an alarm.",
                    params = listOf(
                        ParamSpec("time", ParamType.TIME_HHMM, "24h time", required = true),
                        ParamSpec("at", ParamType.DATETIME, "ISO datetime", required = false),
                        ParamSpec("label", ParamType.STRING, "Label", required = false),
                    ),
                    directReply = false,
                    directText = true,
                ),
            ),
            userTool = "toggle",
            images = listOf("/tmp/photo.jpg"),
            thinkingTokens = 128,
        )

        slot.generate(full).toList()

        assertEquals(listOf(full), llm.requests)
    }
}

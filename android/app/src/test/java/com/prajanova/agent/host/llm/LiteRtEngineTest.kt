package com.prajanova.agent.host.llm

import com.prajanova.agent.core.stopAt
import com.prajanova.agent.core.toGenerationError

import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import com.prajanova.agent.core.FakeEngineFactory
import com.prajanova.agent.core.LlmError
import com.prajanova.agent.core.LlmOptions
import com.prajanova.agent.core.LlmRequest
import com.prajanova.agent.core.LlmRole
import com.prajanova.agent.core.LlmTurn
import com.prajanova.agent.core.TokenScript

@OptIn(ExperimentalCoroutinesApi::class)
class LiteRtLlmTest {
    private lateinit var model: File

    @Before
    fun setUp() {
        model = File.createTempFile("qwen", ".litertlm").apply { writeText("model") }
    }

    @After
    fun tearDown() {
        model.delete()
    }

    private val logs = mutableListOf<String>()

    private fun TestScope.llm(
        factory: LlmEngineFactory,
        contextTokens: Int = LlmOptions.DEFAULT_CONTEXT_TOKENS,
        cpu: Boolean = false,
        npuSoc: String? = null,
    ) =
        LiteRtEngine(
            factory,
            native = StandardTestDispatcher(testScheduler),
            options = { LlmOptions(contextTokens = contextTokens, cpu = cpu) },
            log = { logs += it },
            timingLog = { timings += it },
            npuSoc = npuSoc,
        )

    private val timings = mutableListOf<String>()

    @Test
    fun logsOneTimingLinePerGeneration() = runTest {
        val llm = llm(FakeEngineFactory())
        llm.load(model)

        llm.generate(LlmRequest(user = "hi")).toList()

        assertEquals(1, timings.size)
        assertTrue(timings[0], timings[0].startsWith("gen backend=GPU "))
        assertTrue(timings[0], timings[0].endsWith("outcome=done"))
    }

    @Test
    fun loadsWithoutVisionByDefaultAndWithVisionWhenRequested() = runTest {
        val factory = FakeEngineFactory()
        val llm = llm(factory)
        llm.load(model)
        assertEquals(listOf(false), factory.visions)
        assertFalse(llm.sees)

        llm.unload()
        llm.load(model, vision = true)
        assertEquals(listOf(false, true), factory.visions)
        assertTrue(llm.sees)
    }

    @Test
    fun aPictureForAModelThatCannotSeeFailsAsNoVision() = runTest {
        val factory = FakeEngineFactory()
        val llm = llm(factory)
        llm.load(model)
        factory.engines.single().sees = false

        val error = runCatching { llm.generate(LlmRequest(user = "what is this", images = listOf("/a.jpg"))).toList() }.exceptionOrNull()

        assertTrue("$error", error is LlmError.NoVision)
        assertTrue("the engine is not touched", factory.engines.single().requests.isEmpty())
        assertEquals(listOf("Hello", " world"), llm.generate(LlmRequest(user = "hi")).toList())
    }

    @Test
    fun npuIsTriedFirstOnlyWhenTheSocIsSupportedAndTheFileIsBuiltForIt() = runTest {
        val npuModel = File.createTempFile("gemma_sm8750_", ".litertlm").apply { writeText("model") }
        try {
            val factory = FakeEngineFactory()
            val llm = llm(factory, npuSoc = "sm8750")
            llm.load(npuModel)
            assertEquals("NPU", llm.backend)
            assertEquals(listOf(LlmBackend.NPU), factory.attempts)
        } finally {
            npuModel.delete()
        }
    }

    @Test
    fun aGenericModelNeverTriesNpuEvenOnASupportedSoc() = runTest {
        val factory = FakeEngineFactory()
        llm(factory, npuSoc = "sm8750").load(model)
        assertEquals(listOf(LlmBackend.GPU), factory.attempts)
    }

    @Test
    fun npuFailureFallsBackToGpu() = runTest {
        val npuModel = File.createTempFile("gemma_sm8750_", ".litertlm").apply { writeText("model") }
        try {
            val factory = FakeEngineFactory(failures = mapOf(LlmBackend.NPU to RuntimeException("no dispatch lib")))
            val llm = llm(factory, npuSoc = "sm8750")
            llm.load(npuModel)
            assertEquals("GPU", llm.backend)
            assertEquals(listOf(LlmBackend.NPU, LlmBackend.NPU, LlmBackend.GPU), factory.attempts)
        } finally {
            npuModel.delete()
        }
    }

    @Test
    fun npuSocListHasTheDocumentedChipsOnly() {
        assertEquals("sm8750", NpuSupport.socFor("SM8750"))
        assertEquals("mt6991", NpuSupport.socFor("MT6991"))
        assertEquals(null, NpuSupport.socFor("SM8450")) // Galaxy S22 Ultra: no NPU path
        assertEquals(null, NpuSupport.socFor(""))
    }

    @Test
    fun loadsOnGpuWhenItWorks() = runTest {
        val factory = FakeEngineFactory()
        val llm = llm(factory)
        assertFalse(llm.loaded)

        llm.load(model)

        assertTrue(llm.loaded)
        assertEquals("GPU", llm.backend)
        assertEquals(listOf(LlmBackend.GPU), factory.attempts)
    }

    @Test
    fun gpuInitFailureFallsBackToCpu() = runTest {
        val factory = FakeEngineFactory(failures = mapOf(LlmBackend.GPU to RuntimeException("no OpenCL")))
        val llm = llm(factory)

        llm.load(model)

        assertTrue(llm.loaded)
        assertEquals("CPU", llm.backend)
        assertEquals(listOf(LlmBackend.GPU, LlmBackend.GPU, LlmBackend.CPU), factory.attempts)
        assertEquals(listOf("Hello", " world"), llm.generate(LlmRequest(user = "hi")).toList())
    }

    @Test
    fun bothBackendsFailingGivesLoadFailedWithBothCauses() = runTest {
        val gpu = RuntimeException("no OpenCL")
        val cpu = IllegalStateException("bad model")
        val llm = llm(FakeEngineFactory(failures = mapOf(LlmBackend.GPU to gpu, LlmBackend.CPU to cpu)))

        try {
            llm.load(model)
            fail("expected LoadFailed")
        } catch (e: LlmError.LoadFailed) {
            assertEquals("CPU", e.backend)
            assertSame(cpu, e.cause)
            assertTrue(e.cause!!.suppressed.contains(gpu))
        }
        assertFalse(llm.loaded)
        assertEquals("none", llm.backend)
    }

    @Test
    fun outOfMemoryIsTypedAndDoesNotRetryOnCpu() = runTest {
        val factory = FakeEngineFactory(failures = mapOf(LlmBackend.GPU to OutOfMemoryError("oom")))
        val llm = llm(factory)

        try {
            llm.load(model)
            fail("expected OutOfMemory")
        } catch (e: LlmError.OutOfMemory) {
            assertTrue(e.cause is OutOfMemoryError)
        }
        assertEquals(listOf(LlmBackend.GPU), factory.attempts)
    }

    @Test
    fun gpuRetriesWithHalfContextWindowBeforeFallingBack() = runTest {
        val factory = FakeEngineFactory(
            failOn = { b, ctx -> if (b == LlmBackend.GPU && ctx == 8192) RuntimeException("too big") else null },
        )
        val llm = llm(factory, contextTokens = 8192)

        llm.load(model)

        assertEquals("GPU", llm.backend)
        assertEquals(listOf(LlmBackend.GPU, LlmBackend.GPU), factory.attempts)
        assertEquals(listOf(8192, 4096), factory.contexts)
        assertTrue(logs.contains("Phone brain: GPU failed at 8192 tokens, loaded at 4096"))
        val overflow = runCatching {
            llm.generate(LlmRequest(user = "hi", maxTokens = 4096)).toList()
        }.exceptionOrNull()
        assertTrue("$overflow", overflow is LlmError.ContextOverflow)
        assertEquals(4096, (overflow as LlmError.ContextOverflow).limit)
    }

    @Test
    fun gpuFailureAtBothWindowsFallsBackToCpuAtOriginalWindow() = runTest {
        val factory = FakeEngineFactory(
            failOn = { b, _ -> if (b == LlmBackend.GPU) RuntimeException("gpu broken") else null },
        )
        val llm = llm(factory, contextTokens = 8192)

        llm.load(model)

        assertEquals("CPU", llm.backend)
        assertEquals(listOf(LlmBackend.GPU, LlmBackend.GPU, LlmBackend.CPU), factory.attempts)
        assertEquals(listOf(8192, 4096, 8192), factory.contexts)
    }

    @Test
    fun oomOnGpuDoesNotRetryWithSmallerWindow() = runTest {
        val factory = FakeEngineFactory(
            failOn = { b, _ -> if (b == LlmBackend.GPU) OutOfMemoryError("oom") else null },
        )
        val llm = llm(factory, contextTokens = 8192)

        try {
            llm.load(model)
            fail("expected OutOfMemory")
        } catch (e: LlmError.OutOfMemory) {
            assertTrue(e.cause is OutOfMemoryError)
        }
        assertEquals(listOf(LlmBackend.GPU), factory.attempts)
        assertEquals(listOf(8192), factory.contexts)
    }

    @Test
    fun missingFileIsNotDownloaded() = runTest {
        val factory = FakeEngineFactory()
        val llm = llm(factory)
        try {
            llm.load(File(model.parentFile, "nope.litertlm"))
            fail("expected NotDownloaded")
        } catch (_: LlmError.NotDownloaded) {
        }
        assertTrue(factory.attempts.isEmpty())
    }

    @Test
    fun cancellingCollectionStopsTheEngineStream() = runTest {
        val factory = FakeEngineFactory(script = { TokenScript(listOf("tok"), endless = true) })
        val llm = llm(factory)
        llm.load(model)

        val got = mutableListOf<String>()
        val job = launch { llm.generate(LlmRequest(user = "count forever")).collect { got += it } }
        advanceTimeBy(55)
        runCurrent()
        job.cancel()
        runCurrent()
        val script = factory.engines.single().lastScript!!
        val emittedAtCancel = script.emitted
        advanceTimeBy(1_000)
        runCurrent()

        assertTrue(script.cancelled)
        assertEquals(emittedAtCancel, script.emitted)
        assertEquals(5, got.size)
    }

    @Test
    fun takingFewTokensCancelsTheRest() = runTest {
        val factory = FakeEngineFactory(script = { TokenScript(listOf("a"), endless = true) })
        val llm = llm(factory)
        llm.load(model)

        assertEquals(listOf("a", "a", "a"), llm.generate(LlmRequest(user = "x")).take(3).toList())
        assertTrue(factory.engines.single().lastScript!!.cancelled)
    }

    @Test
    fun stopSequenceTruncatesAndCancelsTheEngine() = runTest {
        val factory = FakeEngineFactory(script = { TokenScript(listOf("Hi ", "the", "re</", "tool", "_call> after", "more"), endless = false) })
        val llm = llm(factory)
        llm.load(model)

        val text = llm.generate(LlmRequest(user = "x", stop = listOf("</tool_call>"))).toList().joinToString("")

        assertEquals("Hi there", text)
        val script = factory.engines.single().lastScript!!
        assertTrue(script.cancelled)
        assertEquals(5, script.emitted)
    }

    @Test
    fun requestIsPassedThroughToTheEngine() = runTest {
        val factory = FakeEngineFactory()
        val llm = llm(factory)
        llm.load(model)
        val req = LlmRequest(
            system = "You are NovaAgent.",
            history = listOf(LlmTurn(LlmRole.USER, "hi"), LlmTurn(LlmRole.MODEL, "hello")),
            user = "what time is it",
            maxTokens = 64,
        )

        llm.generate(req).toList()

        assertEquals(listOf(req), factory.engines.single().requests)
    }

    @Test
    fun unloadClosesTheEngine() = runTest {
        val factory = FakeEngineFactory()
        val llm = llm(factory)
        llm.load(model)

        llm.unload()
        runCurrent()

        assertFalse(llm.loaded)
        assertEquals("none", llm.backend)
        assertTrue(factory.engines.single().closed)
    }

    @Test
    fun generateBeforeLoadFails() = runTest {
        val llm = llm(FakeEngineFactory())
        assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking { llm.generate(LlmRequest(user = "x")).toList() }
        }
    }

    @Test
    fun stopAtHoldsBackPartialMatchesOnly() = runTest {
        // "<" could start the stop string, so it is held until "x" proves otherwise; nothing is lost.
        assertEquals("abc<x", flowOf("abc<", "x").stopAt(listOf("<|im_end|>")).toList().joinToString(""))
        assertEquals("abc", flowOf("abc<|im", "_end|>tail").stopAt(listOf("<|im_end|>")).toList().joinToString(""))
        assertEquals(listOf("pl", "ain"), flowOf("pl", "ain").stopAt(emptyList()).toList())
        // The earliest of several stop strings wins.
        assertEquals("a", flowOf("a</s>b<|im_end|>").stopAt(listOf("<|im_end|>", "</s>")).toList().joinToString(""))
    }

    @Test
    fun contextSizeIsPassedToTheEngine() = runTest {
        val factory = FakeEngineFactory()
        llm(factory, contextTokens = 4096).load(model)
        assertEquals(listOf(4096), factory.contexts)
    }

    @Test
    fun cpuOptionNeverTriesTheGpuAndThinkingCountsTowardTheWindow() = runTest {
        val factory = FakeEngineFactory()
        val llm = llm(factory, contextTokens = 1_000, cpu = true)
        llm.load(model)
        assertEquals("CPU", llm.backend)
        assertEquals(1, factory.contexts.size)
        llm.generate(LlmRequest(user = "hi", maxTokens = 512)).toList()
        try {
            llm.generate(LlmRequest(user = "hi", maxTokens = 512, thinkingTokens = 512)).toList()
            fail("expected ContextOverflow")
        } catch (_: LlmError.ContextOverflow) {
        }
    }

    @Test
    fun theEnginesTooLongMessageIsAContextOverflow() {
        val e = RuntimeException("Status Code: 3. Message: Input token ids are too long. Exceeding the maximum number of tokens")
        assertTrue(e.toGenerationError() is LlmError.ContextOverflow)
    }

    @Test
    fun promptTooBigForTheContextIsRejectedBeforeTheEngine() = runTest {
        val factory = FakeEngineFactory()
        val llm = llm(factory, contextTokens = 1_000)
        llm.load(model)

        try {
            // ~3.5 Latin chars per token: 2400 chars ≈ 686 tokens, + 512 reply tokens > 1000.
            llm.generate(LlmRequest(user = "x".repeat(2_400), maxTokens = 512)).toList()
            fail("expected ContextOverflow")
        } catch (e: LlmError.ContextOverflow) {
            assertEquals(1_000, e.limit)
            assertTrue(e.neededTokens!! > 1_000)
        }
        assertTrue(factory.engines.single().requests.isEmpty())
        // A prompt that fits still runs.
        assertEquals("Hello world", llm.generate(LlmRequest(user = "hi", maxTokens = 512)).toList().joinToString(""))
    }

    @Test
    fun historyAndSystemCountTowardTheContext() = runTest {
        val llm = llm(FakeEngineFactory(), contextTokens = 1_000)
        llm.load(model)
        val req = LlmRequest(
            system = "s".repeat(1_400),
            history = listOf(LlmTurn(LlmRole.USER, "u".repeat(600)), LlmTurn(LlmRole.MODEL, "m".repeat(600))),
            user = "hi",
            maxTokens = 256,
        )
        try {
            llm.generate(req).toList()
            fail("expected ContextOverflow")
        } catch (_: LlmError.ContextOverflow) {
        }
    }

    @Test
    fun engineErrorBecomesGenerationFailed() = runTest {
        val boom = RuntimeException("decode failed")
        val llm = llm(FakeEngineFactory(script = { TokenScript(listOf("a"), failWith = boom) }))
        llm.load(model)
        val got = mutableListOf<String>()

        try {
            llm.generate(LlmRequest(user = "x")).collect { got += it }
            fail("expected GenerationFailed")
        } catch (e: LlmError.GenerationFailed) {
            assertSame(boom, e.cause)
        }
        assertEquals("text before the error is delivered", listOf("a"), got)
    }

    @Test
    fun nativeContextWindowErrorBecomesContextOverflow() = runTest {
        val native = RuntimeException("Not enough space left in the context window for the input: 2100")
        val llm = llm(FakeEngineFactory(script = { TokenScript(emptyList(), failWith = native) }))
        llm.load(model)
        try {
            llm.generate(LlmRequest(user = "x")).toList()
            fail("expected ContextOverflow")
        } catch (e: LlmError.ContextOverflow) {
            assertSame(native, e.cause)
        }
    }

    @Test
    fun collectorExceptionsAreNotWrapped() = runTest {
        val llm = llm(FakeEngineFactory())
        llm.load(model)
        try {
            llm.generate(LlmRequest(user = "x")).collect { throw IllegalArgumentException("ui bug") }
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("ui bug", e.message)
        }
    }

    @Test
    fun aWedgedEngineAsksForReload() = runTest {
        val factory = FakeEngineFactory()
        val llm = llm(factory)
        llm.load(model)
        assertFalse(llm.needsReload)

        factory.engines.single().wedged = true

        assertTrue(llm.needsReload)
    }

    @Test
    fun unloadWaitsForTheLastGenerationToStopBeforeClosing() = runTest {
        val factory = FakeEngineFactory()
        val llm = llm(factory)
        llm.load(model)
        val engine = factory.engines.single()
        engine.idle = kotlinx.coroutines.CompletableDeferred()

        llm.unload()
        advanceTimeBy(5_000)
        runCurrent()
        assertFalse(llm.loaded)
        assertFalse("must not close under a live generation", engine.closed)

        engine.idle.complete(Unit)
        runCurrent()
        assertTrue(engine.closed)
    }

    @Test
    fun unloadKeepsWaitingPastTheTimeoutAndClosesOnceIdle() = runTest {
        val factory = FakeEngineFactory()
        val llm = llm(factory)
        llm.load(model)
        val engine = factory.engines.single()
        engine.idle = kotlinx.coroutines.CompletableDeferred()

        llm.unload()
        advanceTimeBy(LiteRtEngine.UNLOAD_IDLE_TIMEOUT_MS + 1)
        runCurrent()
        assertFalse(engine.closed)
        assertEquals("logged once at the timeout", 1, logs.size)

        advanceTimeBy(10 * 60_000L)
        runCurrent()
        assertFalse(engine.closed)

        engine.idle.complete(Unit) // native finally stops: no permanent leak
        runCurrent()
        assertTrue(engine.closed)
        assertEquals(1, logs.size)
    }

    @Test
    fun generateOnAWedgedEngineFailsTyped() = runTest {
        val factory = FakeEngineFactory()
        val llm = llm(factory)
        llm.load(model)
        factory.engines.single().wedged = true

        try {
            llm.generate(LlmRequest(user = "x")).toList()
            fail("expected GenerationFailed")
        } catch (e: LlmError.GenerationFailed) {
            assertTrue(e.message!!.contains("did not stop"))
        }
        assertTrue(factory.engines.single().requests.isEmpty())
    }

    @Test
    fun loadRefusesWhileWedgedEngineIsStillClosing() = runTest {
        val factory = FakeEngineFactory()
        val llm = llm(factory)
        llm.load(model)
        val engine = factory.engines.single()
        engine.idle = kotlinx.coroutines.CompletableDeferred()
        engine.wedged = true

        llm.unload()
        val error = runCatching { llm.load(model) }.exceptionOrNull()

        assertTrue("$error", error is LlmError.LoadFailed)
        assertEquals(1, factory.engines.size)
        assertFalse(llm.loaded)

        engine.idle.complete(Unit)
        runCurrent()
        assertTrue(engine.closed)

        llm.load(model)
        assertEquals(2, factory.engines.size)
        assertTrue(llm.loaded)
    }
}

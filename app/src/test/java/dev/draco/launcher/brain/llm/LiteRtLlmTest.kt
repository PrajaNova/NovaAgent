package dev.draco.launcher.brain.llm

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

    private fun TestScope.llm(factory: LlmEngineFactory) =
        LiteRtLlm(factory, native = StandardTestDispatcher(testScheduler))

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
        assertEquals(listOf(LlmBackend.GPU, LlmBackend.CPU), factory.attempts)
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
            system = "You are Draco.",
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
}

package dev.draco.launcher.brain

import dev.draco.launcher.agent.AgentOutcome
import dev.draco.launcher.agent.AgentRouter
import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.LocalParser
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.ToolRegistry
import dev.draco.launcher.agent.TurnAction
import dev.draco.launcher.agent.TurnEvent
import dev.draco.launcher.brain.llm.FakeLlm
import dev.draco.launcher.brain.llm.LlmError
import dev.draco.launcher.brain.llm.LlmRole
import dev.draco.launcher.brain.llm.LlmTurn
import dev.draco.launcher.brain.llm.ModelSlot
import dev.draco.launcher.brain.llm.SlotState
import dev.draco.launcher.brain.llm.TokenScript
import dev.draco.launcher.brain.llm.estimatedPromptTokens
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneBrainTest {
    private val now = LocalDateTime.parse("2026-12-15T09:30")
    private val registry = ToolRegistry()
    private val parser = LocalParser({ emptyList() }, registry)
    private val modelFile = File("/models/qwen.litertlm")

    private class FakeFallback(val outcome: AgentOutcome = AgentOutcome.Answer("nano says hi", Source.NANO, false)) :
        AgentRouter {
        val calls = mutableListOf<Pair<String, List<ChatTurn>>>()

        override suspend fun route(input: String, history: List<ChatTurn>, onProgress: (Source) -> Unit): AgentOutcome {
            calls += input to history
            onProgress(Source.NANO)
            return outcome
        }

        override suspend fun askCloud(input: String, history: List<ChatTurn>, onProgress: (Source) -> Unit) = outcome
    }

    private fun TestScope.brain(
        llm: FakeLlm,
        file: File? = modelFile,
        fallback: AgentRouter? = null,
        nanoAvailable: Boolean = false,
        contextTokens: Int = 2048,
        maxTokens: Int = 512,
    ): PhoneBrain {
        val slot = ModelSlot(
            modelFile = { file },
            llm = llm,
            scope = backgroundScope,
            foreground = true,
            io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
        )
        return PhoneBrain(
            parser = parser,
            slot = slot,
            clock = { now },
            fallback = fallback,
            fallbackAvailable = { nanoAvailable },
            contextTokens = contextTokens,
            maxTokens = maxTokens,
            // Chat-only: tool schema budgets are covered in PhoneBrainToolsTest.
            registry = ToolRegistry(emptyList()),
        )
    }

    private fun turns(n: Int, len: Int = 10): List<ChatTurn> =
        (1..n).map { i -> ChatTurn(fromUser = i % 2 == 1, text = "t$i:" + "x".repeat(len)) }

    @Test
    fun localParserHitRunsInstantlyWithoutTheModel() = runTest {
        val llm = FakeLlm()
        val events = brain(llm).run(1L, "timer 5 min", emptyList()).toList()

        assertEquals(2, events.size)
        val outcome = (events[0] as TurnEvent.LocalOutcome).outcome as AgentOutcome.Actions
        assertEquals(Source.LOCAL, outcome.source)
        assertEquals(TurnEvent.Done, events[1])
        assertEquals(0, llm.loads)
    }

    @Test
    fun otherInputStreamsFromQwenWithLoadingStatusWhenCold() = runTest {
        val llm = FakeLlm()
        val brain = brain(llm)

        val first = brain.run(1L, "what is the capital of france", emptyList()).toList()
        assertEquals(
            listOf(
                TurnEvent.Status(PhoneBrain.LOADING),
                TurnEvent.TextDelta("Hi"),
                TurnEvent.TextDelta(" there"),
                TurnEvent.Done,
            ),
            first,
        )

        // Warm: no loading status.
        val second = brain.run(2L, "and of spain", emptyList()).toList()
        assertEquals(listOf(TurnEvent.TextDelta("Hi"), TurnEvent.TextDelta(" there"), TurnEvent.Done), second)
        assertEquals(1, llm.loads)
        assertEquals("what is the capital of france", llm.requests[0].user)
        assertEquals(512, llm.requests[0].maxTokens)
    }

    @Test
    fun systemPromptIsConciseAndEnglishOnly() = runTest {
        val llm = FakeLlm()
        brain(llm).run(1L, "hello", emptyList()).toList()

        val system = llm.requests.single().system!!
        assertTrue(system.contains("Draco"))
        assertTrue(system.contains("Always reply in English"))
        assertFalse(system.contains("same language"))
        assertFalse(system.contains("Hinglish"))
        assertTrue(system.contains("short", ignoreCase = true))
        assertTrue("date in prompt", system.contains("2026"))
    }

    @Test
    fun hindiAndHinglishInputGoUnchangedToQwenWithTheEnglishOnlyPrompt() = runTest {
        val llm = FakeLlm()
        val brain = brain(llm)
        brain.run(1L, "मेरी बैटरी कितनी है", emptyList()).toList()
        brain.run(2L, "aaj mausam kaisa hai yaar", emptyList()).toList()

        assertEquals("मेरी बैटरी कितनी है", llm.requests[0].user)
        assertEquals("aaj mausam kaisa hai yaar", llm.requests[1].user)
        llm.requests.forEach { assertTrue(it.system!!.contains("Always reply in English")) }
    }

    @Test
    fun historyIsTheLastSixTurnsWithRoles() = runTest {
        val llm = FakeLlm()
        val history = turns(10)
        brain(llm).run(1L, "why is the sky blue", history).toList()

        val sent = llm.requests.single().history
        assertEquals(6, sent.size)
        assertEquals(
            history.takeLast(6).map { LlmTurn(if (it.fromUser) LlmRole.USER else LlmRole.MODEL, it.text) },
            sent,
        )
    }

    @Test
    fun budgetDropsOldestTurnsFirstToFitTheContext() = runTest {
        val llm = FakeLlm()
        val history = turns(6, len = 300) // ~100 tokens each
        brain(llm, contextTokens = 1_000, maxTokens = 400).run(1L, "why is the sky blue", history).toList()

        val req = llm.requests.single()
        assertTrue(req.history.size in 1..5)
        assertEquals(history.takeLast(req.history.size).map { it.text }, req.history.map { it.text })
        assertTrue(req.estimatedPromptTokens() + 400 <= 1_000)
    }

    @Test
    fun inputTooLongEvenWithoutHistoryFailsClearlyWithoutCallingTheModel() = runTest {
        val llm = FakeLlm()
        val events = brain(llm, contextTokens = 600, maxTokens = 400).run(1L, "y".repeat(2_000), turns(4)).toList()

        assertEquals(listOf(TurnEvent.Failed(PhoneBrain.TOO_LONG, retryable = false)), events)
        assertTrue(llm.requests.isEmpty())
    }

    @Test
    fun notDownloadedShowsTheDownloadCardWithASettingsAction() = runTest {
        val llm = FakeLlm()
        val events = brain(llm, file = null).run(1L, "hello", emptyList()).toList()

        assertEquals(
            listOf(
                TurnEvent.Failed(PhoneBrain.DOWNLOAD_MESSAGE, retryable = false, action = TurnAction.OPEN_PHONE_BRAIN_SETTINGS),
            ),
            events,
        )
        assertEquals(0, llm.loads)
    }

    @Test
    fun notDownloadedFallsBackToNanoWhenNanoIsAvailable() = runTest {
        val llm = FakeLlm()
        val fallback = FakeFallback()
        val history = turns(2)
        val events = brain(llm, file = null, fallback = fallback, nanoAvailable = true).run(1L, "hello", history).toList()

        assertEquals(listOf("hello" to history), fallback.calls)
        assertEquals(TurnEvent.LocalOutcome(fallback.outcome), events[events.size - 2])
        assertEquals(TurnEvent.Done, events.last())
        assertEquals(0, llm.loads)
    }

    @Test
    fun nanoIsNotUsedWhenTheModelIsDownloaded() = runTest {
        val llm = FakeLlm()
        val fallback = FakeFallback()
        brain(llm, fallback = fallback, nanoAvailable = true).run(1L, "hello", emptyList()).toList()

        assertTrue(fallback.calls.isEmpty())
        assertEquals(1, llm.requests.size)
    }

    @Test
    fun notDownloadedWithNanoUnavailableShowsTheCardNotNano() = runTest {
        val fallback = FakeFallback()
        val events = brain(FakeLlm(), file = null, fallback = fallback, nanoAvailable = false).run(1L, "hi", emptyList()).toList()

        assertTrue(fallback.calls.isEmpty())
        assertEquals(TurnAction.OPEN_PHONE_BRAIN_SETTINGS, (events.single() as TurnEvent.Failed).action)
    }

    @Test
    fun loadFailureIsAClearRetryableMessage() = runTest {
        val llm = FakeLlm(loadError = RuntimeException("gpu boom"))
        val events = brain(llm).run(1L, "hello", emptyList()).toList()

        val failed = events.last() as TurnEvent.Failed
        assertEquals(PhoneBrain.LOAD_FAILED, failed.message)
        assertTrue(failed.retryable)
    }

    @Test
    fun outOfMemoryIsAClearRetryableMessage() = runTest {
        val llm = FakeLlm(loadError = OutOfMemoryError("oom"))
        val failed = brain(llm).run(1L, "hello", emptyList()).toList().last() as TurnEvent.Failed

        assertEquals(PhoneBrain.OUT_OF_MEMORY, failed.message)
        assertTrue(failed.retryable)
    }

    @Test
    fun contextOverflowTrimsOlderHistoryAndRetriesOnce() = runTest {
        var calls = 0
        val llm = FakeLlm()
        llm.script = {
            calls++
            if (calls == 1) TokenScript(emptyList(), failWith = LlmError.ContextOverflow(null, null)) else TokenScript(listOf("ok"))
        }
        val events = brain(llm).run(1L, "why is the sky blue", turns(6)).toList()

        assertEquals(TurnEvent.TextDelta("ok"), events[events.size - 2])
        assertEquals(TurnEvent.Done, events.last())
        assertEquals(2, llm.requests.size)
        assertEquals(6, llm.requests[0].history.size)
        assertTrue(llm.requests[1].history.size < 6)
        assertEquals(llm.requests[0].history.takeLast(llm.requests[1].history.size), llm.requests[1].history)
    }

    @Test
    fun contextOverflowTwiceFailsClearly() = runTest {
        val llm = FakeLlm()
        llm.script = { TokenScript(emptyList(), failWith = LlmError.ContextOverflow(null, null)) }
        val events = brain(llm).run(1L, "why is the sky blue", turns(6)).toList()

        assertEquals(2, llm.requests.size)
        assertEquals(TurnEvent.Failed(PhoneBrain.TOO_LONG_CHAT, retryable = false), events.last())
    }

    @Test
    fun generationFailedRetriesOnceAfterReload() = runTest {
        var calls = 0
        val llm = FakeLlm()
        llm.script = {
            calls++
            if (calls == 1) {
                TokenScript(emptyList(), failWith = LlmError.GenerationFailed(RuntimeException("native")))
            } else {
                TokenScript(listOf("ok"))
            }
        }
        val events = brain(llm).run(1L, "hello", emptyList()).toList()

        assertEquals(TurnEvent.TextDelta("ok"), events[events.size - 2])
        assertEquals(TurnEvent.Done, events.last())
        assertEquals(1, llm.unloads)
        assertEquals(2, llm.loads)
    }

    @Test
    fun generationFailedTwiceIsARetryableFailure() = runTest {
        val llm = FakeLlm()
        llm.script = { TokenScript(emptyList(), failWith = LlmError.GenerationFailed(RuntimeException("native"))) }
        val events = brain(llm).run(1L, "hello", emptyList()).toList()

        assertEquals(2, llm.requests.size)
        assertEquals(TurnEvent.Failed(PhoneBrain.GENERATION_FAILED, retryable = true), events.last())
    }

    @Test
    fun failureAfterTextKeepsTheTextAndDoesNotRetry() = runTest {
        val llm = FakeLlm()
        llm.script = { TokenScript(listOf("Hal"), failWith = LlmError.GenerationFailed(RuntimeException("native"))) }
        val events = brain(llm).run(1L, "hello", emptyList()).toList()

        assertEquals(1, llm.requests.size)
        assertTrue(events.contains(TurnEvent.TextDelta("Hal")))
        assertEquals(TurnEvent.Failed(PhoneBrain.GENERATION_FAILED, retryable = true), events.last())
    }

    @Test
    fun cancellingTheCollectorStopsGeneration() = runTest {
        val llm = FakeLlm()
        llm.script = { TokenScript(listOf("tok "), gapMs = 100, endless = true) }
        val events = mutableListOf<TurnEvent>()
        val job = launch { brain(llm).run(1L, "tell me a long story", emptyList()).collect { events += it } }
        advanceTimeBy(1_000 + 550) // load + a few tokens
        runCurrent()
        assertTrue(events.any { it is TurnEvent.TextDelta })

        job.cancel()
        runCurrent()

        assertTrue(llm.lastScript!!.cancelled)
        assertFalse(events.any { it is TurnEvent.Done || it is TurnEvent.Failed })
    }

    @Test
    fun hindiHistoryIsTrimmedToFitWhileEnglishOfTheSameLengthIsNot() = runTest {
        val hindi = (1..6).map { i -> ChatTurn(fromUser = i % 2 == 1, text = "म".repeat(150)) }
        val english = (1..6).map { i -> ChatTurn(fromUser = i % 2 == 1, text = "m".repeat(150)) }
        val llm = FakeLlm()
        val brain = brain(llm, contextTokens = 1_200, maxTokens = 400)

        brain.run(1L, "मौसम कैसा है", hindi).toList()
        brain.run(2L, "how is the weather", english).toList()

        assertTrue(llm.requests[0].history.size < 6)
        assertTrue(llm.requests[0].estimatedPromptTokens() + 400 <= 1_200)
        assertEquals(6, llm.requests[1].history.size)
    }

    @Test
    fun thinkTagsSplitAcrossChunksAreHidden() = runTest {
        val llm = FakeLlm()
        llm.script = { TokenScript(listOf("<thi", "nk>reason", "ing</th", "ink>\n\nHello", " world")) }
        val events = brain(llm).run(1L, "hello", emptyList()).toList()

        val text = events.filterIsInstance<TurnEvent.TextDelta>()
        assertEquals("Hello world", text.joinToString("") { it.text })
        assertTrue(text.none { it.text.isEmpty() })
        assertEquals(TurnEvent.Done, events.last())
    }

    @Test
    fun anEmptyThinkPrefixEmitsOnlyTheAnswer() = runTest {
        val llm = FakeLlm()
        llm.script = { TokenScript(listOf("<think>\n\n</think>\n\n", "Hi")) }
        val events = brain(llm).run(1L, "hello", emptyList()).toList()

        assertEquals(listOf(TurnEvent.Status(PhoneBrain.LOADING), TurnEvent.TextDelta("Hi"), TurnEvent.Done), events)
    }

    @Test
    fun thinkOnlyOutputThenAnErrorStillAllowsTheRetry() = runTest {
        var calls = 0
        val llm = FakeLlm()
        llm.script = {
            calls++
            if (calls == 1) {
                TokenScript(listOf("<think>\n\n</think>"), failWith = LlmError.GenerationFailed(RuntimeException("native")))
            } else {
                TokenScript(listOf("ok"))
            }
        }
        val events = brain(llm).run(1L, "hello", emptyList()).toList()

        assertEquals(2, llm.requests.size)
        assertEquals(TurnEvent.TextDelta("ok"), events[events.size - 2])
        assertEquals(TurnEvent.Done, events.last())
    }

    @Test
    fun historyIsCleanedMergedAndStartsWithTheUser() = runTest {
        val llm = FakeLlm()
        val history = listOf(
            ChatTurn(false, "hello from before"),
            ChatTurn(true, "a"),
            ChatTurn(true, "b"),
            ChatTurn(false, "The phone brain failed."),
            ChatTurn(false, PhoneBrain.LOADING),
            ChatTurn(false, PhoneBrain.GENERATION_FAILED),
            ChatTurn(false, "x"),
            ChatTurn(false, "y"),
        )
        brain(llm).run(1L, "why is the sky blue", history).toList()

        assertEquals(
            listOf(LlmTurn(LlmRole.USER, "a\nb"), LlmTurn(LlmRole.MODEL, "x\ny")),
            llm.requests.single().history,
        )
    }

    @Test
    fun contextOverflowAfterTextEndsWithAnEllipsis() = runTest {
        val llm = FakeLlm()
        llm.script = { TokenScript(listOf("Hal"), failWith = LlmError.ContextOverflow(null, null)) }
        val events = brain(llm).run(1L, "hello", emptyList()).toList()

        assertEquals(listOf(TurnEvent.TextDelta("Hal"), TurnEvent.TextDelta("…"), TurnEvent.Done), events.takeLast(3))
        assertEquals(1, llm.requests.size)
    }

    @Test
    fun anEmptyReplyIsRetriedOnceThenSaysItHasNoAnswer() = runTest {
        val llm = FakeLlm()
        llm.script = { TokenScript(listOf("<think>\n\n</think>", "\n\n")) }
        val events = brain(llm).run(1L, "hello", emptyList()).toList()

        assertEquals(2, llm.requests.size)
        assertEquals(
            listOf(TurnEvent.Status(PhoneBrain.LOADING), TurnEvent.TextDelta(PhoneBrain.NO_ANSWER), TurnEvent.Done),
            events,
        )
    }

    @Test
    fun anEmptyReplyRetryCanSucceed() = runTest {
        var calls = 0
        val llm = FakeLlm()
        llm.script = { calls++; if (calls == 1) TokenScript(emptyList()) else TokenScript(listOf("ok")) }
        val events = brain(llm).run(1L, "hello", emptyList()).toList()

        assertEquals(listOf(TurnEvent.TextDelta("ok"), TurnEvent.Done), events.takeLast(2))
        assertEquals(0, llm.unloads)
    }

    @Test
    fun whitespaceOnlyTextDoesNotCountAsEmittedSoAFailureStillRetries() = runTest {
        var calls = 0
        val llm = FakeLlm()
        llm.script = {
            calls++
            if (calls == 1) {
                TokenScript(listOf("\n", "  "), failWith = LlmError.GenerationFailed(RuntimeException("native")))
            } else {
                TokenScript(listOf("ok"))
            }
        }
        val events = brain(llm).run(1L, "hello", emptyList()).toList()

        assertEquals(2, llm.requests.size)
        assertEquals(listOf("ok"), events.filterIsInstance<TurnEvent.TextDelta>().map { it.text })
    }

    @Test
    fun evictBeforeVisibleTextDoesNotRetryOrLeaveSlotInError() = runTest {
        var file: File? = modelFile
        val llm = FakeLlm(script = { TokenScript(listOf("<think>thinking"), gapMs = 100, endless = true) })
        val slot = ModelSlot(
            modelFile = { file },
            llm = llm,
            scope = backgroundScope,
            foreground = true,
            io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
        )
        val phoneBrain = PhoneBrain(
            parser = parser,
            slot = slot,
            clock = { now },
            registry = ToolRegistry(emptyList()),
        )
        val events = mutableListOf<TurnEvent>()
        val job = launch { phoneBrain.run(1L, "hello", emptyList()).collect { events += it } }
        advanceTimeBy(1_000 + 150) // loaded + hidden <think> chunk emitted, no visible text yet
        runCurrent()

        slot.evict { file = null }
        job.join()

        assertEquals(1, llm.loads)
        assertEquals(1, llm.requests.size)
        assertEquals(SlotState.Unloaded, slot.state.value)
        assertEquals(
            listOf(
                TurnEvent.Status(PhoneBrain.LOADING),
                TurnEvent.Failed(
                    PhoneBrain.DOWNLOAD_MESSAGE,
                    retryable = false,
                    action = TurnAction.OPEN_PHONE_BRAIN_SETTINGS,
                ),
            ),
            events,
        )
    }
}

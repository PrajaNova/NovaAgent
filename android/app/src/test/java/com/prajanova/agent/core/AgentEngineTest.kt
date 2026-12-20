package com.prajanova.agent.core

import java.time.LocalDateTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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
class AgentEngineTest {
    private val now = LocalDateTime.parse("2026-12-14T09:00")

    /** Stands in for the phone brain: records turns, answers with [outcome] (or [events] when set). */
    private class FakeRouter(
        var outcome: AgentOutcome = AgentOutcome.Answer("on-device reply", Source.LOCAL),
        var events: List<TurnEvent>? = null,
        var failWith: Exception? = null,
    ) : PhoneTurns {
        val routeCalls = mutableListOf<Pair<String, List<ChatTurn>>>()
        val parseFlags = mutableListOf<Boolean>()

        override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> =
            run(turnId, input, history, hosted = false, parse = true, source = null)

        override fun run(
            turnId: Long,
            input: String,
            history: List<ChatTurn>,
            hosted: Boolean,
            parse: Boolean,
            source: uniffi.nova_ffi.TurnSource?,
        ): Flow<TurnEvent> = flow {
            routeCalls += input to history
            parseFlags += parse
            failWith?.let { throw it }
            (events ?: listOf(TurnEvent.LocalOutcome(outcome), TurnEvent.Done)).forEach { emit(it) }
        }
    }

    private fun TestScope.newEngine(
        router: PhoneTurns = FakeRouter(),
        onTurnStarted: () -> Unit = {},
        debugLog: ((String, String) -> Unit)? = null,
    ) = AgentEngine(
        phoneBrain = router,
        scope = backgroundScope,
        onTurnStarted = onTurnStarted,
        debugLog = debugLog,
    )

    @Test fun regularTurnsPassParseTrueToPhoneBrain() = runTest {
        val router = FakeRouter()
        newEngine(router).run(1L, "timer 5 min", emptyList()).toList()

        assertEquals(listOf("timer 5 min"), router.routeCalls.map { it.first })
        assertEquals(listOf(true), router.parseFlags)
    }

    @Test fun attachmentTurnsSkipParseOnlyForTheMessageThatBringsTheFile() = runTest {
        val router = FakeRouter()
        val about = FakeRouter(events = listOf(TurnEvent.TextDelta("a bill"), TurnEvent.Done))
        val file = com.prajanova.agent.platform.attach.Attachment("a.pdf", com.prajanova.agent.platform.attach.Attachment.Kind.PDF, java.io.File("a"))
        val engine = AgentEngine(router, backgroundScope, attachmentTurns = { about })

        assertEquals(TurnEvent.TextDelta("a bill"), engine.runAttachment(1L, "timer 5 min", emptyList(), file, isNew = true).toList().first())
        engine.runAttachment(2L, "timer 5 min", emptyList(), file, isNew = false).toList()
        engine.runAttachment(3L, "how much is it", emptyList(), file, isNew = false).toList()
        assertEquals(listOf("timer 5 min", "timer 5 min", "how much is it"), about.routeCalls.map { it.first })
        assertEquals(listOf(false, true, true), about.parseFlags)
        assertTrue(router.routeCalls.isEmpty())
    }

    @Test fun phoneTurnStartsTheTurnService() = runTest {
        var started = 0
        val engine = newEngine(onTurnStarted = { started++ })

        engine.run(1L, "what is the capital of france", emptyList()).toList()
        assertEquals(1, started)
        engine.run(2L, "and of spain", emptyList()).toList()
        assertEquals(2, started)
    }

    @Test fun phoneBrainGetsInputAndHistory() = runTest {
        val expected = AgentOutcome.Answer("On-device answer", Source.LOCAL)
        val router = FakeRouter(expected)
        val history = listOf(ChatTurn(true, "hi"), ChatTurn(false, "hello"))

        val events = newEngine(router).run(1L, "what is the capital of france", history).toList()

        assertEquals(listOf("what is the capital of france" to history), router.routeCalls)
        assertEquals(listOf(TurnEvent.LocalOutcome(expected), TurnEvent.Done), events)
    }

    @Test fun phoneStreamedTextAndDownloadCardPassThrough() = runTest {
        val router = FakeRouter(
            events = listOf(
                TurnEvent.Status("Loading the phone brain…"),
                TurnEvent.Failed("Download the phone brain", retryable = false, action = TurnAction.OPEN_PHONE_BRAIN_SETTINGS),
                TurnEvent.Done, // a second terminal is dropped
            ),
        )
        val engine = newEngine(router)

        val events = engine.run(1L, "hello", emptyList()).toList()

        assertEquals(
            listOf(
                TurnEvent.Status("Loading the phone brain…"),
                TurnEvent.Failed("Download the phone brain", retryable = false, action = TurnAction.OPEN_PHONE_BRAIN_SETTINGS),
            ),
            events,
        )
        assertTrue(engine.activeTurns.value.isEmpty())
    }

    @Test fun phoneBrainWithoutTerminalEndsDoneAndAThrowIsAFailedTurn() = runTest {
        val quiet = newEngine(FakeRouter(events = listOf(TurnEvent.TextDelta("hi"))))
        assertEquals(listOf(TurnEvent.TextDelta("hi"), TurnEvent.Done), quiet.run(1L, "hello", emptyList()).toList())

        val broken = newEngine(FakeRouter(failWith = IllegalStateException("boom")))
        val last = broken.run(2L, "hello", emptyList()).toList().single() as TurnEvent.Failed
        assertTrue(last.retryable)
    }

    @Test fun stopCancelsOnDeviceQwenGeneration() = runTest {
        val llm = com.prajanova.agent.core.FakeLlm(loadMs = 100)
        llm.script = { com.prajanova.agent.core.TokenScript(listOf("tok "), gapMs = 50, endless = true) }
        val slot = com.prajanova.agent.core.ModelSlot(
            modelFile = { java.io.File("/m.litertlm") },
            llm = llm,
            scope = backgroundScope,
            foreground = true,
            io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
        )
        val engine = newEngine(com.prajanova.agent.core.PhoneBrain(slot = slot, clock = { now }))
        val events = mutableListOf<TurnEvent>()
        val job = launch { engine.run(1L, "tell me a long story", emptyList()).collect { events += it } }
        advanceTimeBy(400)
        runCurrent()
        assertTrue(events.any { it is TurnEvent.TextDelta })

        engine.cancel(1L)
        job.join()

        assertTrue(llm.lastScript!!.cancelled)
        assertEquals(listOf(TurnEvent.Status("Stopped"), TurnEvent.Done), events.takeLast(2))
        assertTrue(engine.activeTurns.value.isEmpty())
    }

    @Test fun shownToolCardRaisesAwaitingApproval() = runTest {
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val engine = newEngine(PhoneTurns { _, _, _ -> flow { release.await(); emit(TurnEvent.Done) } })
        val job = launch { engine.run(1L, "send mom hi", emptyList()).toList() }
        runCurrent()

        assertFalse(engine.awaitingApproval.value)
        engine.setToolAwaitingApproval(1L, true)
        assertTrue(engine.awaitingApproval.value)
        engine.setToolAwaitingApproval(1L, false)
        assertFalse(engine.awaitingApproval.value)

        engine.setToolAwaitingApproval(1L, true)
        release.complete(Unit)
        job.join()
        assertFalse(engine.awaitingApproval.value)
    }

    @Test fun debugLogRecordsTurnTiming() = runTest {
        val lines = mutableListOf<Pair<String, String>>()
        newEngine(debugLog = { tag, msg -> lines += tag to msg }).run(1L, "hello", emptyList()).toList()

        val (tag, msg) = lines.single()
        assertEquals(AgentEngine.TIMING_LOG_TAG, tag)
        assertTrue(msg, msg.startsWith("turn=1 ") && "done=" in msg && "brain=" !in msg)
    }
}

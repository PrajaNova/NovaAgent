package com.prajanova.agent.core

import com.prajanova.agent.host.llm.LlmEngineFactory
import com.prajanova.agent.host.llm.conversationFlow

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import com.prajanova.agent.host.llm.CANCEL_GRACE_MS
import com.prajanova.agent.host.llm.GenerationTracker
import com.prajanova.agent.host.llm.LiteRtLlmTest

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationFlowTest {
    private val logs = mutableListOf<String>()
    private val tracker = GenerationTracker()
    private fun TestScope.flowOf(conv: FakeConversation) =
        conversationFlow({ conv }, "hi", tracker, detached = backgroundScope, log = { logs += it })

    @Test
    fun streamsTextAndClosesWhenDone() = runTest {
        val conv = FakeConversation(onSend = { l -> l.onText("Hel"); l.onText("lo"); l.onDone() })

        assertEquals(listOf("Hel", "lo"), flowOf(conv).toList())
        assertTrue(conv.closed)
        assertEquals(0, conv.cancels)
    }

    @Test
    fun sendThrowingClosesTheConversationAtOnceAndIsTyped() = runTest {
        val boom = IllegalStateException("send failed")
        val conv = FakeConversation(sendError = boom)

        try {
            flowOf(conv).toList()
            fail("expected GenerationFailed")
        } catch (e: LlmError.GenerationFailed) {
            assertSame(boom, e.cause)
        }
        assertTrue(conv.closed)
        assertEquals("no grace wait when send threw", 0L, currentTime)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun openThrowingIsTyped() = runTest {
        val boom = RuntimeException("createConversation failed")
        try {
            conversationFlow({ throw boom }, "hi", tracker, detached = backgroundScope, log = {}).toList()
            fail("expected GenerationFailed")
        } catch (e: LlmError.GenerationFailed) {
            assertSame(boom, e.cause)
        }
    }

    @Test
    fun nativeErrorIsTypedAndCloses() = runTest {
        val boom = RuntimeException("decode failed")
        val conv = FakeConversation(onSend = { l -> l.onText("a"); l.onError(boom) })
        try {
            flowOf(conv).toList()
            fail("expected GenerationFailed")
        } catch (e: LlmError.GenerationFailed) {
            assertSame(boom, e.cause)
        }
        assertTrue(conv.closed)
    }

    @Test
    fun nativeContextFullIsContextOverflow() = runTest {
        val conv = FakeConversation(onSend = { l ->
            l.onError(RuntimeException("Max number of tokens reached, the context window is full."))
        })
        try {
            flowOf(conv).toList()
            fail("expected ContextOverflow")
        } catch (_: LlmError.ContextOverflow) {
        }
        assertTrue(conv.closed)
    }

    @Test
    fun cancellingCancelsNativeThenCloses() = runTest {
        val conv = FakeConversation(onSend = { l -> l.onText("a") })
        val job = launch { flowOf(conv).collect {} }
        runCurrent()
        assertFalse(conv.closed)

        job.cancel()
        runCurrent()

        assertEquals(1, conv.cancels)
        assertTrue(conv.closed)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun forcesCloseAndLogsWhenNativeIgnoresCancel() = runTest {
        // Name kept from round 1; it now asserts the opposite: never close under a live generation.
        val conv = FakeConversation(onSend = { l -> l.onText("a") }, ignoresCancel = true)
        val job = launch { flowOf(conv).collect {} }
        runCurrent()
        job.cancel()
        runCurrent()
        assertFalse("waits for native to stop", conv.closed)

        advanceTimeBy(CANCEL_GRACE_MS + 1)
        runCurrent()
        assertFalse("must not close while native still generates", conv.closed)
        assertTrue(tracker.wedged)
        assertEquals(1, logs.size)

        advanceTimeBy(60_000)
        runCurrent()
        assertFalse(conv.closed)

        conv.listener!!.onDone() // native finally stops
        runCurrent()
        assertTrue(conv.closed)
    }

    @Test
    fun aGenerationThatWontStopIsLeftOpenAndMarksTheEngineWedged() = runTest {
        // A cancel must stay a cancel (a throw here would crash a cancelled launch); the engine is marked
        // wedged instead, and the next generation on it fails typed (see LiteRtLlmTest).
        val conv = FakeConversation(onSend = { l -> l.onText("a") }, ignoresCancel = true)

        assertEquals(listOf("a"), flowOf(conv).take(1).toList())

        assertTrue(tracker.wedged)
        assertFalse(conv.closed)
        assertEquals(1, logs.size)
    }

    @Test
    fun trackerIsIdleOnlyWhenNativeStopped() = runTest {
        val conv = FakeConversation(onSend = { l -> l.onText("a") }, ignoresCancel = true)
        assertTrue(tracker.awaitIdle(0))
        val job = launch { flowOf(conv).collect {} }
        runCurrent()
        job.cancel()
        advanceTimeBy(CANCEL_GRACE_MS + 1)
        runCurrent()

        assertFalse(tracker.awaitIdle(1_000))
        conv.listener!!.onDone()
        assertTrue(tracker.awaitIdle(1_000))
    }

    @Test
    fun aGenerationStaysLiveUntilItsConversationIsClosed() = runTest {
        // The engine must never close before its last conversation: "live" ends at close, not at onDone.
        val conv = FakeConversation(onSend = { l -> l.onText("a") }, ignoresCancel = true)
        val job = launch { flowOf(conv).collect {} }
        runCurrent()
        job.cancel()
        advanceTimeBy(CANCEL_GRACE_MS + 1)
        runCurrent()

        conv.listener!!.onDone() // native stopped, but the detached close hasn't run yet
        assertFalse(conv.closed)
        assertFalse(tracker.awaitIdle(0))

        runCurrent()
        assertTrue(conv.closed)
        assertTrue(tracker.awaitIdle(0))
    }
}

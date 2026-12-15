package dev.draco.launcher.brain.llm

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationFlowTest {
    private val logs = mutableListOf<String>()
    private fun flowOf(conv: FakeConversation) = conversationFlow({ conv }, "hi", log = { logs += it })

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
            conversationFlow({ throw boom }, "hi", log = {}).toList()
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
        val conv = FakeConversation(onSend = { l -> l.onText("a") }, ignoresCancel = true)
        val job = launch { flowOf(conv).collect {} }
        runCurrent()
        job.cancel()
        runCurrent()
        assertFalse("waits for native to stop", conv.closed)

        advanceTimeBy(CANCEL_GRACE_MS + 1)
        runCurrent()

        assertTrue(conv.closed)
        assertEquals(1, logs.size)
    }
}

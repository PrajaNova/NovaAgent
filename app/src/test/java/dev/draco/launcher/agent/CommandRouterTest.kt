package dev.draco.launcher.agent

import dev.draco.launcher.agent.AgentOutcome.Actions
import dev.draco.launcher.agent.AgentOutcome.Answer
import dev.draco.launcher.agent.AgentOutcome.Failure
import java.io.IOException
import java.time.LocalDateTime
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private val NOW = LocalDateTime.parse("2026-12-14T09:00")

/** A reply is a ModelReply, a Throwable to throw, or a Long to delay (ms). */
private class FakeNano(
    private val status: NanoStatus = NanoStatus.AVAILABLE,
    private val statusError: Throwable? = null,
    replies: List<Any> = emptyList(),
) : NanoModel {
    private val queue = ArrayDeque(replies)
    var calls = 0
    val seenHistories = mutableListOf<List<ChatTurn>>()
    override val source = Source.NANO
    override suspend fun status(): NanoStatus { statusError?.let { throw it }; return status }
    override fun download(): Flow<NanoStatus> = emptyFlow()
    override suspend fun complete(input: String, now: LocalDateTime, history: List<ChatTurn>): ModelReply {
        calls++
        seenHistories += history
        return when (val r = queue.removeFirst()) {
            is ModelReply -> r
            is Throwable -> throw r
            is Long -> { delay(r); ModelReply.Answer("late") }
            else -> error("bad fake")
        }
    }
}

private class FakeCloud(override val source: Source, private val reply: Any) : ModelBackend {
    var calls = 0
    val seenHistories = mutableListOf<List<ChatTurn>>()
    override suspend fun complete(input: String, now: LocalDateTime, history: List<ChatTurn>): ModelReply {
        calls++
        seenHistories += history
        return when (reply) {
            is ModelReply -> reply
            is Throwable -> throw reply
            is Long -> { delay(reply); ModelReply.Answer("late") }
            else -> error("bad fake")
        }
    }
}

class CommandRouterTest {
    private val registry = ToolRegistry()
    private val parser = LocalParser({ emptyList() }, registry)
    private val inv = ModelReply.Invalid("bad")

    private fun router(nano: NanoModel?, cloud: ModelBackend?) =
        CommandRouter(parser, registry, nano, { cloud }, { NOW })

    private fun throwingCloudRouter(nano: NanoModel?) =
        CommandRouter(parser, registry, nano, { throw IllegalStateException("keystore") }, { NOW })

    @Test fun localWinsWithoutCallingModels() = runTest {
        val nano = FakeNano()
        val out = router(nano, null).route("timer 5 min")
        assertTrue(out is Actions)
        assertEquals(Source.LOCAL, (out as Actions).source)
        assertEquals(0, nano.calls)
    }

    @Test fun nanoAnswerHasAskCloudWhenCloudConfigured() = runTest {
        val nano = FakeNano(replies = listOf(ModelReply.Answer("hi")))
        val cloud = FakeCloud(Source.CLOUD_CLAUDE, inv)
        assertEquals(Answer("hi", Source.NANO, true), router(nano, cloud).route("what is love"))
    }

    @Test fun nanoAnswerNoAskCloudWithoutCloud() = runTest {
        val nano = FakeNano(replies = listOf(ModelReply.Answer("hi")))
        assertEquals(Answer("hi", Source.NANO, false), router(nano, null).route("what is love"))
    }

    @Test fun nanoInvalidRetriesOnceThenCloud() = runTest {
        val nano = FakeNano(replies = listOf(inv, inv))
        val cloud = FakeCloud(Source.CLOUD_CLAUDE, ModelReply.Answer("cloud"))
        assertEquals(Answer("cloud", Source.CLOUD_CLAUDE, false), router(nano, cloud).route("x"))
        assertEquals(2, nano.calls)
    }

    @Test fun nanoInvalidToolCallCountsAsInvalid() = runTest {
        val good = ToolCall("set_alarm", mapOf("time" to "07:00"))
        val nano = FakeNano(replies = listOf(
            ModelReply.Calls(listOf(ToolCall("set_alarm", mapOf("time" to "25:00")))),
            ModelReply.Calls(listOf(good)),
        ))
        assertEquals(Actions(listOf(good), Source.NANO), router(nano, null).route("x"))
        assertEquals(2, nano.calls)
    }

    @Test fun oneBadCallInvalidatesWholeReply() = runTest {
        val good = ToolCall("flashlight", mapOf("state" to "on"))
        val nano = FakeNano(replies = listOf(
            ModelReply.Calls(listOf(good, ToolCall("nope", emptyMap()))),
            ModelReply.Answer("ok"),
        ))
        assertEquals(Answer("ok", Source.NANO, false), router(nano, null).route("x"))
    }

    @Test fun blankOptionalArgsAreDroppedAndEnumsNormalized() = runTest {
        val nano = FakeNano(replies = listOf(ModelReply.Calls(listOf(
            ToolCall("set_alarm", mapOf("time" to "07:00", "label" to "")),
            ToolCall("flashlight", mapOf("state" to " ON ")),
        ))))
        val out = router(nano, null).route("x")
        assertEquals(
            Actions(listOf(
                ToolCall("set_alarm", mapOf("time" to "07:00")),
                ToolCall("flashlight", mapOf("state" to "on")),
            ), Source.NANO),
            out,
        )
    }

    @Test fun blankRequiredArgStillInvalid() = runTest {
        val nano = FakeNano(replies = listOf(
            ModelReply.Calls(listOf(ToolCall("note", mapOf("text" to "")))),
            ModelReply.Calls(listOf(ToolCall("note", mapOf("text" to "")))),
        ))
        assertEquals(Failure("I couldn't do that."), router(nano, null).route("x"))
    }

    @Test fun nanoTimeoutSkipsRetry() = runTest {
        val nano = FakeNano(replies = listOf(9_000L, 9_000L))
        val cloud = FakeCloud(Source.CLOUD_GEMINI, ModelReply.Answer("c"))
        val out = router(nano, cloud).route("x")
        assertEquals(1, nano.calls)
        assertEquals(1, cloud.calls)
        assertEquals(Answer("c", Source.CLOUD_GEMINI, false), out)
    }

    @Test fun nanoExceptionRetries() = runTest {
        val nano = FakeNano(replies = listOf(IllegalStateException("boom"), ModelReply.Answer("ok")))
        assertEquals(Answer("ok", Source.NANO, false), router(nano, null).route("x"))
        assertEquals(2, nano.calls)
    }

    @Test fun nanoUnavailableGoesToCloud() = runTest {
        val nano = FakeNano(status = NanoStatus.DOWNLOADING)
        val cloud = FakeCloud(Source.CLOUD_CLAUDE, ModelReply.Answer("c"))
        assertEquals(Answer("c", Source.CLOUD_CLAUDE, false), router(nano, cloud).route("x"))
        assertEquals(0, nano.calls)
    }

    @Test fun offlineCloudThrowsGivesFailure() = runTest {
        val nano = FakeNano(replies = listOf(inv, inv))
        val cloud = FakeCloud(Source.CLOUD_GEMINI, IOException("offline"))
        assertEquals(Failure("I couldn't do that."), router(nano, cloud).route("x"))
    }

    @Test fun progressReportsCloudSource() = runTest {
        val nano = FakeNano(replies = listOf(inv, inv))
        val cloud = FakeCloud(Source.CLOUD_GEMINI, ModelReply.Answer("c"))
        val seen = mutableListOf<Source>()
        router(nano, cloud).route("x") { seen += it }
        assertEquals(listOf(Source.NANO, Source.NANO, Source.CLOUD_GEMINI), seen)
    }

    @Test fun askCloudWithoutCloud() = runTest {
        assertEquals(Failure("No cloud AI is set up."), router(null, null).askCloud("x"))
    }

    @Test fun askCloudReturnsActionsAndCatchesErrors() = runTest {
        val call = ToolCall("web_search", mapOf("query" to "q"))
        val ok = FakeCloud(Source.CLOUD_CLAUDE, ModelReply.Calls(listOf(call)))
        assertEquals(Actions(listOf(call), Source.CLOUD_CLAUDE), router(null, ok).askCloud("x"))
        val bad = FakeCloud(Source.CLOUD_CLAUDE, IOException("x"))
        assertEquals(Failure("I couldn't do that."), router(null, bad).askCloud("x"))
    }

    @Test fun cloudTimeoutGivesFailure() = runTest {
        val cloud = FakeCloud(Source.CLOUD_CLAUDE, 16_000L)
        assertEquals(Failure("I couldn't do that."), router(null, cloud).askCloud("x"))
        assertEquals(1, cloud.calls)
    }

    @Test fun throwingNanoStatusFallsToCloud() = runTest {
        val nano = FakeNano(statusError = IllegalStateException("aicore"))
        val cloud = FakeCloud(Source.CLOUD_CLAUDE, ModelReply.Answer("c"))
        assertEquals(Answer("c", Source.CLOUD_CLAUDE, false), router(nano, cloud).route("x"))
        assertEquals(0, nano.calls)
        assertEquals(Failure("I couldn't do that."), router(nano, null).route("x"))
    }

    @Test fun throwingCloudProviderIsTreatedAsNoCloud() = runTest {
        val nano = FakeNano(replies = listOf(ModelReply.Answer("hi")))
        assertEquals(Answer("hi", Source.NANO, false), throwingCloudRouter(nano).route("x"))
        assertEquals(Failure("I couldn't do that."), throwingCloudRouter(null).route("x"))
        assertEquals(Failure("No cloud AI is set up."), throwingCloudRouter(null).askCloud("x"))
    }

    @Test fun linkageErrorFromBackendIsInvalid() = runTest {
        val nano = FakeNano(replies = listOf(NoClassDefFoundError("mlkit"), ModelReply.Answer("ok")))
        assertEquals(Answer("ok", Source.NANO, false), router(nano, null).route("x"))
    }

    @Test fun passesLastSixHistoryTurnsToNanoAndCloud() = runTest {
        val history = (1..10).map { ChatTurn(it % 2 == 1, "turn $it") }
        val nano = FakeNano(replies = listOf(inv, inv))
        val cloud = FakeCloud(Source.CLOUD_CLAUDE, ModelReply.Answer("ok"))
        router(nano, cloud).route("make it 10", history = history)
        assertEquals(history.takeLast(6), nano.seenHistories.first())
        assertEquals(history.takeLast(6), cloud.seenHistories.single())
    }

    @Test fun askCloudPassesLastSixHistoryTurns() = runTest {
        val history = (1..8).map { ChatTurn(it % 2 == 1, "turn $it") }
        val cloud = FakeCloud(Source.CLOUD_GEMINI, ModelReply.Answer("ok"))
        router(null, cloud).askCloud("make it 10", history = history)
        assertEquals(history.takeLast(6), cloud.seenHistories.single())
    }

    @Test fun bypassNanoRoutesDirectlyToTermuxAgyWithLongerTimeout() = runTest {
        val nano = FakeNano(replies = listOf(ModelReply.Answer("nano shouldn't run")))
        val termux = FakeCloud(Source.TERMUX_AGY, 20_000L)
        val r = CommandRouter(
            parser = parser,
            registry = registry,
            nano = nano,
            cloud = { termux },
            clock = { NOW },
            termuxTimeoutMs = 30_000,
            bypassNano = { true },
        )
        assertEquals(Answer("late", Source.TERMUX_AGY, false), r.route("find my resume"))
        assertEquals(0, nano.calls)
        assertEquals(1, termux.calls)
    }
}

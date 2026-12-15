package dev.draco.launcher.agent

import dev.draco.launcher.agent.acp.AcpEvent
import dev.draco.launcher.agent.acp.AcpTransport
import dev.draco.launcher.agent.acp.ContentBlock
import dev.draco.launcher.agent.mcp.McpToolResult
import dev.draco.launcher.agent.relay.AgentRelay
import dev.draco.launcher.agent.relay.RelayHealth
import dev.draco.launcher.settings.Brain
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentEngineTest {
    private val now = LocalDateTime.parse("2026-12-14T09:00")
    private val registry = ToolRegistry()
    private val localParser = LocalParser({ emptyList() }, registry)

    private class FakeTransport(
        var onSend: suspend (String) -> Unit = {},
    ) : AcpTransport {
        val incomingChannel = Channel<String>(Channel.UNLIMITED)
        val outgoingChannel = Channel<String>(Channel.UNLIMITED)
        var closed = false

        override val incoming: Flow<String> = incomingChannel.receiveAsFlow()

        override suspend fun send(line: String) {
            onSend(line)
            outgoingChannel.send(line)
        }

        override fun close() {
            closed = true
            incomingChannel.close()
        }

        suspend fun nextSentJson(): JsonObject =
            Json.parseToJsonElement(withTimeout(10_000) { outgoingChannel.receive() }).jsonObject

        suspend fun sendJson(json: String) {
            incomingChannel.send(json)
        }
    }

    private class FakeRelay(
        var probeHealth: RelayHealth = RelayHealth.READY,
        var connectHandler: suspend (String, Long) -> Result<AcpTransport>,
    ) : AgentRelay {
        val connects = AtomicInteger(0)
        val probes = AtomicInteger(0)
        val lost = AtomicInteger(0)

        override fun onConnectionLost() {
            lost.incrementAndGet()
        }

        override suspend fun probe(agent: String, timeoutMs: Long): RelayHealth {
            probes.incrementAndGet()
            return probeHealth
        }

        override suspend fun connect(agent: String, timeoutMs: Long): Result<AcpTransport> {
            connects.incrementAndGet()
            return connectHandler(agent, timeoutMs)
        }
    }

    /** Stands in for the phone brain: records turns, answers with [outcome] (or [events] when set). */
    private class FakeRouter(
        var outcome: AgentOutcome = AgentOutcome.Answer("on-device reply", Source.NANO, false),
        var events: List<TurnEvent>? = null,
        var failWith: Exception? = null,
    ) : PhoneTurns {
        val routeCalls = mutableListOf<Pair<String, List<ChatTurn>>>()

        override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> = flow {
            routeCalls += input to history
            failWith?.let { throw it }
            (events ?: listOf(TurnEvent.LocalOutcome(outcome), TurnEvent.Done)).forEach { emit(it) }
        }
    }

    private suspend fun handleHandshake(transport: FakeTransport, sessionId: String = "s1"): JsonObject {
        val initReq = transport.nextSentJson()
        assertEquals("initialize", initReq["method"]!!.jsonPrimitive.content)
        transport.sendJson("""{"jsonrpc":"2.0","id":${initReq["id"]},"result":{"protocolVersion":1,"agentInfo":{"name":"agy"}}}""")

        val newReq = transport.nextSentJson()
        assertEquals("session/new", newReq["method"]!!.jsonPrimitive.content)
        transport.sendJson("""{"jsonrpc":"2.0","id":${newReq["id"]},"result":{"sessionId":"$sessionId"}}""")
        return newReq
    }

    @Test fun localCommandNeverTouchesAgent() = runTest {
        val relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.failure(AssertionError("should not connect")) }
        val router = FakeRouter()
        val engine = AgentEngine(
            localParser = localParser,
            phoneBrain = router,
            relay = relay,
            relayToken = { "tok" },
            allowList = { emptySet() },
            rememberAllow = {},
            clock = { now },
            scope = backgroundScope,
        )

        val events = engine.run(1L, "timer 5 min", Brain.PHONE, emptyList()).toList()

        assertEquals(0, relay.connects.get())
        assertEquals(0, relay.probes.get())
        assertTrue(router.routeCalls.isEmpty())
        assertEquals(2, events.size)
        val local = events[0] as TurnEvent.LocalOutcome
        assertTrue(local.outcome is AgentOutcome.Actions)
        assertEquals(Source.LOCAL, (local.outcome as AgentOutcome.Actions).source)
        assertEquals(TurnEvent.Done, events[1])
    }

    @Test fun agyStreamsOverAcpWithBothMcpServers() = runTest {
        val transport = FakeTransport()
        val relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) }
        val router = FakeRouter()
        val engine = AgentEngine(
            localParser = localParser,
            phoneBrain = router,
            relay = relay,
            relayToken = { "secret-tok" },
            allowList = { emptySet() },
            rememberAllow = {},
            clock = { now },
            scope = backgroundScope,
        )

        val agentJob = launch {
            val newReq = handleHandshake(transport)
            val newParams = newReq["params"]!!.jsonObject
            assertEquals("/sdcard", newParams["cwd"]!!.jsonPrimitive.content)
            val servers = newParams["mcpServers"]!!.jsonArray
            assertEquals(2, servers.size)
            val phoneMcp = servers.first { it.jsonObject["name"]!!.jsonPrimitive.content == "draco-phone" }.jsonObject
            assertEquals("http", phoneMcp["type"]!!.jsonPrimitive.content)
            assertEquals("http://127.0.0.1:8767/mcp", phoneMcp["url"]!!.jsonPrimitive.content)
            val phoneAuth = phoneMcp["headers"]!!.jsonArray.single().jsonObject
            assertEquals("Authorization", phoneAuth["name"]!!.jsonPrimitive.content)
            assertEquals("Bearer secret-tok", phoneAuth["value"]!!.jsonPrimitive.content)

            val dracoMcp = servers.first { it.jsonObject["name"]!!.jsonPrimitive.content == "draco" }.jsonObject
            assertEquals("http", dracoMcp["type"]!!.jsonPrimitive.content)
            val dracoUrl = dracoMcp["url"]!!.jsonPrimitive.content
            assertTrue(dracoUrl, dracoUrl.startsWith("http://127.0.0.1:") && dracoUrl.endsWith("/mcp"))
            val dracoAuth = dracoMcp["headers"]!!.jsonArray.single().jsonObject
            assertEquals("Authorization", dracoAuth["name"]!!.jsonPrimitive.content)
            val dracoBearer = dracoAuth["value"]!!.jsonPrimitive.content
            assertTrue(dracoBearer.startsWith("Bearer "))
            assertNotEquals("Bearer secret-tok", dracoBearer)

            val promptReq = transport.nextSentJson()
            assertEquals("session/prompt", promptReq["method"]!!.jsonPrimitive.content)
            transport.sendJson(
                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Hello "}}}}""",
            )
            transport.sendJson(
                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"world"}}}}""",
            )
            transport.sendJson("""{"jsonrpc":"2.0","id":${promptReq["id"]},"result":{"stopReason":"end_turn"}}""")
        }

        val events = engine.run(1L, "find my resume", Brain.AGY, emptyList()).toList()
        agentJob.join()

        assertEquals(
            listOf(
                TurnEvent.Status("Starting agy…"),
                TurnEvent.TextDelta("Hello "),
                TurnEvent.TextDelta("world"),
                TurnEvent.Done,
            ),
            events,
        )
        assertTrue(router.routeCalls.isEmpty())
    }

    @Test fun phoneBrainAnswersAndNeverTouchesAgy() = runTest {
        val relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.failure(AssertionError("should not connect")) }
        val expected = AgentOutcome.Answer("On-device answer", Source.NANO, false)
        val router = FakeRouter(expected)
        val engine = AgentEngine(
            localParser = localParser,
            phoneBrain = router,
            relay = relay,
            relayToken = { "tok" },
            allowList = { emptySet() },
            rememberAllow = {},
            clock = { now },
            scope = backgroundScope,
        )
        val history = listOf(ChatTurn(true, "hi"), ChatTurn(false, "hello"))

        val events = engine.run(1L, "what is the capital of france", Brain.PHONE, history).toList()

        assertEquals(0, relay.connects.get())
        assertEquals(0, relay.probes.get())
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
        val engine = newEngine(FakeRelay(RelayHealth.DOWN) { _, _ -> Result.failure(AssertionError("no")) }, router)

        val events = engine.run(1L, "hello", Brain.PHONE, emptyList()).toList()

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
        val relay = FakeRelay(RelayHealth.DOWN) { _, _ -> Result.failure(AssertionError("no")) }
        val quiet = newEngine(relay, FakeRouter(events = listOf(TurnEvent.TextDelta("hi"))))
        assertEquals(listOf(TurnEvent.TextDelta("hi"), TurnEvent.Done), quiet.run(1L, "hello", Brain.PHONE, emptyList()).toList())

        val broken = newEngine(relay, FakeRouter(failWith = IllegalStateException("boom")))
        val last = broken.run(2L, "hello", Brain.PHONE, emptyList()).toList().single() as TurnEvent.Failed
        assertTrue(last.retryable)
    }

    @Test fun stopCancelsOnDeviceQwenGeneration() = runTest {
        val llm = dev.draco.launcher.brain.llm.FakeLlm(loadMs = 100)
        llm.script = { dev.draco.launcher.brain.llm.TokenScript(listOf("tok "), gapMs = 50, endless = true) }
        val slot = dev.draco.launcher.brain.llm.ModelSlot(
            modelFile = { java.io.File("/m.litertlm") },
            llm = llm,
            scope = backgroundScope,
            foreground = true,
            io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
        )
        val phone = dev.draco.launcher.brain.PhoneBrain(parser = localParser, slot = slot, clock = { now })
        val engine = AgentEngine(
            localParser = localParser,
            phoneBrain = phone,
            relay = FakeRelay(RelayHealth.DOWN) { _, _ -> Result.failure(AssertionError("no")) },
            relayToken = { "tok" },
            allowList = { emptySet() },
            rememberAllow = {},
            clock = { now },
            scope = backgroundScope,
        )
        val events = mutableListOf<TurnEvent>()
        val job = launch { engine.run(1L, "tell me a long story", Brain.PHONE, emptyList()).collect { events += it } }
        advanceTimeBy(400)
        runCurrent()
        assertTrue(events.any { it is TurnEvent.TextDelta })

        engine.cancel(1L)
        job.join()

        assertTrue(llm.lastScript!!.cancelled)
        assertEquals(listOf(TurnEvent.Status("Stopped"), TurnEvent.Done), events.takeLast(2))
        assertTrue(engine.activeTurns.value.isEmpty())
    }

    @Test fun explicitAgyWaitsAndStreams() = runTest {
        val transport = FakeTransport()
        val relay = FakeRelay(RelayHealth.DOWN) { _, timeoutMs ->
            assertEquals(20_000L, timeoutMs)
            delay(2_000L)
            Result.success(transport)
        }
        val engine = AgentEngine(
            localParser = localParser,
            phoneBrain = FakeRouter(),
            relay = relay,
            relayToken = { "tok" },
            allowList = { emptySet() },
            rememberAllow = {},
            clock = { now },
            scope = backgroundScope,
        )

        val events = mutableListOf<TurnEvent>()
        val collectJob = launch {
            engine.run(1L, "check battery", Brain.AGY, emptyList()).collect { events += it }
        }
        runCurrent()
        assertEquals(listOf(TurnEvent.Status("Starting agy…")), events)

        val agentJob = launch {
            handleHandshake(transport)
            val promptReq = transport.nextSentJson()
            transport.sendJson(
                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"85%"}}}}""",
            )
            transport.sendJson("""{"jsonrpc":"2.0","id":${promptReq["id"]},"result":{"stopReason":"end_turn"}}""")
        }

        advanceTimeBy(2_001L)
        runCurrent()
        collectJob.join()
        agentJob.join()

        assertEquals(
            listOf(
                TurnEvent.Status("Starting agy…"),
                TurnEvent.TextDelta("85%"),
                TurnEvent.Done,
            ),
            events,
        )
    }

    @Test fun autoAllowedPermissionAnsweredSilently() = runTest {
        val transport = FakeTransport()
        val relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) }
        val engine = AgentEngine(
            localParser = localParser,
            phoneBrain = FakeRouter(),
            relay = relay,
            relayToken = { "tok" },
            allowList = { setOf("prog:termux-battery-status") },
            rememberAllow = {},
            clock = { now },
            scope = backgroundScope,
        )

        val agentJob = launch {
            handleHandshake(transport)
            val promptReq = transport.nextSentJson()
            transport.sendJson(
                """{"jsonrpc":"2.0","id":77,"method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"name":"call_mcp_tool","args":{"ToolName":"phone_shell","Arguments":{"command":"termux-battery-status"}}},"options":[{"optionId":"allow_once","name":"Allow once","kind":"allow_once"},{"optionId":"reject_once","name":"Deny","kind":"reject_once"}]}}""",
            )
            val permReply = transport.nextSentJson()
            assertEquals("77", permReply["id"]!!.jsonPrimitive.content)
            val outcome = permReply["result"]!!.jsonObject["outcome"]!!.jsonObject
            assertEquals("selected", outcome["outcome"]!!.jsonPrimitive.content)
            assertEquals("allow_once", outcome["optionId"]!!.jsonPrimitive.content)

            transport.sendJson("""{"jsonrpc":"2.0","id":${promptReq["id"]},"result":{"stopReason":"end_turn"}}""")
        }

        val events = engine.run(1L, "battery level", Brain.AGY, emptyList()).toList()
        agentJob.join()

        assertFalse(events.any { it is TurnEvent.Permission })
        assertEquals(TurnEvent.Done, events.last())
    }

    @Test fun riskyPermissionSurfaced() = runTest {
        val transport = FakeTransport()
        val relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) }
        val remembered = mutableSetOf<String>()
        val engine = AgentEngine(
            localParser = localParser,
            phoneBrain = FakeRouter(),
            relay = relay,
            relayToken = { "tok" },
            allowList = { remembered },
            rememberAllow = { remembered += it },
            clock = { now },
            scope = backgroundScope,
        )

        val events = mutableListOf<TurnEvent>()
        val permDeferred = CompletableDeferred<TurnEvent.Permission>()
        val collectJob = launch {
            engine.run(1L, "delete temp", Brain.AGY, emptyList()).collect { ev ->
                events += ev
                if (ev is TurnEvent.Permission) permDeferred.complete(ev)
            }
        }

        val agentJob = launch {
            handleHandshake(transport)
            val promptReq = transport.nextSentJson()
            transport.sendJson(
                """{"jsonrpc":"2.0","id":88,"method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"name":"call_mcp_tool","args":{"ToolName":"phone_shell","Arguments":{"command":"rm -rf /sdcard/tmp"}}},"options":[{"optionId":"allow_once","name":"Allow once","kind":"allow_once"},{"optionId":"reject_once","name":"Deny","kind":"reject_once"}]}}""",
            )
            val permReply = transport.nextSentJson()
            assertEquals("88", permReply["id"]!!.jsonPrimitive.content)
            val outcome = permReply["result"]!!.jsonObject["outcome"]!!.jsonObject
            assertEquals("selected", outcome["outcome"]!!.jsonPrimitive.content)
            assertEquals("allow_once", outcome["optionId"]!!.jsonPrimitive.content)
            transport.sendJson("""{"jsonrpc":"2.0","id":${promptReq["id"]},"result":{"stopReason":"end_turn"}}""")
        }

        val permEvent = permDeferred.await()
        assertEquals(PolicyDecision.AlwaysAsk, permEvent.decision)
        engine.answerPermission(1L, permEvent.req, optionId = "allow_once", rememberKey = null)

        collectJob.join()
        agentJob.join()
        assertTrue(remembered.isEmpty())
    }

    @Test fun cancelSendsSessionCancelAndCancelsPendingPermission() = runTest {
        val transport = FakeTransport()
        val relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) }
        val engine = AgentEngine(
            localParser = localParser,
            phoneBrain = FakeRouter(),
            relay = relay,
            relayToken = { "tok" },
            allowList = { emptySet() },
            rememberAllow = {},
            clock = { now },
            scope = backgroundScope,
        )

        val permDeferred = CompletableDeferred<TurnEvent.Permission>()
        val events = mutableListOf<TurnEvent>()
        val collectJob = launch {
            engine.run(42L, "do stuff", Brain.AGY, emptyList()).collect { ev ->
                events += ev
                if (ev is TurnEvent.Permission) permDeferred.complete(ev)
            }
        }

        val agentJob = launch {
            handleHandshake(transport)
            transport.nextSentJson() // session/prompt
            transport.sendJson(
                """{"jsonrpc":"2.0","id":99,"method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"name":"call_mcp_tool","args":{"ToolName":"phone_shell","Arguments":{"command":"rm foo"}}},"options":[{"optionId":"allow_once","name":"Allow","kind":"allow_once"}]}}""",
            )
        }

        permDeferred.await()
        engine.cancel(42L)

        val sent1 = transport.nextSentJson()
        val sent2 = transport.nextSentJson()
        val sent = listOf(sent1, sent2)

        val permReply = sent.first { it["id"] != null }
        assertEquals("99", permReply["id"]!!.jsonPrimitive.content)
        assertEquals("cancelled", permReply["result"]!!.jsonObject["outcome"]!!.jsonObject["outcome"]!!.jsonPrimitive.content)

        val cancelNotif = sent.first { it["method"] != null }
        assertEquals("session/cancel", cancelNotif["method"]!!.jsonPrimitive.content)
        assertEquals("s1", cancelNotif["params"]!!.jsonObject["sessionId"]!!.jsonPrimitive.content)

        collectJob.join()
        agentJob.join()
        assertEquals(listOf(TurnEvent.Status("Stopped"), TurnEvent.Done), events.takeLast(2))
        assertTrue(engine.activeTurns.value.isEmpty())
    }

    @Test fun connectionLostMidTurnIsRetryableFailure() = runTest {
        val transport = FakeTransport()
        val relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) }
        val engine = AgentEngine(
            localParser = localParser,
            phoneBrain = FakeRouter(),
            relay = relay,
            relayToken = { "tok" },
            allowList = { emptySet() },
            rememberAllow = {},
            clock = { now },
            scope = backgroundScope,
        )

        val agentJob = launch {
            handleHandshake(transport)
            transport.nextSentJson() // session/prompt
            transport.sendJson(
                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"partial"}}}}""",
            )
            transport.close()
        }

        val events = engine.run(1L, "find my resume", Brain.AGY, emptyList()).toList()
        agentJob.join()

        assertEquals(
            listOf(
                TurnEvent.Status("Starting agy…"),
                TurnEvent.TextDelta("partial"),
                TurnEvent.Failed("agy stopped unexpectedly", retryable = true),
            ),
            events,
        )
    }

    @Test fun brainSwitchCarriesLastSixTurns() = runTest {
        val transport = FakeTransport()
        val relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) }
        val router = FakeRouter()
        val engine = AgentEngine(
            localParser = localParser,
            phoneBrain = router,
            relay = relay,
            relayToken = { "tok" },
            allowList = { emptySet() },
            rememberAllow = {},
            clock = { now },
            scope = backgroundScope,
        )

        // Turn 1 on PHONE sets previous brain to PHONE.
        engine.run(1L, "what is 2+2", Brain.PHONE, emptyList()).toList()

        val history = (1..8).map { i -> ChatTurn(fromUser = i % 2 == 1, text = "turn-$i") }

        val promptTexts = mutableListOf<String>()
        val agentJob = launch {
            handleHandshake(transport)
            val p1 = transport.nextSentJson()
            promptTexts += p1["params"]!!.jsonObject["prompt"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
            transport.sendJson("""{"jsonrpc":"2.0","id":${p1["id"]},"result":{"stopReason":"end_turn"}}""")

            // Second AGY turn reuses warm session and does not repeat history.
            val p2 = transport.nextSentJson()
            promptTexts += p2["params"]!!.jsonObject["prompt"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
            transport.sendJson("""{"jsonrpc":"2.0","id":${p2["id"]},"result":{"stopReason":"end_turn"}}""")
        }

        engine.run(2L, "follow up", Brain.AGY, history).toList()
        engine.run(3L, "another question", Brain.AGY, history + ChatTurn(true, "follow up")).toList()
        agentJob.join()

        val firstPrompt = promptTexts[0]
        assertTrue(firstPrompt.startsWith("Earlier in this chat:\n"))
        assertFalse(firstPrompt.contains("turn-1"))
        assertFalse(firstPrompt.contains("turn-2"))
        for (i in 3..8) {
            assertTrue("Expected turn-$i in $firstPrompt", firstPrompt.contains("turn-$i"))
        }
        assertTrue(firstPrompt.endsWith("follow up"))
        assertEquals("another question", promptTexts[1])
        assertEquals(1, relay.connects.get())
    }

    // ---- Fix round 1 ----

    private fun TestScope.newEngine(
        relay: FakeRelay,
        router: FakeRouter = FakeRouter(),
        remembered: MutableSet<String> = mutableSetOf(),
    ) = AgentEngine(
        localParser = localParser,
        phoneBrain = router,
        relay = relay,
        relayToken = { "tok" },
        allowList = { remembered.toSet() },
        rememberAllow = { remembered += it },
        clock = { now },
        scope = backgroundScope,
    )

    private suspend fun FakeTransport.sendChunk(text: String) = sendJson(
        """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"$text"}}}}""",
    )

    private suspend fun FakeTransport.finish(promptReq: JsonObject, stopReason: String = "end_turn") =
        sendJson("""{"jsonrpc":"2.0","id":${promptReq["id"]},"result":{"stopReason":"$stopReason"}}""")

    private fun JsonObject.method(): String? = this["method"]?.jsonPrimitive?.content

    private fun JsonObject.promptText(): String =
        this["params"]!!.jsonObject["prompt"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content

    @Test fun lateOutputFromCancelledTurnDoesNotLeakIntoNextTurn() = runTest {
        val transport = FakeTransport()
        val engine = newEngine(FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) })

        val firstChunk = CompletableDeferred<Unit>()
        val aJob = launch {
            engine.run(1L, "find my resume", Brain.AGY, emptyList()).collect {
                if (it is TurnEvent.TextDelta) firstChunk.complete(Unit)
            }
        }
        val agentJob = launch {
            handleHandshake(transport)
            val pA = transport.nextSentJson()
            transport.sendChunk("a-1")
            assertEquals("session/cancel", transport.nextSentJson().method())
            delay(100)
            transport.sendChunk("late-A")
            transport.finish(pA, "cancelled")
            val pB = transport.nextSentJson()
            assertEquals("session/prompt", pB.method())
            transport.sendChunk("b-1")
            transport.finish(pB)
        }

        firstChunk.await()
        engine.cancel(1L)
        val bEvents = engine.run(2L, "another question", Brain.AGY, emptyList()).toList()
        aJob.join()
        agentJob.join()

        assertEquals(listOf(TurnEvent.TextDelta("b-1"), TurnEvent.Done), bEvents)
    }

    @Test fun cancelRightAfterFinishedEmitsSingleDone() = runTest {
        val transport = FakeTransport()
        val engine = newEngine(FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) })
        val agentJob = launch {
            handleHandshake(transport)
            val p = transport.nextSentJson()
            transport.sendChunk("x")
            transport.finish(p)
        }

        val events = mutableListOf<TurnEvent>()
        engine.run(1L, "find my resume", Brain.AGY, emptyList()).buffer(0).collect {
            events += it
            if (it == TurnEvent.Done) engine.cancel(1L)
        }
        agentJob.join()

        assertEquals(1, events.count { it == TurnEvent.Done })
        assertFalse(events.contains(TurnEvent.Status("Stopped")))
    }

    @Test fun explicitAgyWaitsAtMost20sForConnectAndSetup() = runTest {
        val transport = FakeTransport() // never answers initialize
        val engine = newEngine(
            FakeRelay(RelayHealth.DOWN) { _, _ ->
                delay(15_000L)
                Result.success(transport)
            },
        )

        val events = engine.run(1L, "find my resume", Brain.AGY, emptyList()).toList()

        assertTrue("took ${currentTime} ms", currentTime <= 20_000L)
        val last = events.last() as TurnEvent.Failed
        assertTrue(last.retryable)
        assertTrue(transport.closed)
    }

    @Test fun cancelWhileConnectingStopsQuickly() = runTest {
        val engine = newEngine(
            FakeRelay(RelayHealth.DOWN) { _, _ ->
                delay(5_000L)
                Result.success(FakeTransport())
            },
        )
        val events = mutableListOf<TurnEvent>()
        val collectJob = launch { engine.run(1L, "find my resume", Brain.AGY, emptyList()).collect { events += it } }
        advanceTimeBy(1_000L)
        engine.cancel(1L)
        collectJob.join()

        assertTrue("took ${currentTime} ms", currentTime < 5_000L)
        assertEquals(
            listOf(TurnEvent.Status("Starting agy…"), TurnEvent.Status("Stopped"), TurnEvent.Done),
            events,
        )
        assertTrue(engine.activeTurns.value.isEmpty())
    }

    @Test fun allowWithRememberKeyAddsToAllowList() = runTest {
        val transport = FakeTransport()
        val remembered = mutableSetOf<String>()
        val engine = newEngine(FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) }, remembered = remembered)

        val permDeferred = CompletableDeferred<TurnEvent.Permission>()
        val collectJob = launch {
            engine.run(1L, "find my resume", Brain.AGY, emptyList()).collect {
                if (it is TurnEvent.Permission) permDeferred.complete(it)
            }
        }
        val agentJob = launch {
            handleHandshake(transport)
            val p = transport.nextSentJson()
            transport.sendJson(
                """{"jsonrpc":"2.0","id":55,"method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"name":"call_mcp_tool","args":{"ToolName":"phone_shell","Arguments":{"command":"termux-battery-status"}}},"options":[{"optionId":"allow_once","name":"Allow once","kind":"allow_once"},{"optionId":"reject_once","name":"Deny","kind":"reject_once"}]}}""",
            )
            val reply = transport.nextSentJson()
            assertEquals("55", reply["id"]!!.jsonPrimitive.content)
            assertEquals(
                "allow_once",
                reply["result"]!!.jsonObject["outcome"]!!.jsonObject["optionId"]!!.jsonPrimitive.content,
            )
            transport.finish(p)
        }

        val perm = permDeferred.await()
        assertEquals(PolicyDecision.Ask("prog:termux-battery-status"), perm.decision)
        engine.answerPermission(1L, perm.req, optionId = "allow_once", rememberKey = "prog:termux-battery-status")
        collectJob.join()
        agentJob.join()

        assertEquals(setOf("prog:termux-battery-status"), remembered)
    }

    @Test fun pipelineAlwaysRemembersEveryProgram() = runTest {
        val transport = FakeTransport()
        val remembered = mutableSetOf<String>()
        val engine = newEngine(FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) }, remembered = remembered)

        val permDeferred = CompletableDeferred<TurnEvent.Permission>()
        val collectJob = launch {
            engine.run(1L, "find pdfs", Brain.AGY, emptyList()).collect {
                if (it is TurnEvent.Permission) permDeferred.complete(it)
            }
        }
        val agentJob = launch {
            handleHandshake(transport)
            val p = transport.nextSentJson()
            transport.sendJson(
                """{"jsonrpc":"2.0","id":56,"method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"name":"run_command","kind":"execute","args":{"CommandLine":"ls /sdcard/Download | grep pdf | head"}},"options":[{"optionId":"allow_once","name":"Allow once","kind":"allow_once"},{"optionId":"reject_once","name":"Deny","kind":"reject_once"}]}}""",
            )
            transport.nextSentJson()
            transport.finish(p)
        }

        val perm = permDeferred.await()
        assertEquals(PolicyDecision.Ask("prog:ls prog:grep prog:head"), perm.decision)
        engine.answerPermission(1L, perm.req, optionId = "allow_once", rememberKey = "prog:ls prog:grep prog:head")
        collectJob.join()
        agentJob.join()

        assertEquals(setOf("prog:ls", "prog:grep", "prog:head"), remembered)
    }

    @Test fun agyReusesItsWarmSessionAndNeverProbes() = runTest {
        val transport = FakeTransport()
        val relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) }
        val engine = newEngine(relay)
        val agentJob = launch {
            handleHandshake(transport)
            transport.finish(transport.nextSentJson())
            transport.finish(transport.nextSentJson())
        }

        engine.run(1L, "find my resume", Brain.AGY, emptyList()).toList()
        engine.run(2L, "and my cv", Brain.AGY, emptyList()).toList()
        agentJob.join()

        assertEquals(0, relay.probes.get())
        assertEquals(1, relay.connects.get())
    }

    @Test fun collectorCancellationSendsSessionCancel() = runTest {
        val transport = FakeTransport()
        val engine = newEngine(FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) })
        val firstChunk = CompletableDeferred<Unit>()
        val collectJob = launch {
            engine.run(1L, "find my resume", Brain.AGY, emptyList()).collect {
                if (it is TurnEvent.TextDelta) firstChunk.complete(Unit)
            }
        }
        handleHandshakeAsync(transport)
        firstChunk.await()
        collectJob.cancel()
        collectJob.join()

        val cancelMsg = transport.nextSentJson()
        assertEquals("session/cancel", cancelMsg.method())
        assertEquals("s1", cancelMsg["params"]!!.jsonObject["sessionId"]!!.jsonPrimitive.content)
        assertTrue(engine.activeTurns.value.isEmpty())
    }

    private fun TestScope.handleHandshakeAsync(transport: FakeTransport) = launch {
        handleHandshake(transport)
        transport.nextSentJson() // session/prompt
        transport.sendChunk("partial")
    }

    @Test fun switchOnlyCarriesContextOnWarmSession() = runTest {
        val transport = FakeTransport()
        val relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) }
        val engine = newEngine(relay)
        val promptTexts = mutableListOf<String>()
        val agentJob = launch {
            handleHandshake(transport)
            repeat(2) {
                val p = transport.nextSentJson()
                promptTexts += p.promptText()
                transport.finish(p)
            }
        }

        engine.run(1L, "first", Brain.AGY, emptyList()).toList()
        engine.run(2L, "what is 2+2", Brain.PHONE, emptyList()).toList()
        val history = (1..8).map { i -> ChatTurn(fromUser = i % 2 == 1, text = "turn-$i") }
        engine.run(3L, "back to agy", Brain.AGY, history).toList()
        yield()
        agentJob.join()

        assertEquals("first", promptTexts[0])
        val carried = promptTexts[1]
        assertTrue(carried.startsWith("Earlier in this chat:\n"))
        assertFalse(carried.contains("turn-2"))
        assertTrue(carried.contains("turn-3") && carried.contains("turn-8"))
        assertTrue(carried.endsWith("back to agy"))
        assertEquals(1, relay.connects.get())
    }

    // ---- Task 6 fix round 1: reset agent connection ----

    @Test fun resetSessionsDropsWarmSessionSoNextTurnReconnects() = runTest {
        val t1 = FakeTransport()
        val t2 = FakeTransport()
        val transports = ArrayDeque(listOf(t1, t2))
        val relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transports.removeFirst()) }
        val engine = newEngine(relay)

        val agent1 = launch {
            handleHandshake(t1)
            t1.finish(t1.nextSentJson())
        }
        engine.run(1L, "hello agy", Brain.AGY, emptyList()).toList()
        agent1.join()
        assertEquals(1, relay.connects.get())

        engine.resetSessions()
        assertTrue(t1.closed)

        val agent2 = launch {
            handleHandshake(t2)
            t2.finish(t2.nextSentJson())
        }
        engine.run(2L, "hello again", Brain.AGY, emptyList()).toList()
        agent2.join()
        assertEquals(2, relay.connects.get())
    }

    // ---- Final review fixes ----

    @Test fun busyWhileTurnRunsAndWhileSessionIsWarm() = runTest {
        val transport = FakeTransport()
        val engine = newEngine(FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) })
        assertFalse(engine.isBusy)
        val prompted = CompletableDeferred<JsonObject>()
        val agentJob = launch {
            handleHandshake(transport)
            prompted.complete(transport.nextSentJson())
        }
        val turn = launch { engine.run(1L, "find my resume", Brain.AGY, emptyList()).toList() }
        val promptReq = prompted.await()
        assertTrue(engine.isBusy)
        transport.finish(promptReq)
        turn.join()
        agentJob.join()
        // Turn over, but the warm session is still live.
        assertTrue(engine.activeTurns.value.isEmpty())
        assertTrue(engine.isBusy)
        engine.resetSessions()
        assertFalse(engine.isBusy)
    }

    @Test fun lostConnectionTellsRelay() = runTest {
        val transport = FakeTransport()
        val relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) }
        val engine = newEngine(relay)
        val agentJob = launch {
            handleHandshake(transport)
            transport.nextSentJson() // session/prompt
            transport.close()
        }
        val events = engine.run(1L, "find my resume", Brain.AGY, emptyList()).toList()
        agentJob.join()
        assertEquals(TurnEvent.Failed("agy stopped unexpectedly", retryable = true), events.last())
        assertEquals(1, relay.lost.get())
    }

    @Test fun silentAgentTimesOutAfterTenMinutes() = runTest {
        val transport = FakeTransport()
        val engine = newEngine(FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) })
        val events = mutableListOf<TurnEvent>()
        val turn = launch { engine.run(1L, "find my resume", Brain.AGY, emptyList()).toList(events) }
        handleHandshake(transport)
        transport.nextSentJson() // session/prompt
        runCurrent()
        val start = currentTime

        advanceTimeBy(9 * 60_000L)
        transport.sendChunk("still here")
        runCurrent()
        // An event resets the idle clock: 9 more minutes is not enough.
        advanceTimeBy(9 * 60_000L)
        runCurrent()
        assertFalse(events.any { it is TurnEvent.Failed })

        advanceTimeBy(60_001L)
        runCurrent()
        turn.join()
        assertEquals(TurnEvent.Failed("agy didn't respond", retryable = true), events.last())
        assertTrue(currentTime - start <= 19 * 60_000L + 1_000L)
        assertEquals("session/cancel", transport.nextSentJson().method())
        assertTrue(engine.activeTurns.value.isEmpty())
    }

    @Test fun pendingPermissionDoesNotTimeOutAndRaisesAwaitingApproval() = runTest {
        val transport = FakeTransport()
        val engine = newEngine(FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) })
        val events = mutableListOf<TurnEvent>()
        val perm = CompletableDeferred<TurnEvent.Permission>()
        val turn = launch {
            engine.run(1L, "delete temp", Brain.AGY, emptyList()).collect {
                events += it
                if (it is TurnEvent.Permission) perm.complete(it)
            }
        }
        handleHandshake(transport)
        val promptReq = transport.nextSentJson()
        assertFalse(engine.awaitingApproval.value)
        transport.sendJson(
            """{"jsonrpc":"2.0","id":88,"method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"name":"call_mcp_tool","args":{"ToolName":"phone_shell","Arguments":{"command":"rm -rf /sdcard/tmp"}}},"options":[{"optionId":"allow_once","name":"Allow once","kind":"allow_once"},{"optionId":"reject_once","name":"Deny","kind":"reject_once"}]}}""",
        )
        val ev = perm.await()
        assertTrue(engine.awaitingApproval.value)
        advanceTimeBy(30 * 60_000L)
        runCurrent()
        assertFalse(events.any { it is TurnEvent.Failed })

        engine.answerPermission(1L, ev.req, optionId = "reject_once", rememberKey = null)
        assertFalse(engine.awaitingApproval.value)
        transport.nextSentJson() // permission reply
        transport.finish(promptReq)
        turn.join()
        assertEquals(TurnEvent.Done, events.last())
    }

    private fun JsonObject.dracoMcpEndpoint(): Pair<String, String> {
        val draco = this["params"]!!.jsonObject["mcpServers"]!!.jsonArray
            .first { it.jsonObject["name"]!!.jsonPrimitive.content == "draco" }
            .jsonObject
        val url = draco["url"]!!.jsonPrimitive.content
        val token = draco["headers"]!!.jsonArray.single().jsonObject["value"]!!.jsonPrimitive.content
            .removePrefix("Bearer ")
        return url to token
    }

    private fun postMcp(url: String, token: String, body: String): Pair<Int, String> {
        val client = OkHttpClient()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(req).execute().use { resp ->
            return resp.code to (resp.body?.string() ?: "")
        }
    }

    @Test fun dracoMcpToolCallEmitsToolRequestAndReturnsReplyToAgent() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = FakeTransport()
            val engine = AgentEngine(
                localParser = localParser,
                phoneBrain = FakeRouter(),
                relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) },
                relayToken = { "tok" },
                allowList = { emptySet() },
                rememberAllow = {},
                clock = { now },
                scope = scope,
            )
            val reqDeferred = CompletableDeferred<TurnEvent.ToolRequest>()
            val events = mutableListOf<TurnEvent>()
            val turn = launch(Dispatchers.Default) {
                engine.run(1L, "set a 1 min timer via agent", Brain.AGY, emptyList()).collect { ev ->
                    events += ev
                    if (ev is TurnEvent.ToolRequest) reqDeferred.complete(ev)
                }
            }

            val newReq = handleHandshake(transport)
            val (mcpUrl, mcpToken) = newReq.dracoMcpEndpoint()
            val promptReq = transport.nextSentJson()

            val httpCall = async(Dispatchers.IO) {
                postMcp(
                    mcpUrl,
                    mcpToken,
                    """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"set_timer","arguments":{"seconds":60}}}""",
                )
            }

            val toolReq = withTimeout(5_000) { reqDeferred.await() }
            assertEquals(1L, toolReq.turnId)
            assertEquals(ToolCall("set_timer", mapOf("seconds" to "60")), toolReq.call)
            assertFalse(engine.awaitingApproval.value)
            toolReq.reply.complete(McpToolResult("Timer set for 1 min", isError = false))

            val (code, respBody) = withTimeout(5_000) { httpCall.await() }
            assertEquals(200, code)
            val result = Json.parseToJsonElement(respBody).jsonObject["result"]!!.jsonObject
            assertFalse(result["isError"]!!.jsonPrimitive.boolean)
            assertEquals("Timer set for 1 min", result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
            assertFalse(engine.awaitingApproval.value)

            transport.finish(promptReq)
            turn.join()
            assertEquals(TurnEvent.Done, events.last())
        } finally {
            scope.cancel()
        }
    }

    @Test fun cancelTurnCompletesPendingMcpToolRequestAsUserCancelled() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = FakeTransport()
            val engine = AgentEngine(
                localParser = localParser,
                phoneBrain = FakeRouter(),
                relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) },
                relayToken = { "tok" },
                allowList = { emptySet() },
                rememberAllow = {},
                clock = { now },
                scope = scope,
            )
            val reqDeferred = CompletableDeferred<TurnEvent.ToolRequest>()
            val turn = launch(Dispatchers.Default) {
                engine.run(1L, "text mom", Brain.AGY, emptyList()).collect { ev ->
                    if (ev is TurnEvent.ToolRequest) reqDeferred.complete(ev)
                }
            }

            val newReq = handleHandshake(transport)
            val (mcpUrl, mcpToken) = newReq.dracoMcpEndpoint()
            val promptReq = transport.nextSentJson()

            val httpCall = async(Dispatchers.IO) {
                postMcp(
                    mcpUrl,
                    mcpToken,
                    """{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"message","arguments":{"who":"Mom","text":"hi"}}}""",
                )
            }

            val toolReq = withTimeout(5_000) { reqDeferred.await() }
            engine.cancel(1L)

            val reply = withTimeout(5_000) { toolReq.reply.await() }
            assertTrue(reply.isError)
            assertEquals("User cancelled", reply.text)

            val (code, respBody) = withTimeout(5_000) { httpCall.await() }
            assertEquals(200, code)
            val result = Json.parseToJsonElement(respBody).jsonObject["result"]!!.jsonObject
            assertTrue(result["isError"]!!.jsonPrimitive.boolean)
            assertEquals("User cancelled", result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)

            assertEquals("session/cancel", transport.nextSentJson().method())
            transport.finish(promptReq, "cancelled")
            turn.join()
        } finally {
            scope.cancel()
        }
    }

    @Test fun sessionDropStopsDracoMcpServerAndCompletesPendingToolRequest() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = FakeTransport()
            val engine = AgentEngine(
                localParser = localParser,
                phoneBrain = FakeRouter(),
                relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) },
                relayToken = { "tok" },
                allowList = { emptySet() },
                rememberAllow = {},
                clock = { now },
                scope = scope,
            )
            val reqDeferred = CompletableDeferred<TurnEvent.ToolRequest>()
            val turn = launch(Dispatchers.Default) {
                engine.run(1L, "text mom", Brain.AGY, emptyList()).collect { ev ->
                    if (ev is TurnEvent.ToolRequest) reqDeferred.complete(ev)
                }
            }

            val newReq = handleHandshake(transport)
            val (mcpUrl, mcpToken) = newReq.dracoMcpEndpoint()
            transport.nextSentJson() // session/prompt

            val httpCall = async(Dispatchers.IO) {
                runCatching {
                    postMcp(
                        mcpUrl,
                        mcpToken,
                        """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"message","arguments":{"who":"Mom","text":"hi"}}}""",
                    )
                }
            }

            val toolReq = withTimeout(5_000) { reqDeferred.await() }
            transport.close()
            turn.join()

            val reply = withTimeout(5_000) { toolReq.reply.await() }
            assertTrue(reply.isError)
            assertEquals("User cancelled", reply.text)
            withTimeout(5_000) { httpCall.await() }

            val uri = URI(mcpUrl)
            try {
                Socket().use { sock -> sock.connect(InetSocketAddress(uri.host, uri.port), 500) }
                fail("Expected ConnectException after session drop")
            } catch (_: ConnectException) {
                // Expected
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun resetSessionsStopsDracoMcpServer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = FakeTransport()
            val engine = AgentEngine(
                localParser = localParser,
                phoneBrain = FakeRouter(),
                relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) },
                relayToken = { "tok" },
                allowList = { emptySet() },
                rememberAllow = {},
                clock = { now },
                scope = scope,
            )
            var mcpEndpoint = "" to ""
            val agentJob = launch(Dispatchers.Default) {
                val newReq = handleHandshake(transport)
                mcpEndpoint = newReq.dracoMcpEndpoint()
                transport.finish(transport.nextSentJson())
            }
            engine.run(1L, "hello agy", Brain.AGY, emptyList()).toList()
            agentJob.join()
            val (mcpUrl, mcpToken) = mcpEndpoint
            assertTrue(mcpUrl.isNotEmpty())

            val (listCode, _) = withTimeout(5_000) {
                async(Dispatchers.IO) {
                    postMcp(mcpUrl, mcpToken, """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
                }.await()
            }
            assertEquals(200, listCode)

            engine.resetSessions()
            val uri = URI(mcpUrl)
            try {
                Socket().use { sock -> sock.connect(InetSocketAddress(uri.host, uri.port), 500) }
                fail("Expected ConnectException after resetSessions()")
            } catch (_: ConnectException) {
                // Expected
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun racingMcpToolCallDuringIdleTimeoutIsRejectedWithoutRegistering() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val mcpEndpoint = CompletableDeferred<Pair<String, String>>()
            val raceDone = CompletableDeferred<Pair<Int, String>>()
            val transport = FakeTransport()
            transport.onSend = { line ->
                if (Json.parseToJsonElement(line).jsonObject.method() == "session/cancel") {
                    val (mcpUrl, mcpToken) = mcpEndpoint.await()
                    val result = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        postMcp(
                            mcpUrl,
                            mcpToken,
                            """{"jsonrpc":"2.0","id":99,"method":"tools/call","params":{"name":"message","arguments":{"who":"Mom","text":"hi"}}}""",
                        )
                    }
                    raceDone.complete(result)
                }
            }
            val engine = AgentEngine(
                localParser = localParser,
                phoneBrain = FakeRouter(),
                relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) },
                relayToken = { "tok" },
                allowList = { emptySet() },
                rememberAllow = {},
                clock = { now },
                scope = scope,
                idleTimeoutMs = 150L,
            )
            val events = mutableListOf<TurnEvent>()
            val turn = launch(Dispatchers.Default) {
                engine.run(1L, "text mom", Brain.AGY, emptyList()).collect { events += it }
            }

            val newReq = handleHandshake(transport)
            mcpEndpoint.complete(newReq.dracoMcpEndpoint())
            transport.nextSentJson() // session/prompt

            val (code, respBody) = withTimeout(5_000) { raceDone.await() }
            assertEquals(200, code)
            val result = Json.parseToJsonElement(respBody).jsonObject["result"]!!.jsonObject
            assertTrue(result["isError"]!!.jsonPrimitive.boolean)
            assertEquals("User cancelled", result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)

            turn.join()
            assertTrue(events.none { it is TurnEvent.ToolRequest })
            assertEquals(TurnEvent.Failed("agy didn't respond", retryable = true), events.last())
        } finally {
            scope.cancel()
        }
    }

    @Test fun lateMcpToolCallWhileNextTurnAwaitsPreviousTurnIsRejected() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = FakeTransport()
            val engine = AgentEngine(
                localParser = localParser,
                phoneBrain = FakeRouter(),
                relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) },
                relayToken = { "tok" },
                allowList = { emptySet() },
                rememberAllow = {},
                clock = { now },
                scope = scope,
            )
            val eventsA = mutableListOf<TurnEvent>()
            val turnA = launch(Dispatchers.Default) {
                engine.run(1L, "text mom", Brain.AGY, emptyList()).collect { eventsA += it }
            }
            val newReq = handleHandshake(transport)
            val (mcpUrl, mcpToken) = newReq.dracoMcpEndpoint()
            val promptA = transport.nextSentJson()

            engine.cancel(1L)
            assertEquals("session/cancel", transport.nextSentJson().method())

            val eventsB = mutableListOf<TurnEvent>()
            val turnB = launch(Dispatchers.Default) {
                engine.run(2L, "second turn", Brain.AGY, emptyList()).collect { eventsB += it }
            }
            // Wait until turn B is registered and parked inside awaitPreviousTurn.
            withTimeout(5_000) {
                while (2L !in engine.activeTurns.value) kotlinx.coroutines.delay(5)
                kotlinx.coroutines.delay(40)
            }

            val (code, respBody) = withTimeout(5_000) {
                async(Dispatchers.IO) {
                    postMcp(
                        mcpUrl,
                        mcpToken,
                        """{"jsonrpc":"2.0","id":77,"method":"tools/call","params":{"name":"message","arguments":{"who":"Mom","text":"hi"}}}""",
                    )
                }.await()
            }
            assertEquals(200, code)
            val result = Json.parseToJsonElement(respBody).jsonObject["result"]!!.jsonObject
            assertTrue(result["isError"]!!.jsonPrimitive.boolean)
            assertEquals("User cancelled", result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
            assertTrue(eventsB.none { it is TurnEvent.ToolRequest })

            transport.finish(promptA, "cancelled")
            turnA.join()
            val promptB = transport.nextSentJson()
            transport.finish(promptB)
            turnB.join()
            assertTrue(eventsB.none { it is TurnEvent.ToolRequest })
            assertEquals(TurnEvent.Done, eventsB.last())
        } finally {
            scope.cancel()
        }
    }

    @Test fun mcpToolCallTimesOutAfterApprovalBudget() = runBlocking {
        assertEquals(25_000L, AgentEngine.TOOL_APPROVAL_TIMEOUT_MS)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = FakeTransport()
            val engine = AgentEngine(
                localParser = localParser,
                phoneBrain = FakeRouter(),
                relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) },
                relayToken = { "tok" },
                allowList = { emptySet() },
                rememberAllow = {},
                clock = { now },
                scope = scope,
                toolApprovalTimeoutMs = 150L,
            )
            val reqDeferred = CompletableDeferred<TurnEvent.ToolRequest>()
            val turn = launch(Dispatchers.Default) {
                engine.run(1L, "text mom", Brain.AGY, emptyList()).collect { ev ->
                    if (ev is TurnEvent.ToolRequest) reqDeferred.complete(ev)
                }
            }
            val newReq = handleHandshake(transport)
            val (mcpUrl, mcpToken) = newReq.dracoMcpEndpoint()
            val promptReq = transport.nextSentJson()

            val httpCall = async(Dispatchers.IO) {
                postMcp(
                    mcpUrl,
                    mcpToken,
                    """{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"message","arguments":{"who":"Mom","text":"hi"}}}""",
                )
            }
            val toolReq = withTimeout(5_000) { reqDeferred.await() }
            val (code, respBody) = withTimeout(5_000) { httpCall.await() }
            assertEquals(200, code)
            val result = Json.parseToJsonElement(respBody).jsonObject["result"]!!.jsonObject
            assertTrue(result["isError"]!!.jsonPrimitive.boolean)
            assertEquals(
                "Timed out waiting for the user",
                result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content,
            )
            assertTrue(toolReq.reply.isCompleted)
            assertEquals(McpToolResult("Timed out waiting for the user", isError = true), toolReq.reply.await())
            assertFalse(engine.awaitingApproval.value)

            transport.finish(promptReq)
            turn.join()
        } finally {
            scope.cancel()
        }
    }

    @Test fun awaitingApprovalCountsOnlyVisibleToolCardsAndPermissions() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = FakeTransport()
            val engine = AgentEngine(
                localParser = localParser,
                phoneBrain = FakeRouter(),
                relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) },
                relayToken = { "tok" },
                allowList = { emptySet() },
                rememberAllow = {},
                clock = { now },
                scope = scope,
            )
            val reqDeferred = CompletableDeferred<TurnEvent.ToolRequest>()
            val turn = launch(Dispatchers.Default) {
                engine.run(1L, "check", Brain.AGY, emptyList()).collect { ev ->
                    if (ev is TurnEvent.ToolRequest) reqDeferred.complete(ev)
                }
            }
            val newReq = handleHandshake(transport)
            val (mcpUrl, mcpToken) = newReq.dracoMcpEndpoint()
            val promptReq = transport.nextSentJson()

            val httpCall = async(Dispatchers.IO) {
                postMcp(
                    mcpUrl,
                    mcpToken,
                    """{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"message","arguments":{"who":"Mom","text":"hi"}}}""",
                )
            }
            val toolReq = withTimeout(5_000) { reqDeferred.await() }
            // Safe or not-yet-surfaced tool does not raise awaitingApproval.
            assertFalse(engine.awaitingApproval.value)

            engine.setToolAwaitingApproval(1L, true)
            assertTrue(engine.awaitingApproval.value)

            // User tapped confirm -> card dismissed while execution still running.
            engine.setToolAwaitingApproval(1L, false)
            assertFalse(engine.awaitingApproval.value)

            // Re-arm and complete reply concurrently -> never stuck true.
            engine.setToolAwaitingApproval(1L, true)
            assertTrue(engine.awaitingApproval.value)
            toolReq.reply.complete(McpToolResult("Sent", isError = false))
            withTimeout(5_000) { httpCall.await() }
            assertFalse(engine.awaitingApproval.value)

            transport.finish(promptReq)
            turn.join()
        } finally {
            scope.cancel()
        }
    }

    @Test fun singleChunkAcpDebugLogIsRedacted() = runTest {
        val engine = AgentEngine(
            localParser = localParser,
            phoneBrain = FakeRouter(),
            relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.failure(AssertionError("should not connect")) },
            relayToken = { "tok" },
            allowList = { emptySet() },
            rememberAllow = {},
            clock = { now },
            scope = backgroundScope,
        )
        val emitted = mutableListOf<Pair<String, String>>()

        engine.logChunked(
            log = { tag, msg -> emitted += tag to msg },
            msg = """{"Authorization":"Bearer abc123"}""",
        )

        assertEquals(1, emitted.size)
        assertEquals(AgentEngine.ACP_LOG_TAG, emitted[0].first)
        assertFalse("Secret leaked in single-chunk ACP log: ${emitted[0].second}", emitted[0].second.contains("abc123"))
        assertEquals("""{"Authorization":"[REDACTED]"}""", emitted[0].second)
    }
}

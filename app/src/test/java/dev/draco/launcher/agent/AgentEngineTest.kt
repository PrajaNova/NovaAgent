package dev.draco.launcher.agent

import dev.draco.launcher.agent.acp.AcpEvent
import dev.draco.launcher.agent.acp.AcpTransport
import dev.draco.launcher.agent.acp.ContentBlock
import dev.draco.launcher.agent.relay.AgentRelay
import dev.draco.launcher.agent.relay.RelayHealth
import dev.draco.launcher.settings.Brain
import java.io.IOException
import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentEngineTest {
    private val now = LocalDateTime.parse("2026-12-14T09:00")
    private val registry = ToolRegistry()
    private val localParser = LocalParser({ emptyList() }, registry)

    private class FakeTransport : AcpTransport {
        val incomingChannel = Channel<String>(Channel.UNLIMITED)
        val outgoingChannel = Channel<String>(Channel.UNLIMITED)
        var closed = false

        override val incoming: Flow<String> = incomingChannel.receiveAsFlow()

        override suspend fun send(line: String) {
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

        override suspend fun probe(agent: String, timeoutMs: Long): RelayHealth {
            probes.incrementAndGet()
            return probeHealth
        }

        override suspend fun connect(agent: String, timeoutMs: Long): Result<AcpTransport> {
            connects.incrementAndGet()
            return connectHandler(agent, timeoutMs)
        }
    }

    private class FakeRouter(
        var outcome: AgentOutcome = AgentOutcome.Answer("on-device reply", Source.NANO, false),
    ) : AgentRouter {
        val routeCalls = mutableListOf<Pair<String, List<ChatTurn>>>()

        override suspend fun route(
            input: String,
            history: List<ChatTurn>,
            onProgress: (Source) -> Unit,
        ): AgentOutcome {
            routeCalls += input to history
            return outcome
        }

        override suspend fun askCloud(
            input: String,
            history: List<ChatTurn>,
            onProgress: (Source) -> Unit,
        ): AgentOutcome = outcome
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
            commandRouter = router,
            relay = relay,
            relayToken = { "tok" },
            allowList = { emptySet() },
            rememberAllow = {},
            clock = { now },
            scope = backgroundScope,
        )

        val events = engine.run(1L, "timer 5 min", Brain.AUTO, emptyList()).toList()

        assertEquals(0, relay.connects.get())
        assertEquals(0, relay.probes.get())
        assertTrue(router.routeCalls.isEmpty())
        assertEquals(2, events.size)
        val local = events[0] as TurnEvent.LocalOutcome
        assertTrue(local.outcome is AgentOutcome.Actions)
        assertEquals(Source.LOCAL, (local.outcome as AgentOutcome.Actions).source)
        assertEquals(TurnEvent.Done, events[1])
    }

    @Test fun autoUsesAgyWhenReady() = runTest {
        val transport = FakeTransport()
        val relay = FakeRelay(RelayHealth.READY) { _, _ -> Result.success(transport) }
        val router = FakeRouter()
        val engine = AgentEngine(
            localParser = localParser,
            commandRouter = router,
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
            val mcp = newParams["mcpServers"]!!.jsonArray.single().jsonObject
            assertEquals("http", mcp["type"]!!.jsonPrimitive.content)
            assertEquals("http://127.0.0.1:8767/mcp", mcp["url"]!!.jsonPrimitive.content)
            val auth = mcp["headers"]!!.jsonArray.single().jsonObject
            assertEquals("Authorization", auth["name"]!!.jsonPrimitive.content)
            assertEquals("Bearer secret-tok", auth["value"]!!.jsonPrimitive.content)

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

        val events = engine.run(1L, "find my resume", Brain.AUTO, emptyList()).toList()
        agentJob.join()

        assertEquals(
            listOf(
                TurnEvent.TextDelta("Hello "),
                TurnEvent.TextDelta("world"),
                TurnEvent.Done,
            ),
            events,
        )
        assertTrue(router.routeCalls.isEmpty())
    }

    @Test fun autoFallsBackFastWhenNotReady() = runTest {
        val relay = FakeRelay(RelayHealth.DOWN) { _, _ -> Result.failure(AssertionError("should not connect")) }
        val expected = AgentOutcome.Answer("On-device answer", Source.NANO, false)
        val router = FakeRouter(expected)
        val engine = AgentEngine(
            localParser = localParser,
            commandRouter = router,
            relay = relay,
            relayToken = { "tok" },
            allowList = { emptySet() },
            rememberAllow = {},
            clock = { now },
            scope = backgroundScope,
        )

        val events = engine.run(1L, "what is the capital of france", Brain.AUTO, emptyList()).toList()

        assertEquals(0, relay.connects.get())
        assertEquals(
            listOf(
                TurnEvent.Status("agy is starting… using on-device"),
                TurnEvent.LocalOutcome(expected),
                TurnEvent.Done,
            ),
            events,
        )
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
            commandRouter = FakeRouter(),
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
            commandRouter = FakeRouter(),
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
            commandRouter = FakeRouter(),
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
            commandRouter = FakeRouter(),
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
            commandRouter = FakeRouter(),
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
            commandRouter = router,
            relay = relay,
            relayToken = { "tok" },
            allowList = { emptySet() },
            rememberAllow = {},
            clock = { now },
            scope = backgroundScope,
        )

        // Turn 1 on ON_DEVICE sets previous brain to ON_DEVICE.
        engine.run(1L, "what is 2+2", Brain.ON_DEVICE, emptyList()).toList()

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
}

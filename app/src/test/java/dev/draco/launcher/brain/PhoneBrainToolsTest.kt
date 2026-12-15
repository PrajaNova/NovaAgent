package dev.draco.launcher.brain

import dev.draco.launcher.agent.AgentEngine
import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.LocalParser
import dev.draco.launcher.agent.ParamSpec
import dev.draco.launcher.agent.ParamType
import dev.draco.launcher.agent.Risk
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.TurnEvent
import dev.draco.launcher.agent.mcp.McpToolResult
import dev.draco.launcher.brain.llm.FakeLlm
import dev.draco.launcher.brain.llm.LlmRequest
import dev.draco.launcher.brain.llm.LlmRole
import dev.draco.launcher.brain.llm.ModelSlot
import dev.draco.launcher.brain.llm.TokenScript
import dev.draco.launcher.brain.llm.estimatedPromptTokens
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Task 4: the Qwen tool loop, with fake tool specs (Task 5's tools arrive by merge). */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneBrainToolsTest {
    private val now = LocalDateTime.parse("2026-12-15T09:30")
    private val tools = ToolRegistry(
        listOf(
            ToolSpec("device_info", "Battery, storage and Wi-Fi state.", emptyList()),
            ToolSpec(
                "toggle", "Turn a phone setting on or off.",
                listOf(
                    ParamSpec("setting", ParamType.ENUM, "Setting", enumValues = listOf("wifi", "bluetooth")),
                    ParamSpec("state", ParamType.ENUM, "State", enumValues = listOf("on", "off")),
                ),
                Risk.CONFIRM,
            ),
            ToolSpec("set_alarm", "Set an alarm.", listOf(ParamSpec("time", ParamType.TIME_HHMM, "24h HH:mm"))),
        ),
    )

    /** Replies in order; the last one repeats. */
    private fun llm(vararg replies: List<String>): FakeLlm {
        var i = 0
        return FakeLlm(loadMs = 0, script = { TokenScript(replies[minOf(i++, replies.size - 1)]) })
    }

    private fun TestScope.brain(llm: FakeLlm, registry: ToolRegistry = tools, contextTokens: Int = 8_192, toolTimeoutMs: Long = 25_000) =
        PhoneBrain(
            parser = LocalParser({ emptyList() }, ToolRegistry()),
            slot = ModelSlot(
                modelFile = { File("/models/qwen.litertlm") },
                llm = llm,
                scope = backgroundScope,
                foreground = true,
                io = StandardTestDispatcher(testScheduler),
            ),
            clock = { now },
            contextTokens = contextTokens,
            registry = registry,
            toolTimeoutMs = toolTimeoutMs,
        )

    private fun call(json: String) = listOf("<tool_call>\n", json, "\n</tool_call>")

    /** Collects the turn, answering each ToolRequest with [answer] (null = leave it pending). */
    private fun TestScope.runTurn(
        brain: PhoneBrain,
        input: String,
        history: List<ChatTurn> = emptyList(),
        answer: (ToolCall) -> McpToolResult? = { McpToolResult("ok: ${it.tool}") },
    ): MutableList<TurnEvent> {
        val events = mutableListOf<TurnEvent>()
        backgroundScope.launch {
            brain.run(1L, input, history).collect { ev ->
                events += ev
                if (ev is TurnEvent.ToolRequest) answer(ev.call)?.let { ev.reply.complete(it) }
            }
        }
        runCurrent()
        return events
    }

    /** backgroundScope work isn't counted by advanceUntilIdle; run the virtual clock forward instead. */
    private fun TestScope.settle() {
        advanceTimeBy(20_000)
        runCurrent()
    }

    private fun List<TurnEvent>.text() = filterIsInstance<TurnEvent.TextDelta>().joinToString("") { it.text }
    private fun List<TurnEvent>.requests() = filterIsInstance<TurnEvent.ToolRequest>()

    @Test
    fun validCallIsRequestedThenResultFedBackThenFinalAnswerStreams() = runTest {
        val llm = llm(call("""{"name": "device_info", "arguments": {}}"""), listOf("Battery ", "is 80%."))
        val events = runTurn(brain(llm), "how is my battery") { McpToolResult("Battery 80%") }
        settle()

        assertEquals(listOf(ToolCall("device_info", emptyMap())), events.requests().map { it.call })
        assertEquals("Battery is 80%.", events.text())
        assertEquals(TurnEvent.Done, events.last())
        assertEquals(2, llm.requests.size)
        val second = llm.requests[1]
        assertEquals("<tool_response>\nBattery 80%\n</tool_response>", second.user)
        assertEquals(listOf(LlmRole.USER, LlmRole.MODEL), second.history.takeLast(2).map { it.role })
        assertEquals("how is my battery", second.history[second.history.size - 2].text)
        assertTrue(second.history.last().text.contains("<tool_call>"))
        assertTrue(second.history.last().text.contains("device_info"))
    }

    @Test
    fun argsAreNormalizedBeforeTheRequest() = runTest {
        val llm = llm(call("""{"name": "toggle", "arguments": {"setting": "WiFi ", "state": "Off"}}"""), listOf("Done."))
        val events = runTurn(brain(llm), "turn wifi off")
        settle()
        assertEquals(ToolCall("toggle", mapOf("setting" to "wifi", "state" to "off")), events.requests().single().call)
    }

    @Test
    fun callMarkupNeverReachesTextDeltaEvenSplitAcrossChunks() = runTest {
        val llm = llm(
            listOf("Let me check. <to", "ol_", "call>{\"name\":", " \"device_info\", \"arguments\": {}}</tool", "_call> It is 100%!"),
            listOf("<think>hmm</think>", "Battery is 80%."),
        )
        val events = runTurn(brain(llm), "battery?")
        settle()
        val text = events.text()
        assertFalse(text, text.contains("<"))
        assertFalse(text, text.contains("device_info"))
        assertFalse("text after a call is never shown", text.contains("100%"))
        assertEquals("Let me check.\nBattery is 80%.", text.replace(" \n", "\n"))
    }

    @Test
    fun malformedJsonIsTextAndNothingIsExecuted() = runTest {
        val llm = llm(listOf("Sure. ", "<tool_call>{\"name\": \"set_alarm\", \"arguments\": {\"time\": \"07:30\",}}</tool_call>"))
        val events = runTurn(brain(llm), "wake me early please")
        settle()
        assertTrue(events.requests().isEmpty())
        assertEquals("Sure.", events.text().trim())
        assertEquals(TurnEvent.Done, events.last())
        assertEquals(1, llm.requests.size)
    }

    @Test
    fun malformedCallWithNoTextIsRetriedOnceThenNoAnswer() = runTest {
        val llm = llm(listOf("<tool_call>{\"name\": \"set_alarm\", \"arguments\": "))
        val events = runTurn(brain(llm), "wake me early please")
        settle()
        assertTrue(events.requests().isEmpty())
        assertEquals(PhoneBrain.NO_ANSWER, events.text())
        assertEquals(2, llm.requests.size)
    }

    @Test
    fun duplicateKeyCallIsNeverExecuted() = runTest {
        val llm = llm(call("""{"name": "set_alarm", "arguments": {"time": "07:30", "time": "23:00"}}"""), listOf("Ok."))
        val events = runTurn(brain(llm), "wake me early please")
        settle()
        assertTrue(events.requests().isEmpty())
        assertEquals("the model was asked", 2, llm.requests.size)
    }

    @Test
    fun unknownToolIsRefusedNotExecutedAndTheErrorFedBackOnce() = runTest {
        val llm = llm(call("""{"name": "launch_missiles", "arguments": {}}"""))
        val events = runTurn(brain(llm), "do it")
        settle()
        assertTrue(events.requests().isEmpty())
        assertEquals(PhoneBrain.COULDNT, events.text())
        assertEquals(TurnEvent.Done, events.last())
        // First invalid call: error fed back once. Second invalid call: stop.
        assertEquals(2, llm.requests.size)
        assertTrue(llm.requests[1].user.contains("Unknown tool"))
    }

    @Test
    fun badArgsAreRefusedAndTheModelMayRecover() = runTest {
        val llm = llm(
            call("""{"name": "set_alarm", "arguments": {"time": "7.30pm"}}"""),
            call("""{"name": "set_alarm", "arguments": {"time": "19:30"}}"""),
            listOf("Alarm set for 19:30."),
        )
        val events = runTurn(brain(llm), "alarm 7.30pm")
        settle()
        assertEquals(listOf(ToolCall("set_alarm", mapOf("time" to "19:30"))), events.requests().map { it.call })
        assertTrue(events.text().startsWith(PhoneBrain.COULDNT))
        assertTrue(events.text().endsWith("Alarm set for 19:30."))
    }

    @Test
    fun bareJsonReplyIsACall() = runTest {
        val llm = llm(listOf("{\"name\": \"device_info\", \"arguments\": {}}"), listOf("Fine."))
        val events = runTurn(brain(llm), "battery")
        settle()
        assertEquals(1, events.requests().size)
        assertEquals("Fine.", events.text())
    }

    @Test
    fun confirmToolWaitsOnTheCardAndOnlyContinuesAfterTheReply() = runTest {
        val llm = llm(call("""{"name": "toggle", "arguments": {"setting": "wifi", "state": "off"}}"""), listOf("Wi-Fi is off."))
        val events = runTurn(brain(llm), "turn off wifi") { null }
        advanceTimeBy(10_000)
        val req = events.requests().single()
        assertFalse(req.reply.isCompleted)
        assertEquals(1, llm.requests.size)
        assertTrue(events.none { it is TurnEvent.Done })

        req.reply.complete(McpToolResult("Wi-Fi off"))
        settle()
        assertEquals("<tool_response>\nWi-Fi off\n</tool_response>", llm.requests[1].user)
        assertEquals("Wi-Fi is off.", events.text())
    }

    @Test
    fun deniedCardFeedsTheCancelBack() = runTest {
        val llm = llm(call("""{"name": "toggle", "arguments": {"setting": "wifi", "state": "off"}}"""), listOf("Okay, left it on."))
        val events = runTurn(brain(llm), "turn off wifi") { McpToolResult(AgentEngine.USER_CANCELLED, isError = true) }
        settle()
        assertEquals("<tool_response>\nError: ${AgentEngine.USER_CANCELLED}\n</tool_response>", llm.requests[1].user)
        assertEquals("Okay, left it on.", events.text())
    }

    @Test
    fun unansweredCardTimesOutAndTheReplyIsClosedSoALateTapCannotRunIt() = runTest {
        val llm = llm(call("""{"name": "toggle", "arguments": {"setting": "wifi", "state": "off"}}"""), listOf("I didn't change it."))
        val events = runTurn(brain(llm, toolTimeoutMs = 5_000), "turn off wifi") { null }
        advanceTimeBy(6_000)
        runCurrent()
        val req = events.requests().single()
        assertEquals(McpToolResult(AgentEngine.TOOL_TIMED_OUT, isError = true), req.reply.getCompleted())
        settle()
        assertTrue(llm.requests[1].user.contains(AgentEngine.TOOL_TIMED_OUT))
    }

    @Test
    fun cancelMidToolCancelsTheWaitAndTheGeneration() = runTest {
        val llm = llm(call("""{"name": "toggle", "arguments": {"setting": "wifi", "state": "off"}}"""))
        val events = mutableListOf<TurnEvent>()
        val job = backgroundScope.launch { brain(llm).run(1L, "turn off wifi", emptyList()).collect { events += it } }
        advanceTimeBy(1_000)
        val req = events.requests().single()
        job.cancel()
        runCurrent()
        assertEquals(McpToolResult(AgentEngine.USER_CANCELLED, isError = true), req.reply.getCompleted())
        settle()
        assertEquals(1, llm.requests.size)
        assertTrue(events.none { it is TurnEvent.Done })
    }

    @Test
    fun cancelDuringGenerationStopsTheStream() = runTest {
        val script = TokenScript(listOf("a"), endless = true)
        val llm = FakeLlm(loadMs = 0, script = { script })
        val job = backgroundScope.launch { brain(llm).run(1L, "talk", emptyList()).collect {} }
        advanceTimeBy(100)
        job.cancel()
        runCurrent()
        assertTrue(script.cancelled)
    }

    @Test
    fun atMostThreeToolRoundsThenAPlainAnswer() = runTest {
        val llm = llm(call("""{"name": "device_info", "arguments": {}}"""))
        val events = runTurn(brain(llm), "loop forever")
        settle()
        assertEquals(PhoneBrain.MAX_TOOL_ROUNDS, events.requests().size)
        assertEquals(PhoneBrain.MAX_TOOL_ROUNDS + 1, llm.requests.size)
        assertEquals(PhoneBrain.TOO_MANY_STEPS, events.text())
        assertEquals(TurnEvent.Done, events.last())
    }

    @Test
    fun systemPromptHasEveryRegistryToolAsCompactJsonAndTheCallFormat() = runTest {
        val llm = llm(listOf("Hi."))
        runTurn(brain(llm), "hello")
        settle()
        val system = llm.requests.single().system!!
        assertTrue(system.contains("<tools>"))
        assertTrue(system.contains("<tool_call>"))
        tools.specs.forEach { assertTrue(it.name, system.contains("\"name\":\"${it.name}\"")) }
        assertTrue(system.contains("\"enum\":[\"wifi\",\"bluetooth\"]"))
        assertTrue(system.contains("\"required\":[\"setting\",\"state\"]"))
        assertFalse("compact JSON", system.substringAfter("<tools>").substringBefore("</tools>").contains("\": "))
    }

    @Test
    fun noToolsMeansNoToolBlock() = runTest {
        val llm = llm(listOf("Hi."))
        runTurn(brain(llm, registry = ToolRegistry(emptyList())), "hello")
        settle()
        assertFalse(llm.requests.single().system!!.contains("<tools>"))
    }

    @Test
    fun jsonIsEstimatedDenserThanProse() {
        val json = "{\"name\":\"set_alarm\",\"arguments\":{\"time\":\"07:30\"}}".repeat(10)
        val prose = "a".repeat(json.length)
        val j = LlmRequest(user = json).estimatedPromptTokens()
        val p = LlmRequest(user = prose).estimatedPromptTokens()
        assertTrue("$j > $p", j > p)
        // ~2.5 chars per token for JSON.
        assertTrue(j >= json.length * 2 / 5)
    }

    @Test
    fun theToolSchemaIsBudgetedAndHistoryIsTrimmedToFit() = runTest {
        val llm = llm(listOf("Ok."))
        // Room for the schema prompt, the reply and ~150 tokens of history: not all 6 history turns.
        val bare = LlmRequest(system = Prompts.system(now, tools.specs), user = "hello").estimatedPromptTokens()
        val context = bare + PhoneBrain.MAX_REPLY_TOKENS + 150
        val history = (1..12).map { ChatTurn(fromUser = it % 2 == 1, text = "turn $it " + "x".repeat(200)) }
        runTurn(brain(llm, contextTokens = context), "hello", history)
        settle()
        val req = llm.requests.single()
        assertTrue("trimmed to ${req.history.size}", req.history.size in 1..5)
        assertTrue(req.system!!.contains("<tools>"))
        assertTrue(req.estimatedPromptTokens() + req.maxTokens <= context)
    }

    @Test
    fun theDefaultRegistryFitsTheRealContextWithRoomForHistory() {
        val system = Prompts.system(now, ToolRegistry().specs)
        val tokens = LlmRequest(system = system, user = "x", maxTokens = PhoneBrain.MAX_REPLY_TOKENS).estimatedPromptTokens()
        assertTrue("schema prompt ~$tokens tokens", tokens + PhoneBrain.MAX_REPLY_TOKENS <= 2048 - 300)
    }

    @Test
    fun longToolResultsAreCappedBeforeFeedingBack() = runTest {
        val llm = llm(call("""{"name": "device_info", "arguments": {}}"""), listOf("Ok."))
        runTurn(brain(llm), "info") { McpToolResult("y".repeat(10_000)) }
        settle()
        assertTrue(llm.requests[1].user.length <= PhoneBrain.MAX_RESULT_CHARS + 40)
    }
}

package com.prajanova.agent.platform.bubble

import com.prajanova.agent.core.AgentEngine
import com.prajanova.agent.core.AgentOutcome
import com.prajanova.agent.core.ChatTurn
import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.core.LlmOptions
import com.prajanova.agent.core.Source
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.ToolResult
import com.prajanova.agent.core.TurnEngine
import com.prajanova.agent.core.TurnEvent
import com.prajanova.agent.core.wellFormed
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.host.phone.OutlineLine
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.ScreenControl
import com.prajanova.agent.host.phone.ScreenNode
import com.prajanova.agent.host.phone.ScreenOutline
import com.prajanova.agent.host.phone.ScreenRect
import com.prajanova.agent.host.phone.StepExecutor
import com.prajanova.agent.platform.accessibility.ScreenTask
import java.time.LocalDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BubbleControllerTest {
    private val main = StandardTestDispatcher()
    private var nodes = emptyList<ScreenNode>()
    private val log = ArrayList<String>()
    private var now = 0L

    private val screen = object : ScreenControl {
        override fun enabled() = true
        override fun read(maxLines: Int) = ScreenOutline.build("com.example.app", ScreenNode(children = nodes), maxLines)
        override fun tap(id: Int): Boolean { log += "tap $id"; return true }
        override fun type(id: Int, text: String): Boolean { log += "type $id $text"; return true }
        override fun submit(id: Int): Boolean { log += "submit $id"; return true }
        override fun scroll(forward: Boolean) = true
        override fun press(button: String): Boolean { log += button; return true }
    }

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }
    @After fun tearDown() = Dispatchers.resetMain()

    private var engineRuns = ArrayList<Triple<String, Boolean, Boolean>>()
    private var engineFlow: (Long, String) -> Flow<TurnEvent> = { _, _ -> emptyFlow() }
    private var stepConfirm: (String) -> Boolean = { false }
    private var skillMatcher: (String) -> Boolean = { true }
    private val screenTaskPrompts = ArrayList<String>()
    private val spokenAloud = ArrayList<String>()

    private val engine = object : TurnEngine {
        override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> =
            run(turnId, input, history, hosted = false, fromVoice = false)

        override fun run(
            turnId: Long, input: String, history: List<ChatTurn>, hosted: Boolean, fromVoice: Boolean,
        ): Flow<TurnEvent> {
            engineRuns += Triple(input, hosted, fromVoice)
            return engineFlow(turnId, input)
        }

        override suspend fun cancel(turnId: Long) = Unit
    }

    private val tools = object : StepExecutor {
        override suspend fun prepare(calls: List<ToolCall>, now: LocalDateTime): List<PreparedStep> =
            calls.map { c ->
                PreparedStep.Ready("${c.tool} ${c.args}") {
                    log += "tool:${c.tool}"
                    "Ran ${c.tool}"
                }
            }

        override fun prepareChosen(call: ToolCall, option: ContactOption): PreparedStep =
            PreparedStep.Unavailable("unused")

        override suspend fun runAll(steps: List<PreparedStep.Ready>): List<String> =
            steps.map { it.run() }
    }

    private fun TestScope.bubble() = BubbleController(
        screen = screen, apps = { emptyList() }, launch = {},
        screenTask = ScreenTask(
            generate = { req ->
                screenTaskPrompts += req.user
                flow { emit("done: Done") }
            },
            screen = screen,
            apps = { emptyList() },
            launch = {},
            options = { LlmOptions(contextTokens = 2048) },
        ),
        engine = engine, tools = tools,
        voiceProvider = { error("voice not needed") }, settings = { LauncherSettings() },
        scope = backgroundScope, compute = main, uptimeMs = { now },
        clock = { LocalDateTime.of(2026, 12, 20, 12, 0) },
        requiresConfirm = stepConfirm, matchesSkill = { skillMatcher(it) },
        speakAloud = { spokenAloud += it }, trace = {},
    )

    private fun button(text: String) = ScreenNode(text = text, clickable = true)
    private fun input(text: String? = null, focused: Boolean = false) = ScreenNode(text = text, editable = true, clickable = true, focused = focused)

    @Test fun riskyTapNeedsTheTickAndNotTooSoon() = runTest(main) {
        nodes = listOf(input("Love this mix!"), button("Post"))
        val b = bubble()
        b.submitFromVoice("tap post"); runCurrent()
        assertEquals(BubbleLook.Approval, b.look.value)
        b.approve(); runCurrent()
        assertEquals(emptyList<String>(), log)
        now = 10_000
        b.approve(); runCurrent()
        assertEquals(listOf("tap 2"), log)
    }

    @Test fun noTapWhenTimeRanOut() = runTest(main) {
        nodes = listOf(input("hi"), button("Send"))
        val b = bubble()
        b.submitFromVoice("tap send"); runCurrent()
        advanceTimeBy(BubbleController.APPROVAL_TIMEOUT_MS + 1); runCurrent()
        assertEquals(emptyList<String>(), log)
    }

    @Test fun severalMatchesWaitForTheAnswer() = runTest(main) {
        nodes = listOf(button("Play"), button("Open"), button("Play"))
        val b = bubble()
        b.submitFromVoice("tap play"); runCurrent()
        assertEquals(emptyList<String>(), log)
        b.submitFromVoice("the second one"); runCurrent()
        assertEquals(listOf("tap 3"), log)
    }

    @Test fun searchNeverPressesEnterInAMessageBox() = runTest(main) {
        nodes = listOf(button("Search"), input(focused = true))
        bubble().submitFromVoice("search lofi")
        advanceTimeBy(10_000); runCurrent()
        assertEquals(listOf("tap 1"), log)
    }

    @Test fun searchNeverPressesEnterInFocusedMessageBoxWithSearchText() = runTest(main) {
        nodes = listOf(button("Search"), input(text = "search results attached", focused = true))
        bubble().submitFromVoice("search lofi")
        advanceTimeBy(10_000); runCurrent()
        assertEquals(listOf("tap 1"), log)
    }

    @Test fun backWorksOnUnreadableScreensAndGoodbyeNeverCloses() = runTest(main) {
        bubble().submitFromVoice("go back"); runCurrent()
        assertEquals(listOf("back"), log)
        // Owner, 2026-12-18: only dragging the bubble onto the X closes it.
        for (said in listOf("goodbye", "bye", "hide bubble")) assertEquals(null, ScreenCommands.parse(said))
    }

    @Test fun spokenSumPressesTheKeysAndPlusFindsItsButton() = runTest(main) {
        nodes = listOf("C", "1", "2", "7", "+", "=", "×").map(::button)
        val b = bubble()
        b.submitFromVoice("What is 12 plus 7?"); advanceTimeBy(5_000); runCurrent()
        assertEquals(listOf(1, 2, 3, 5, 4, 6).map { "tap $it" }, log)
        log.clear()
        b.submitFromVoice("tap times"); runCurrent()
        assertEquals(listOf("tap 7"), log)
        val lines = (screen.read(80) as com.prajanova.agent.host.phone.ScreenReading.Outline).lines
        assertEquals(null, ScreenCommands.sumKeys("12 plus 9", lines)) // no 9 key
        assertEquals(null, ScreenCommands.sumKeys("open the second video", lines))
        assertEquals(null, ScreenCommands.sumKeys("12", lines))
    }

    @Test fun negativeAnswersKeepTheirSign() {
        assertEquals("minus 4", ScreenCommandRunner.spokenNumber("Minus 4 Calculation result"))
        assertEquals("minus 4", ScreenCommandRunner.spokenNumber("\u22124"))
        assertEquals("12.5", ScreenCommandRunner.spokenNumber("Calculator input field 12.5"))
        assertEquals(null, ScreenCommandRunner.spokenNumber("Calculator input field 7 Divided by 0"))
    }

    @Test fun theSecondVideoIsTheSecondWideCard() {
        fun line(id: Int, name: String) = OutlineLine(id, name, button(name))
        val lines = listOf(line(1, "Player"), line(2, "Search"), line(3, "Video A"), line(4, "Menu"), line(5, "Video B"))
        val at = mapOf(
            1 to ScreenRect(0, 110, 1000, 500), 2 to ScreenRect(800, 0, 900, 90), 3 to ScreenRect(0, 100, 1000, 700),
            4 to ScreenRect(900, 600, 1000, 690), 5 to ScreenRect(0, 700, 1000, 1300),
        )
        assertEquals(listOf(3, 5), ScreenCommands.rows(lines, at::get).map { it.id })
        assertEquals(ScreenCommand.Nth(1), ScreenCommands.parse("Open the second video."))
        assertEquals(ScreenCommand.Nth(-1), ScreenCommands.parse("tap the last result"))
        assertEquals(null, ScreenCommands.parse("play the 2nd video and then go back"))
    }

    @Test fun halfCharactersNeverReachTheModel() {
        val fancy = "\uD835\uDE7B"
        assertEquals("a$fancy\uFFFD", "a$fancy\uD835".wellFormed())
    }

    @Test fun unparsedCommandRoutesToTurnEngineWithFromVoiceAndSpeaksFinalReply() = runTest(main) {
        engineFlow = { _, _ ->
            flow {
                emit(TurnEvent.Status("Thinking..."))
                emit(TurnEvent.TextDelta("Timer set "))
                emit(TurnEvent.TextDelta("for 2 minutes."))
                emit(TurnEvent.Done)
            }
        }
        val b = bubble()
        val turnId = b.submitFromVoice("set a timer for 2 minutes")!!
        val spoken = ArrayList<String>()
        val flow = b.speechFlowFor(turnId)!!
        runCurrent()
        flow.toList(spoken)
        assertEquals(listOf(Triple("set a timer for 2 minutes", false, true)), engineRuns)
        assertEquals(listOf("Timer set for 2 minutes."), spoken)
    }

    @Test fun askFirstToolInBubbleTurnNeedsTickAndIgnoresSpokenYes() = runTest(main) {
        val reply = CompletableDeferred<ToolResult>()
        engineFlow = { turnId, _ ->
            flow {
                emit(
                    TurnEvent.ToolRequest(
                        turnId = turnId,
                        call = ToolCall("use_app", mapOf("app" to "YouTube", "task" to "like this video")),
                        reply = reply,
                        requireConfirm = true,
                        decidedByCore = true,
                    ),
                )
                emit(TurnEvent.Done)
            }
        }
        val b = bubble()
        val turnId = b.submitFromVoice("like this video")!!
        runCurrent()
        assertEquals(BubbleLook.Approval, b.look.value)
        assertFalse(b.confirmFromVoice(turnId, b.visibleVoiceCard()!!.cardId))
        assertEquals(emptyList<String>(), log)
        now = 10_000
        b.approve()
        runCurrent()
        assertEquals(listOf("tool:use_app"), log)
        assertEquals(ToolResult("Ran use_app", isError = false), reply.getCompleted())
    }

    @Test fun cancelledAskFirstToolReturnsUserCancelledToTurnEngine() = runTest(main) {
        val reply = CompletableDeferred<ToolResult>()
        engineFlow = { turnId, _ ->
            flow {
                emit(
                    TurnEvent.ToolRequest(
                        turnId = turnId,
                        call = ToolCall("toggle", mapOf("setting" to "wifi", "state" to "off")),
                        reply = reply,
                        requireConfirm = true,
                        decidedByCore = true,
                    ),
                )
                emit(TurnEvent.Done)
            }
        }
        val b = bubble()
        b.submitFromVoice("turn off wifi")
        runCurrent()
        assertEquals(BubbleLook.Approval, b.look.value)
        b.cancel()
        runCurrent()
        assertEquals(emptyList<String>(), log)
        assertEquals(ToolResult(AgentEngine.USER_CANCELLED, isError = true), reply.getCompleted())
    }

    @Test fun localOutcomeRunsHarmlessWithoutAskingAndAsksForOutward() = runTest(main) {
        stepConfirm = { it == "toggle" }
        engineFlow = { _, input ->
            flow {
                val tool = if (input.contains("wifi")) "toggle" else "set_timer"
                emit(TurnEvent.LocalOutcome(AgentOutcome.Actions(listOf(ToolCall(tool, emptyMap())), Source.LOCAL)))
                emit(TurnEvent.Done)
            }
        }
        val b = bubble()
        val t1 = b.submitFromVoice("set a timer for 1 minute")!!
        val spoken = ArrayList<String>()
        val flow = b.speechFlowFor(t1)!!
        runCurrent()
        flow.toList(spoken)
        assertEquals(listOf("tool:set_timer"), log)
        assertEquals(listOf("Ran set_timer"), spoken)

        log.clear()
        b.submitFromVoice("turn off wifi")
        runCurrent()
        assertEquals(BubbleLook.Approval, b.look.value)
        assertEquals(emptyList<String>(), log)
        now = 10_000
        b.approve()
        runCurrent()
        assertEquals(listOf("tool:toggle"), log)
        assertEquals(listOf("Ran toggle"), spokenAloud)
    }

    @Test fun skillMatchRoutesToEngineAndNonMatchRunsScreenTask() = runTest(main) {
        skillMatcher = { it.contains("timer") }
        nodes = listOf(button("Comments"))
        engineFlow = { _, _ ->
            flow {
                emit(TurnEvent.TextDelta("Timer set."))
                emit(TurnEvent.Done)
            }
        }
        val b = bubble()
        b.submitFromVoice("set a timer for 2 minutes")
        runCurrent()
        assertEquals(1, engineRuns.size)
        assertEquals("set a timer for 2 minutes", engineRuns.single().first)
        assertEquals(emptyList<String>(), screenTaskPrompts)

        engineRuns.clear()
        b.submitFromVoice("open the comments")
        runCurrent()
        assertEquals(emptyList<Triple<String, Boolean, Boolean>>(), engineRuns)

        b.submitFromVoice("like this video")
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(emptyList<Triple<String, Boolean, Boolean>>(), engineRuns)
        assertTrue(screenTaskPrompts.isNotEmpty())
    }
}

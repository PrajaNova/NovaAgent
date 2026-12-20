package com.prajanova.agent.platform.bubble

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.prajanova.agent.core.AgentEngine
import com.prajanova.agent.core.ChatTurn
import com.prajanova.agent.core.SettingsRepository
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.ToolResult
import com.prajanova.agent.core.TurnEngine
import com.prajanova.agent.core.TurnEvent
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.ScreenControl
import com.prajanova.agent.host.phone.ScreenNode
import com.prajanova.agent.host.phone.ScreenOutline
import com.prajanova.agent.host.phone.StepExecutor
import com.prajanova.agent.platform.accessibility.ScreenTask
import com.prajanova.agent.platform.apps.AppEntry
import com.prajanova.agent.core.LlmOptions
import com.prajanova.agent.ui.chat.ChatViewModel
import java.time.LocalDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uniffi.nova_ffi.TurnSource

@OptIn(ExperimentalCoroutinesApi::class)
class BubbleControllerTest {
    private val main = StandardTestDispatcher()
    private var now = 1_000L
    private val log = ArrayList<String>()
    private val sources = ArrayList<TurnSource?>()
    private var engineFlow: (Long, String) -> Flow<TurnEvent> = { _, _ -> emptyFlow() }
    private var cancelCalls = 0

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private class MemoryPrefs : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(data.value)
            data.value = next
            return next
        }
    }

    private val engine = object : TurnEngine {
        override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> =
            run(turnId, input, history, hosted = false, fromVoice = false, source = null)

        override fun run(
            turnId: Long,
            input: String,
            history: List<ChatTurn>,
            hosted: Boolean,
            fromVoice: Boolean,
        ): Flow<TurnEvent> = run(turnId, input, history, hosted, fromVoice, source = null)

        override fun run(
            turnId: Long,
            input: String,
            history: List<ChatTurn>,
            hosted: Boolean,
            fromVoice: Boolean,
            source: TurnSource?,
        ): Flow<TurnEvent> {
            sources += source
            return engineFlow(turnId, input)
        }

        override suspend fun cancel(turnId: Long) {
            cancelCalls++
        }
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

    private fun vm(): ChatViewModel = ChatViewModel(
        settingsRepository = SettingsRepository(MemoryPrefs()),
        toolExecutor = tools,
        engine = engine,
        compute = main,
        io = main,
        uptimeMs = { now },
        parseMarkdown = { emptyList() },
    )

    private fun TestScope.bubble(chat: ChatViewModel) = BubbleController(
        chat = chat,
        voiceProvider = { error("voice not needed") },
        scope = backgroundScope,
        trace = {},
    )

    @Test fun lookFollowsActiveTurnApproveAndCancel() = runTest(main) {
        val chat = vm()
        val b = bubble(chat)
        runCurrent()
        assertEquals(BubbleLook.Idle, b.look.value)

        val reply = CompletableDeferred<ToolResult>()
        engineFlow = { turnId, _ ->
            flow {
                emit(
                    TurnEvent.ToolRequest(
                        turnId = turnId,
                        call = ToolCall("use_app", mapOf("app" to "YouTube", "task" to "like")),
                        reply = reply,
                        requireConfirm = true,
                        decidedByCore = true,
                    ),
                )
                reply.await()
                emit(TurnEvent.TextDelta("Done."))
                emit(TurnEvent.Done)
            }
        }

        chat.setBubbleActive(true)
        assertTrue(chat.currentSettings().voiceReply)
        chat.submitFromVoice("like this video")
        runCurrent()
        assertEquals(listOf<TurnSource?>(TurnSource.BUBBLE), sources)
        assertEquals(BubbleLook.Approval, b.look.value)

        // Too soon: PERMISSION_ARM_MS blocks premature approve.
        b.approve()
        runCurrent()
        assertEquals(emptyList<String>(), log)

        now = 10_000L
        b.approve()
        runCurrent()
        assertEquals(listOf("tool:use_app"), log)
        assertEquals(ToolResult("Ran use_app", isError = false), reply.getCompleted())
        assertEquals(BubbleLook.Done, b.look.value)

        advanceTimeBy(BubbleController.OUTCOME_HOLD_MS + 1)
        runCurrent()
        assertEquals(BubbleLook.Idle, b.look.value)
    }

    @Test fun cancelAndFailedAndStop() = runTest(main) {
        val chat = vm()
        val b = bubble(chat)
        runCurrent()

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
                reply.await()
                emit(TurnEvent.Failed("Nope", retryable = false))
            }
        }

        chat.setBubbleActive(true)
        chat.submitFromVoice("turn off wifi")
        runCurrent()
        assertEquals(BubbleLook.Approval, b.look.value)

        now = 10_000L
        b.cancel()
        runCurrent()
        assertEquals(ToolResult(AgentEngine.USER_CANCELLED, isError = true), reply.getCompleted())
        assertEquals(BubbleLook.Failed, b.look.value)

        advanceTimeBy(BubbleController.OUTCOME_HOLD_MS + 1)
        runCurrent()
        assertEquals(BubbleLook.Idle, b.look.value)

        // Tapping while working stops the turn.
        val gate = CompletableDeferred<Unit>()
        engineFlow = { _, _ ->
            flow {
                emit(TurnEvent.Status("Working..."))
                gate.await()
                emit(TurnEvent.Done)
            }
        }
        chat.submitFromVoice("scroll down")
        runCurrent()
        assertEquals(BubbleLook.Working, b.look.value)
        b.onBubbleTap()
        runCurrent()
        assertTrue(cancelCalls > 0)
        assertEquals(BubbleLook.Idle, b.look.value)
    }

    @Test fun chatVoiceDoesNotForceBubbleSourceOrVoiceReply() = runTest(main) {
        val repo = SettingsRepository(MemoryPrefs())
        repo.setVoiceReply(false)
        val chat = ChatViewModel(
            settingsRepository = repo,
            toolExecutor = tools,
            engine = engine,
            compute = main,
            io = main,
            uptimeMs = { now },
            parseMarkdown = { emptyList() },
        )
        runCurrent()
        engineFlow = { _, _ -> flow { emit(TurnEvent.Done) } }
        chat.setBubbleActive(false)
        assertFalse(chat.currentSettings().voiceReply)
        chat.submitFromVoice("hello")
        runCurrent()
        assertEquals(listOf<TurnSource?>(null), sources)
        chat.setBubbleActive(true)
        assertTrue(chat.currentSettings().voiceReply)
    }

    @Test fun screenTaskRunsInPlaceWhenFrontPackageMatches() = runTest(main) {
        var front: String? = "com.google.android.youtube"
        val pressed = ArrayList<String>()
        val screen = object : ScreenControl {
            override fun enabled() = true
            override fun read(maxLines: Int) = ScreenOutline.build(
                "com.google.android.youtube",
                ScreenNode(children = listOf(ScreenNode(text = "Feed", scrollable = true))),
                maxLines,
            )
            override fun tap(id: Int) = true
            override fun type(id: Int, text: String) = true
            override fun scroll(forward: Boolean) = true
            override fun press(button: String): Boolean { pressed += button; return true }
            override fun frontPackage(): String? = front
        }
        val yt = AppEntry(
            id = "com.google.android.youtube/MainActivity#0",
            label = "YouTube",
            packageName = "com.google.android.youtube",
            activityName = "MainActivity",
            userSerial = 0L,
            isWork = false,
        )
        val task = ScreenTask(
            generate = { flow { emit("done: Scrolled.") } },
            screen = screen,
            apps = { listOf(yt) },
            launch = { log += "launch:${it.packageName}" },
            options = { LlmOptions(contextTokens = 2048) },
        )
        task.run("YouTube", "scroll down", status = {}, approve = { true })
        assertEquals(emptyList<String>(), pressed)
        assertEquals(emptyList<String>(), log)

        front = null
        task.run("YouTube", "scroll down", status = {}, approve = { true })
        assertEquals(listOf("home"), pressed)
    }
}

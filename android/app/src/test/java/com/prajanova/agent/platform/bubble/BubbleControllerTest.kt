package com.prajanova.agent.platform.bubble

import com.prajanova.agent.host.phone.OutlineLine
import com.prajanova.agent.host.phone.ScreenControl
import com.prajanova.agent.host.phone.ScreenNode
import com.prajanova.agent.host.phone.ScreenOutline
import com.prajanova.agent.host.phone.ScreenRect
import com.prajanova.agent.platform.accessibility.ScreenTask
import com.prajanova.agent.core.LlmOptions
import com.prajanova.agent.core.wellFormed
import com.prajanova.agent.core.LauncherSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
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

    private fun TestScope.bubble() = BubbleController(
        screen = screen, apps = { emptyList() }, launch = {},
        screenTask = ScreenTask({ emptyFlow() }, screen, { emptyList() }, {}, { LlmOptions() }),
        voiceProvider = { error("voice not needed") }, settings = { LauncherSettings() },
        scope = backgroundScope, compute = main, uptimeMs = { now }, trace = {},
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
}

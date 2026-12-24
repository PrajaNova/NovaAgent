package com.prajanova.agent.host.phone

import com.prajanova.agent.host.apptools.youtube.YouTubeScreen
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenReaderTest {
    private fun outline(
        pkg: String,
        root: ScreenNode,
        density: Float = 1f,
        app: AppScreen? = null,
    ) = ScreenReader.build(pkg, root, density = density, app = app)

    @Test fun listsOnlyUsefulNodesNumberedFromOne() {
        val root = ScreenNode(children = listOf(
            ScreenNode(), // empty layout: skipped
            ScreenNode(text = "Search", editable = true),
            ScreenNode(text = "Fastest", clickable = true),
            ScreenNode(text = "12 min via NH48"),
            ScreenNode(scrollable = true),
        ))
        val r = outline("com.google.android.apps.maps", root) as ScreenReading.Outline
        assertEquals(
            "[1] (INPUT) Search\n[2] (BTN) Fastest\n- 12 min via NH48",
            r.text,
        )
        assertEquals(listOf(1, 2, 3), r.lines.map { it.id })
    }

    @Test fun passwordFieldsAreMarkedAndTheirTextIsNeverShown() {
        val root = ScreenNode(children = listOf(ScreenNode(text = "hunter2", password = true, editable = true)))
        val r = outline("com.example", root) as ScreenReading.Outline
        assertTrue(r.text, r.text.contains(ScreenReader.PASSWORD_MARK))
        assertTrue(r.text, !r.text.contains("hunter2"))
    }

    @Test fun paymentAndSecurityAppsAreDeniedWithoutReadingAnything() {
        val root = ScreenNode(children = listOf(ScreenNode(text = "Pay", clickable = true)))
        assertTrue(outline("com.phonepe.app", root) is ScreenReading.Denied)
        assertTrue(outline("com.google.android.permissioncontroller", root) is ScreenReading.Denied)
    }

    @Test fun capsLinesAndLabelLength() {
        val many = ScreenNode(children = (1..100).map { ScreenNode(text = "item $it".padEnd(200, 'x'), clickable = true) })
        val r = outline("com.example", many) as ScreenReading.Outline
        assertEquals(ScreenReader.MAX_LINES, r.lines.size)
        assertTrue(r.lines.all { it.label.length <= ScreenReader.MAX_LABEL })
    }

    @Test fun theModelSeesShortLabelsWhileLinesKeepTheFullOne() {
        val long = "word ".repeat(30).trim()
        val r = outline("com.example", ScreenNode(children = listOf(ScreenNode(text = long, clickable = true)))) as ScreenReading.Outline
        assertEquals("[1] (BTN) ${long.take(ScreenReader.MAX_SHOWN)}…", r.text)
        assertEquals(long, r.lines.single().label)
    }

    @Test fun aRowTakesItsNameFromItsChildrenWhichAreThenNotRepeated() {
        val row = ScreenNode(clickable = true, children = listOf(ScreenNode(text = "Display"), ScreenNode(text = "Brightness")))
        val r = outline("com.example", ScreenNode(children = listOf(row, ScreenNode(text = "Footer")))) as ScreenReading.Outline
        assertEquals("[1] (CARD) Display | Brightness\n- Footer", r.text)
    }

    @Test fun collapsesACardIntoOneItem() {
        val card = ScreenNode(
            clickable = true,
            bounds = ScreenRect(0, 100, 1000, 300),
            children = listOf(
                ScreenNode(text = "Mom"),
                ScreenNode(text = "9:45 AM"),
                ScreenNode(text = "Did you reach?"),
            ),
        )
        val r = outline("com.example", ScreenNode(children = listOf(card))) as ScreenReading.Outline
        assertEquals("[1] (CARD) Mom | 9:45 AM | Did you reach?", r.text)
        assertEquals(listOf("Mom", "9:45 AM", "Did you reach?"), r.lines.single().parts)
        assertEquals(ItemKind.CARD, r.lines.single().kind)
    }

    @Test fun childControlsStayTheirOwnItems() {
        val card = ScreenNode(
            clickable = true,
            bounds = ScreenRect(0, 100, 1000, 300),
            children = listOf(
                ScreenNode(text = "Post title", bounds = ScreenRect(10, 110, 500, 150)),
                ScreenNode(text = "More options", clickable = true, bounds = ScreenRect(900, 110, 920, 130)),
                ScreenNode(text = "Like", clickable = true, bounds = ScreenRect(10, 200, 110, 240)),
            ),
        )
        val r = outline("com.example", ScreenNode(children = listOf(card))) as ScreenReading.Outline
        assertEquals("[1] (CARD) Post title\n[2] (BTN) Like", r.text)
        assertEquals(listOf("Post title"), r.lines[0].parts)
        assertEquals(ItemKind.BTN, r.lines[1].kind)
    }

    @Test fun dropsTinyAndUnlabeledItems() {
        val root = ScreenNode(children = listOf(
            ScreenNode(text = "x", clickable = true, bounds = ScreenRect(0, 0, 20, 15)),
            ScreenNode(clickable = true, bounds = ScreenRect(0, 50, 200, 150)),
            ScreenNode(text = "Keep", clickable = true, bounds = ScreenRect(0, 200, 100, 240)),
        ))
        val r = outline("com.example", root) as ScreenReading.Outline
        assertEquals("[1] (BTN) Keep", r.text)
    }

    @Test fun keepsSmallTextItemsRegardlessOfSize() {
        val root = ScreenNode(children = listOf(
            ScreenNode(text = "11:37", bounds = ScreenRect(880, 350, 964, 396)), // 84x46 px at density 2.8125 (< 18 dp tall)
            ScreenNode(desc = "Delivered", bounds = ScreenRect(970, 350, 1015, 386)),
            ScreenNode(text = "x", clickable = true, bounds = ScreenRect(0, 0, 60, 40)), // control < 24x18 dp: still dropped
        ))
        val r = outline("com.example", root, density = 2.8125f) as ScreenReading.Outline
        assertEquals(listOf("11:37", "Delivered"), r.lines.map { it.label })
    }

    @Test fun sortsByRowThenLeft() {
        val root = ScreenNode(children = listOf(
            ScreenNode(text = "Right", clickable = true, bounds = ScreenRect(500, 100, 600, 140)),
            ScreenNode(text = "Left", clickable = true, bounds = ScreenRect(0, 105, 100, 145)),
            ScreenNode(text = "Below", clickable = true, bounds = ScreenRect(0, 300, 100, 340)),
        ))
        val r = outline("com.example", root) as ScreenReading.Outline
        assertEquals("[1] (BTN) Left\n[2] (BTN) Right\n[3] (BTN) Below", r.text)
    }

    @Test fun densityScalesThresholds() {
        val root = ScreenNode(children = listOf(
            ScreenNode(text = "Ok", clickable = true, bounds = ScreenRect(0, 0, 60, 50)),
        ))
        val low = outline("com.example", root, density = 1f) as ScreenReading.Outline
        assertEquals("[1] (BTN) Ok", low.text)
        assertEquals(ScreenReading.Empty, outline("com.example", root, density = 3.5f))
    }

    @Test fun dedupesSameLabelInsideEarlierItem() {
        val root = ScreenNode(children = listOf(
            ScreenNode(text = "Search", clickable = true, bounds = ScreenRect(0, 0, 1000, 120)),
            ScreenNode(text = "Filter", clickable = true, bounds = ScreenRect(200, 10, 400, 50)),
            ScreenNode(text = "Search", clickable = true, bounds = ScreenRect(10, 50, 110, 100)),
        ))
        val r = outline("com.example", root) as ScreenReading.Outline
        assertEquals(listOf("Search", "Filter"), r.lines.map { it.label })
    }

    @Test fun tagsInputsAndSwitches() {
        val root = ScreenNode(children = listOf(
            ScreenNode(text = "Name", editable = true),
            ScreenNode(clickable = true, checked = true, children = listOf(ScreenNode(text = "Wi-Fi"))),
        ))
        val r = outline("com.example", root) as ScreenReading.Outline
        assertEquals("[1] (INPUT) Name\n[2] (BTN) Wi-Fi (on)", r.text)
    }

    @Test fun nodesWithoutBoundsKeepTreeOrder() {
        val root = ScreenNode(children = listOf(
            ScreenNode(text = "Second", clickable = true),
            ScreenNode(text = "First", clickable = true),
            ScreenNode(text = "x", clickable = true),
        ))
        val r = outline("com.example", root) as ScreenReading.Outline
        assertEquals("[1] (BTN) Second\n[2] (BTN) First\n[3] (BTN) x", r.text)
    }

    @Test fun appModuleCleansBeforeNumbering() {
        val app = object : AppScreen {
            override val pkg = "com.example"
            override fun clean(items: List<OutlineLine>) = items.filterNot { it.label == "Ad" }
        }
        val root = ScreenNode(children = listOf(
            ScreenNode(text = "One", clickable = true),
            ScreenNode(text = "Ad", clickable = true),
            ScreenNode(text = "Two", clickable = true),
        ))
        val r = outline("com.example", root, app = app) as ScreenReading.Outline
        assertEquals("[1] (BTN) One\n[2] (BTN) Two", r.text)
        assertEquals(listOf(1, 2), r.lines.map { it.id })
    }

    @Test fun textInsideAButtonCarriesTheButtonsOwnWordsForTheRiskCheck() {
        val button = ScreenNode(desc = "Delete chat", clickable = true, children = listOf(ScreenNode(text = "Mom")))
        val r = outline("com.example", ScreenNode(children = listOf(button))) as ScreenReading.Outline
        assertTrue(r.lines.single().tapText.contains("Delete chat"))
        assertTrue(r.lines.single().tapText.contains("Mom"))
    }

    @Test fun aWrapperAroundOtherButtonsHidesNothing() {
        val wrapper = ScreenNode(clickable = true, children = listOf(ScreenNode(text = "Hello"), ScreenNode(text = "Send", clickable = true)))
        val r = outline("com.example", ScreenNode(children = listOf(wrapper))) as ScreenReading.Outline
        assertEquals("[1] (BTN) Hello\n[2] (BTN) Send", r.text)
    }

    @Test fun tapTextHasEveryWordOnTheButtonNotJustTheShownLabel() {
        fun first(n: ScreenNode) = (outline("com.example", n) as ScreenReading.Outline).lines.first()
        assertTrue(first(ScreenNode(text = "\uE001", desc = "Send", clickable = true)).tapText.contains("Send"))
        assertTrue(first(ScreenNode(desc = "Order 123", clickable = true, children = listOf(ScreenNode(text = "Pay now")))).tapText.contains("Pay now"))
        assertTrue(first(ScreenNode(text = "x".repeat(300) + " delete", clickable = true)).tapText.contains("delete"))
    }

    @Test fun switchesShowTheirStateIncludingInsideARow() {
        val row = ScreenNode(clickable = true, children = listOf(ScreenNode(text = "Wi-Fi"), ScreenNode(checked = true)))
        val r = outline("com.example", ScreenNode(children = listOf(row, ScreenNode(text = "Dark", clickable = true, checked = false)))) as ScreenReading.Outline
        assertTrue(r.text, r.text.startsWith("[1] (BTN) Wi-Fi (on)\n"))
        assertTrue(r.text, r.text.endsWith("[2] (BTN) Dark (off)"))
    }

    @Test fun bankAndWalletAppsAreDenied() {
        assertTrue(ScreenReader.denied("com.dbs.sg.digibank"))
        assertTrue(ScreenReader.denied("com.samsung.android.wallet"))
        assertTrue(!ScreenReader.denied("com.android.settings"))
    }

    @Test fun anEmptyScreenIsEmpty() {
        assertEquals(ScreenReading.Empty, outline("com.example", ScreenNode(children = listOf(ScreenNode()))))
    }

    private class SequenceScreen(private val readings: List<ScreenReading>) : ScreenControl {
        var reads = 0
        override fun enabled() = true
        override fun read(maxLines: Int): ScreenReading {
            val r = readings[minOf(reads, readings.lastIndex)]
            reads++
            return r
        }
        override fun tap(id: Int) = false
        override fun type(id: Int, text: String) = false
        override fun scroll(forward: Boolean) = false
        override fun press(button: String) = false
    }

    @Test fun readWhenReadyWaitsForTheAppAndAStableScreen() = runTest {
        val screen = SequenceScreen(listOf(
            ScreenReading.Outline("home", emptyList(), "com.other"),
            ScreenReading.Outline("loading", emptyList(), "com.target"),
            ScreenReading.Outline("done", emptyList(), "com.target"),
            ScreenReading.Outline("done", emptyList(), "com.target"),
        ))
        val ready = screen.readWhenReady("com.target", timeoutMs = 5_000, pollMs = 100)
        assertEquals("done", ready?.text)
        assertEquals("com.target", ready?.pkg)
        assertEquals(4, screen.reads)
    }

    @Test fun readWhenReadyGivesUpAfterTimeout() = runTest {
        var i = 0
        val screen = object : ScreenControl {
            override fun enabled() = true
            override fun read(maxLines: Int) = ScreenReading.Outline("tick ${i++}", emptyList(), "com.target")
            override fun tap(id: Int) = false
            override fun type(id: Int, text: String) = false
            override fun scroll(forward: Boolean) = false
            override fun press(button: String) = false
        }
        assertNull(screen.readWhenReady("com.target", timeoutMs = 500, pollMs = 100))
    }

    @Test fun readWhenReadyWithUntilReturnsOnAChangingScreen() = runTest {
        var i = 0
        val screen = object : ScreenControl {
            override fun enabled() = true
            override fun read(maxLines: Int): ScreenReading {
                i++
                val viewId = if (i == 2) "com.google.android.youtube:id/watch_player" else null
                val line = OutlineLine(1, "0:0$i", ScreenNode(text = "0:0$i", viewId = viewId))
                return ScreenReading.Outline("0:0$i", listOf(line), YouTubeScreen.PKG)
            }
            override fun tap(id: Int) = false
            override fun type(id: Int, text: String) = false
            override fun scroll(forward: Boolean) = false
            override fun press(button: String) = false
        }
        val ready = screen.readWhenReady(YouTubeScreen.PKG, timeoutMs = 1_000, pollMs = 100, until = YouTubeScreen::isPlayer)
        assertEquals("0:02", ready?.text)
        assertEquals(2, i)
    }
}

package com.prajanova.agent.host.apptools.whatsapp

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.prajanova.agent.core.NotesRepository
import com.prajanova.agent.core.SkillCatalog
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.ToolRegistry
import com.prajanova.agent.host.phone.ACCESSIBILITY_PERMISSION
import com.prajanova.agent.host.phone.AppScreens
import com.prajanova.agent.host.phone.BraveSearch
import com.prajanova.agent.host.phone.CalendarReader
import com.prajanova.agent.host.phone.ContactResolver
import com.prajanova.agent.host.phone.DeviceSnapshot
import com.prajanova.agent.host.phone.FileCreator
import com.prajanova.agent.host.phone.FindFiles
import com.prajanova.agent.host.apptools.notifications.NoNotices
import com.prajanova.agent.host.phone.NoScreen
import com.prajanova.agent.host.apptools.notifications.NoticeBoard
import com.prajanova.agent.host.apptools.notifications.NoticeStore
import com.prajanova.agent.host.phone.OutlineLine
import com.prajanova.agent.host.phone.PageFetcher
import com.prajanova.agent.host.phone.PreparedStep.Ready
import com.prajanova.agent.host.phone.PreparedStep.Unavailable
import com.prajanova.agent.host.phone.ReadFile
import com.prajanova.agent.host.phone.ScreenControl
import com.prajanova.agent.host.phone.ScreenNode
import com.prajanova.agent.host.phone.ScreenReader
import com.prajanova.agent.host.phone.ScreenReading
import com.prajanova.agent.host.phone.ScreenRect
import com.prajanova.agent.host.phone.ShizukuAccess
import com.prajanova.agent.host.phone.ShizukuState
import com.prajanova.agent.host.phone.SystemActions
import com.prajanova.agent.host.phone.ToolEnv
import com.prajanova.agent.host.phone.ToolTexts
import com.prajanova.agent.platform.apps.AppActions
import com.prajanova.agent.platform.apps.AppEntry
import com.prajanova.agent.platform.apps.AppRepository
import com.prajanova.agent.platform.apps.FakeAppSource
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import uniffi.nova_ffi.NotesStore

@RunWith(RobolectricTestRunner::class)
class WhatsAppToolTest {
    @get:Rule val tmp = TemporaryFolder()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val now = LocalDateTime.of(2026, 12, 22, 12, 0)
    private lateinit var store: NotesStore
    private lateinit var root: File

    private val launched = mutableListOf<String>()
    private val openedLinks = mutableListOf<Pair<String, String>>()
    private val delays = mutableListOf<Long>()
    private var clockMs = 1_000_000L

    private val actions = object : AppActions {
        override fun launch(app: AppEntry) {
            launched += app.packageName
        }
        override fun openInfo(app: AppEntry) = Unit
        override fun uninstall(app: AppEntry) = Unit
    }

    private fun waEntry(pkg: String = "com.whatsapp", label: String = "WhatsApp") = AppEntry(
        id = "$pkg/.Main#0",
        label = label,
        packageName = pkg,
        activityName = ".Main",
        userSerial = 0L,
        isWork = false,
    )

    private fun searchBar(pkg: String) = ScreenNode(
        desc = "Search…",
        clickable = true,
        bounds = ScreenRect(24, 120, 1056, 250),
        viewId = "$pkg:id/search_bar_inner_layout",
    )

    private fun searchInput(pkg: String, text: String = "") = ScreenNode(
        text = text.ifEmpty { "Search…" },
        editable = true,
        bounds = ScreenRect(24, 120, 1056, 250),
        viewId = "$pkg:id/search_input",
    )

    private fun chatRow(pkg: String, name: String, top: Int, date: String = "10:00", lastMsg: String = "Hi") = ScreenNode(
        clickable = true,
        bounds = ScreenRect(0, top, 1080, top + 190),
        viewId = "$pkg:id/contact_row_container",
        children = listOf(
            ScreenNode(text = name, bounds = ScreenRect(190, top + 20, 700, top + 80), viewId = "$pkg:id/conversations_row_contact_name"),
            ScreenNode(text = date, bounds = ScreenRect(910, top + 25, 1040, top + 71), viewId = "$pkg:id/conversations_row_date"),
            ScreenNode(text = lastMsg, bounds = ScreenRect(190, top + 90, 900, top + 145), viewId = "$pkg:id/single_msg_tv"),
        ),
    )

    private fun headerNode(pkg: String, title: String) = ScreenNode(
        text = title,
        bounds = ScreenRect(180, 120, 700, 190),
        viewId = "$pkg:id/conversation_contact_name",
    )

    private fun entryNode(pkg: String, text: String = "Message") = ScreenNode(
        text = text,
        editable = true,
        bounds = ScreenRect(40, 2100, 880, 2220),
        viewId = "$pkg:id/entry",
    )

    private fun micNode(pkg: String) = ScreenNode(
        desc = "Voice message",
        clickable = true,
        bounds = ScreenRect(900, 2100, 1040, 2220),
        viewId = "$pkg:id/voice_note_btn",
    )

    private fun sendNode(pkg: String) = ScreenNode(
        desc = "Send",
        clickable = true,
        bounds = ScreenRect(900, 2100, 1040, 2220),
        viewId = "$pkg:id/send",
    )

    private fun msgNodes(pkg: String, text: String, time: String, top: Int, own: Boolean = false): List<ScreenNode> = buildList {
        val left = if (own) 175 else 28
        val right = if (own) 1052 else 700
        add(ScreenNode(text = text, bounds = ScreenRect(left + 20, top, right - 120, top + 60), viewId = "$pkg:id/message_text"))
        add(ScreenNode(text = time, bounds = ScreenRect(right - 140, top + 64, right - 56, top + 110), viewId = "$pkg:id/date"))
        if (own) add(ScreenNode(desc = "Delivered", bounds = ScreenRect(right - 52, top + 64, right - 4, top + 110), viewId = "$pkg:id/status"))
    }

    private fun chatScreenNodes(
        pkg: String,
        header: String,
        messages: List<Pair<Boolean, String>> = emptyList(),
        hasSend: Boolean = false,
        entryText: String = "Message",
    ): List<ScreenNode> = buildList {
        add(headerNode(pkg, header))
        var y = 260
        messages.forEachIndexed { idx, (own, text) ->
            addAll(msgNodes(pkg, text, "10:${idx.toString().padStart(2, '0')}", y, own))
            y += 140
        }
        add(entryNode(pkg, entryText))
        add(if (hasSend) sendNode(pkg) else micNode(pkg))
    }

    private class FakeWhatsAppScreen(
        var on: Boolean = true,
        var front: String = "com.whatsapp",
        var nodes: List<ScreenNode> = emptyList(),
        var onTap: FakeWhatsAppScreen.(OutlineLine) -> Boolean = { false },
        var onType: FakeWhatsAppScreen.(OutlineLine, String) -> Boolean = { _, _ -> false },
        var onPress: FakeWhatsAppScreen.(String) -> Boolean = { false },
        var beforeRead: FakeWhatsAppScreen.() -> Unit = {},
    ) : ScreenControl {
        val tappedIds = mutableListOf<String?>()
        val typed = mutableListOf<Pair<String?, String>>()
        val presses = mutableListOf<String>()
        private var last: ScreenReading.Outline? = null

        override fun enabled() = on
        override fun frontPackage(): String = front
        override fun read(maxLines: Int): ScreenReading {
            beforeRead()
            val root = ScreenNode(children = nodes)
            return ScreenReader.build(front, root, maxLines, density = 1f, app = AppScreens.forPkg(front))
                .also { last = it as? ScreenReading.Outline }
        }
        override fun tap(id: Int): Boolean {
            val line = last!!.lines.first { it.id == id }
            tappedIds += line.node.viewId
            return onTap(line)
        }
        override fun type(id: Int, text: String): Boolean {
            val line = last!!.lines.first { it.id == id }
            typed += line.node.viewId to text
            return onType(line, text)
        }
        override fun scroll(forward: Boolean) = false
        override fun press(button: String): Boolean {
            presses += button
            return onPress(button)
        }
    }

    private fun repo(apps: List<AppEntry>): AppRepository =
        AppRepository(FakeAppSource(apps), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined).apply { start() }

    private fun env(
        screen: ScreenControl,
        apps: List<AppEntry> = listOf(waEntry()),
        notices: NoticeBoard = NoNotices,
        appActions: AppActions = actions,
    ): ToolEnv = ToolEnv(
        ctx = app,
        io = Dispatchers.Unconfined,
        apps = repo(apps),
        appActions = appActions,
        contacts = ContactResolver(app),
        system = SystemActions(app),
        notes = NotesRepository(store) { 1L },
        reminders = { error("unused") },
        findFiles = FindFiles(root = { root }, hasAccess = { true }, query = { _, _ -> null }),
        readFile = ReadFile(root = { root }, hasAccess = { true }, pdfText = { _, _ -> null }),
        device = { DeviceSnapshot(50, false, null, null, null, "16", "Pixel") },
        shizuku = object : ShizukuAccess {
            override fun state() = ShizukuState.UNAVAILABLE
            override fun run(command: List<String>) = false
            override fun requestPermission(onResult: (Boolean) -> Unit) = Unit
        },
        search = BraveSearch.create(app),
        calendar = CalendarReader.create(app),
        fileCreator = FileCreator.create(app),
        pageFetcher = PageFetcher.create(),
        sharedRoot = { root },
        openFile = { _, _ -> true },
        lookAtImage = { _, _ -> null },
        trash = { 0 },
        notices = notices,
        screen = screen,
        skills = SkillCatalog.EMPTY,
        memory = null,
        tasks = null,
    )

    private fun searchFlowScreen(
        pkg: String = "com.whatsapp",
        results: List<ScreenNode> = listOf(chatRow(pkg, "Test Friend", 330)),
        openedHeader: String = "Test Friend",
        openedMessages: List<Pair<Boolean, String>> = listOf(false to "Hey"),
        showSendAfterType: Boolean = true,
        sendAppearsAfterReads: Int = 0,
        showOutgoingAfterSend: Boolean = true,
        outgoingAppearsAfterRechecks: Int = 0,
    ): FakeWhatsAppScreen {
        var sentText: String? = null
        var tappedSend = false
        var readsAfterSend = 0
        var readsSinceEntryType = 0
        var waitingForSend = false
        return FakeWhatsAppScreen(
            front = pkg,
            nodes = listOf(searchBar(pkg), chatRow(pkg, "Other Contact", 330)),
            onTap = { line ->
                when (line.node.viewId) {
                    "$pkg:id/search_bar_inner_layout" -> {
                        nodes = listOf(searchInput(pkg))
                        true
                    }
                    "$pkg:id/contact_row_container" -> {
                        nodes = chatScreenNodes(pkg, openedHeader, openedMessages, hasSend = false)
                        true
                    }
                    "$pkg:id/send" -> {
                        tappedSend = true
                        readsAfterSend = 0
                        val msgs = if (showOutgoingAfterSend && outgoingAppearsAfterRechecks == 0 && sentText != null) {
                            openedMessages + (true to sentText!!)
                        } else {
                            openedMessages
                        }
                        nodes = chatScreenNodes(pkg, openedHeader, msgs, hasSend = false)
                        true
                    }
                    else -> false
                }
            },
            onType = { line, text ->
                when (line.node.viewId) {
                    "$pkg:id/search_input" -> {
                        nodes = listOf(
                            searchInput(pkg, text),
                            ScreenNode(text = "CHATS", bounds = ScreenRect(28, 260, 200, 310), viewId = "$pkg:id/title"),
                        ) + results
                        true
                    }
                    "$pkg:id/entry" -> {
                        sentText = text
                        if (showSendAfterType) {
                            waitingForSend = sendAppearsAfterReads > 0
                            readsSinceEntryType = 0
                            nodes = chatScreenNodes(pkg, openedHeader, openedMessages, hasSend = sendAppearsAfterReads == 0, entryText = text)
                        }
                        true
                    }
                    else -> false
                }
            },
            beforeRead = {
                if (waitingForSend) {
                    readsSinceEntryType++
                    if (readsSinceEntryType >= sendAppearsAfterReads) {
                        waitingForSend = false
                        nodes = chatScreenNodes(pkg, openedHeader, openedMessages, hasSend = true, entryText = sentText ?: "Message")
                    }
                }
                if (tappedSend && showOutgoingAfterSend && outgoingAppearsAfterRechecks > 0 && sentText != null) {
                    readsAfterSend++
                    if (readsAfterSend >= outgoingAppearsAfterRechecks) {
                        nodes = chatScreenNodes(pkg, openedHeader, openedMessages + (true to sentText!!), hasSend = false)
                    }
                }
            },
        )
    }

    private fun newTool(memory: WhatsAppMemory = WhatsAppMemory()): WhatsAppTool = WhatsAppTool(
        memory = memory,
        nowMs = { clockMs },
        openLink = { _, pkg, url ->
            openedLinks += pkg to url
            true
        },
        delayMs = { ms -> delays += ms },
    )

    @Before fun setUp() {
        root = tmp.newFolder("emulated0")
        store = NotesStore.openInMemory()
        launched.clear()
        openedLinks.clear()
        delays.clear()
        clockMs = 1_000_000L
        WhatsAppTool.memory.clear()
    }

    @After fun tearDown() {
        store.close()
    }

    @Test fun sendByName() = runTest {
        val pkg = "com.whatsapp"
        val screen = searchFlowScreen(pkg = pkg)
        val memory = WhatsAppMemory()
        val tool = newTool(memory)
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "send", "contact" to "Test Friend", "text" to "Hello there")),
            env(screen),
            now,
        ) as Ready
        assertEquals("WhatsApp Test Friend: \"Hello there\"", step.description)
        assertEquals("Sent to Test Friend: \"Hello there\".", step.run())
        assertTrue(screen.typed.contains("$pkg:id/entry" to "Hello there"))
        assertTrue(screen.tappedIds.contains("$pkg:id/send"))
        assertEquals("Test Friend", memory.contactOrLast(clockMs))
    }

    @Test fun sendByNumberOpensWaMeLink() = runTest {
        val pkg = "com.whatsapp"
        val screen = FakeWhatsAppScreen(
            front = pkg,
            nodes = chatScreenNodes(pkg, "+1 555 010 9999", listOf(false to "Hi"), hasSend = true, entryText = "Test ping"),
            onTap = { line ->
                if (line.node.viewId == "$pkg:id/send") {
                    nodes = chatScreenNodes(pkg, "+1 555 010 9999", listOf(false to "Hi", true to "Test ping"), hasSend = false)
                    true
                } else {
                    false
                }
            },
        )
        val tool = newTool()
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "send", "contact" to "+1 555-010-9999", "text" to "Test ping")),
            env(screen),
            now,
        ) as Ready
        assertEquals("Sent to +1 555 010 9999: \"Test ping\".", step.run())
        assertEquals(listOf(pkg to "https://wa.me/15550109999?text=Test%20ping"), openedLinks)
        assertTrue(screen.tappedIds.contains("$pkg:id/send"))
    }

    @Test fun sendWithEmptyContactWhileChatIsOpen() = runTest {
        val pkg = "com.whatsapp"
        val screen = FakeWhatsAppScreen(
            front = pkg,
            nodes = chatScreenNodes(pkg, "Test Friend", listOf(false to "Hey"), hasSend = false),
            onType = { line, text ->
                if (line.node.viewId == "$pkg:id/entry") {
                    nodes = chatScreenNodes(pkg, "Test Friend", listOf(false to "Hey"), hasSend = true, entryText = text)
                    true
                } else {
                    false
                }
            },
            onTap = { line ->
                if (line.node.viewId == "$pkg:id/send") {
                    nodes = chatScreenNodes(pkg, "Test Friend", listOf(false to "Hey", true to "On my way"), hasSend = false)
                    true
                } else {
                    false
                }
            },
        )
        val tool = newTool()
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "send", "text" to "On my way")),
            env(screen),
            now,
        ) as Ready
        assertEquals("WhatsApp Test Friend: \"On my way\"", step.description)
        assertEquals("Sent to Test Friend: \"On my way\".", step.run())
        assertTrue(launched.isEmpty())
    }

    @Test fun sendWithEmptyContactUsesMemory() = runTest {
        val pkg = "com.whatsapp"
        val memory = WhatsAppMemory().apply { remember("Test Friend", clockMs) }
        val screen = searchFlowScreen(pkg = pkg, openedHeader = "Test Friend").apply {
            front = "com.android.launcher"
        }
        val launchToFront = object : AppActions {
            override fun launch(app: AppEntry) {
                launched += app.packageName
                screen.front = app.packageName
            }
            override fun openInfo(app: AppEntry) = Unit
            override fun uninstall(app: AppEntry) = Unit
        }
        val tool = newTool(memory)
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "send", "text" to "Second ping")),
            env(screen, appActions = launchToFront),
            now,
        ) as Ready
        assertEquals("WhatsApp Test Friend: \"Second ping\"", step.description)
        assertEquals("Sent to Test Friend: \"Second ping\".", step.run())
        assertEquals(listOf(pkg), launched)
    }

    @Test fun sendUnconfirmedThenSeenOnRecheck() = runTest {
        val pkg = "com.whatsapp"
        val screen = searchFlowScreen(pkg = pkg, showOutgoingAfterSend = false)
        val tool = WhatsAppTool(
            nowMs = { clockMs },
            openLink = { _, p, u ->
                openedLinks += p to u
                true
            },
            delayMs = { ms ->
                delays += ms
                if (delays.size == 2) {
                    screen.nodes = chatScreenNodes(
                        pkg,
                        "Test Friend",
                        listOf(false to "Hey", true to "Checking"),
                        hasSend = false,
                    )
                }
            },
        )
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "send", "contact" to "Test Friend", "text" to "Checking")),
            env(screen),
            now,
        ) as Ready
        assertEquals("Sent to Test Friend: \"Checking\".", step.run())
        assertEquals(listOf(1_000L, 1_000L), delays)
    }

    @Test fun send_confirmed_when_newest_line_has_text_but_no_status() = runTest {
        val pkg = "com.whatsapp"
        val sentText = "No status here"
        val screen = FakeWhatsAppScreen(
            front = pkg,
            nodes = chatScreenNodes(pkg, "Test Friend", listOf(false to "Hey"), hasSend = false),
            onType = { line, text ->
                if (line.node.viewId == "$pkg:id/entry") {
                    nodes = chatScreenNodes(pkg, "Test Friend", listOf(false to "Hey"), hasSend = true, entryText = text)
                    true
                } else {
                    false
                }
            },
            onTap = { line ->
                if (line.node.viewId == "$pkg:id/send") {
                    nodes = chatScreenNodes(
                        pkg,
                        "Test Friend",
                        listOf(false to "Hey", false to sentText),
                        hasSend = false,
                    )
                    true
                } else {
                    false
                }
            },
        )
        val tool = newTool()
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "send", "contact" to "Test Friend", "text" to sentText)),
            env(screen),
            now,
        ) as Ready
        assertEquals("Sent to Test Friend: \"$sentText\".", step.run())
        assertTrue(delays.isEmpty())
    }

    @Test fun send_confirmed_when_new_line_is_out_of_order_without_time() = runTest {
        val pkg = "com.whatsapp"
        val sentText = "App tools test 6"
        val screen = FakeWhatsAppScreen(
            front = pkg,
            nodes = chatScreenNodes(pkg, "Test Friend", listOf(false to "Okay", true to "App tools test 5"), hasSend = false),
            onType = { line, text ->
                if (line.node.viewId == "$pkg:id/entry") {
                    nodes = chatScreenNodes(pkg, "Test Friend", listOf(false to "Okay", true to "App tools test 5"), hasSend = true, entryText = text)
                    true
                } else {
                    false
                }
            },
            onTap = { line ->
                if (line.node.viewId == "$pkg:id/send") {
                    nodes = buildList {
                        add(headerNode(pkg, "Test Friend"))
                        // New line sits above the previous own message and has no time node.
                        add(ScreenNode(text = sentText, bounds = ScreenRect(195, 260, 932, 320), viewId = "$pkg:id/message_text"))
                        addAll(msgNodes(pkg, "App tools test 5", "20:05", 340, own = true))
                        addAll(msgNodes(pkg, "Okay", "19:45", 480, own = false))
                        add(entryNode(pkg, "Message"))
                        add(micNode(pkg))
                    }
                    true
                } else {
                    false
                }
            },
        )
        val tool = newTool()
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "send", "contact" to "Test Friend", "text" to sentText)),
            env(screen),
            now,
        ) as Ready
        assertEquals("Sent to Test Friend: \"$sentText\".", step.run())
        assertTrue(delays.isEmpty())
    }

    @Test fun send_of_same_text_twice_needs_a_new_line() = runTest {
        val pkg = "com.whatsapp"
        val repeated = "Okay"
        val screen = FakeWhatsAppScreen(
            front = pkg,
            nodes = chatScreenNodes(pkg, "Test Friend", listOf(true to repeated), hasSend = false),
            onType = { line, text ->
                if (line.node.viewId == "$pkg:id/entry") {
                    nodes = chatScreenNodes(pkg, "Test Friend", listOf(true to repeated), hasSend = true, entryText = text)
                    true
                } else {
                    false
                }
            },
            onTap = { line ->
                if (line.node.viewId == "$pkg:id/send") {
                    // Only the old single line is visible right after tapping Send.
                    nodes = chatScreenNodes(pkg, "Test Friend", listOf(true to repeated), hasSend = false)
                    true
                } else {
                    false
                }
            },
        )
        val tool = newTool()
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "send", "contact" to "Test Friend", "text" to repeated)),
            env(screen),
            now,
        ) as Ready
        assertEquals(
            "I tapped Send to Test Friend but couldn't see the message yet. Check WhatsApp before sending it again.",
            step.run(),
        )
        assertEquals(listOf(1_000L, 1_000L, 1_000L), delays)

        delays.clear()
        val screenTwo = FakeWhatsAppScreen(
            front = pkg,
            nodes = chatScreenNodes(pkg, "Test Friend", listOf(true to repeated), hasSend = false),
            onType = { line, text ->
                if (line.node.viewId == "$pkg:id/entry") {
                    nodes = chatScreenNodes(pkg, "Test Friend", listOf(true to repeated), hasSend = true, entryText = text)
                    true
                } else {
                    false
                }
            },
            onTap = { line ->
                if (line.node.viewId == "$pkg:id/send") {
                    nodes = chatScreenNodes(pkg, "Test Friend", listOf(true to repeated, true to repeated), hasSend = false)
                    true
                } else {
                    false
                }
            },
        )
        val stepTwo = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "send", "contact" to "Test Friend", "text" to repeated)),
            env(screenTwo),
            now,
        ) as Ready
        assertEquals("Sent to Test Friend: \"$repeated\".", stepTwo.run())
        assertTrue(delays.isEmpty())
    }

    @Test fun sendUnconfirmedAfterThreeReads() = runTest {
        ShadowLog.clear()
        val screen = searchFlowScreen(
            openedMessages = listOf(false to "One", true to "Two", false to "Three", true to "Four"),
            showOutgoingAfterSend = false,
        )
        val tool = newTool()
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "send", "contact" to "Test Friend", "text" to "Maybe")),
            env(screen),
            now,
        ) as Ready
        assertEquals(
            "I tapped Send to Test Friend but couldn't see the message yet. Check WhatsApp before sending it again.",
            step.run(),
        )
        assertEquals(listOf(1_000L, 1_000L, 1_000L), delays)
        val logMsg = ShadowLog.getLogsForTag("NovaTool").mapNotNull { it.msg }.joinToString("\n")
        assertTrue("expected newest 3 lines in log, got: $logMsg", logMsg.contains("You|Four|10:03"))
        assertTrue("expected newest 3 lines in log, got: $logMsg", logMsg.contains("Test Friend|Three|10:02"))
        assertTrue("expected newest 3 lines in log, got: $logMsg", logMsg.contains("You|Two|10:01"))
    }

    @Test fun readWithCountThree() = runTest {
        val pkg = "com.whatsapp"
        val msgs = listOf(
            false to "first",
            true to "second",
            false to "third",
            true to "fourth",
            false to "fifth",
        )
        val screen = FakeWhatsAppScreen(
            front = pkg,
            nodes = chatScreenNodes(pkg, "Test Friend", msgs),
        )
        val tool = newTool()
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "read", "count" to "3")),
            env(screen),
            now,
        ) as Ready
        val expected = """
            Test Friend's last message (10:04): fifth
            Newest first:
            1. Test Friend (10:04): fifth
            2. You (10:03): fourth
            3. Test Friend (10:02): third
        """.trimIndent()
        assertEquals(expected, step.run())
    }

    @Test fun readWhenOnlyYouMessages() = runTest {
        val pkg = "com.whatsapp"
        val msgs = listOf(
            true to "first own",
            true to "second own",
        )
        val screen = FakeWhatsAppScreen(
            front = pkg,
            nodes = chatScreenNodes(pkg, "Test Friend", msgs),
        )
        val tool = newTool()
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "read")),
            env(screen),
            now,
        ) as Ready
        val expected = """
            You sent the last message (10:01): second own
            Newest first:
            1. You (10:01): second own
            2. You (10:00): first own
        """.trimIndent()
        assertEquals(expected, step.run())
    }

    @Test fun summarizeReturnsSameMessageListAsRead() = runTest {
        val pkg = "com.whatsapp"
        val msgs = (1..12).map { i -> (i % 2 == 0) to "msg $i" }
        val screen = FakeWhatsAppScreen(
            front = pkg,
            nodes = chatScreenNodes(pkg, "Test Friend", msgs),
        )
        val tool = newTool()
        val readStep = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "read", "count" to "10")),
            env(screen),
            now,
        ) as Ready
        val sumStep = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "summarize")),
            env(screen),
            now,
        ) as Ready
        assertEquals(readStep.run(), sumStep.run())
    }

    @Test fun replyWithNoNotice() = runTest {
        val notices = NoticeStore(enabled = { true })
        val tool = newTool()
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "reply", "text" to "Got it")),
            env(NoScreen, notices = notices),
            now,
        ) as Unavailable
        assertEquals(ToolTexts.WHATSAPP_WHICH_CHAT, step.message)
    }

    @Test fun replyWithContactPicksMatchingOlderNotice() = runTest {
        var momReplied: String? = null
        var mahendraReplied: String? = null
        val notices = NoticeStore(enabled = { true })
        notices.add("k1", "com.whatsapp", "WhatsApp", "Mahendra", "See you soon", 1_000L) { text ->
            mahendraReplied = text
            true
        }
        notices.add("k2", "com.whatsapp", "WhatsApp", "Mom", "Dinner?", 2_000L) { text ->
            momReplied = text
            true
        }
        val memory = WhatsAppMemory()
        val tool = newTool(memory)
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "reply", "contact" to "Mahendra", "text" to "Ok")),
            env(NoScreen, notices = notices),
            now,
        ) as Ready
        assertEquals("Reply to Mahendra on WhatsApp: \"Ok\"", step.description)
        assertEquals("Replied to Mahendra: \"Ok\".", step.run())
        assertEquals("Ok", mahendraReplied)
        assertEquals(null, momReplied)
        assertEquals("Mahendra", memory.contactOrLast(clockMs))
    }

    @Test fun replyWithContactFallsBackToSendWhenNoNoticeMatches() = runTest {
        val pkg = "com.whatsapp"
        var momReplied: String? = null
        val notices = NoticeStore(enabled = { true })
        notices.add("k1", pkg, "WhatsApp", "Mom", "Call me", 2_000L) { text ->
            momReplied = text
            true
        }
        val screen = searchFlowScreen(
            pkg = pkg,
            results = listOf(chatRow(pkg, "Mahendra", 330)),
            openedHeader = "Mahendra",
            openedMessages = listOf(false to "Hey"),
        )
        val memory = WhatsAppMemory()
        val tool = newTool(memory)
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "reply", "contact" to "Mahendra", "text" to "Ok")),
            env(screen, notices = notices),
            now,
        ) as Ready
        assertEquals("WhatsApp Mahendra: \"Ok\"", step.description)
        assertEquals("Sent to Mahendra: \"Ok\".", step.run())
        assertEquals(null, momReplied)
        assertTrue(screen.tappedIds.contains("$pkg:id/send"))
        assertEquals("Mahendra", memory.contactOrLast(clockMs))
    }

    @Test fun replyWithContactDoesNotMatchWordSubstring() = runTest {
        val pkg = "com.whatsapp"
        var aliceReplied: String? = null
        val notices = NoticeStore(enabled = { true })
        notices.add("k1", pkg, "WhatsApp", "Alice", "Hey", 2_000L) { text ->
            aliceReplied = text
            true
        }
        val screen = searchFlowScreen(pkg = pkg, results = emptyList())
        val tool = newTool()
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "reply", "contact" to "Ali", "text" to "Hi")),
            env(screen, notices = notices),
            now,
        ) as Ready
        assertEquals("WhatsApp Ali: \"Hi\"", step.description)
        assertEquals(ToolTexts.whatsappNotFound("Ali"), step.run())
        assertEquals(null, aliceReplied)
    }

    @Test fun replyWithNoContactFallsBackToOpenChat() = runTest {
        val pkg = "com.whatsapp"
        val notices = NoticeStore(enabled = { true })
        val screen = FakeWhatsAppScreen(
            front = pkg,
            nodes = chatScreenNodes(pkg, "Test Friend", listOf(false to "Hey"), hasSend = false),
            onType = { line, text ->
                if (line.node.viewId == "$pkg:id/entry") {
                    nodes = chatScreenNodes(pkg, "Test Friend", listOf(false to "Hey"), hasSend = true, entryText = text)
                    true
                } else {
                    false
                }
            },
            onTap = { line ->
                if (line.node.viewId == "$pkg:id/send") {
                    nodes = chatScreenNodes(pkg, "Test Friend", listOf(false to "Hey", true to "On my way"), hasSend = false)
                    true
                } else {
                    false
                }
            },
        )
        val memory = WhatsAppMemory()
        val tool = newTool(memory)
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "reply", "text" to "On my way")),
            env(screen, notices = notices),
            now,
        ) as Ready
        assertEquals("WhatsApp Test Friend: \"On my way\"", step.description)
        assertEquals("Sent to Test Friend: \"On my way\".", step.run())
        assertEquals("Test Friend", memory.contactOrLast(clockMs))
    }

    @Test fun replyUsesNewestReplyableNotice() = runTest {
        var repliedWith: String? = null
        val notices = NoticeStore(enabled = { true })
        notices.add("k1", "com.whatsapp", "WhatsApp", "Test Friend", "Ping me", 1_000L) { text ->
            repliedWith = text
            true
        }
        notices.add("k2", "com.whatsapp", "WhatsApp", "Group Note", "Backup complete", 2_000L, reply = null)
        val tool = newTool()
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "reply", "text" to "On it")),
            env(NoScreen, notices = notices),
            now,
        ) as Ready
        assertEquals("Replied to Test Friend: \"On it\".", step.run())
        assertEquals("On it", repliedWith)
    }

    @Test fun read_sets_last_chat() = runTest {
        val pkg = "com.whatsapp"
        val memory = WhatsAppMemory()
        val screen = searchFlowScreen(
            pkg = pkg,
            results = listOf(chatRow(pkg, "Test Friend", 330)),
            openedHeader = "Test Friend",
            openedMessages = listOf(false to "Hey"),
        )
        val tool = newTool(memory)
        val step = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "read", "contact" to "Test Friend")),
            env(screen),
            now,
        ) as Ready
        assertTrue(step.run().startsWith("Test Friend's last message"))
        assertEquals("Test Friend", memory.contactOrLast(clockMs))
    }

    @Test fun whatsAppMissingIsUnavailable() = runTest {
        val tool = newTool()
        val u = tool.prepare(
            ToolCall("whatsapp", mapOf("action" to "read", "contact" to "Test Friend")),
            env(FakeWhatsAppScreen(), apps = emptyList()),
            now,
        ) as Unavailable
        assertEquals(ToolTexts.NO_WHATSAPP, u.message)
    }

    @Test fun screenControlOffNeedsAccessibility() = runTest {
        val tool = newTool()
        for (action in listOf("send", "read", "summarize")) {
            val args = if (action == "send") {
                mapOf("action" to action, "contact" to "Test Friend", "text" to "Hi")
            } else {
                mapOf("action" to action, "contact" to "Test Friend")
            }
            val u = tool.prepare(ToolCall("whatsapp", args), env(NoScreen), now) as Unavailable
            assertEquals(ACCESSIBILITY_PERMISSION, u.permission)
        }
    }
}

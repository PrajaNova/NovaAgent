package com.prajanova.agent.host.phone

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.prajanova.agent.core.NotesRepository
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.ToolRegistry
import com.prajanova.agent.host.phone.PreparedStep.Ready
import com.prajanova.agent.host.phone.PreparedStep.Unavailable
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
import uniffi.nova_ffi.NotesStore

@RunWith(RobolectricTestRunner::class)
class WhatsAppToolsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val now = LocalDateTime.of(2026, 12, 21, 12, 0)
    private lateinit var store: NotesStore
    private lateinit var root: File

    private val launched = mutableListOf<String>()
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

    private fun exec(screen: ScreenControl, apps: List<AppEntry> = listOf(waEntry())): ToolExecutor = ToolExecutor(
        context = app,
        registry = ToolRegistry(),
        apps = repo(apps),
        appActions = actions,
        contacts = ContactResolver(app),
        system = SystemActions(app),
        notes = NotesRepository(store) { 1L },
        reminders = { error("unused") },
        io = Dispatchers.Unconfined,
        findFiles = FindFiles(root = { root }, hasAccess = { true }, query = { _, _ -> null }),
        readFile = ReadFile(root = { root }, hasAccess = { true }, pdfText = { _, _ -> null }),
        device = { DeviceSnapshot(50, false, null, null, null, "16", "Pixel") },
        shizuku = object : ShizukuAccess {
            override fun state() = ShizukuState.UNAVAILABLE
            override fun run(command: List<String>) = false
            override fun requestPermission(onResult: (Boolean) -> Unit) = Unit
        },
        sharedRoot = { root },
        openFile = { _, _ -> true },
        screen = screen,
    )

    private fun searchFlowScreen(
        pkg: String = "com.whatsapp",
        results: List<ScreenNode> = listOf(chatRow(pkg, "Rahul", 330)),
        openedHeader: String = "Rahul",
        openedMessages: List<Pair<Boolean, String>> = listOf(false to "Hey"),
        showSendAfterType: Boolean = true,
        sendAppearsAfterReads: Int = 0,
        showOutgoingAfterSend: Boolean = true,
    ): FakeWhatsAppScreen {
        var readsSinceEntryType = 0
        var waitingForSend = false
        var sentText: String? = null
        return FakeWhatsAppScreen(
            front = pkg,
            nodes = listOf(searchBar(pkg), chatRow(pkg, "Mom", 330)),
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
                        val msgs = if (showOutgoingAfterSend && sentText != null) {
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
            },
        )
    }

    @Before fun setUp() {
        root = tmp.newFolder("emulated0")
        store = NotesStore.openInMemory()
        launched.clear()
    }

    @After fun tearDown() {
        store.close()
    }

    @Test fun opensChatThroughWhatsAppSearch() = runTest {
        val pkg = "com.whatsapp"
        val screen = searchFlowScreen(pkg = pkg, results = listOf(chatRow(pkg, "Rahul", 330)), openedHeader = "Rahul")
        val opened = openWhatsAppChat(execEnv(screen), "Rahul")
        assertTrue(opened is ChatOpen.Opened)
        assertEquals("Rahul", (opened as ChatOpen.Opened).name)
        assertEquals(listOf("$pkg:id/search_bar_inner_layout", "$pkg:id/contact_row_container"), screen.tappedIds)
        assertEquals(listOf("$pkg:id/search_input" to "Rahul"), screen.typed)
        assertTrue(screen.presses.isEmpty())
        assertEquals(listOf(pkg), launched)
    }

    @Test fun alreadyInTheChatSkipsSearch() = runTest {
        val pkg = "com.whatsapp"
        val screen = FakeWhatsAppScreen(
            front = pkg,
            nodes = chatScreenNodes(pkg, "+91 94247 86497", listOf(false to "Hello")),
        )
        val opened = openWhatsAppChat(execEnv(screen), "9424786497")
        assertTrue(opened is ChatOpen.Opened)
        assertEquals("+91 94247 86497", (opened as ChatOpen.Opened).name)
        assertTrue(screen.tappedIds.isEmpty())
        assertTrue(screen.typed.isEmpty())
        assertTrue(screen.presses.isEmpty())
    }

    @Test fun severalChatsAreListedForTheUser() = runTest {
        val pkg = "com.whatsapp"
        val screen = searchFlowScreen(
            pkg = pkg,
            results = listOf(chatRow(pkg, "Rahul Sharma", 330), chatRow(pkg, "Rahul's birthday", 540)),
        )
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("read_whatsapp_chat", mapOf("chat" to "rahul"))), now).single() as Ready
        val result = e.runAll(listOf(step)).single()
        assertEquals("Several WhatsApp chats match: 1. Rahul Sharma, 2. Rahul's birthday. Which one?", result)
        assertEquals(listOf("$pkg:id/search_bar_inner_layout"), screen.tappedIds)
    }

    @Test fun wrongHeaderStops() = runTest {
        val pkg = "com.whatsapp"
        val screen = searchFlowScreen(
            pkg = pkg,
            results = listOf(chatRow(pkg, "Rahul", 330)),
            openedHeader = "Rahul Sharma",
        )
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("send_whatsapp", mapOf("chat" to "Rahul", "text" to "Hi"))), now).single() as Ready
        val result = e.runAll(listOf(step)).single()
        assertEquals(ToolTexts.whatsappWrongChat("Rahul"), result)
        assertEquals(listOf("$pkg:id/search_input" to "Rahul"), screen.typed)
        assertTrue(screen.tappedIds.none { it == "$pkg:id/send" })
    }

    @Test fun readReturnsLastTenMessages() = runTest {
        val pkg = "com.whatsapp"
        val msgs = (1..14).map { i -> (i % 2 == 0) to "msg $i" }
        val screen = searchFlowScreen(
            pkg = pkg,
            results = listOf(chatRow(pkg, "Rahul", 330)),
            openedHeader = "Rahul",
            openedMessages = msgs,
        )
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("read_whatsapp_chat", mapOf("chat" to "Rahul"))), now).single() as Ready
        val result = e.runAll(listOf(step)).single()
        val lines = result.lines()
        assertEquals("Chat: Rahul (open on screen)", lines[0])
        assertEquals("Newest first. \"You\" is the user.", lines[1])
        assertEquals(10, lines.size - 2)
        assertTrue(lines[2].startsWith("1. ") && lines[2].contains("msg 14"))
        assertTrue(lines.last().startsWith("10. ") && lines.last().contains("msg 5"))
    }

    @Test fun readsTheOpenChatWhenNoNameIsGiven() = runTest {
        val msgs = (1..14).map { i -> (i % 2 == 0) to "msg $i" }
        for (pkg in WhatsAppScreen.PKGS) {
            launched.clear()
            val screen = FakeWhatsAppScreen(
                front = pkg,
                nodes = chatScreenNodes(pkg, "Rahul", msgs),
            )
            val e = exec(screen, apps = listOf(waEntry(pkg)))
            val step = e.prepare(listOf(ToolCall("read_whatsapp_chat", emptyMap())), now).single() as Ready
            val blankStep = ReadWhatsAppChat.prepare(
                ToolCall("read_whatsapp_chat", mapOf("chat" to "   ")),
                execEnv(screen, apps = listOf(waEntry(pkg))),
                now,
            ) as Ready
            for (s in listOf(step, blankStep)) {
                val lines = e.runAll(listOf(s)).single().lines()
                assertEquals("Chat: Rahul (open on screen)", lines[0])
                assertEquals("Newest first. \"You\" is the user.", lines[1])
                assertEquals(10, lines.size - 2)
                assertTrue(lines[2].startsWith("1. ") && lines[2].contains("msg 14"))
                assertTrue(lines.last().startsWith("10. ") && lines.last().contains("msg 5"))
            }
            assertTrue(launched.isEmpty())
            assertTrue(screen.tappedIds.isEmpty())
            assertTrue(screen.typed.isEmpty())
        }
    }

    @Test fun asksWhichChatWhenNoneIsOpen() = runTest {
        val otherApp = FakeWhatsAppScreen(
            front = "com.android.launcher",
            nodes = listOf(headerNode("com.whatsapp", "Rahul")),
        )
        val e1 = exec(otherApp)
        val s1 = e1.prepare(listOf(ToolCall("read_whatsapp_chat", emptyMap())), now).single() as Ready
        assertEquals("Which WhatsApp chat?", e1.runAll(listOf(s1)).single())

        val chatList = FakeWhatsAppScreen(
            front = "com.whatsapp",
            nodes = listOf(searchBar("com.whatsapp"), chatRow("com.whatsapp", "Mom", 330)),
        )
        val e2 = exec(chatList)
        val s2 = e2.prepare(listOf(ToolCall("read_whatsapp_chat", emptyMap())), now).single() as Ready
        assertEquals("Which WhatsApp chat?", e2.runAll(listOf(s2)).single())
        assertTrue(launched.isEmpty())
        assertTrue(chatList.tappedIds.isEmpty())
    }

    @Test fun sendCardShowsChatAndText() = runTest {
        val pkg = "com.whatsapp"
        val screen = searchFlowScreen(pkg = pkg)
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("send_whatsapp", mapOf("chat" to "Rahul", "text" to "I'll be late"))), now).single() as Ready
        assertEquals("WhatsApp Rahul: \"I'll be late\"", step.description)
        assertTrue(launched.isEmpty())
        assertTrue(screen.tappedIds.isEmpty())
        assertTrue(screen.typed.isEmpty())
    }

    @Test fun sendTypesIntoEntryAndTapsSendThenChecks() = runTest {
        val pkg = "com.whatsapp"
        val confirmed = searchFlowScreen(pkg = pkg, showOutgoingAfterSend = true)
        val e1 = exec(confirmed)
        val s1 = e1.prepare(listOf(ToolCall("send_whatsapp", mapOf("chat" to "Rahul", "text" to "I'll be late"))), now).single() as Ready
        assertEquals("Sent to Rahul: \"I'll be late\". Newest from them: \"Hey\" (10:00).", e1.runAll(listOf(s1)).single())
        assertTrue(confirmed.typed.contains("$pkg:id/entry" to "I'll be late"))
        assertTrue(confirmed.tappedIds.contains("$pkg:id/send"))

        val unconfirmed = searchFlowScreen(pkg = pkg, showOutgoingAfterSend = false)
        val e2 = exec(unconfirmed)
        val s2 = e2.prepare(listOf(ToolCall("send_whatsapp", mapOf("chat" to "Rahul", "text" to "I'll be late"))), now).single() as Ready
        assertEquals("I tapped Send but can't see the message in the chat yet.", e2.runAll(listOf(s2)).single())
        assertTrue(unconfirmed.tappedIds.contains("$pkg:id/send"))
    }

    @Test fun sendWaitsForSendToReplaceTheMic() = runTest {
        val pkg = "com.whatsapp"
        val delayedSend = searchFlowScreen(pkg = pkg, showSendAfterType = true, sendAppearsAfterReads = 2)
        val e1 = exec(delayedSend)
        val s1 = e1.prepare(listOf(ToolCall("send_whatsapp", mapOf("chat" to "Rahul", "text" to "Ping"))), now).single() as Ready
        assertEquals("Sent to Rahul: \"Ping\". Newest from them: \"Hey\" (10:00).", e1.runAll(listOf(s1)).single())
        assertTrue(delayedSend.tappedIds.contains("$pkg:id/send"))

        val noSend = searchFlowScreen(pkg = pkg, showSendAfterType = false)
        val e2 = exec(noSend)
        val s2 = e2.prepare(listOf(ToolCall("send_whatsapp", mapOf("chat" to "Rahul", "text" to "Ping"))), now).single() as Ready
        assertEquals(ToolTexts.WHATSAPP_NO_SEND, e2.runAll(listOf(s2)).single())
        assertTrue(noSend.tappedIds.none { it == "$pkg:id/send" })
    }

    @Test fun backPressesStopAtSearchAndNeverLeaveWhatsApp() = runTest {
        val pkg = "com.whatsapp"
        val alreadyOnList = searchFlowScreen(pkg = pkg)
        val opened = openWhatsAppChat(execEnv(alreadyOnList), "Rahul")
        assertTrue(opened is ChatOpen.Opened)
        assertTrue(alreadyOnList.presses.isEmpty())

        launched.clear()
        val leaves = FakeWhatsAppScreen(
            front = pkg,
            nodes = chatScreenNodes(pkg, "Bob"),
            onPress = { btn ->
                if (btn == "back") {
                    front = "com.android.launcher"
                    nodes = listOf(ScreenNode(text = "Home", bounds = ScreenRect(0, 0, 1080, 200)))
                    true
                } else {
                    false
                }
            },
        )
        // Relaunch returns to Bob again so the second back press fails instead of looping.
        val relaunchHook = object : AppActions {
            override fun launch(app: AppEntry) {
                launched += app.packageName
                leaves.front = pkg
                leaves.nodes = chatScreenNodes(pkg, "Bob")
            }
            override fun openInfo(app: AppEntry) = Unit
            override fun uninstall(app: AppEntry) = Unit
        }
        val env = execEnv(leaves, appActions = relaunchHook)
        val result = openWhatsAppChat(env, "Rahul")
        assertEquals(ChatOpen.Failed(ToolTexts.WHATSAPP_LEFT), result)
        assertEquals(listOf(pkg, pkg), launched)
        assertEquals(listOf("back", "back"), leaves.presses)
    }

    @Test fun emptyTextIsRefused() = runTest {
        val e = exec(searchFlowScreen())
        assertTrue(e.prepare(listOf(ToolCall("send_whatsapp", mapOf("chat" to "Rahul", "text" to "   "))), now).single() is Unavailable)
    }

    @Test fun whatsAppMissingIsUnavailable() = runTest {
        val e = exec(searchFlowScreen(), apps = emptyList())
        assertTrue(e.prepare(listOf(ToolCall("read_whatsapp_chat", mapOf("chat" to "Rahul"))), now).single() is Unavailable)
        assertTrue(e.prepare(listOf(ToolCall("send_whatsapp", mapOf("chat" to "Rahul", "text" to "Hi"))), now).single() is Unavailable)
    }

    @Test fun needsAccessibility() = runTest {
        val e = exec(NoScreen)
        for (call in listOf(
            ToolCall("read_whatsapp_chat", mapOf("chat" to "Rahul")),
            ToolCall("send_whatsapp", mapOf("chat" to "Rahul", "text" to "Hi")),
        )) {
            val u = e.prepare(listOf(call), now).single() as Unavailable
            assertEquals(ACCESSIBILITY_PERMISSION, u.permission)
        }
    }

    @Test fun prefersRegularWhatsAppOverBusiness() = runTest {
        val both = listOf(waEntry("com.whatsapp.w4b", "WhatsApp Business"), waEntry("com.whatsapp", "WhatsApp"))
        val screen1 = searchFlowScreen("com.whatsapp")
        assertTrue(openWhatsAppChat(execEnv(screen1, apps = both), "Rahul") is ChatOpen.Opened)
        assertEquals(listOf("com.whatsapp"), launched)

        launched.clear()
        val onlyBiz = listOf(waEntry("com.whatsapp.w4b", "WhatsApp Business"))
        val screen2 = searchFlowScreen("com.whatsapp.w4b")
        assertTrue(openWhatsAppChat(execEnv(screen2, apps = onlyBiz), "Rahul") is ChatOpen.Opened)
        assertEquals(listOf("com.whatsapp.w4b"), launched)
    }

    @Test fun formatChatIsNewestFirstAndNumbered() = runTest {
        val pkg = "com.whatsapp"
        val nodes = buildList {
            add(headerNode(pkg, "MAHENDRA BAGHEL"))
            addAll(msgNodes(pkg, "First hi", "16:15", 260, own = false))
            addAll(msgNodes(pkg, "test 1 from NovaAgent", "16:17", 400, own = true))
            addAll(msgNodes(pkg, "Hello nova", "16:17", 540, own = false))
            add(entryNode(pkg))
            add(micNode(pkg))
        }
        val screen = FakeWhatsAppScreen(front = pkg, nodes = nodes)
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("read_whatsapp_chat", emptyMap())), now).single() as Ready
        val result = e.runAll(listOf(step)).single()
        val expected = """
            Chat: MAHENDRA BAGHEL (open on screen)
            Newest first. "You" is the user.
            1. MAHENDRA BAGHEL (16:17): Hello nova
            2. You (16:17): test 1 from NovaAgent
            3. MAHENDRA BAGHEL (16:15): First hi
        """.trimIndent()
        assertEquals(expected, result)
    }

    @Test fun formatChatKeepsTenNewest() = runTest {
        val pkg = "com.whatsapp"
        val msgs = (1..12).map { i -> (i % 2 == 0) to "msg $i" }
        val screen = FakeWhatsAppScreen(front = pkg, nodes = chatScreenNodes(pkg, "Rahul", msgs))
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("read_whatsapp_chat", emptyMap())), now).single() as Ready
        val lines = e.runAll(listOf(step)).single().lines()
        assertEquals("Chat: Rahul (open on screen)", lines[0])
        assertEquals("Newest first. \"You\" is the user.", lines[1])
        assertEquals(10, lines.size - 2)
        assertTrue(lines[2].startsWith("1. ") && lines[2].contains("msg 12"))
        assertTrue(lines.last().startsWith("10. ") && lines.last().contains("msg 3"))
    }

    @Test fun sentResultNamesNewestIncoming() = runTest {
        val pkg = "com.whatsapp"
        val screen = searchFlowScreen(
            pkg = pkg,
            openedHeader = "MAHENDRA BAGHEL",
            results = listOf(chatRow(pkg, "MAHENDRA BAGHEL", 330)),
            openedMessages = listOf(false to "Hello nova"),
            showOutgoingAfterSend = true,
        )
        val e = exec(screen)
        val step = e.prepare(
            listOf(ToolCall("send_whatsapp", mapOf("chat" to "MAHENDRA BAGHEL", "text" to "test 1 from NovaAgent"))),
            now,
        ).single() as Ready
        assertEquals(
            "Sent to MAHENDRA BAGHEL: \"test 1 from NovaAgent\". Newest from them: \"Hello nova\" (10:00).",
            e.runAll(listOf(step)).single(),
        )
    }

    @Test fun sentResultWithoutIncoming() = runTest {
        val pkg = "com.whatsapp"
        val screen = searchFlowScreen(
            pkg = pkg,
            openedHeader = "Rahul",
            openedMessages = listOf(true to "Earlier"),
            showOutgoingAfterSend = true,
        )
        val e = exec(screen)
        val step = e.prepare(
            listOf(ToolCall("send_whatsapp", mapOf("chat" to "Rahul", "text" to "Ping"))),
            now,
        ).single() as Ready
        assertEquals("Sent to Rahul: \"Ping\".", e.runAll(listOf(step)).single())
    }

    @Test fun approvalTimeoutIsSixtySeconds() {
        assertEquals(60_000L, com.prajanova.agent.core.AgentEngine.TOOL_APPROVAL_TIMEOUT_MS)
    }

    private fun execEnv(
        screen: ScreenControl,
        apps: List<AppEntry> = listOf(waEntry()),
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
        notices = NoNotices,
        screen = screen,
        skills = com.prajanova.agent.core.SkillCatalog.EMPTY,
        memory = null,
        tasks = null,
    )
}

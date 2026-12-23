package com.prajanova.agent.host.apptools.notifications

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.prajanova.agent.core.NotesRepository
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.host.phone.AppScreens
import com.prajanova.agent.host.phone.BraveSearch
import com.prajanova.agent.host.phone.CalendarReader
import com.prajanova.agent.host.phone.ContactResolver
import com.prajanova.agent.host.phone.DeviceSnapshot
import com.prajanova.agent.host.phone.FileCreator
import com.prajanova.agent.host.phone.FindFiles
import com.prajanova.agent.host.phone.PageFetcher
import com.prajanova.agent.host.phone.PreparedStep.Ready
import com.prajanova.agent.host.phone.PreparedStep.Unavailable
import com.prajanova.agent.host.phone.ReadFile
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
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
class NotificationsToolTest {
    @get:Rule val tmp = TemporaryFolder()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val now = LocalDateTime.of(2026, 12, 23, 12, 0)
    private lateinit var store: NotesStore
    private lateinit var root: File

    private val summarized = mutableListOf<List<NoticeView>>()
    private val suggested = mutableListOf<Pair<List<NoticeView>, Int>>()
    private val sent = mutableListOf<Pair<Int, String>>()

    private val tool = NotificationsTool(
        summarize = { items -> summarized += items; "SUMMARY of ${items.size}" },
        suggestContext = { items, id -> suggested += items to id; "CONTEXT for $id" },
    )

    @Before fun setUp() {
        root = tmp.newFolder("root")
        store = NotesStore.openInMemory()
    }

    private fun notice(id: Int, app: String, title: String, text: String, ms: Long, canReply: Boolean = true) =
        NoticeView(id, app, title, text, ms, canReply)

    private class FakeBoard(
        private val items: List<NoticeView>,
        private val on: Boolean = true,
        private val sent: MutableList<Pair<Int, String>>,
        private val replyOk: Boolean = true,
    ) : NoticeBoard {
        var lastRecent: Pair<String?, Int>? = null
        override fun enabled() = on
        override fun recent(app: String?, limit: Int): List<NoticeView> {
            lastRecent = app to limit
            return items.filter { app == null || it.app.contains(app, ignoreCase = true) }.take(limit)
        }
        override fun find(id: Int) = items.firstOrNull { it.id == id }
        override fun reply(id: Int, text: String): Boolean {
            sent += id to text
            return replyOk
        }
    }

    // newest first, like NoticeStore.recent
    private val items = listOf(
        notice(5, "Gmail", "Boss", "report", 5_000L, canReply = false),
        notice(4, "Messages", "Mom", "dinner?", 4_000L),
        notice(3, "WhatsApp", "Mom", "call me", 3_000L),
        notice(2, "WhatsApp", "Sam", "hey", 2_000L),
        notice(1, "WhatsApp", "Sam", "old", 1_000L),
    )

    private fun env(board: NoticeBoard) = ToolEnv(
        ctx = app,
        io = Dispatchers.Unconfined,
        apps = AppRepository(FakeAppSource(emptyList<AppEntry>()), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined),
        appActions = object : AppActions {
            override fun launch(app: AppEntry) = Unit
            override fun openInfo(app: AppEntry) = Unit
            override fun uninstall(app: AppEntry) = Unit
        },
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
        notices = board,
    )

    private suspend fun prepare(board: NoticeBoard, vararg args: Pair<String, String>) =
        tool.prepare(ToolCall("notifications", args.toMap()), env(board), now)

    @Test fun summary_calls_core_with_recent() = runTest {
        val board = FakeBoard(items, sent = sent)
        val s = prepare(board, "action" to "summary") as Ready
        assertEquals("SUMMARY of 5", s.run())
        assertEquals(null to 50, board.lastRecent)
        assertEquals(items, summarized.single())
    }

    @Test fun read_filters_by_person() = runTest {
        val board = FakeBoard(items, sent = sent)
        val s = prepare(board, "action" to "read", "who" to "mom") as Ready
        val text = s.run()
        assertTrue(text, text.contains("#4 Messages · Mom: dinner?") && text.contains("#3 WhatsApp · Mom: call me"))
        assertTrue(text, !text.contains("Sam") && !text.contains("Boss"))
    }

    @Test fun read_ignores_counts_copied_from_summary() = runTest {
        for (who in listOf("Mom 2", "2 from Mom")) {
            val text = (prepare(FakeBoard(items, sent = sent), "action" to "read", "who" to who) as Ready).run()
            assertTrue("$who → $text", text.contains("Mom: dinner?") && !text.contains("Boss"))
        }
    }

    @Test fun read_none_says_no_notifications() = runTest {
        val s = prepare(FakeBoard(items, sent = sent), "action" to "read", "who" to "Zed") as Ready
        assertEquals(ToolTexts.noNotices("Zed"), s.run())
    }

    @Test fun reply_without_text_asks_and_does_not_send() = runTest {
        val s = prepare(FakeBoard(items, sent = sent), "action" to "reply", "who" to "Mom") as Unavailable
        assertEquals("What should I say to Mom?", s.message)
        assertTrue(sent.isEmpty())
    }

    @Test fun reply_by_person_picks_newest_repliable() = runTest {
        val s = prepare(FakeBoard(items, sent = sent), "action" to "reply", "who" to "Mom", "text" to "on my way") as Ready
        assertEquals("Reply to Mom on Messages: on my way", s.description)
        assertTrue(sent.isEmpty())
        assertEquals("Replied to Mom on Messages", s.run())
        assertEquals(listOf(4 to "on my way"), sent)
    }

    @Test fun reply_failure_says_so() = runTest {
        val s = prepare(FakeBoard(items, sent = sent, replyOk = false), "action" to "reply", "id" to "3", "text" to "hi") as Ready
        assertEquals(ToolTexts.replyFailed("WhatsApp"), s.run())
    }

    @Test fun reply_cannot_reply() = runTest {
        val s = prepare(FakeBoard(items, sent = sent), "action" to "reply", "id" to "5", "text" to "hi") as Unavailable
        assertEquals(ToolTexts.cantReply("Gmail"), s.message)
        assertTrue(sent.isEmpty())
    }

    @Test fun unknown_id_says_gone() = runTest {
        val s = prepare(FakeBoard(items, sent = sent), "action" to "suggest", "id" to "99") as Unavailable
        assertEquals(ToolTexts.noNotice(99), s.message)
    }

    @Test fun suggest_uses_core_context_for_target() = runTest {
        val s = prepare(FakeBoard(items, sent = sent), "action" to "suggest", "who" to "sam") as Ready
        assertEquals("CONTEXT for 2", s.run())
        assertEquals(items, suggested.single().first)
        assertEquals(2, suggested.single().second)
    }

    @Test fun suggest_without_who_takes_newest_repliable() = runTest {
        val s = prepare(FakeBoard(items, sent = sent), "action" to "suggest") as Ready
        assertEquals("CONTEXT for 4", s.run())
    }

    @Test fun suggest_unknown_person_says_no_replyable() = runTest {
        val s = prepare(FakeBoard(items, sent = sent), "action" to "suggest", "who" to "Zed") as Unavailable
        assertEquals(ToolTexts.NO_REPLYABLE, s.message)
        assertEquals("I don't see a message I can reply to.", s.message)
    }

    @Test fun no_access_asks_for_permission() = runTest {
        for (action in listOf("summary", "read", "suggest", "reply")) {
            val s = prepare(FakeBoard(items, on = false, sent = sent), "action" to action) as Unavailable
            assertEquals(NOTIFICATION_ACCESS_PERMISSION, s.permission)
            assertEquals(ToolTexts.NEED_NOTIFICATION_ACCESS, s.message)
        }
    }

    @Test fun reply_prefers_exact_title_over_contains() = runTest {
        val list = listOf(
            notice(2, "WhatsApp", "Mommy", "newer", 2_000L),
            notice(1, "WhatsApp", "Mom", "older", 1_000L),
        )
        val s = prepare(FakeBoard(list, sent = sent), "action" to "reply", "who" to "mom", "text" to "hi") as Ready
        assertEquals("Reply to Mom on WhatsApp: hi", s.description)
        s.run()
        assertEquals(listOf(1 to "hi"), sent)
    }

    @Test fun summary_who_filters_by_app() = runTest {
        val board = FakeBoard(items, sent = sent)
        val s = prepare(board, "action" to "summary", "who" to "whatsapp") as Ready
        assertEquals("SUMMARY of 3", s.run())
        assertEquals("whatsapp" to 50, board.lastRecent)
        assertTrue(summarized.single().all { it.app == "WhatsApp" })
    }

    @Test fun read_limit_defaults_to_5_and_caps_at_10() = runTest {
        val many = (1..15).map { notice(it, "WhatsApp", "P$it", "t", it * 1_000L) }.reversed()
        fun lines(vararg a: Pair<String, String>): Int = runBlocking {
            (prepare(FakeBoard(many, sent = sent), "action" to "read", *a) as Ready).run().lines().size
        }
        assertEquals(5, lines())
        assertEquals(10, lines("limit" to "50"))
        assertEquals(3, lines("limit" to "3"))
    }

    @Test fun unknown_action_is_invalid() = runTest {
        val s = prepare(FakeBoard(items, sent = sent), "action" to "dance") as Unavailable
        assertEquals(ToolTexts.invalid("unknown action"), s.message)
    }
}

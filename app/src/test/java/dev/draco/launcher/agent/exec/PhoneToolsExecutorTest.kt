package dev.draco.launcher.agent.exec

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import dev.draco.launcher.agent.exec.PreparedStep.Ready
import dev.draco.launcher.agent.exec.PreparedStep.Unavailable
import dev.draco.launcher.agent.tools.DeviceSnapshot
import dev.draco.launcher.agent.tools.FindFiles
import dev.draco.launcher.agent.tools.MAX_PDF_BYTES
import dev.draco.launcher.agent.tools.ReadFile
import dev.draco.launcher.agent.tools.SHIZUKU_PERMISSION
import dev.draco.launcher.agent.tools.ShizukuAccess
import dev.draco.launcher.agent.tools.ShizukuState
import dev.draco.launcher.apps.AppActions
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.apps.AppRepository
import dev.draco.launcher.apps.FakeAppSource
import dev.draco.launcher.notes.NotesDb
import dev.draco.launcher.notes.NotesRepository
import dev.draco.launcher.notes.ReminderScheduler
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class PhoneToolsExecutorTest {
    @get:Rule val tmp = TemporaryFolder()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val now = LocalDateTime.of(2026, 12, 15, 10, 0)
    private lateinit var db: NotesDb
    private lateinit var root: File
    private var access = true

    private class FakeShizuku(var state: ShizukuState, var ok: Boolean = true) : ShizukuAccess {
        val ran = mutableListOf<List<String>>()
        var requested = 0
        override fun state() = state
        override fun run(command: List<String>): Boolean { ran += command; return ok }
        override fun requestPermission(onResult: (Boolean) -> Unit) { requested++ }
    }

    private val shizuku = FakeShizuku(ShizukuState.READY)

    private val noActions = object : AppActions {
        override fun launch(app: AppEntry) = Unit
        override fun openInfo(app: AppEntry) = Unit
        override fun uninstall(app: AppEntry) = Unit
    }

    private lateinit var exec: ToolExecutor

    @Before fun setUp() {
        root = tmp.newFolder("emulated0")
        db = Room.inMemoryDatabaseBuilder(app, NotesDb::class.java).allowMainThreadQueries().build()
        val repo = AppRepository(FakeAppSource(emptyList()), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)
        exec = ToolExecutor(
            context = app,
            registry = ToolRegistry(),
            apps = repo,
            appActions = noActions,
            contacts = ContactResolver(app),
            system = SystemActions(app),
            notes = NotesRepository(db.dao()) { 1L },
            reminders = { error("unused") },
            io = Dispatchers.Unconfined,
            findFiles = FindFiles(root = { root }, hasAccess = { access }, query = { _, _ -> null }),
            readFile = ReadFile(root = { root }, hasAccess = { access }, pdfText = { _, _ -> null }),
            device = { DeviceSnapshot(50, false, null, null, null, "16", "Pixel") },
            shizuku = shizuku,
            sharedRoot = { root },
            openFile = { f, _ -> opened += f.path; openOk },
        )
    }

    private val opened = mutableListOf<String>()
    private var openOk = true

    @After fun tearDown() = db.close()

    private suspend fun one(tool: String, vararg args: Pair<String, String>) =
        exec.prepare(listOf(ToolCall(tool, mapOf(*args))), now).single()

    private fun handles(action: String) {
        val cn = ComponentName("handler.${action.hashCode()}", "Main")
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(cn)
        pm.addIntentFilterForActivity(cn, IntentFilter(action).apply { addCategory(Intent.CATEGORY_DEFAULT) })
    }

    // --- read-only tools: no confirm card ---

    @Test fun findFilesRunsWithoutConfirm() = runTest {
        val s = one("find_files", "query" to "invoice") as Ready
        assertFalse(s.needsConfirm)
        assertTrue(exec.runAll(listOf(s)).single().contains("No files"))
    }

    // --- find_files "showing": the pictures themselves are checked, not only their names and dates ---

    private fun screenshotRows() = android.database.MatrixCursor(FindFiles.PROJECTION).apply {
        listOf("Freeview_TV_Guide_Schedule_20251210_113417.jpg", "Home_Screen_Weather_20250314_121035.jpg", "Freeview_TV_Guide_Loading_20251210_113412.jpg")
            .forEachIndexed { i, n -> addRow(arrayOf<Any?>(n, "DCIM/Screenshots/", 100L, 300L - i, "image/jpeg")) }
    }

    private fun execShowing(look: suspend (String, String) -> String?) = ToolExecutor(
        context = app, registry = ToolRegistry(), apps = AppRepository(FakeAppSource(emptyList()), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined),
        appActions = noActions, contacts = ContactResolver(app), system = SystemActions(app),
        notes = NotesRepository(db.dao()) { 1L }, reminders = { error("unused") }, io = Dispatchers.Unconfined,
        findFiles = FindFiles(root = { root }, hasAccess = { true }, query = { _, _ -> screenshotRows() }),
        readFile = ReadFile(root = { root }, hasAccess = { true }, pdfText = { _, _ -> null }),
        device = { DeviceSnapshot(50, false, null, null, null, "16", "Pixel") },
        shizuku = shizuku, sharedRoot = { root }, openFile = { _, _ -> true }, lookAtImage = look,
    )

    @Test fun showingKeepsOnlyThePicturesTheModelSaysMatch() = runTest {
        val asked = mutableListOf<String>()
        val e = execShowing { path, q -> asked += q; if ("TV_Guide" in path) "Yes, a schedule." else "No." }
        val s = e.prepare(listOf(ToolCall("find_files", mapOf("kind" to "screenshot", "showing" to "a TV guide"))), now).single() as Ready
        assertFalse(s.needsConfirm)
        val text = e.runAll(listOf(s)).single()
        assertTrue(text, text.contains("Freeview_TV_Guide_Schedule") && text.contains("Freeview_TV_Guide_Loading"))
        assertFalse(text, text.contains("Weather"))
        assertTrue(text, text.contains("Here are the 2 files I found"))
        assertEquals(3, asked.size)
        assertTrue(asked.all { it.contains("a TV guide") })
    }

    @Test fun showingWithNoMatchSaysSoAndNamesHowManyWereChecked() = runTest {
        val e = execShowing { _, _ -> "No." }
        val s = e.prepare(listOf(ToolCall("find_files", mapOf("kind" to "screenshot", "showing" to "a map"))), now).single() as Ready
        val text = e.runAll(listOf(s)).single()
        assertTrue(text, text.contains("No files matching") && text.contains("a map"))
        assertTrue(text, text.contains("checked the 3 newest"))
    }

    @Test fun showingOnAModelWithoutVisionSaysSoInsteadOfGuessing() = runTest {
        val e = execShowing { _, _ -> null }
        val s = e.prepare(listOf(ToolCall("find_files", mapOf("kind" to "screenshot", "showing" to "a map"))), now).single() as Ready
        assertTrue(e.runAll(listOf(s)).single().contains("can't look inside pictures"))
    }

    // --- delete_files: always a tap-only card with the exact count; files go to the trash ---

    private fun execDeleting(trash: (List<File>) -> Int) = ToolExecutor(
        context = app, registry = ToolRegistry(), apps = AppRepository(FakeAppSource(emptyList()), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined),
        appActions = noActions, contacts = ContactResolver(app), system = SystemActions(app),
        notes = NotesRepository(db.dao()) { 1L }, reminders = { error("unused") }, io = Dispatchers.Unconfined,
        findFiles = FindFiles(root = { root }, hasAccess = { access }, query = { _, _ -> screenshotRows() }),
        readFile = ReadFile(root = { root }, hasAccess = { true }, pdfText = { _, _ -> null }),
        device = { DeviceSnapshot(50, false, null, null, null, "16", "Pixel") },
        shizuku = shizuku, sharedRoot = { root }, openFile = { _, _ -> true }, trash = trash,
    )

    @Test fun deleteFilesAsksWithTheExactCountThenMovesThemToTheTrash() = runTest {
        File(root, "DCIM/Screenshots").mkdirs()
        val trashed = mutableListOf<File>()
        val e = execDeleting { trashed += it; it.size }
        val s = e.prepare(listOf(ToolCall("delete_files", mapOf("kind" to "screenshot"))), now).single() as Ready
        assertTrue(s.needsConfirm)
        assertTrue(s.description, s.description.contains("3 screenshots"))
        assertTrue(trashed.isEmpty())
        assertTrue(e.runAll(listOf(s)).single().startsWith("Moved 3 to the trash"))
        assertEquals(3, trashed.size)
    }

    @Test fun deleteFilesWithNoKindOrWordsRefusesInsteadOfMatchingEverything() = runTest {
        val e = execDeleting { error("must not run") }
        assertTrue(e.prepare(listOf(ToolCall("delete_files", emptyMap())), now).single() is Unavailable)
    }

    @Test fun deleteFilesSaysWhenOnlySomeCouldBeMoved() = runTest {
        val e = execDeleting { 2 }
        val s = e.prepare(listOf(ToolCall("delete_files", mapOf("kind" to "screenshot"))), now).single() as Ready
        assertTrue(e.runAll(listOf(s)).single().startsWith("Moved 2 of 3"))
    }

    @Test fun deleteFilesWithoutAccessAsksForAllFiles() = runTest {
        access = false
        val s = execDeleting { 0 }.prepare(listOf(ToolCall("delete_files", mapOf("kind" to "screenshot"))), now).single() as Unavailable
        assertEquals(Manifest.permission.MANAGE_EXTERNAL_STORAGE, s.permission)
    }

    // --- notifications: read-only listing, and a tap-only reply that shows the exact words ---

    private fun execNotices(board: dev.draco.launcher.agent.tools.NoticeBoard) = ToolExecutor(
        context = app, registry = ToolRegistry(), apps = AppRepository(FakeAppSource(emptyList()), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined),
        appActions = noActions, contacts = ContactResolver(app), system = SystemActions(app),
        notes = NotesRepository(db.dao()) { 1L }, reminders = { error("unused") }, io = Dispatchers.Unconfined,
        findFiles = FindFiles(root = { root }, hasAccess = { true }, query = { _, _ -> null }),
        readFile = ReadFile(root = { root }, hasAccess = { true }, pdfText = { _, _ -> null }),
        device = { DeviceSnapshot(50, false, null, null, null, "16", "Pixel") },
        shizuku = shizuku, sharedRoot = { root }, openFile = { _, _ -> true }, notices = board,
    )

    private fun board(enabled: Boolean = true, sent: MutableList<String> = mutableListOf()) =
        dev.draco.launcher.agent.tools.NoticeStore(enabled = { enabled }).apply {
            add("a", "com.whatsapp", "WhatsApp", "Mom", "call me", System.currentTimeMillis()) { sent += it; true }
            add("b", "com.gmail", "Gmail", "Boss", "report", System.currentTimeMillis(), null)
        }

    @Test fun readNotificationsListsThemWithIdsWithoutConfirm() = runTest {
        val e = execNotices(board())
        val s = e.prepare(listOf(ToolCall("read_notifications", mapOf("app" to "whatsapp"))), now).single() as Ready
        assertFalse(s.needsConfirm)
        val text = e.runAll(listOf(s)).single()
        assertTrue(text, text.contains("WhatsApp · Mom: call me") && !text.contains("Boss"))
    }

    @Test fun notificationToolsAskForNotificationAccessWhenItIsOff() = runTest {
        val e = execNotices(board(enabled = false))
        val read = e.prepare(listOf(ToolCall("read_notifications", emptyMap())), now).single() as Unavailable
        assertEquals(dev.draco.launcher.agent.tools.NOTIFICATION_ACCESS_PERMISSION, read.permission)
        val reply = e.prepare(listOf(ToolCall("reply_notification", mapOf("id" to "1", "text" to "hi"))), now).single() as Unavailable
        assertEquals(dev.draco.launcher.agent.tools.NOTIFICATION_ACCESS_PERMISSION, reply.permission)
    }

    @Test fun replyNeedsATapShowsTheWordsAndSendsOnlyWhenRun() = runTest {
        val sent = mutableListOf<String>()
        val b = board(sent = sent)
        val id = b.recent("WhatsApp", 1).single().id
        val e = execNotices(b)
        val s = e.prepare(listOf(ToolCall("reply_notification", mapOf("id" to "$id", "text" to "running late"))), now).single() as Ready
        assertTrue(s.needsConfirm)
        assertEquals("Reply to Mom on WhatsApp: running late", s.description)
        assertTrue(sent.isEmpty())
        assertEquals("Replied to Mom on WhatsApp", e.runAll(listOf(s)).single())
        assertEquals(listOf("running late"), sent)
    }

    @Test fun replyRefusesAMissingNotificationOrOneWithoutAReplyAction() = runTest {
        val b = board()
        val boss = b.recent("Gmail", 1).single().id
        val e = execNotices(b)
        assertTrue(e.prepare(listOf(ToolCall("reply_notification", mapOf("id" to "999", "text" to "hi"))), now).single() is Unavailable)
        val cant = e.prepare(listOf(ToolCall("reply_notification", mapOf("id" to "$boss", "text" to "hi"))), now).single() as Unavailable
        assertTrue(cant.message, cant.message.contains("Gmail doesn't let me reply"))
    }

    // --- screen control: reading is free, acting needs a tap, passwords are never typed ---

    private class FakeScreen(var on: Boolean = true) : dev.draco.launcher.agent.tools.ScreenControl {
        val log = mutableListOf<String>()
        private val labels = mapOf(1 to "input \"Search\"", 2 to "button \"Fastest\"", 3 to "password field")
        override fun enabled() = on
        override fun read(maxLines: Int): dev.draco.launcher.agent.tools.ScreenReading = dev.draco.launcher.agent.tools.ScreenReading.Outline(
            "1. input \"Search\"\n2. button \"Fastest\"", emptyList(),
        )
        override fun describe(id: Int) = labels[id]
        override fun tap(id: Int): Boolean { log += "tap$id"; return true }
        override fun type(id: Int, text: String): Boolean { log += "type$id:$text"; return true }
        override fun scroll(forward: Boolean): Boolean { log += "scroll$forward"; return true }
        override fun press(button: String): Boolean { log += "press$button"; return true }
    }

    private fun execScreen(screen: FakeScreen) = ToolExecutor(
        context = app, registry = ToolRegistry(), apps = AppRepository(FakeAppSource(emptyList()), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined),
        appActions = noActions, contacts = ContactResolver(app), system = SystemActions(app),
        notes = NotesRepository(db.dao()) { 1L }, reminders = { error("unused") }, io = Dispatchers.Unconfined,
        findFiles = FindFiles(root = { root }, hasAccess = { true }, query = { _, _ -> null }),
        readFile = ReadFile(root = { root }, hasAccess = { true }, pdfText = { _, _ -> null }),
        device = { DeviceSnapshot(50, false, null, null, null, "16", "Pixel") },
        shizuku = shizuku, sharedRoot = { root }, openFile = { _, _ -> true }, screen = screen,
    )

    @Test fun readScreenNeedsNoTapAndReturnsTheOutline() = runTest {
        val e = execScreen(FakeScreen())
        val s = e.prepare(listOf(ToolCall("read_screen", emptyMap())), now).single() as Ready
        assertFalse(s.needsConfirm)
        assertTrue(e.runAll(listOf(s)).single().contains("2. button \"Fastest\""))
    }

    @Test fun screenToolsAskForAccessibilityWhenItIsOff() = runTest {
        val e = execScreen(FakeScreen(on = false))
        for (c in listOf(ToolCall("read_screen", emptyMap()), ToolCall("screen_tap", mapOf("id" to "1")), ToolCall("screen_scroll", mapOf("direction" to "down")))) {
            val u = e.prepare(listOf(c), now).single() as Unavailable
            assertEquals(dev.draco.launcher.agent.tools.ACCESSIBILITY_PERMISSION, u.permission)
        }
    }

    @Test fun tapAndTypeNeedATapAndActOnlyWhenRun() = runTest {
        val screen = FakeScreen()
        val e = execScreen(screen)
        val tap = e.prepare(listOf(ToolCall("screen_tap", mapOf("id" to "2"))), now).single() as Ready
        val type = e.prepare(listOf(ToolCall("screen_type", mapOf("id" to "1", "text" to "lofi"))), now).single() as Ready
        assertTrue(tap.needsConfirm && type.needsConfirm)
        assertEquals("Tap button \"Fastest\"", tap.description)
        assertEquals("Type \"lofi\" into input \"Search\"", type.description)
        assertTrue(screen.log.isEmpty())
        e.runAll(listOf(tap, type))
        assertEquals(listOf("tap2", "type1:lofi"), screen.log)
    }

    @Test fun typingIntoAPasswordFieldIsRefused() = runTest {
        val screen = FakeScreen()
        val u = execScreen(screen).prepare(listOf(ToolCall("screen_type", mapOf("id" to "3", "text" to "x"))), now).single() as Unavailable
        assertTrue(u.message, u.message.contains("never type passwords"))
        assertTrue(screen.log.isEmpty())
    }

    @Test fun anIdFromAnOldScreenIsRejected() = runTest {
        val u = execScreen(FakeScreen()).prepare(listOf(ToolCall("screen_tap", mapOf("id" to "9"))), now).single() as Unavailable
        assertTrue(u.message, u.message.contains("Read the screen again"))
    }

    @Test fun scrollAndPressNeedNoTap() = runTest {
        val screen = FakeScreen()
        val e = execScreen(screen)
        val steps = e.prepare(listOf(ToolCall("screen_scroll", mapOf("direction" to "down")), ToolCall("screen_press", mapOf("button" to "back"))), now)
        assertTrue(steps.all { it is Ready && !it.needsConfirm })
        e.runAll(steps.filterIsInstance<Ready>())
        assertEquals(listOf("scrolltrue", "pressback"), screen.log)
    }

    @Test fun findFilesWithoutQueryListsByKind() = runTest {
        val s = one("find_files", "kind" to "image") as Ready
        assertFalse(s.needsConfirm)
        assertTrue(exec.runAll(listOf(s)).single().contains("No"))
    }

    @Test fun openFileOpensASharedFileWithoutConfirm() = runTest {
        File(root, "DCIM/Screenshots").mkdirs()
        val f = File(root, "DCIM/Screenshots/Screenshot_1.jpg").apply { writeText("x") }
        val s = one("open_file", "path" to f.path) as Ready
        assertFalse(s.needsConfirm)
        assertTrue(exec.runAll(listOf(s)).single().startsWith("Opened"))
        assertEquals(listOf(f.canonicalPath), opened)
    }

    @Test fun openFileRefusesPathsOutsideSharedStorage() = runTest {
        val outside = tmp.newFolder("outside").let { File(it, "a.jpg").apply { writeText("x") } }
        assertTrue(one("open_file", "path" to outside.path) is Unavailable)
        assertTrue(one("open_file", "path" to "${root.path}/Download/missing.jpg") is Unavailable)
        assertTrue(opened.isEmpty())
    }

    @Test fun findFilesWithoutAccessAsksForAllFiles() = runTest {
        access = false
        val s = one("find_files", "query" to "invoice") as Unavailable
        assertEquals(Manifest.permission.MANAGE_EXTERNAL_STORAGE, s.permission)
    }

    @Test fun readFileReturnsTextWithoutConfirm() = runTest {
        File(root, "Documents").mkdirs()
        val f = File(root, "Documents/a.md").apply { writeText("# hi") }
        val s = one("read_file", "path" to f.path) as Ready
        assertFalse(s.needsConfirm)
        assertEquals("# hi", exec.runAll(listOf(s)).single())
    }

    @Test fun readFileMarksTruncation() = runTest {
        File(root, "Download").mkdirs()
        val f = File(root, "Download/big.txt").apply { writeText("z".repeat(9000)) }
        val out = exec.runAll(listOf(one("read_file", "path" to f.path) as Ready)).single()
        assertTrue(out.endsWith(ToolTexts.TRUNCATED))
    }

    @Test fun readFileTooLargePdfSaysSo() = runTest {
        val f = File(root, "Download/huge.pdf").apply { parentFile!!.mkdirs() }
        java.io.RandomAccessFile(f, "rw").use { it.setLength(MAX_PDF_BYTES + 1) }
        val s = one("read_file", "path" to f.path) as Unavailable
        assertNull(s.permission)
        assertEquals(ToolTexts.PDF_TOO_LARGE, s.message)
    }

    @Test fun readFileOutsideGateIsRefusedWithoutPermissionPrompt() = runTest {
        val outside = tmp.newFile("x.txt").apply { writeText("secret") }
        val s = one("read_file", "path" to outside.path) as Unavailable
        assertNull(s.permission)
        assertEquals(ToolTexts.NOT_SHARED, s.message)
    }

    @Test fun readFileWithoutAccessAsksForAllFiles() = runTest {
        access = false
        val s = one("read_file", "path" to "${root.path}/Download/a.txt") as Unavailable
        assertEquals(Manifest.permission.MANAGE_EXTERNAL_STORAGE, s.permission)
    }

    @Test fun pdfWithoutTextSaysSo() = runTest {
        File(root, "Download").mkdirs()
        val f = File(root, "Download/scan.pdf").apply { writeText("%PDF") }
        assertEquals(ToolTexts.NO_PDF_TEXT, (one("read_file", "path" to f.path) as Unavailable).message)
    }

    @Test fun deviceInfoRunsWithoutConfirm() = runTest {
        val s = one("device_info") as Ready
        assertFalse(s.needsConfirm)
        assertTrue(exec.runAll(listOf(s)).single().contains("50%"))
    }

    // --- toggle: always a confirm card ---

    @Test fun toggleWithShizukuConfirmsThenRunsCommand() = runTest {
        val s = one("toggle", "setting" to "wifi", "on" to "false") as Ready
        assertTrue(s.needsConfirm)
        assertTrue(shizuku.ran.isEmpty()) // nothing runs before the tap
        assertEquals("Wi-Fi off", exec.runAll(listOf(s)).single())
        assertEquals(listOf(listOf("svc", "wifi", "disable")), shizuku.ran)
    }

    @Test fun toggleShizukuFailureIsReported() = runTest {
        shizuku.ok = false
        val s = one("toggle", "setting" to "dark_mode", "on" to "true") as Ready
        assertEquals(ToolTexts.toggleFailed("Dark mode"), exec.runAll(listOf(s)).single())
    }

    @Test fun toggleWithoutShizukuConfirmsThenOpensSettingsPanel() = runTest {
        shizuku.state = ShizukuState.UNAVAILABLE
        handles(Settings.Panel.ACTION_WIFI)
        val s = one("toggle", "setting" to "wifi", "on" to "true") as Ready
        assertTrue(s.needsConfirm)
        val out = exec.runAll(listOf(s)).single()
        assertTrue(out, out.contains("Shizuku"))
        assertEquals(Settings.Panel.ACTION_WIFI, shadowOf(app).nextStartedActivity.action)
        assertTrue(shizuku.ran.isEmpty())
    }

    @Test fun toggleNotGrantedShowsShizukuCardAndNeverRequestsSilently() = runTest {
        shizuku.state = ShizukuState.NOT_GRANTED
        val s = one("toggle", "setting" to "bluetooth", "on" to "true") as Unavailable
        assertEquals(SHIZUKU_PERMISSION, s.permission)
        assertTrue(s.message.contains("Shizuku"))
        assertEquals(0, shizuku.requested)
    }

    @Test fun toggleArgsAreValidated() = runTest {
        assertTrue(one("toggle", "setting" to "airplane", "on" to "true") is Unavailable)
        assertTrue(one("toggle", "setting" to "wifi", "on" to "maybe") is Unavailable)
        assertTrue(one("toggle", "setting" to "wifi") is Unavailable)
        assertTrue(shizuku.ran.isEmpty())
    }
}

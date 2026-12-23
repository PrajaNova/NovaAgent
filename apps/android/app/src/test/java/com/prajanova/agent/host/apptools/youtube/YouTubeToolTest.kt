package com.prajanova.agent.host.apptools.youtube

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.prajanova.agent.core.NotesRepository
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
import com.prajanova.agent.host.phone.ToolExecutor
import com.prajanova.agent.host.phone.ToolTexts
import com.prajanova.agent.platform.apps.AppActions
import com.prajanova.agent.platform.apps.AppEntry
import com.prajanova.agent.platform.apps.AppRepository
import com.prajanova.agent.platform.apps.FakeAppSource
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import uniffi.nova_ffi.NotesStore

@RunWith(RobolectricTestRunner::class)
class YouTubeToolTest {
    @get:Rule val tmp = TemporaryFolder()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val now = LocalDateTime.of(2026, 12, 21, 12, 0)
    private lateinit var store: NotesStore
    private lateinit var root: File

    private val noActions = object : AppActions {
        override fun launch(app: AppEntry) = Unit
        override fun openInfo(app: AppEntry) = Unit
        override fun uninstall(app: AppEntry) = Unit
    }

    private fun queryBox(query: String) = ScreenNode(
        text = query,
        clickable = true,
        bounds = ScreenRect(0, 0, 1080, 120),
    )

    private fun videoCard(title: String, channel: String, top: Int) = ScreenNode(
        clickable = true,
        bounds = ScreenRect(0, top, 1080, top + 300),
        children = listOf(ScreenNode(text = title), ScreenNode(text = channel)),
    )

    private class FakeYouTubeScreen(
        var on: Boolean = true,
        var front: String? = YouTubeScreen.PKG,
        pages: List<List<ScreenNode>> = emptyList(),
        var beforeRead: () -> Unit = {},
        var onTap: FakeYouTubeScreen.(OutlineLine) -> Unit = { nodes = listOf(
            ScreenNode(desc = "Video player", clickable = true, bounds = ScreenRect(0, 0, 1080, 600), viewId = "com.google.android.youtube:id/watch_player"),
        ) },
        var onPress: FakeYouTubeScreen.(String) -> Unit = {},
    ) : ScreenControl {
        val pageList = pages.toMutableList()
        var pageIndex = 0
        var nodes: List<ScreenNode> = pages.firstOrNull().orEmpty()
        var scrolls = 0
        var backScrolls = 0
        val scrollDirs = mutableListOf<Boolean>()
        val tapped = mutableListOf<Int>()
        val tappedTitles = mutableListOf<String>()
        val presses = mutableListOf<String>()
        private var last: ScreenReading.Outline? = null
        override fun enabled() = on
        override fun frontPackage(): String? = front
        override fun read(maxLines: Int): ScreenReading {
            beforeRead()
            return ScreenReader.build(front ?: "", ScreenNode(children = nodes), maxLines, density = 1f, app = AppScreens.forPkg(front ?: ""))
                .also { last = it as? ScreenReading.Outline }
        }
        override fun tap(id: Int): Boolean {
            val line = last!!.lines.first { it.id == id }
            tapped += id
            tappedTitles += YouTubeScreen.title(line)
            onTap(line)
            return true
        }
        override fun type(id: Int, text: String) = false
        override fun scroll(forward: Boolean): Boolean {
            scrollDirs += forward
            if (forward) {
                if (pageList.isNotEmpty() && pageIndex + 1 >= pageList.size) return false
                scrolls++
                if (pageIndex + 1 < pageList.size) {
                    pageIndex++
                    nodes = pageList[pageIndex]
                }
                return true
            }
            if (pageIndex <= 0) return false
            backScrolls++
            pageIndex--
            nodes = pageList[pageIndex]
            return true
        }
        override fun press(button: String): Boolean {
            presses += button
            onPress(button)
            return true
        }
    }

    private fun installYouTube() {
        val cn = ComponentName(YouTubeScreen.PKG, "com.google.android.youtube.HomeActivity")
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(cn)
        pm.addIntentFilterForActivity(
            cn,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                addDataScheme("https")
                addDataAuthority("www.youtube.com", null)
            },
        )
    }

    private fun exec(screen: ScreenControl): ToolExecutor = ToolExecutor(
        context = app,
        registry = ToolRegistry(),
        apps = AppRepository(FakeAppSource(emptyList()), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined),
        appActions = noActions,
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

    @Before fun setUp() {
        root = tmp.newFolder("emulated0")
        store = NotesStore.openInMemory()
        YouTubeResults.query = null
        YouTubeResults.titles = emptyList()
    }

    @After fun tearDown() {
        store.close()
        YouTubeResults.query = null
        YouTubeResults.titles = emptyList()
    }

    @Test fun searchListsTopFive() = runTest {
        installYouTube()
        val cards = listOf(queryBox("lofi")) + listOf("A", "B", "C", "D", "E", "F", "G").mapIndexed { i, title ->
            videoCard(title, "ch", top = 160 + i * 320)
        }
        val screen = FakeYouTubeScreen(pages = listOf(cards))
        val step = exec(screen).prepare(listOf(ToolCall("youtube", mapOf("action" to "search", "query" to "lofi", "index" to "0"))), now).single() as Ready
        val result = exec(screen).runAll(listOf(step)).single()
        assertEquals(
            "Top two: A, and B. Which one should I play?\n1. A | ch\n2. B | ch\n3. C | ch\n4. D | ch\n5. E | ch",
            result,
        )
        assertEquals(listOf("A", "B", "C", "D", "E"), YouTubeResults.titles)
        assertEquals("lofi", YouTubeResults.query)
        assertEquals(0, screen.scrolls)
    }

    @Test fun searchKeepsChannelForLongTitlesFromParts() = runTest {
        installYouTube()
        val longTitle = "A very long song title that definitely exceeds sixty characters in length"
        val screen = FakeYouTubeScreen(pages = listOf(listOf(queryBox("long"), videoCard(longTitle, "Demo Channel", top = 160))))
        val step = exec(screen).prepare(listOf(ToolCall("youtube", mapOf("action" to "search", "query" to "long", "index" to "0"))), now).single() as Ready
        val result = exec(screen).runAll(listOf(step)).single()
        assertEquals(
            "I found ${longTitle.take(60)}. Should I play it?\n1. ${longTitle.take(60)} | Demo Channel",
            result,
        )
        assertEquals(listOf(longTitle), YouTubeResults.titles)
    }

    @Test fun searchShowsShortTitleAndCleanedChannelWhileKeepingFullTitle() = runTest {
        installYouTube()
        val pipeTitle = "Best Of Arijit Singh 2024 | Arijit Singh Hits Songs | Arijit Singh Jukebox Songs | Indian Songs"
        val screen = FakeYouTubeScreen(pages = listOf(listOf(
            queryBox("arijit"),
            videoCard(pipeTitle, "T-Series, verified", top = 160),
            videoCard("Another Mix | Part 2", "Another Mix, verified", top = 480),
        )))
        val step = exec(screen).prepare(listOf(ToolCall("youtube", mapOf("action" to "search", "query" to "arijit", "index" to "0"))), now).single() as Ready
        val result = exec(screen).runAll(listOf(step)).single()
        assertEquals(
            "Top two: Best Of Arijit Singh 2024, and Another Mix. Which one should I play?\n1. Best Of Arijit Singh 2024 | T-Series\n2. Another Mix",
            result,
        )
        assertEquals(listOf(pipeTitle, "Another Mix | Part 2"), YouTubeResults.titles)
    }

    @Test fun searchScrollsUntilFiveOrThreeScrolls() = runTest {
        installYouTube()
        val reachesFive = FakeYouTubeScreen(pages = listOf(
            listOf(queryBox("five"), videoCard("A", "ch", 160), videoCard("B", "ch", 480)),
            listOf(queryBox("five"), videoCard("B", "ch", 160), videoCard("C", "ch", 480), videoCard("D", "ch", 800)),
            listOf(queryBox("five"), videoCard("E", "ch", 160), videoCard("F", "ch", 480)),
        ))
        val e1 = exec(reachesFive)
        val s1 = e1.prepare(listOf(ToolCall("youtube", mapOf("action" to "search", "query" to "five", "index" to "0"))), now).single() as Ready
        assertEquals(
            "Top two: A, and B. Which one should I play?\n1. A | ch\n2. B | ch\n3. C | ch\n4. D | ch\n5. E | ch",
            e1.runAll(listOf(s1)).single(),
        )
        assertEquals(2, reachesFive.scrolls)

        val capsAtThree = FakeYouTubeScreen(pages = listOf(
            listOf(queryBox("few"), videoCard("A", "ch", 160)),
            listOf(queryBox("few"), videoCard("B", "ch", 160)),
            listOf(queryBox("few"), videoCard("C", "ch", 160)),
            listOf(queryBox("few"), videoCard("D", "ch", 160)),
            listOf(queryBox("few"), videoCard("E", "ch", 160)),
        ))
        val e2 = exec(capsAtThree)
        val s2 = e2.prepare(listOf(ToolCall("youtube", mapOf("action" to "search", "query" to "few", "index" to "0"))), now).single() as Ready
        assertEquals(
            "Top two: A, and B. Which one should I play?\n1. A | ch\n2. B | ch\n3. C | ch\n4. D | ch",
            e2.runAll(listOf(s2)).single(),
        )
        assertEquals(3, capsAtThree.scrolls)
    }

    @Test fun badIndexOrNoListIsRefused() = runTest {
        installYouTube()
        val e = exec(FakeYouTubeScreen())
        assertTrue(e.prepare(listOf(ToolCall("youtube", mapOf("action" to "play", "query" to "", "index" to "1"))), now).single() is Unavailable)

        YouTubeResults.query = "lofi"
        YouTubeResults.titles = listOf("A", "B", "C", "D", "E")
        val high = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "play", "query" to "", "index" to "6"))), now).single() as Unavailable
        assertTrue(high.message, high.message.contains("1 to 5"))
    }

    @Test fun playFindsCardByTitleNotPosition() = runTest {
        installYouTube()
        YouTubeResults.query = "songs"
        YouTubeResults.titles = listOf("C", "A", "B")
        val screen = FakeYouTubeScreen(pages = listOf(listOf(
            videoCard("A", "ch1", 0),
            videoCard("B", "ch2", 320),
            videoCard("C", "ch3", 640),
        )))
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "play", "query" to "", "index" to "1"))), now).single() as Ready
        assertEquals("Playing C", e.runAll(listOf(step)).single())
        assertEquals(listOf(3), screen.tapped)
        assertEquals(listOf("C"), screen.tappedTitles)
    }

    @Test fun playReopensSearchWhenYouTubeIsNotInFront() = runTest {
        installYouTube()
        YouTubeResults.query = "lofi beats"
        YouTubeResults.titles = listOf("First", "Second")
        val screen = FakeYouTubeScreen(
            front = "com.prajanova.agent",
            pages = listOf(listOf(queryBox("lofi beats"), videoCard("First", "ch1", 160), videoCard("Second", "ch2", 480))),
        )
        screen.beforeRead = { if (shadowOf(app).peekNextStartedActivity() != null) screen.front = YouTubeScreen.PKG }
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "play", "query" to "", "index" to "2"))), now).single() as Ready
        val result = e.runAll(listOf(step)).single()
        val started = shadowOf(app).nextStartedActivity
        assertNotNull(started)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(YouTubeScreen.PKG, started.`package`)
        assertEquals("https://www.youtube.com/results?search_query=lofi%20beats", started.dataString)
        assertEquals("Playing Second", result)
        assertEquals(listOf("Second"), screen.tappedTitles)
    }

    @Test fun playSaysItFailedWhenNoPlayerOpens() = runTest {
        installYouTube()
        YouTubeResults.query = "songs"
        YouTubeResults.titles = listOf("Target")
        val screen = FakeYouTubeScreen(
            pages = listOf(listOf(videoCard("Target", "ch", 0))),
            onTap = { /* player never opens */ },
        )
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "play", "query" to "", "index" to "1"))), now).single() as Ready
        assertEquals("I couldn't start Target.", e.runAll(listOf(step)).single())
        assertEquals(listOf("Target"), screen.tappedTitles)
    }

    @Test fun needsAccessibility() = runTest {
        installYouTube()
        YouTubeResults.query = "songs"
        YouTubeResults.titles = listOf("A")
        val e = exec(NoScreen)
        for (call in listOf(
            ToolCall("youtube", mapOf("action" to "search", "query" to "lofi", "index" to "0")),
            ToolCall("youtube", mapOf("action" to "play", "query" to "", "index" to "1")),
            ToolCall("youtube", mapOf("action" to "list", "query" to "", "index" to "0")),
            ToolCall("youtube", mapOf("action" to "back", "query" to "", "index" to "0")),
        )) {
            val u = e.prepare(listOf(call), now).single() as Unavailable
            assertEquals(ACCESSIBILITY_PERMISSION, u.permission)
        }
    }

    @Test fun searchIgnoresAStaleScreenUntilTheQueryShows() = runTest {
        installYouTube()
        var reads = 0
        val screen = FakeYouTubeScreen()
        screen.beforeRead = {
            reads++
            screen.nodes = if (reads <= 2) {
                listOf(videoCard("Old Video 1", "oldCh", 160), videoCard("Old Video 2", "oldCh", 480))
            } else {
                listOf(queryBox("New Query"), videoCard("Fresh A", "newCh", 160), videoCard("Fresh B", "newCh", 480))
            }
        }
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "search", "query" to "new query", "index" to "0"))), now).single() as Ready
        val result = e.runAll(listOf(step)).single()
        assertEquals(
            "Top two: Fresh A, and Fresh B. Which one should I play?\n1. Fresh A | newCh\n2. Fresh B | newCh",
            result,
        )
        assertEquals(listOf("Fresh A", "Fresh B"), YouTubeResults.titles)
        assertTrue("expected at least 3 reads, got $reads", reads >= 3)
    }

    @Test fun playDoesNotWaitOnAPlayingWatchPage() = runTest {
        installYouTube()
        YouTubeResults.query = "lofi beats"
        YouTubeResults.titles = listOf("Target")
        var reads = 0
        var timeAtReopen: Long? = null
        val screen = FakeYouTubeScreen(front = YouTubeScreen.PKG)
        screen.beforeRead = {
            reads++
            if (shadowOf(app).peekNextStartedActivity() == null) {
                screen.nodes = listOf(
                    ScreenNode(desc = "Video player", clickable = true, bounds = ScreenRect(0, 0, 1080, 600), viewId = "com.google.android.youtube:id/watch_player"),
                    ScreenNode(text = "0:0$reads", bounds = ScreenRect(0, 620, 200, 680)),
                )
            } else {
                if (timeAtReopen == null) timeAtReopen = currentTime
                if (screen.tapped.isEmpty()) {
                    screen.nodes = listOf(queryBox("lofi beats"), videoCard("Target", "ch", 160))
                }
            }
        }
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "play", "query" to "", "index" to "1"))), now).single() as Ready
        val result = e.runAll(listOf(step)).single()
        assertEquals("Playing Target", result)
        assertEquals(0L, timeAtReopen)
        assertTrue("expected < 6000ms virtual time, got $currentTime", currentTime < 6_000L)
        assertNotNull(shadowOf(app).nextStartedActivity)
        assertEquals(listOf("Target"), screen.tappedTitles)
    }

    @Test fun searchScrollsBackToTopAfterCollecting() = runTest {
        installYouTube()
        val screen = FakeYouTubeScreen(pages = listOf(
            listOf(queryBox("mix"), videoCard("A", "ch", 160)),
            listOf(queryBox("mix"), videoCard("B", "ch", 160)),
            listOf(queryBox("mix"), videoCard("C", "ch", 160)),
            listOf(queryBox("mix"), videoCard("D", "ch", 160), videoCard("E", "ch", 480)),
        ))
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "search", "query" to "mix", "index" to "0"))), now).single() as Ready
        val result = e.runAll(listOf(step)).single()
        assertEquals(
            "Top two: A, and B. Which one should I play?\n1. A | ch\n2. B | ch\n3. C | ch\n4. D | ch\n5. E | ch",
            result,
        )
        assertEquals(3, screen.scrolls)
        assertEquals(3, screen.backScrolls)
        assertEquals(0, screen.pageIndex)
        assertEquals(listOf(true, true, true, false, false, false), screen.scrollDirs)
    }

    @Test fun playScrollsBackToFindCardWhenReopenKeepsScrollPosition() = runTest {
        installYouTube()
        YouTubeResults.query = "mix"
        YouTubeResults.titles = listOf("First", "Second", "Third", "Fourth")
        val screen = FakeYouTubeScreen(
            front = "com.prajanova.agent",
            pages = listOf(
                listOf(queryBox("mix"), videoCard("First", "ch", 160)),
                listOf(queryBox("mix"), videoCard("Second", "ch", 160)),
                listOf(queryBox("mix"), videoCard("Third", "ch", 160)),
                listOf(queryBox("mix"), videoCard("Fourth", "ch", 160)),
            ),
        )
        // Simulate YouTube keeping its scrolled position when the same search URL is reopened.
        screen.pageIndex = 3
        screen.nodes = screen.pageList[3]
        screen.beforeRead = { if (shadowOf(app).peekNextStartedActivity() != null) screen.front = YouTubeScreen.PKG }

        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "play", "query" to "", "index" to "1"))), now).single() as Ready
        assertEquals("Playing First", e.runAll(listOf(step)).single())
        assertEquals(listOf(false, false, false), screen.scrollDirs)
        assertEquals(3, screen.backScrolls)
        assertEquals(0, screen.scrolls)
        assertEquals(listOf("First"), screen.tappedTitles)
    }

    @Test fun playScrollsBackThenForwardToFindCardWhenReopenKeepsScrollPosition() = runTest {
        installYouTube()
        YouTubeResults.query = "mix"
        YouTubeResults.titles = listOf("First", "Second", "Third", "Fourth")
        val screen = FakeYouTubeScreen(
            front = "com.prajanova.agent",
            pages = listOf(
                listOf(queryBox("mix"), videoCard("First", "ch", 160)),
                listOf(queryBox("mix"), videoCard("Second", "ch", 160)),
                listOf(queryBox("mix"), videoCard("Third", "ch", 160)),
                listOf(queryBox("mix"), videoCard("Fourth", "ch", 160)),
            ),
        )
        screen.pageIndex = 1
        screen.nodes = screen.pageList[1]
        screen.beforeRead = { if (shadowOf(app).peekNextStartedActivity() != null) screen.front = YouTubeScreen.PKG }

        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "play", "query" to "", "index" to "4"))), now).single() as Ready
        assertEquals("Playing Fourth", e.runAll(listOf(step)).single())
        assertEquals(listOf(false, false, true, true, true), screen.scrollDirs)
        assertEquals(listOf("Fourth"), screen.tappedTitles)
    }

    @Test fun youtubeMissingIsUnavailable() = runTest {
        YouTubeResults.query = "songs"
        YouTubeResults.titles = listOf("A")
        val e = exec(FakeYouTubeScreen())
        assertNull(shadowOf(app).nextStartedActivity)
        assertTrue(e.prepare(listOf(ToolCall("youtube", mapOf("action" to "search", "query" to "lofi", "index" to "0"))), now).single() is Unavailable)
        assertTrue(e.prepare(listOf(ToolCall("youtube", mapOf("action" to "play", "query" to "", "index" to "1"))), now).single() is Unavailable)
    }

    @Test fun backRefusedWhenYouTubeNotInFront() = runTest {
        val screen = FakeYouTubeScreen(front = "com.other.app")
        val u = exec(screen).prepare(listOf(ToolCall("youtube", mapOf("action" to "back", "query" to "", "index" to "0"))), now).single() as Unavailable
        assertEquals("YouTube isn't open.", u.message)
        assertTrue(screen.presses.isEmpty())
    }

    @Test fun backListsVideosWhenItLandsOnResults() = runTest {
        YouTubeResults.query = "old"
        YouTubeResults.titles = listOf("Old")
        val screen = FakeYouTubeScreen(
            front = YouTubeScreen.PKG,
            pages = listOf(listOf(ScreenNode(desc = "Video player", clickable = true, bounds = ScreenRect(0, 0, 1080, 600), viewId = "com.google.android.youtube:id/watch_player"))),
            onPress = {
                nodes = listOf(
                    videoCard("A", "ch1", 160),
                    videoCard("B", "ch2", 480),
                )
            },
        )
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "back", "query" to "", "index" to "0"))), now).single() as Ready
        val result = e.runAll(listOf(step)).single()
        assertEquals("Top two: A, and B. Which one should I play?\n1. A | ch1\n2. B | ch2", result)
        assertEquals(listOf("back"), screen.presses)
        assertNull(YouTubeResults.query)
        assertEquals(listOf("A", "B"), YouTubeResults.titles)
    }

    @Test fun playAfterListUsesScreenNotSearch() = runTest {
        val screen = FakeYouTubeScreen(
            front = YouTubeScreen.PKG,
            pages = listOf(listOf(
                videoCard("A", "ch1", 160),
                videoCard("B", "ch2", 480),
                videoCard("C", "ch3", 800),
            )),
        )
        val e = exec(screen)
        val listStep = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "list", "query" to "", "index" to "0"))), now).single() as Ready
        assertEquals(
            "Top two: A, and B. Which one should I play?\n1. A | ch1\n2. B | ch2\n3. C | ch3",
            e.runAll(listOf(listStep)).single(),
        )
        assertNull(YouTubeResults.query)
        val playStep = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "play", "query" to "", "index" to "2"))), now).single() as Ready
        assertEquals("Playing B", e.runAll(listOf(playStep)).single())
        assertEquals(listOf("B"), screen.tappedTitles)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun playWithoutIndexResumes() = runTest {
        val e = exec(NoScreen)
        val step = YouTubeTool.prepare(ToolCall("youtube", mapOf("action" to "play")), toolEnv(NoScreen), now) as Ready
        assertEquals("Playing.", e.runAll(listOf(step)).single())
    }

    @Test fun resumeSendsPlayKey() = runTest {
        val e = exec(NoScreen)
        val step = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "resume", "query" to "", "index" to "1"))), now).single() as Ready
        assertEquals("Playing.", e.runAll(listOf(step)).single())
        val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val events = shadowOf(audio).dispatchedMediaKeyEvents
        assertEquals(2, events.size)
        assertTrue(events.all { it.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY })
    }

    @Test fun playIndexZeroIsBadIndex() = runTest {
        YouTubeResults.query = "lofi"
        YouTubeResults.titles = listOf("A", "B")
        val e = exec(FakeYouTubeScreen())
        val u = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "play", "query" to "", "index" to "0"))), now).single() as Unavailable
        assertEquals(ToolTexts.youtubeBadIndex(2), u.message)
    }

    @Test fun pauseIgnoresQuery() = runTest {
        val e = exec(NoScreen)
        val step = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "pause", "query" to "pause", "index" to "0"))), now).single() as Ready
        assertEquals("Paused.", e.runAll(listOf(step)).single())
    }

    @Test fun listIgnoresIndexAndQuery() = runTest {
        val screen = FakeYouTubeScreen(
            front = YouTubeScreen.PKG,
            pages = listOf(listOf(videoCard("A", "ch1", 160), videoCard("B", "ch2", 480))),
        )
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "list", "query" to "junk", "index" to "99"))), now).single() as Ready
        assertEquals(
            "Top two: A, and B. Which one should I play?\n1. A | ch1\n2. B | ch2",
            e.runAll(listOf(step)).single(),
        )
    }

    @Test fun registryAcceptsEmptyQueryAndZeroIndexForPause() {
        assertNull(
            ToolRegistry().validate(
                ToolCall("youtube", mapOf("action" to "pause", "query" to "", "index" to "0")),
            ),
        )
    }

    @Test fun listWithNoVideosClearsList() = runTest {
        YouTubeResults.query = "old"
        YouTubeResults.titles = listOf("Old")
        val screen = FakeYouTubeScreen(
            front = YouTubeScreen.PKG,
            pages = listOf(listOf(ScreenNode(text = "Settings", bounds = ScreenRect(0, 100, 400, 180)))),
        )
        val e = exec(screen)
        val step = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "list", "query" to "", "index" to "0"))), now).single() as Ready
        assertEquals("I can't see any videos on this YouTube screen.", e.runAll(listOf(step)).single())
        assertTrue(YouTubeResults.titles.isEmpty())
        assertNull(YouTubeResults.query)
    }

    private fun toolEnv(screen: ScreenControl): ToolEnv = ToolEnv(
        ctx = app,
        io = Dispatchers.Unconfined,
        apps = AppRepository(FakeAppSource(emptyList()), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined),
        appActions = noActions,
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
        notices = NoNotices,
        screen = screen,
    )

    @Test fun unknownActionIsInvalid() = runTest {
        val u = YouTubeTool.prepare(ToolCall("youtube", mapOf("action" to "dislike")), toolEnv(FakeYouTubeScreen()), now) as Unavailable
        assertEquals(ToolTexts.invalid("unknown action"), u.message)
    }

    @Test fun playAcceptsStringIndex() = runTest {
        installYouTube()
        val screen = FakeYouTubeScreen(pages = listOf(listOf(
            queryBox("lofi"),
            videoCard("First", "ch1", 160),
            videoCard("Second", "ch2", 480),
        )))
        val e = exec(screen)
        val searchStep = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "search", "query" to "lofi", "index" to "0"))), now).single() as Ready
        e.runAll(listOf(searchStep))
        val playStep = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "play", "query" to "", "index" to "2"))), now).single() as Ready
        assertEquals("Playing Second", e.runAll(listOf(playStep)).single())
        assertEquals(listOf("Second"), screen.tappedTitles)
    }

    @Test fun pauseSaysPaused() = runTest {
        val e = exec(NoScreen)
        val step = e.prepare(listOf(ToolCall("youtube", mapOf("action" to "pause", "query" to "", "index" to "0"))), now).single() as Ready
        assertEquals("Paused.", e.runAll(listOf(step)).single())
    }
}

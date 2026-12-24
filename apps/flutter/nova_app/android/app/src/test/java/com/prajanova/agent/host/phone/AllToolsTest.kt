package com.prajanova.agent.host.phone

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.NotesRepository
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.ToolRegistry
import com.prajanova.agent.host.phone.PreparedStep.Ready
import com.prajanova.agent.host.phone.PreparedStep.Unavailable
import com.prajanova.agent.platform.apps.AppActions
import com.prajanova.agent.platform.apps.AppEntry
import com.prajanova.agent.platform.apps.AppRepository
import com.prajanova.agent.platform.apps.FakeAppSource
import com.prajanova.agent.platform.apps.appEntryOf
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uniffi.nova_ffi.NotesStore

@RunWith(RobolectricTestRunner::class)
class AllToolsTest {
    private val now = LocalDateTime.of(2026, 12, 23, 10, 0)

    private fun lockedExecutor(locked: Boolean): Pair<ToolExecutor, NotesStore> {
        val app: Application = ApplicationProvider.getApplicationContext()
        val store = NotesStore.openInMemory()
        val apps = AppRepository(
            FakeAppSource(listOf(appEntryOf("Spotify", "com.spotify", "Main", 0L, false))),
            CoroutineScope(Dispatchers.Unconfined),
            Dispatchers.Unconfined,
        ).apply { start() }
        val noActions = object : AppActions {
            override fun launch(app: AppEntry) = Unit
            override fun openInfo(app: AppEntry) = Unit
            override fun uninstall(app: AppEntry) = Unit
        }
        val exec = ToolExecutor(
            context = app,
            registry = ToolRegistry(),
            apps = apps,
            appActions = noActions,
            contacts = ContactResolver(app),
            system = SystemActions(app),
            notes = NotesRepository(store) { 1L },
            reminders = { error("unused") },
            io = Dispatchers.Unconfined,
            isLocked = { locked },
        )
        return exec to store
    }

    @Test
    fun lockedOpenAppIsUnavailable() = runTest {
        val (exec, store) = lockedExecutor(locked = true)
        try {
            val step = exec.prepare(listOf(ToolCall("open_app", mapOf("name" to "Spotify"))), now).single()
            assertEquals(Unavailable("Unlock your phone first."), step)
        } finally {
            store.close()
        }
    }

    @Test
    fun lockedGetTimeStillReady() = runTest {
        val (exec, store) = lockedExecutor(locked = true)
        try {
            val step = exec.prepare(listOf(ToolCall("get_time", emptyMap())), now).single()
            assertTrue(step is Ready)
        } finally {
            store.close()
        }
    }

    @Test
    fun appToolsNeedUnlocked() {
        val mustUnlock = setOf(
            "open_app",
            "open_link",
            "open_file",
            "open_settings",
            "navigate",
            "read_screen",
            "use_app",
            "screen_confirm",
            "youtube",
            "whatsapp",
        )
        val byName = ALL_TOOLS.associateBy { it.spec.name }
        for (name in mustUnlock) {
            assertTrue("$name should require unlocked phone", byName.getValue(name).needsUnlocked)
        }
        for (name in listOf("get_time", "flashlight", "note", "set_alarm", "set_timer")) {
            assertFalse("$name should work on a locked phone", byName.getValue(name).needsUnlocked)
        }
    }
    @Test
    fun everyToolHasAUniqueName() {
        assertEquals(ALL_TOOLS.size, ALL_TOOLS.map { it.spec.name }.toSet().size)
    }

    @Test
    fun callAndMessageAreContactTools() {
        assertTrue(Call is ContactTool)
        assertTrue(Message is ContactTool)
        assertEquals(setOf("phone_call", "message"), ALL_TOOLS.filterIsInstance<ContactTool>().map { it.spec.name }.toSet())
    }

    @Test
    fun everyRustToolSpecIsInAllTools() {
        assertEquals(CoreHolder.allToolSpecs().map { it.name }.toSet(), ALL_TOOLS.map { it.spec.name }.toSet())
    }

    @Test
    fun theAlwaysOfferedToolsAreCore() {
        assertEquals(setOf("open_app", "set_alarm", "set_timer", "search_tools", "get_time", "skill_read"), ALL_TOOLS.filter { it.core }.map { it.spec.name }.toSet())
    }

    @Test
    fun onlyPhotosVideosAndAudioCanGoToTheTrash() {
        assertTrue(trashable("image/png") && trashable("video/mp4") && trashable("audio/mpeg"))
        assertTrue(!trashable("application/pdf") && !trashable("text/plain"))
    }

    @Test
    fun routeOptionsKeepTimesDistancesAndViaLines() {
        val labels = listOf("Directions", "Your location", "25 min", "12 km", "via NH48", "1 h 5 min", "Start", "via Ring Rd", "25 min")
        assertEquals(listOf("25 min", "12 km", "via NH48", "1 h 5 min", "via Ring Rd"), CompareRoutes.routeOptions(labels))
    }

    @Test
    fun severalMatchingPlacesAreListedForTheUserToChoose() {
        val labels = listOf("Choose destination", "Close", "button", "Layers", "Singapore Changi Airport", "Directions to Singapore Changi Airport", "T1 Arrival")
        assertEquals(listOf("Singapore Changi Airport", "T1 Arrival"), CompareRoutes.placeChoices(labels))
        assertTrue(CompareRoutes.placeChoices(listOf("25 min", "via NH48")).isEmpty())
    }

    @Test
    fun mapsRouteCardsWinOverGenericLines() {
        val labels = listOf(
            "Alternate route 19 minutes via Balestier Rd, no tolls",
            "Selected route 14 minutes via Balestier Rd and Republic Ave, has tolls",
            "Driving mode: 14 minutes", "14 min", "(6.1\u00a0km)", "Walking mode: 1 hour 29 minutes",
        )
        assertEquals(
            listOf(
                "Selected: 14 minutes via Balestier Rd and Republic Ave, has tolls",
                "Alternative: 19 minutes via Balestier Rd, no tolls",
            ),
            CompareRoutes.routeOptions(labels).map { it.replace(" 6.1\u00a0km", "") },
        )
    }

    @Test
    fun mapsTransitCardsNameTheBusAndWhenItLeaves() {
        val labels = listOf(
            "Public transport mode: 1 hour 16 minutes", "Refresh", "Duration 1 hr 17 min", "1h", "17m", "11:23 \u2013 12:39",
            "Walk for 5 min, then Bus, \u200b145, then Walk for 5 min, then Underground, \u200bEW", "5", "145",
            "in 6 min (live) from Bef Balestier Plaza Also scheduled at 11:37, 11:52",
            "Duration 1 hr 16 min", "11:24 \u2013 12:39", "Walk for 5 min, then Bus, \u200b130, then Underground, \u200bEW",
            "in 7 min (live) from Bef Balestier Plaza Also in 17 min (live)", "Your location",
        )
        val out = CompareRoutes.routeOptions(labels)
        assertEquals(2, out.size)
        assertTrue(out[0], out[0].startsWith("1 hr 17 min (11:23\u201312:39)") && "Bus 145" in out[0] && "in 6 min (live) from Bef Balestier Plaza" in out[0])
        assertTrue(out[1], "Bus 130" in out[1])
    }

    @Test
    fun getTimeFormatsLocalTimeWithZone() {
        val t = LocalDateTime.of(2026, 12, 24, 18, 0)
        assertEquals(
            "It is 18:00 on Thursday 24 December 2026 (UTC+08:00).",
            GetTime.formatTime(t, ZoneId.of("Asia/Singapore")),
        )
        assertEquals(
            "It is 18:00 on Thursday 24 December 2026 (UTC).",
            GetTime.formatTime(t, ZoneId.of("UTC")),
        )
    }
}

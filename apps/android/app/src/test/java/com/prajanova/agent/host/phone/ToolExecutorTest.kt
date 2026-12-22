package com.prajanova.agent.host.phone

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import uniffi.nova_ffi.TurnSource
import com.prajanova.agent.core.ToolRegistry
import com.prajanova.agent.host.phone.PreparedStep.ChooseContact
import com.prajanova.agent.host.phone.PreparedStep.Ready
import com.prajanova.agent.host.phone.PreparedStep.Unavailable
import com.prajanova.agent.platform.apps.AppActions
import com.prajanova.agent.platform.apps.AppEntry
import com.prajanova.agent.platform.apps.AppRepository
import com.prajanova.agent.platform.apps.FakeAppSource
import com.prajanova.agent.platform.apps.appEntryOf
import com.prajanova.agent.core.NotesRepository
import com.prajanova.agent.platform.schedule.ReminderScheduler
import uniffi.nova_ffi.NotesStore
import java.time.LocalDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ToolExecutorTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val now = LocalDateTime.of(2026, 12, 14, 10, 0)
    private lateinit var store: NotesStore
    private lateinit var notes: NotesRepository
    private lateinit var exec: ToolExecutor
    private val launched = mutableListOf<AppEntry>()

    private val actions = object : AppActions {
        override fun launch(app: AppEntry) { launched += app }
        override fun openInfo(app: AppEntry) = Unit
        override fun uninstall(app: AppEntry) = Unit
    }

    @Before fun setUp() {
        Robolectric.buildContentProvider(FakeContactsProvider::class.java).create(ContactsContract.AUTHORITY)
        FakeContactsProvider.rows = emptyList()
        store = NotesStore.openInMemory()
        notes = NotesRepository(store) { 1L }
        val repo = AppRepository(
            FakeAppSource(
                listOf(
                    appEntryOf("Spotify", "com.spotify", "Main", 0L, false),
                    appEntryOf("Gmail", "com.google.gmail", "Main", 10L, true),
                    appEntryOf("Gmail", "com.google.gmail", "Main", 0L, false),
                ),
            ),
            CoroutineScope(Dispatchers.Unconfined),
            Dispatchers.Unconfined,
        )
        repo.start()
        exec = ToolExecutor(
            context = app,
            registry = ToolRegistry(),
            apps = repo,
            appActions = actions,
            contacts = ContactResolver(app),
            system = SystemActions(app),
            notes = notes,
            reminders = { ReminderScheduler(app, WorkManager.getInstance(app)) },
            io = Dispatchers.Unconfined,
            // Offline: a blank token means web_search never touches the network (it reports it isn't set up).
            search = BraveSearch("", "https://example.invalid/"),
        )
    }

    @After fun tearDown() = store.close()

    /** Registers a fake activity handling [action] (and [scheme], if given). */
    private fun handles(action: String, scheme: String? = null) {
        val cn = ComponentName("handler.${action.hashCode()}.${scheme ?: ""}", "Main")
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(cn)
        pm.addIntentFilterForActivity(
            cn,
            IntentFilter(action).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                if (scheme != null) addDataScheme(scheme)
            },
        )
    }

    private fun nextStarted(): Intent = shadowOf(app).nextStartedActivity

    private suspend fun one(tool: String, vararg args: Pair<String, String>) =
        exec.prepare(listOf(ToolCall(tool, mapOf(*args))), now).single()

    @Test fun timerFiresIntentWithoutConfirm() = runTest {
        handles(AlarmClock.ACTION_SET_TIMER)
        val s = one("set_timer", "seconds" to "600") as Ready
        assertFalse(CoreHolder.requiresConfirm("set_timer", source = TurnSource.LOCAL))
        assertEquals(listOf("Timer set for 10 min"), exec.runAll(listOf(s)))
        val i = nextStarted()
        assertEquals(AlarmClock.ACTION_SET_TIMER, i.action)
        assertEquals(600, i.getIntExtra(AlarmClock.EXTRA_LENGTH, 0))
        assertTrue(i.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false))
        assertTrue(i.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test fun alarmSetsHourMinutesAndLabel() = runTest {
        handles(AlarmClock.ACTION_SET_ALARM)
        val s = one("set_alarm", "time" to "07:05", "label" to "gym") as Ready
        assertEquals(listOf("Alarm set for 07:05"), exec.runAll(listOf(s)))
        val i = nextStarted()
        assertEquals(7, i.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
        assertEquals(5, i.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
        assertEquals("gym", i.getStringExtra(AlarmClock.EXTRA_MESSAGE))
        assertTrue(i.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false))
    }

    @Test fun unresolvedIntentIsUnavailable() = runTest {
        val s = one("set_timer", "seconds" to "60") as Unavailable
        assertEquals("No app can do that", s.message)
    }

    @Test fun messageNeedsConfirmAndPrefills() = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        FakeContactsProvider.rows = listOf("Mom" to "+911")
        handles(Intent.ACTION_SENDTO, "smsto")
        val s = one("message", "who" to "Mom", "text" to "on my way") as Ready
        assertTrue(CoreHolder.requiresConfirm("message", source = TurnSource.LOCAL))
        assertEquals("Text Mom (+911): on my way", s.description)
        exec.runAll(listOf(s))
        val i = nextStarted()
        assertEquals(Intent.ACTION_SENDTO, i.action)
        assertEquals("smsto", i.data!!.scheme)
        assertEquals("+911", i.data!!.schemeSpecificPart)
        assertEquals("on my way", i.getStringExtra("sms_body"))
    }

    @Test fun emailNeedsConfirmAndOpensTheMailComposerWithTheDraft() = runTest {
        handles(Intent.ACTION_SENDTO, "mailto")
        val s = one("send_email", "to" to "boss@example.com", "subject" to "Late", "body" to "Running 10 min late") as Ready
        assertTrue(CoreHolder.requiresConfirm("send_email", source = TurnSource.LOCAL))
        assertEquals("Email boss@example.com: Late", s.description)
        exec.runAll(listOf(s))
        val i = nextStarted()
        assertEquals(Intent.ACTION_SENDTO, i.action)
        assertEquals("mailto", i.data!!.scheme)
        assertEquals("boss@example.com", i.getStringArrayExtra(Intent.EXTRA_EMAIL)!!.single())
        assertEquals("Late", i.getStringExtra(Intent.EXTRA_SUBJECT))
        assertEquals("Running 10 min late", i.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test fun emailToANameWithNoStoredAddressAsksForTheAddress() = runTest {
        handles(Intent.ACTION_SENDTO, "mailto")
        val s = one("send_email", "to" to "Nobody", "body" to "hi") as Unavailable
        assertTrue(s.message, s.message.contains("email address for Nobody"))
    }

    @Test fun callFoundRequiresConfirm() = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        FakeContactsProvider.rows = listOf("Mom" to "+911")
        handles(Intent.ACTION_DIAL, "tel")
        val s = one("phone_call", "who" to "Mom") as Ready
        assertTrue(CoreHolder.requiresConfirm("phone_call", source = TurnSource.LOCAL))
        assertEquals(listOf("Calling Mom"), exec.runAll(listOf(s)))
        val i = nextStarted()
        assertEquals(Intent.ACTION_DIAL, i.action)
        assertEquals("+911", i.data!!.schemeSpecificPart)
    }

    @Test fun callAmbiguousAsksChoice() = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        FakeContactsProvider.rows = listOf("Mom" to "555 0100", "Mom" to "555 0199")
        handles(Intent.ACTION_DIAL, "tel")
        val s = one("phone_call", "who" to "Mom") as ChooseContact
        assertEquals(2, s.options.size)
        assertEquals("phone_call", s.call.tool)
        val chosen = exec.prepareChosen(s.call, s.options[1]) as Ready
        exec.runAll(listOf(chosen))
        assertEquals("555 0199", nextStarted().data!!.schemeSpecificPart)
    }

    @Test fun contactsPermissionMissing() = runTest {
        val s = one("phone_call", "who" to "Mom") as Unavailable
        assertEquals(Manifest.permission.READ_CONTACTS, s.permission)
    }

    @Test fun contactNotFound() = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        val s = one("phone_call", "who" to "Nobody") as Unavailable
        assertNull(s.permission)
    }

    @Test fun openMissingAppIsUnavailable() = runTest {
        val s = one("open_app", "name" to "Netflix") as Unavailable
        assertEquals("No app called Netflix", s.message)
        assertTrue(launched.isEmpty())
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun openAppPrefersPersonal() = runTest {
        val s = one("open_app", "name" to "gmail") as Ready
        assertEquals(listOf("Opening Gmail"), exec.runAll(listOf(s)))
        assertEquals(0L, launched.single().userSerial)
    }

    @Test fun openAppSubsequenceIsNotEnough() = runTest {
        assertTrue(one("open_app", "name" to "sptfy") is Unavailable)
    }

    @Test fun deleteUnknownNote() = runTest {
        assertTrue(one("delete_note", "id" to "99") is Unavailable)
    }

    @Test fun deleteNoteConfirms() = runTest {
        val id = notes.add("milk")
        val s = one("delete_note", "id" to id.toString()) as Ready
        assertTrue(CoreHolder.requiresConfirm("delete_note", source = TurnSource.LOCAL))
        assertEquals(listOf("Note deleted"), exec.runAll(listOf(s)))
        assertTrue(notes.list().isEmpty())
    }

    @Test fun noteAndListNotes() = runTest {
        val save = one("note", "text" to "buy milk") as Ready
        assertEquals(listOf("Note saved"), exec.runAll(listOf(save)))
        val id = notes.list().single().id
        val list = one("list_notes") as Ready
        assertEquals(listOf("#$id buy milk"), exec.runAll(listOf(list)))
    }

    @Test fun remindPastTime() = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val s = one("remind", "text" to "x", "at" to "2026-12-14T09:00") as Unavailable
        assertEquals("That time has passed", s.message)
    }

    @Test fun remindNeedsNotificationPermission() = runTest {
        val s = one("remind", "text" to "x", "at" to "2026-12-14T18:00") as Unavailable
        assertEquals(Manifest.permission.POST_NOTIFICATIONS, s.permission)
    }

    @Test fun remindSchedules() = runTest {
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().build())
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val s = one("remind", "text" to "x", "at" to "2026-12-14T18:00") as Ready
        exec.runAll(listOf(s))
        assertEquals(1, shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.size)
    }

    @Test fun webSearchDefersQueryUntilRun() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setBody("""{"web":{"results":[{"title":"T","url":"https://e.com","description":"S"}]}}"""))
            val searchExec = ToolExecutor(
                context = app,
                registry = ToolRegistry(),
                apps = AppRepository(FakeAppSource(emptyList()), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined),
                appActions = actions,
                contacts = ContactResolver(app),
                system = SystemActions(app),
                notes = notes,
                reminders = { ReminderScheduler(app, WorkManager.getInstance(app)) },
                io = Dispatchers.Unconfined,
                search = BraveSearch("tok", server.url("/").toString()),
            )
            val step = searchExec.prepare(listOf(ToolCall("web_search", mapOf("query" to "cats"))), now).single() as Ready
            assertEquals(0, server.requestCount)
            searchExec.runAll(listOf(step))
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test fun navigateFallsBackToGeo() = runTest {
        handles(Intent.ACTION_VIEW, "geo")
        val s = one("navigate", "destination" to "Central Park", "mode" to "walking") as Ready
        exec.runAll(listOf(s))
        val i = nextStarted()
        assertEquals("geo", i.data!!.scheme)
        assertTrue(i.data.toString().contains("Central"))
    }

    @Test fun navigateUsesGoogleNavigation() = runTest {
        handles(Intent.ACTION_VIEW, "google.navigation")
        val s = one("navigate", "destination" to "Central Park", "mode" to "walking") as Ready
        exec.runAll(listOf(s))
        val d = nextStarted().data.toString()
        assertTrue(d, d.startsWith("google.navigation:q=Central"))
        assertTrue(d, d.endsWith("&mode=w"))
    }

    @Test fun webSearchReturnsTextWithoutAConfirmCard() = runTest {
        // No token is built into tests, so BraveSearch reports it isn't set up; the point here is that
        // web_search returns text (a read) and never needs a tap. Hits and parsing are covered by BraveSearchTest.
        val s = one("web_search", "query" to "kotlin") as Ready
        assertFalse(CoreHolder.requiresConfirm("web_search", source = TurnSource.LOCAL))
        assertEquals(ToolTexts.SEARCH_NOT_SET_UP, exec.runAll(listOf(s)).single())
    }

    @Test fun settingsWifi() = runTest {
        handles(Settings.ACTION_WIFI_SETTINGS)
        exec.runAll(listOf(one("open_settings", "page" to "wifi") as Ready))
        assertEquals(Settings.ACTION_WIFI_SETTINGS, nextStarted().action)
    }

    @Test fun settingsNotificationsFallsBack() = runTest {
        handles(Settings.ACTION_SETTINGS)
        exec.runAll(listOf(one("open_settings", "page" to "notifications") as Ready))
        assertEquals(Settings.ACTION_SETTINGS, nextStarted().action)
    }

    @Test fun invalidCallIsUnavailable() = runTest {
        assertTrue(one("set_timer", "seconds" to "ten") is Unavailable)
        assertTrue(one("launch_rocket") is Unavailable)
    }

    @Test fun runFailureReturnsText() = runTest {
        handles(AlarmClock.ACTION_SET_TIMER)
        val s = one("set_timer", "seconds" to "60") as Ready
        shadowOf(app).checkActivities(true) // now startActivity throws ActivityNotFoundException
        shadowOf(app.packageManager).removeActivity(ComponentName("handler.${AlarmClock.ACTION_SET_TIMER.hashCode()}.", "Main"))
        assertEquals(listOf("No app can do that"), exec.runAll(listOf(s)))
    }
}

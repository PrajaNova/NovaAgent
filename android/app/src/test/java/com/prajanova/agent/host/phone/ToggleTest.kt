package com.prajanova.agent.host.phone

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.NotesRepository
import uniffi.nova_ffi.TurnSource
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.ToolRegistry
import com.prajanova.agent.host.phone.PreparedStep.Ready
import com.prajanova.agent.host.phone.PreparedStep.Unavailable
import com.prajanova.agent.platform.apps.AppActions
import com.prajanova.agent.platform.apps.AppEntry
import com.prajanova.agent.platform.apps.AppRepository
import com.prajanova.agent.platform.apps.FakeAppSource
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
import java.io.File
import java.time.LocalDateTime

@RunWith(RobolectricTestRunner::class)
class ToggleTest {
    @get:Rule val tmp = TemporaryFolder()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val now = LocalDateTime.of(2026, 12, 15, 10, 0)
    private lateinit var store: NotesStore
    private lateinit var root: File
    private var canWrite = true
    private var dndAccess = true

    private class FakeShizuku(var state: ShizukuState = ShizukuState.READY) : ShizukuAccess {
        val ran = mutableListOf<List<String>>()
        override fun state() = state
        override fun run(command: List<String>): Boolean { ran += command; return true }
        override fun requestPermission(onResult: (Boolean) -> Unit) = Unit
    }

    private val shizuku = FakeShizuku()
    private lateinit var exec: ToolExecutor

    private val noActions = object : AppActions {
        override fun launch(app: AppEntry) = Unit
        override fun openInfo(app: AppEntry) = Unit
        override fun uninstall(app: AppEntry) = Unit
    }

    @Before
    fun setUp() {
        root = tmp.newFolder("emulated0")
        store = NotesStore.openInMemory()
        canWrite = true
        dndAccess = true
        shizuku.ran.clear()
        val repo = AppRepository(FakeAppSource(emptyList()), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)
        exec = ToolExecutor(
            context = app,
            registry = ToolRegistry(),
            apps = repo,
            appActions = noActions,
            contacts = ContactResolver(app),
            system = SystemActions(app, canWrite = { canWrite }, hasDnd = { dndAccess }),
            notes = NotesRepository(store) { 1L },
            reminders = { error("unused") },
            io = Dispatchers.Unconfined,
            findFiles = FindFiles(root = { root }, hasAccess = { true }, query = { _, _ -> null }),
            readFile = ReadFile(root = { root }, hasAccess = { true }, pdfText = { _, _ -> null }),
            device = { DeviceSnapshot(50, false, null, null, null, "16", "Pixel") },
            shizuku = shizuku,
            sharedRoot = { root },
            openFile = { _, _ -> true },
        )
    }

    @After
    fun tearDown() = store.close()

    private suspend fun prep(setting: String, on: Boolean) =
        exec.prepare(listOf(ToolCall("toggle", mapOf("setting" to setting, "on" to on.toString()))), now).single()

    @Test fun shizukuCommands() {
        assertEquals(listOf("svc", "wifi", "enable"), toggleCommand("wifi", true))
        assertEquals(listOf("svc", "wifi", "disable"), toggleCommand("wifi", false))
        assertEquals(listOf("svc", "bluetooth", "enable"), toggleCommand("bluetooth", true))
        assertEquals(listOf("svc", "data", "disable"), toggleCommand("mobile_data", false))
        assertEquals(listOf("cmd", "uimode", "night", "yes"), toggleCommand("dark_mode", true))
        assertEquals(listOf("cmd", "uimode", "night", "no"), toggleCommand("dark_mode", false))
    }

    @Test fun settingsFallbackPages() {
        assertEquals(Settings.Panel.ACTION_WIFI, toggleSettingsIntent("wifi").action)
        assertEquals(Settings.Panel.ACTION_INTERNET_CONNECTIVITY, toggleSettingsIntent("mobile_data").action)
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, toggleSettingsIntent("bluetooth").action)
        assertEquals(Settings.ACTION_DISPLAY_SETTINGS, toggleSettingsIntent("dark_mode").action)
    }

    @Test fun dndWithoutAccessIsUnavailableWithGrant() = runTest {
        dndAccess = false
        val step = prep("dnd", true) as Unavailable
        assertEquals(DND_ACCESS_GRANT, step.permission)
        assertTrue(shizuku.ran.isEmpty())
    }

    @Test fun silentOnAndOffSetsRingerMode() = runTest {
        val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val onStep = prep("silent", true) as Ready
        assertTrue(CoreHolder.requiresConfirm("toggle", source = TurnSource.LOCAL))
        onStep.run()
        assertEquals(AudioManager.RINGER_MODE_SILENT, audio.ringerMode)

        val offStep = prep("silent", false) as Ready
        offStep.run()
        assertEquals(AudioManager.RINGER_MODE_NORMAL, audio.ringerMode)
        assertTrue(shizuku.ran.isEmpty())
    }

    @Test fun vibrateOnSetsRingerModeVibrate() = runTest {
        val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val step = prep("vibrate", true) as Ready
        assertTrue(CoreHolder.requiresConfirm("toggle", source = TurnSource.LOCAL))
        step.run()
        assertEquals(AudioManager.RINGER_MODE_VIBRATE, audio.ringerMode)
        assertTrue(shizuku.ran.isEmpty())
    }

    @Test fun rotationNeedsWriteSettingsGrantWhenMissing() = runTest {
        canWrite = false
        val step = prep("rotation", false) as Unavailable
        assertEquals(WRITE_SETTINGS_GRANT, step.permission)
        assertTrue(shizuku.ran.isEmpty())
    }

    @Test fun rotationOnSetsAccelerometerRotationAndAlwaysConfirms() = runTest {
        val step = prep("rotation", false) as Ready
        assertTrue(CoreHolder.requiresConfirm("toggle", source = TurnSource.LOCAL))
        step.run()
        assertEquals(0, Settings.System.getInt(app.contentResolver, Settings.System.ACCELEROMETER_ROTATION))
        assertTrue(shizuku.ran.isEmpty())
    }

    @Test fun dndOnAlwaysConfirmsAndDoesNotUseShizuku() = runTest {
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val step = prep("dnd", true) as Ready
        assertTrue(CoreHolder.requiresConfirm("toggle", source = TurnSource.LOCAL))
        step.run()
        assertEquals(NotificationManager.INTERRUPTION_FILTER_PRIORITY, nm.currentInterruptionFilter)
        assertTrue(shizuku.ran.isEmpty())
    }

    @Test fun wifiStillUsesShizukuPath() = runTest {
        val step = prep("wifi", true) as Ready
        assertTrue(CoreHolder.requiresConfirm("toggle", source = TurnSource.LOCAL))
        step.run()
        assertEquals(listOf(listOf("svc", "wifi", "enable")), shizuku.ran)
    }
}

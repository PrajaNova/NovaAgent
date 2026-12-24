package com.prajanova.agent.host.phone

import android.app.Application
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import uniffi.nova_ffi.NotesStore
import java.io.File
import java.time.LocalDateTime
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
class DisplaySoundTest {
    @get:Rule val tmp = TemporaryFolder()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val now = LocalDateTime.of(2026, 12, 15, 10, 0)
    private lateinit var store: NotesStore
    private lateinit var root: File
    private var canWrite = true
    private lateinit var exec: ToolExecutor
    private lateinit var audio: AudioManager

    private val noActions = object : AppActions {
        override fun launch(app: AppEntry) = Unit
        override fun openInfo(app: AppEntry) = Unit
        override fun uninstall(app: AppEntry) = Unit
    }

    @Before
    fun setUp() {
        root = tmp.newFolder("emulated0")
        store = NotesStore.openInMemory()
        audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        canWrite = true
        val repo = AppRepository(FakeAppSource(emptyList()), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)
        exec = ToolExecutor(
            context = app,
            registry = ToolRegistry(),
            apps = repo,
            appActions = noActions,
            contacts = ContactResolver(app),
            system = SystemActions(app, canWrite = { canWrite }),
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
        )
    }

    @After
    fun tearDown() = store.close()

    private suspend fun prep(vararg args: Pair<String, String>) =
        exec.prepare(listOf(ToolCall("display_sound", mapOf(*args))), now).single()

    @Test
    fun everyActionInSpecHasAHandler() {
        val specActions = DisplaySound.spec.params.first { it.name == "action" }.enumValues.toSet()
        assertEquals(specActions, DISPLAY_SOUND_ACTIONS.keys)
    }

    @Test
    fun brightnessSetSetsPercentAndTurnsAutoBrightnessOff() = runTest {
        Settings.System.putInt(
            app.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC,
        )
        val step = prep("action" to "brightness_set", "level" to "30") as Ready
        assertFalse(CoreHolder.requiresConfirm("display_sound", source = TurnSource.LOCAL))
        step.run()
        val mode = Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
        assertEquals(Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL, mode)
        val raw = Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        assertEquals((30 * 255 / 100.0).roundToInt(), raw)
    }

    @Test
    fun brightnessDownLowersBy20AndClampsAtZero() = runTest {
        Settings.System.putInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS, (10 * 255 / 100.0).roundToInt())
        val step = prep("action" to "brightness_down") as Ready
        step.run()
        val raw = Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        assertEquals(0, raw)
    }

    @Test
    fun brightnessWithoutWriteSettingsGrantIsUnavailableWithGrant() = runTest {
        canWrite = false
        val step = prep("action" to "brightness_up") as Unavailable
        assertEquals(WRITE_SETTINGS_GRANT, step.permission)
    }

    @Test
    fun brightnessSetWithoutLevelIsUnavailable() = runTest {
        val step = prep("action" to "brightness_set")
        assertTrue("Expected Unavailable, got $step", step is Unavailable)
    }

    @Test
    fun volumeSet150ClampsTo100() = runTest {
        val step = prep("action" to "volume_set", "level" to "150") as Ready
        assertFalse(CoreHolder.requiresConfirm("display_sound", source = TurnSource.LOCAL))
        step.run()
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        assertEquals(max, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun volumeUpOnAlarmStreamChangesAlarmNotRing() = runTest {
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 1, 0)
        val ringBefore = audio.getStreamVolume(AudioManager.STREAM_RING)
        val step = prep("action" to "volume_up", "stream" to "alarm") as Ready
        step.run()
        assertEquals(2, audio.getStreamVolume(AudioManager.STREAM_ALARM))
        assertEquals(ringBefore, audio.getStreamVolume(AudioManager.STREAM_RING))
    }

    @Test
    fun displaySoundRunsWithoutConfirm() = runTest {
        val step = prep("action" to "mute") as Ready
        assertFalse(CoreHolder.requiresConfirm("display_sound", source = TurnSource.LOCAL))
        step.run()
        assertEquals(0, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun brightnessDownWithLevelActsLikeSet() = runTest {
        val step = prep("action" to "brightness_down", "level" to "30") as Ready
        step.run()
        val raw = Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        assertEquals((30 * 255 / 100.0).roundToInt(), raw)
    }

    @Test
    fun brightnessUpWithLevelActsLikeSet() = runTest {
        val step = prep("action" to "brightness_up", "level" to "80") as Ready
        step.run()
        val raw = Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        assertEquals((80 * 255 / 100.0).roundToInt(), raw)
    }

    @Test
    fun volumeDownWithLevelOnMediaActsLikeSet() = runTest {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
        val step = prep("action" to "volume_down", "level" to "30") as Ready
        step.run()
        val expected = (30 * max / 100.0).roundToInt().coerceIn(0, max)
        assertEquals(expected, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
    }
}

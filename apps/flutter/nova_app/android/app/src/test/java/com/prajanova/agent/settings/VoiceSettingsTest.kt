package com.prajanova.agent.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.core.SettingsRepository
import com.prajanova.agent.voice.ListenSensitivity
import com.prajanova.agent.voice.VoicePacing
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.VoiceModelActions
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModels
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSettingsTest {

    @org.junit.Test
    fun pacingAndSensitivityLabels() {
        org.junit.Assert.assertEquals("Tight", pacingLabel(VoicePacing.TIGHT))
        org.junit.Assert.assertEquals("Natural", pacingLabel(VoicePacing.NATURAL))
        org.junit.Assert.assertEquals("Relaxed", pacingLabel(VoicePacing.RELAXED))
        org.junit.Assert.assertEquals("Quick", sensitivityLabel(ListenSensitivity.QUICK))
        org.junit.Assert.assertEquals("Normal", sensitivityLabel(ListenSensitivity.NORMAL))
        org.junit.Assert.assertEquals("Patient", sensitivityLabel(ListenSensitivity.PATIENT))
    }

    private class InMemoryPrefs : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        private val mutex = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock { transform(state.value).also { state.value = it } }
    }

    private class FakeModelActions : VoiceModelActions {
        val flows = VoiceModelId.entries.associateWith { MutableStateFlow<ModelState>(ModelState.Missing) }
        val downloads = mutableListOf<VoiceModelId>()
        val deletes = mutableListOf<VoiceModelId>()
        var defaultsDownloads = 0

        override fun state(id: VoiceModelId): StateFlow<ModelState> = flows.getValue(id)
        override suspend fun ready(id: VoiceModelId): File? = (flows.getValue(id).value as? ModelState.Ready)?.dir
        override suspend fun download(id: VoiceModelId) { downloads += id }
        override suspend fun downloadDefaults() { defaultsDownloads++ }
        override suspend fun delete(id: VoiceModelId) { deletes += id }
    }

    @Test
    fun modelRowsReflectCatalog() {
        val states = VoiceModelId.entries.associateWith { ModelState.Missing }
        val rows = VoiceSettings.modelRows(VoiceModels.all, states)

        assertFalse(rows.any { it.title.contains("Light English", ignoreCase = true) })
        assertTrue(rows.any { it.id == VoiceModelId.VAD })
        assertTrue(rows.any { it.id == VoiceModelId.ASR_MOONSHINE_BASE_EN })
        assertTrue(rows.any { it.id == VoiceModelId.TTS_SUPERTONIC_EN })
        val kws = rows.firstOrNull { it.id == VoiceModelId.KWS_EN }
        assertTrue(kws != null && !kws.isDefault)
        assertTrue(rows.all { it.sizeLabel.isNotBlank() })
    }

    @Test
    fun rowActionTriggersDownloadDeleteAndDefaults() = runTest {
        val actions = FakeModelActions()
        val id = VoiceModelId.ASR_MOONSHINE_BASE_EN

        assertEquals(ModelAction.DOWNLOAD, VoiceSettings.actionFor(ModelState.Missing))
        assertEquals(ModelAction.CANCEL, VoiceSettings.actionFor(ModelState.Downloading(50, 100)))
        assertEquals(0.5f, VoiceSettings.progressFor(ModelState.Downloading(50, 100))!!, 0.01f)
        assertEquals(ModelAction.NONE, VoiceSettings.actionFor(ModelState.Extracting))
        assertEquals(ModelAction.DELETE, VoiceSettings.actionFor(ModelState.Ready(File("/tmp/x"))))
        assertEquals(ModelAction.RETRY, VoiceSettings.actionFor(ModelState.Failed("err", true)))

        VoiceSettings.triggerModelAction(actions, id, ModelState.Missing)
        assertEquals(listOf(id), actions.downloads)

        VoiceSettings.triggerModelAction(actions, id, ModelState.Ready(File("/tmp/x")))
        assertEquals(listOf(id), actions.deletes)

        actions.downloadDefaults()
        assertEquals(1, actions.defaultsDownloads)
    }

    @Test
    fun voiceTogglesAndPickerDefaultsAndUpdates() = runTest {
        val repo = SettingsRepository(InMemoryPrefs())
        val defaults = repo.settings.first()
        assertTrue(defaults.voiceReply)
        assertFalse(defaults.voiceHandsFree)
        assertEquals(0, defaults.voiceSpeakerId)
        assertEquals(1.0f, defaults.voiceSpeed, 0.001f)

        repo.setVoiceReply(false)
        repo.setVoiceHandsFree(true)
        repo.setVoiceSpeakerId(3)
        repo.setVoiceSpeed(1.15f)

        val updated = repo.settings.first()
        assertFalse(updated.voiceReply)
        assertTrue(updated.voiceHandsFree)
        assertEquals(3, updated.voiceSpeakerId)
        assertEquals(1.15f, updated.voiceSpeed, 0.001f)
    }

    @Test
    fun licensesAreValid() {
        val licenses = VoiceSettings.licenses(VoiceModels.all)
        assertTrue(licenses.any { it.name.contains("Moonshine", ignoreCase = true) && it.license == "MIT" })
        assertTrue(licenses.any { it.name.contains("Supertonic", ignoreCase = true) && it.license == "OpenRAIL-M" })
        assertTrue(licenses.any { it.name.contains("KWS", ignoreCase = true) && it.license == "Apache-2.0" })
        assertTrue(licenses.any { it.name.contains("sherpa-onnx", ignoreCase = true) && it.license == "Apache-2.0" })
        assertFalse(licenses.any { it.name.contains("MediaPipe", ignoreCase = true) })
        assertFalse(licenses.any { it.name.contains("Piper", ignoreCase = true) })
        assertTrue(licenses.any { it.name.contains("Qwen3", ignoreCase = true) && it.license == "Apache-2.0" })
        assertTrue(licenses.any { it.name.contains("bge-small", ignoreCase = true) && it.license == "MIT" })
    }

    @Test
    fun wakeDefaultsOffScreenOffOn() = runTest {
        val repo = SettingsRepository(InMemoryPrefs())
        val defaults = repo.settings.first()
        assertFalse(defaults.wakeWord)
        assertTrue(defaults.wakeScreenOff)
    }

    @Test
    fun wakeSettingsRoundTrip() = runTest {
        val repo = SettingsRepository(InMemoryPrefs())
        repo.setWakeWord(true)
        repo.setWakeScreenOff(false)
        val updated = repo.settings.first()
        assertTrue(updated.wakeWord)
        assertFalse(updated.wakeScreenOff)

        repo.setWakeWord(false)
        repo.setWakeScreenOff(true)
        val restored = repo.settings.first()
        assertFalse(restored.wakeWord)
        assertTrue(restored.wakeScreenOff)
    }

    @Test
    fun wakeOnDownloadsModelThenStarts() = runTest {
        val events = mutableListOf<String>()
        val repo = SettingsRepository(InMemoryPrefs())
        val controller = WakeToggleController(
            hasMicPermission = { true },
            requestMicPermission = { events += "askMic" },
            hasOverlayPermission = { true },
            requestOverlayPermission = { events += "askOverlay" },
            isKwsReady = { false },
            downloadKws = {
                events += "download"
                ModelState.Ready(File("/tmp/kws"))
            },
            saveWakeWord = {
                events += "save:$it"
                repo.setWakeWord(it)
            },
            startWakeService = { events += "start" },
            stopWakeService = { events += "stop" },
        )

        assertTrue(controller.setEnabled(true))
        assertEquals(listOf("download", "save:true", "start"), events)
        assertTrue(repo.settings.first().wakeWord)
    }

    @Test
    fun wakeOnWithoutPermissionStaysOff() = runTest {
        val micEvents = mutableListOf<String>()
        val repo = SettingsRepository(InMemoryPrefs())
        val noMic = WakeToggleController(
            hasMicPermission = { false },
            requestMicPermission = { micEvents += "askMic" },
            hasOverlayPermission = { true },
            requestOverlayPermission = { micEvents += "askOverlay" },
            isKwsReady = { false },
            downloadKws = {
                micEvents += "download"
                ModelState.Ready(File("/tmp/kws"))
            },
            saveWakeWord = { repo.setWakeWord(it) },
            startWakeService = { micEvents += "start" },
            stopWakeService = { micEvents += "stop" },
        )

        assertFalse(noMic.setEnabled(true))
        assertEquals(listOf("askMic"), micEvents)
        assertFalse(repo.settings.first().wakeWord)

        val overlayEvents = mutableListOf<String>()
        val noOverlay = WakeToggleController(
            hasMicPermission = { true },
            requestMicPermission = { overlayEvents += "askMic" },
            hasOverlayPermission = { false },
            requestOverlayPermission = { overlayEvents += "askOverlay" },
            isKwsReady = { false },
            downloadKws = {
                overlayEvents += "download"
                ModelState.Ready(File("/tmp/kws"))
            },
            saveWakeWord = { repo.setWakeWord(it) },
            startWakeService = { overlayEvents += "start" },
            stopWakeService = { overlayEvents += "stop" },
        )

        assertFalse(noOverlay.setEnabled(true))
        assertEquals(listOf("askOverlay"), overlayEvents)
        assertFalse(repo.settings.first().wakeWord)
    }

    @Test
    fun wakeDownloadFailureStaysOff() = runTest {
        val events = mutableListOf<String>()
        val repo = SettingsRepository(InMemoryPrefs())
        val controller = WakeToggleController(
            hasMicPermission = { true },
            requestMicPermission = { events += "askMic" },
            hasOverlayPermission = { true },
            requestOverlayPermission = { events += "askOverlay" },
            isKwsReady = { false },
            downloadKws = {
                events += "download"
                ModelState.Failed("No internet connection.", retryable = true)
            },
            saveWakeWord = {
                events += "save:$it"
                repo.setWakeWord(it)
            },
            startWakeService = { events += "start" },
            stopWakeService = { events += "stop" },
        )

        assertFalse(controller.setEnabled(true))
        assertEquals(listOf("download"), events)
        assertFalse(repo.settings.first().wakeWord)
    }

    @Test
    fun wakeOffStopsService() = runTest {
        val events = mutableListOf<String>()
        val repo = SettingsRepository(InMemoryPrefs())
        repo.setWakeWord(true)
        val controller = WakeToggleController(
            hasMicPermission = { true },
            requestMicPermission = { events += "askMic" },
            hasOverlayPermission = { true },
            requestOverlayPermission = { events += "askOverlay" },
            isKwsReady = { true },
            downloadKws = {
                events += "download"
                ModelState.Ready(File("/tmp/kws"))
            },
            saveWakeWord = {
                events += "save:$it"
                repo.setWakeWord(it)
            },
            startWakeService = { events += "start" },
            stopWakeService = { events += "stop" },
        )

        assertFalse(controller.setEnabled(false))
        assertEquals(listOf("save:false", "stop"), events)
        assertFalse(repo.settings.first().wakeWord)
    }
}

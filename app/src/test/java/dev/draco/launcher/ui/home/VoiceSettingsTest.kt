package dev.draco.launcher.ui.home

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.draco.launcher.settings.LauncherSettings
import dev.draco.launcher.settings.SettingsRepository
import dev.draco.launcher.voice.ListenSensitivity
import dev.draco.launcher.voice.VoicePacing
import dev.draco.launcher.voice.models.ModelState
import dev.draco.launcher.voice.models.VoiceModelActions
import dev.draco.launcher.voice.models.VoiceModelId
import dev.draco.launcher.voice.models.VoiceModels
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
    fun modelRowsReflectCatalogAndDropPiper() {
        val states = VoiceModelId.entries.associateWith { ModelState.Missing }
        val rows = VoiceSettings.modelRows(VoiceModels.all, states)

        // Piper was removed: no Light English voice row
        assertFalse(rows.any { it.title.contains("Light English", ignoreCase = true) })
        // Whisper small is in catalog: Better Hindi recognition row is present
        assertTrue(rows.any { it.id == VoiceModelId.ASR_WHISPER_SMALL && it.title.contains("Better Hindi", ignoreCase = true) })
        assertTrue(rows.any { it.id == VoiceModelId.VAD })
        assertTrue(rows.any { it.id == VoiceModelId.ASR_WHISPER_BASE })
        assertTrue(rows.any { it.id == VoiceModelId.TTS_KOKORO_EN })
        assertTrue(rows.all { it.sizeLabel.isNotBlank() })

        // If Whisper small is absent from catalog, its row is omitted
        val withoutSmall = VoiceSettings.modelRows(
            VoiceModels.all.filterNot { it.id == VoiceModelId.ASR_WHISPER_SMALL },
            states,
        )
        assertFalse(withoutSmall.any { it.id == VoiceModelId.ASR_WHISPER_SMALL })
    }

    @Test
    fun rowActionTriggersDownloadDeleteAndDefaults() = runTest {
        val actions = FakeModelActions()
        val id = VoiceModelId.ASR_WHISPER_BASE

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
        assertFalse(defaults.voiceAlwaysSpeak)
        assertEquals(0, defaults.voiceSpeakerId)
        assertEquals(1.0f, defaults.voiceSpeed, 0.001f)

        repo.setVoiceReply(false)
        repo.setVoiceHandsFree(true)
        repo.setVoiceAlwaysSpeak(true)
        repo.setVoiceSpeakerId(3)
        repo.setVoiceSpeed(1.15f)

        val updated = repo.settings.first()
        assertFalse(updated.voiceReply)
        assertTrue(updated.voiceHandsFree)
        assertTrue(updated.voiceAlwaysSpeak)
        assertEquals(3, updated.voiceSpeakerId)
        assertEquals(1.15f, updated.voiceSpeed, 0.001f)
    }

    @Test
    fun kokoroEnglishSpeakersAndLicensesAreValid() {
        val voices = KokoroVoices.english
        assertTrue(voices.size >= 20)
        assertEquals(0, voices.first().id)
        assertEquals(voices.size, voices.map { it.id }.toSet().size)

        val licenses = VoiceSettings.licenses(VoiceModels.all)
        assertTrue(licenses.any { it.name.contains("Whisper", ignoreCase = true) && it.license == "MIT" })
        assertTrue(licenses.any { it.name.contains("Kokoro", ignoreCase = true) && it.license == "Apache-2.0" })
        assertTrue(licenses.any { it.name.contains("sherpa-onnx", ignoreCase = true) && it.license == "Apache-2.0" })
        assertFalse(licenses.any { it.name.contains("Piper", ignoreCase = true) })
        assertTrue(licenses.any { it.name.contains("Qwen3", ignoreCase = true) && it.license == "Apache-2.0" })
    }
}

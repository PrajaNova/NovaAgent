package com.prajanova.agent.ui.settings

import com.prajanova.agent.voice.VoiceEngineChoice
import com.prajanova.agent.voice.models.PackState
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceSettingsRowsTest {
    @Test fun nativeRouteHidesAMissingPackAndShowsTheModelVoice() {
        assertEquals(
            VoiceSettingsRows(speechPack = false, packVoice = false),
            voiceSettingsRows(VoiceEngineChoice.AUTO, nativeVoice = true, speechPack = PackState.Missing),
        )
    }

    @Test fun nativeRouteStillShowsADownloadedPackSoItCanBeRemoved() {
        assertEquals(
            VoiceSettingsRows(speechPack = true, packVoice = false),
            voiceSettingsRows(VoiceEngineChoice.AUTO, nativeVoice = true, speechPack = PackState.Ready),
        )
    }

    @Test fun packRouteShowsTheDownloadAndThePackVoice() {
        assertEquals(
            VoiceSettingsRows(speechPack = true, packVoice = true),
            voiceSettingsRows(VoiceEngineChoice.AUTO, nativeVoice = false, speechPack = PackState.Missing),
        )
        assertEquals(
            VoiceSettingsRows(speechPack = true, packVoice = true),
            voiceSettingsRows(VoiceEngineChoice.PACK, nativeVoice = true, speechPack = PackState.Missing),
        )
    }
}

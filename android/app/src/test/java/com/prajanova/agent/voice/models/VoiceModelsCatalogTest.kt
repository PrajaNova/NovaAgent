package com.prajanova.agent.voice.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceModelsCatalogTest {
    @Test
    fun noPiperWhisperOrPocketInCatalog() {
        assertFalse(VoiceModelId.values().any { it.name.contains("PIPER") || it.name.contains("WHISPER") || it.name.contains("POCKET") })
        assertFalse(VoiceModels.all.any { it.url.contains("piper") })
    }

    @Test
    fun voicePackContainsVadMoonshineAndSupertonicOnly() {
        val expected = setOf(VoiceModelId.VAD, VoiceModelId.ASR_MOONSHINE_BASE_EN, VoiceModelId.TTS_SUPERTONIC_EN)
        assertEquals(expected, VoiceModels.pack)
        assertEquals(expected, VoiceModels.defaults)
        assertFalse(VoiceModelId.DOC_SEARCH in VoiceModels.pack)
        assertTrue(VoiceModels.legacyDirs.containsAll(setOf("asr_whisper_base", "asr_whisper_small", "tts_pocket_en")))
    }
}

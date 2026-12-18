package com.prajanova.agent.voice.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VoiceModelsCatalogTest {
    @Test
    fun noPiperVoicesInCatalog() {
        assertFalse(VoiceModelId.values().any { it.name.contains("PIPER") })
        assertFalse(VoiceModels.all.any { it.url.contains("piper") })
    }

    @Test
    fun defaultsAreVadWhisperBaseAndPocket() {
        assertEquals(
            setOf(VoiceModelId.VAD, VoiceModelId.ASR_WHISPER_BASE, VoiceModelId.TTS_POCKET_EN),
            VoiceModels.defaults,
        )
    }
}

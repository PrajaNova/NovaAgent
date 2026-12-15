package dev.draco.launcher.voice.models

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
    fun defaultsAreVadWhisperBaseAndKokoro() {
        assertEquals(
            setOf(VoiceModelId.VAD, VoiceModelId.ASR_WHISPER_BASE, VoiceModelId.TTS_KOKORO_EN),
            VoiceModels.defaults,
        )
    }

    @Test
    fun kokoroKeepsNoEspeakData() {
        assertFalse(VoiceModels[VoiceModelId.TTS_KOKORO_EN].keep.any { it.pattern.contains("espeak") })
    }
}

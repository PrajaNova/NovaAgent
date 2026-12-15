package dev.draco.launcher.voice.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun phoneBrainQwenIsPinnedSingleFileFromLitertCommunity() {
        val spec = VoiceModels[VoiceModelId.LLM_QWEN3_1_7B]
        assertTrue(spec.url.startsWith("https://huggingface.co/litert-community/Qwen3-1.7B/resolve/"))
        assertTrue(spec.url.endsWith("/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm"))
        assertEquals("2a72330b504a6596d53a2c00923c57173b10f1b83e6a541213ffec08d1fc5de8", spec.sha256)
        assertEquals(977_184_032L, spec.approxBytes)
        assertFalse(spec.archive)
        assertEquals("Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm", spec.fileName)
    }

    @Test
    fun phoneBrainModelIsNotAVoiceDefault() {
        assertFalse(VoiceModelId.LLM_QWEN3_1_7B in VoiceModels.defaults)
    }
}

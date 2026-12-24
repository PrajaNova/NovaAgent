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
    fun basePackIsVadOnlyAndSpeechPackIsMoonshineAndSupertonic() {
        val expected = setOf(VoiceModelId.VAD)
        assertEquals(expected, VoiceModels.pack)
        assertEquals(expected, VoiceModels.defaults)
        assertEquals(setOf(VoiceModelId.ASR_MOONSHINE_BASE_EN, VoiceModelId.TTS_SUPERTONIC_EN), VoiceModels.speechPack)
        assertTrue(VoiceModels.legacyDirs.containsAll(setOf("asr_whisper_base", "asr_whisper_small", "tts_pocket_en")))
        // The speech pack's folders are live again: startup must not delete them.
        assertFalse(VoiceModels.legacyDirs.any { it == "asr_moonshine_base_en" || it == "tts_supertonic_en" })
    }

    @Test
    fun kwsIsPinnedAndNotInPack() {
        val spec = VoiceModels[VoiceModelId.KWS_EN]
        assertEquals(64, spec.sha256.length)
        assertTrue(spec.sha256.all { it in '0'..'9' || it in 'a'..'f' })
        assertFalse(VoiceModelId.KWS_EN in VoiceModels.pack)
        assertFalse(VoiceModelId.KWS_EN in VoiceModels.defaults)
    }

    @Test
    fun kwsKeepsOnlyRuntimeFiles() {
        val keep = VoiceModels[VoiceModelId.KWS_EN].keep
        val matches = { name: String -> keep.any { it.containsMatchIn(name) } }
        assertTrue(matches("tokens.txt"))
        assertTrue(matches("sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01/tokens.txt"))
        assertFalse(matches("bpe.model"))
        assertFalse(matches("encoder-epoch-12-avg-2-chunk-16-left-64.fp32.onnx"))
        assertFalse(matches("decoder-epoch-12-avg-2-chunk-16-left-64.fp32.onnx"))
        assertFalse(matches("joiner-epoch-12-avg-2-chunk-16-left-64.fp32.onnx"))
    }

    @Test
    fun kwsKeepsInt8EncoderDecoderJoiner() {
        val keep = VoiceModels[VoiceModelId.KWS_EN].keep
        val matches = { name: String -> keep.any { it.containsMatchIn(name) } }
        assertTrue(matches("encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"))
        assertTrue(matches("decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"))
        assertTrue(matches("joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"))
        assertFalse(matches("encoder-epoch-12-avg-2-chunk-16-left-64.onnx"))
    }
}

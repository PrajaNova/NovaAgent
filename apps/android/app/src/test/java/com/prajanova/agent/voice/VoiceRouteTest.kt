package com.prajanova.agent.voice

import com.prajanova.agent.core.BuiltInModels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceRouteTest {
    @Test fun routeAutoUsesNativeVoiceModel() {
        assertEquals(VoiceRoute.NATIVE, voiceRoute(VoiceEngineChoice.AUTO, nativeVoice = true))
    }

    @Test fun routeAutoWithoutNativeVoiceUsesPack() {
        assertEquals(VoiceRoute.PACK, voiceRoute(VoiceEngineChoice.AUTO, nativeVoice = false))
    }

    @Test fun routePackAlwaysPack() {
        assertEquals(VoiceRoute.PACK, voiceRoute(VoiceEngineChoice.PACK, nativeVoice = true))
        assertEquals(VoiceRoute.PACK, voiceRoute(VoiceEngineChoice.PACK, nativeVoice = false))
    }

    @Test fun unknownChoiceReadsAsAuto() {
        assertEquals(VoiceEngineChoice.AUTO, VoiceEngineChoice.fromName("gone"))
        assertEquals(VoiceEngineChoice.PACK, VoiceEngineChoice.fromName("PACK"))
    }

    @Test fun onlyOmniHasItsOwnVoice() {
        assertTrue(BuiltInModels.LFM3_OMNI_2B.nativeVoice)
        assertFalse(BuiltInModels.LFM3_1_7B.nativeVoice)
        assertFalse(BuiltInModels.QWEN35_2B.nativeVoice)
    }

    @Test
    fun voiceEngineReadyNeedsThePackOnlyOnThePackRoute() {
        assertTrue(voiceEngineReady(VoiceEngineChoice.AUTO, nativeVoice = true, speechPackReady = false))
        assertFalse(voiceEngineReady(VoiceEngineChoice.AUTO, nativeVoice = false, speechPackReady = false))
        assertTrue(voiceEngineReady(VoiceEngineChoice.AUTO, nativeVoice = false, speechPackReady = true))
        assertFalse(voiceEngineReady(VoiceEngineChoice.PACK, nativeVoice = true, speechPackReady = false))
        assertTrue(voiceEngineReady(VoiceEngineChoice.PACK, nativeVoice = true, speechPackReady = true))
    }
}

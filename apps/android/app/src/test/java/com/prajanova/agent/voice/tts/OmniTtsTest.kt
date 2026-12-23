package com.prajanova.agent.voice.tts

import com.prajanova.agent.core.LlmError
import com.prajanova.agent.voice.FakeMediaSlot
import com.prajanova.agent.voice.ModelSpeech
import com.prajanova.agent.voice.VOICE_NEEDS_OMNI
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class OmniTtsTest {
    @Test fun oneChunkPerSentence() = runTest {
        val slot = FakeMediaSlot(speech = ModelSpeech(24_000, FloatArray(4_800) { 0.1f }))
        var voice = "female"
        val tts = OmniTts(slot) { voice }
        val chunks = mutableListOf<FloatArray>()

        tts.synth("Timer set.") { chunks += it; true }
        voice = "male"
        tts.synth("Done.") { chunks += it; true }
        tts.synth("   ") { chunks += it; true }

        assertEquals(2, chunks.size)
        assertEquals(4_800, chunks[0].size)
        assertEquals(24_000, tts.sampleRate)
        assertEquals(listOf("Timer set." to "female", "Done." to "male"), slot.spoken)
        assertEquals(true, tts.wholeReply)
    }

    @Test fun modelWithoutProjectorIsAModelError() = runTest {
        val tts = OmniTts(FakeMediaSlot(error = LlmError.NoVision())) { "female" }
        try {
            tts.synth("Hi.") { true }
            fail("expected an error")
        } catch (e: TtsModelException) {
            assertEquals(VOICE_NEEDS_OMNI, e.message)
        }
    }
}

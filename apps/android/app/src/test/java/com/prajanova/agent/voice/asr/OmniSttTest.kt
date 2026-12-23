package com.prajanova.agent.voice.asr

import com.prajanova.agent.core.LlmError
import com.prajanova.agent.voice.FakeMediaSlot
import com.prajanova.agent.voice.VOICE_NEEDS_OMNI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OmniSttTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun writesWavAndReturnsTranscript() = runTest {
        val slot = FakeMediaSlot(transcript = " Set a timer for 10 minutes. ")
        val stt = OmniStt(slot, tmp.root)

        val result = stt.transcribe(FloatArray(16_000) { 0.25f }, 16_000)

        assertEquals("Set a timer for 10 minutes.", result.text)
        val wav = stt.lastWav!!
        assertTrue(wav.isFile)
        assertEquals(listOf(wav.path), slot.transcribed)
        val bytes = wav.readBytes()
        val header = ByteBuffer.wrap(bytes, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(bytes, 0, 4))
        assertEquals("WAVE", String(bytes, 8, 4))
        assertEquals(1, header.getShort(22).toInt()) // mono
        assertEquals(16_000, header.getInt(24)) // sample rate
        assertEquals(16, header.getShort(34).toInt()) // bits per sample
        assertEquals(44 + 16_000 * 2, bytes.size)
    }

    @Test fun blankTranscriptIsEmpty() = runTest {
        val stt = OmniStt(FakeMediaSlot(transcript = "  "), tmp.root)
        assertEquals("", stt.transcribe(FloatArray(1_600), 16_000).text)
    }

    @Test fun keepsOnlyTheLastTwoRecordings() = runTest {
        val stt = OmniStt(FakeMediaSlot(transcript = "hi"), tmp.root)
        stt.transcribe(FloatArray(160), 16_000)
        val first = stt.lastWav!!
        stt.transcribe(FloatArray(160), 16_000)
        val second = stt.lastWav!!
        stt.transcribe(FloatArray(160), 16_000)
        assertFalse(first.exists())
        assertTrue(second.exists())
        assertTrue(stt.lastWav!!.exists())
    }

    @Test fun modelWithoutProjectorSaysVoiceNeedsOmni() = runTest {
        val stt = OmniStt(FakeMediaSlot(error = LlmError.NoVision()), tmp.root)
        try {
            stt.transcribe(FloatArray(160), 16_000)
            fail("expected an error")
        } catch (e: IllegalStateException) {
            assertEquals(VOICE_NEEDS_OMNI, e.message)
        }
    }
}

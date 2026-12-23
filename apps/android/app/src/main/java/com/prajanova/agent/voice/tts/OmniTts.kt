package com.prajanova.agent.voice.tts

import com.prajanova.agent.core.LlmError
import com.prajanova.agent.voice.MediaSlot
import com.prajanova.agent.voice.VOICE_NEEDS_OMNI

/**
 * Text to speech through LFM3-Omni: each sentence the [SpeechPlayer] hands over is spoken whole by
 * [MediaSlot.speak] and delivered in one chunk. [voice] is read per sentence, so a change in Settings
 * applies to the next one.
 */
class OmniTts(private val slot: MediaSlot, private val voice: () -> String) : TtsEngine {
    @Volatile private var rate = SAMPLE_RATE

    override val sampleRate: Int get() = rate

    override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
        if (text.isBlank()) return
        val speech = try {
            slot.speak(text, voice())
        } catch (e: LlmError.NoVision) {
            throw TtsModelException(VOICE_NEEDS_OMNI, e)
        } catch (e: LlmError) {
            throw TtsUnavailableException(e.message ?: "Could not speak", e)
        }
        rate = speech.sampleRate
        if (speech.samples.isNotEmpty()) onChunk(speech.samples)
    }

    companion object {
        /** LFM3-Omni's audio decoder rate. */
        const val SAMPLE_RATE = 24_000
    }
}

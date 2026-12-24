package com.prajanova.agent.voice

/** Speech from the model: mono float samples in -1..1 at [sampleRate]. */
class ModelSpeech(val sampleRate: Int, val samples: FloatArray)

/**
 * The phone brain's ears and voice: LFM3-Omni through its projector (`core.ModelSlot` in the app).
 * Both calls load the model if needed and throw `LlmError` (`NoVision` when the model has no projector).
 */
interface MediaSlot {
    /** What is said in the 16 kHz mono WAV at [wavPath], in English; blank for silence. */
    suspend fun transcribe(wavPath: String): String

    /** [text] spoken in [voice] (`female` or `male`). */
    suspend fun speak(text: String, voice: String): ModelSpeech
}

/** Shown when voice is used with a model that has no projector. */
const val VOICE_NEEDS_OMNI = "Voice needs LFM3 Omni."

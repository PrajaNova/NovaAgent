package com.prajanova.agent.voice

/** A [MediaSlot] that answers from fixed values and records what it was asked. */
class FakeMediaSlot(
    var transcript: String = "",
    var error: Throwable? = null,
    private val speech: ModelSpeech = ModelSpeech(24_000, FloatArray(240)),
) : MediaSlot {
    val transcribed = mutableListOf<String>()
    val spoken = mutableListOf<Pair<String, String>>()

    override suspend fun transcribe(wavPath: String): String {
        transcribed += wavPath
        error?.let { throw it }
        return transcript
    }

    override suspend fun speak(text: String, voice: String): ModelSpeech {
        spoken += text to voice
        error?.let { throw it }
        return speech
    }
}

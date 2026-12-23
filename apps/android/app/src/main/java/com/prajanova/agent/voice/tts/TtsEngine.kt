package com.prajanova.agent.voice.tts

/** Base type for speech synthesis failures. */
open class TtsException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The synthesizer could not be created. Transient causes (OOM, native load) are retried on the next call. */
open class TtsUnavailableException(message: String, cause: Throwable?) : TtsException(message, cause)

/** Model files are missing or the config is invalid. Permanent for this instance; rebuild it after a download. */
class TtsModelException(message: String, cause: Throwable?) : TtsUnavailableException(message, cause)

/** An on-device synthesizer producing PCM float chunks ([OmniTts]). */
interface TtsEngine {
    /** Output rate in Hz. Exact once the model has loaded (after the first [synth]); a default before that. */
    val sampleRate: Int

    /** Synthesizes [text], calling [onChunk] per audio chunk; return false from it to stop generation early. */
    suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean)
}

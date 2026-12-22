package com.prajanova.agent.voice.asr


/** Result of a speech recognition pass. An empty [text] means "didn't catch that". */
data class Transcript(val text: String, val language: String = "")

/** On-device speech-to-text engine. */
interface SpeechToText {
    suspend fun transcribe(audio: FloatArray, sampleRate: Int = 16000): Transcript
}

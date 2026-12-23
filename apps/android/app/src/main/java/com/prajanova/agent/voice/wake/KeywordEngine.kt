package com.prajanova.agent.voice.wake

/** Keyword spotting engine used by [WakeGate]. */
interface KeywordEngine : AutoCloseable {
    /** Feeds 16 kHz mono samples; returns true when the keyword was spotted in this call. */
    fun accept(samples: FloatArray): Boolean

    /** Flushes trailing silence so the final chunk is decoded; returns true if spotted. */
    fun finish(): Boolean

    fun reset()
}

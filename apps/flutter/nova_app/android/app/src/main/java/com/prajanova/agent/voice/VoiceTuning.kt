package com.prajanova.agent.voice


/**
 * Owner-facing voice tuning presets, mapped to the millisecond values the pipeline uses. Presets are
 * stored in settings by [Enum.name] (see [fromName]) so an unknown or removed value degrades to the
 * default instead of crashing.
 */

/** How long a silence to leave between spoken sentences, so replies breathe instead of running together. */
enum class VoicePacing(val gapMs: Int) {
    TIGHT(0),
    NATURAL(250),
    RELAXED(450),
    ;

    companion object {
        /** The preset stored under [name], or [NATURAL] when null/unknown. */
        fun fromName(name: String?): VoicePacing =
            entries.firstOrNull { it.name == name } ?: NATURAL
    }
}

/** How much end-of-speech silence ends the user's turn; higher tolerates longer mid-sentence pauses. */
enum class ListenSensitivity(val endSilenceMs: Int) {
    QUICK(700),
    NORMAL(1200),
    PATIENT(1600),
    ;

    companion object {
        /** The preset stored under [name], or [NORMAL] when null/unknown. */
        fun fromName(name: String?): ListenSensitivity =
            entries.firstOrNull { it.name == name } ?: NORMAL
    }
}

object VoiceTuning {
    /** Hard cap on one dictated utterance; long sentences survive but the turn still terminates. */
    const val MAX_UTTERANCE_MS = 30_000
}

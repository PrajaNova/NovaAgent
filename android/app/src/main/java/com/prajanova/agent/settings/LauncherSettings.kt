package com.prajanova.agent.settings

import com.prajanova.agent.brain.llm.LlmOptions

/** GLASS is the default (spec §6A). DARK was removed; a stored "DARK" or unknown value reads as GLASS. */
enum class Theme { GLASS, BLACK, LIGHT }

enum class FontScale(val factor: Float) {
    SMALL(0.9f),
    MEDIUM(1f),
    LARGE(1.15f),
}

data class LauncherSettings(
    val theme: Theme = Theme.GLASS,
    val fontScale: FontScale = FontScale.MEDIUM,
    val favorites: List<String> = emptyList(),
    val hidden: Set<String> = emptySet(),
    /** A `file://` URI of the background photo copied into app storage, or null for the built-in backdrop. */
    val backgroundUri: String? = null,
    val voiceReply: Boolean = true,
    val voiceHandsFree: Boolean = false,
    val voiceAlwaysSpeak: Boolean = false,
    /** Off: Whisper is forced to English and Whisper small is not used. */
    val voiceHindi: Boolean = false,
    val voiceSpeakerId: Int = 0,
    val voiceSpeed: Float = 1.0f,
    /** [com.prajanova.agent.voice.VoicePacing] name: silence between spoken sentences. Unknown -> NATURAL. */
    val voicePacing: String = "NATURAL",
    /** [com.prajanova.agent.voice.ListenSensitivity] name: how long a pause ends the turn. Unknown -> NORMAL. */
    val voiceListenSensitivity: String = "NORMAL",
    /** Apply NoiseSuppressor + AutomaticGainControl to the mic while listening. */
    val voiceNoiseReduction: Boolean = true,
    val talkHintShown: Boolean = false,
    val onboardingDone: Boolean = false,
    val brain: LlmOptions = LlmOptions(),
)

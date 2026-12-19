package com.prajanova.agent.core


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
    /** A `file://` URI of the background photo copied into app storage, or null for the built-in backdrop. */
    val backgroundUri: String? = null,
    val voiceReply: Boolean = true,
    val voiceHandsFree: Boolean = false,
    val voiceAlwaysSpeak: Boolean = false,
    /** Off: Whisper is forced to English and Whisper small is not used. */
    val voiceHindi: Boolean = false,
    val voiceSpeakerId: Int = 0,
    val voiceSpeed: Float = 1.0f,
    /** [com.prajanova.agent.ui.settings.VoicePacing] name: silence between spoken sentences. Unknown -> NATURAL. */
    val voicePacing: String = "NATURAL",
    /** [com.prajanova.agent.ui.settings.ListenSensitivity] name: how long a pause ends the turn. Unknown -> NORMAL. */
    val voiceListenSensitivity: String = "NORMAL",
    /** Apply NoiseSuppressor + AutomaticGainControl to the mic while listening. */
    val voiceNoiseReduction: Boolean = true,
    val talkHintShown: Boolean = false,
    val onboardingDone: Boolean = false,
    val hostedUrl: String = "",
    val hostedModel: String = "",
    val autoApproveTaskLists: Boolean = false,
)

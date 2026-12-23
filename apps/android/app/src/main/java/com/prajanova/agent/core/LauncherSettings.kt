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
    /** LFM3-Omni's voice: one of [VOICES]. */
    val voiceName: String = DEFAULT_VOICE,
    /** [com.prajanova.agent.voice.VoiceEngineChoice] name: the model's own voice or the voice pack. Unknown -> AUTO. */
    val voiceEngine: String = "AUTO",
    /** Supertonic's voice (voice pack). */
    val voiceSpeakerId: Int = 0,
    /** Supertonic's speed (voice pack). */
    val voiceSpeed: Float = 1.0f,
    /** [com.prajanova.agent.ui.settings.VoicePacing] name: silence between spoken sentences. Unknown -> NATURAL. */
    val voicePacing: String = "NATURAL",
    /** [com.prajanova.agent.ui.settings.ListenSensitivity] name: how long a pause ends the turn. Unknown -> NORMAL. */
    val voiceListenSensitivity: String = "NORMAL",
    /** Apply NoiseSuppressor + AutomaticGainControl to the mic while listening. */
    val voiceNoiseReduction: Boolean = true,
    val wakeWord: Boolean = false,
    val wakeScreenOff: Boolean = true,
    val talkHintShown: Boolean = false,
    val onboardingDone: Boolean = false,
    val hostedUrl: String = "",
    val hostedModel: String = "",
) {
    companion object {
        const val DEFAULT_VOICE = "female"
        /** The voices LFM3-Omni speaks in, by the name it takes. */
        val VOICES: List<String> = listOf("female", "male")
    }
}

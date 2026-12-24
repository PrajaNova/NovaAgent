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
    val voiceSpeakerId: Int = 0,
    val voiceSpeed: Float = 1.0f,
    /** [com.prajanova.agent.voice.VoicePacing] name: silence between spoken sentences. Unknown -> NATURAL. */
    val voicePacing: String = "NATURAL",
    /** [com.prajanova.agent.voice.ListenSensitivity] name: how long a pause ends the turn. Unknown -> NORMAL. */
    val voiceListenSensitivity: String = "NORMAL",
    /** Apply NoiseSuppressor + AutomaticGainControl to the mic while listening. */
    val voiceNoiseReduction: Boolean = true,
    val wakeWord: Boolean = false,
    val wakeScreenOff: Boolean = true,
    val talkHintShown: Boolean = false,
    val onboardingDone: Boolean = false,
    val hostedUrl: String = "",
    val hostedModel: String = "",
    /** Show the voice bubble over other apps. Off: it never shows (the wake word still opens it). */
    val voiceBubble: Boolean = true,
    /** Keep the phone brain loaded in the background while the bubble is on. Off: it unloads as if the bubble were off. */
    val keepModelLoaded: Boolean = true,
    /** Show reply stats (tokens, speed) under finished replies. */
    val replyStats: Boolean = true,
    /** The hosted model may be picked for typed chats. Stored for the UI; the chat menu reads it. */
    val hostedTypedChats: Boolean = false,
)

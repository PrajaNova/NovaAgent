package dev.draco.launcher.settings

/** GLASS is the default (spec §6A). DARK was removed; a stored "DARK" or unknown value reads as GLASS. */
enum class Theme { GLASS, BLACK, LIGHT }

enum class FontScale(val factor: Float) {
    SMALL(0.9f),
    MEDIUM(1f),
    LARGE(1.15f),
}

enum class CloudProvider { NONE, GEMINI, CLAUDE }

/**
 * Which brain answers chat turns. PHONE (default) is the on-device phone brain (local parser, then Qwen;
 * Nano/cloud only as its fallback when Qwen isn't downloaded). AGY is the optional cloud agent.
 * Stored AUTO / ON_DEVICE (and unknown values) read as PHONE.
 */
enum class Brain { PHONE, AGY }

data class LauncherSettings(
    val theme: Theme = Theme.GLASS,
    val fontScale: FontScale = FontScale.MEDIUM,
    val favorites: List<String> = emptyList(),
    val hidden: Set<String> = emptySet(),
    val cloudProvider: CloudProvider = CloudProvider.NONE,
    val useCloud: Boolean = true,
    /** A `file://` URI of the background photo copied into app storage, or null for the built-in backdrop. */
    val backgroundUri: String? = null,
    val brain: Brain = Brain.PHONE,
    /** "Cloud agent (agy)" in Settings: off for new installs, on for installs that already used AGY. */
    val cloudAgent: Boolean = false,
    val voiceReply: Boolean = true,
    val voiceHandsFree: Boolean = false,
    val voiceAlwaysSpeak: Boolean = false,
    /** Off: Whisper is forced to English and Whisper small is not used. */
    val voiceHindi: Boolean = false,
    val voiceSpeakerId: Int = 0,
    val voiceSpeed: Float = 1.0f,
    val talkHintShown: Boolean = false,
    val alwaysAllow: Set<String> = emptySet(),
) {
    /** The brain picker: AGY only while the cloud agent is enabled. */
    val brainChoices: List<Brain> get() = if (cloudAgent) Brain.entries else listOf(Brain.PHONE)
}

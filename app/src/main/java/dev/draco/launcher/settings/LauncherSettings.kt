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
 * Which brain answers chat turns. AUTO uses agy when its relay is ready, else on-device.
 * ON_DEVICE is Nano with the optional cloud fallback ([CloudProvider]). Claude Code arrives in Phase 4.
 */
enum class Brain { AUTO, AGY, ON_DEVICE }

data class LauncherSettings(
    val theme: Theme = Theme.GLASS,
    val fontScale: FontScale = FontScale.MEDIUM,
    val favorites: List<String> = emptyList(),
    val hidden: Set<String> = emptySet(),
    val cloudProvider: CloudProvider = CloudProvider.NONE,
    val useCloud: Boolean = true,
    /** A `file://` URI of the background photo copied into app storage, or null for the built-in backdrop. */
    val backgroundUri: String? = null,
    val brain: Brain = Brain.AUTO,
    val voiceReply: Boolean = true,
    val voiceHandsFree: Boolean = false,
    val voiceAlwaysSpeak: Boolean = false,
    val voiceSpeakerId: Int = 0,
    val voiceSpeed: Float = 1.0f,
    val talkHintShown: Boolean = false,
    val alwaysAllow: Set<String> = emptySet(),
)

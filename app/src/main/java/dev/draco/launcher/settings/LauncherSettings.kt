package dev.draco.launcher.settings

enum class Theme { BLACK, DARK, LIGHT }

enum class FontScale(val factor: Float) {
    SMALL(0.9f),
    MEDIUM(1f),
    LARGE(1.15f),
}

enum class CloudProvider { NONE, GEMINI, CLAUDE }

data class LauncherSettings(
    val theme: Theme = Theme.BLACK,
    val fontScale: FontScale = FontScale.MEDIUM,
    val favorites: List<String> = emptyList(),
    val hidden: Set<String> = emptySet(),
    val cloudProvider: CloudProvider = CloudProvider.NONE,
    val useCloud: Boolean = true,
)

package dev.draco.launcher.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The dock holds one row of favourites. */
const val MAX_FAVORITES = 5
const val MIN_VOICE_SPEED = 0.8f
const val MAX_VOICE_SPEED = 1.3f

/** The agy-era provider value; reads as NONE and is cleared with [RETIRED_KEYS]. */
private const val LEGACY_TERMUX_PROVIDER = "TERMUX_AGY"

/** Keys of removed settings (agy brain, cloud agent, its allow-list): ignored on read, removed on the next write. */
private val RETIRED_KEYS = listOf(
    stringPreferencesKey("brain"),
    booleanPreferencesKey("cloud_agent"),
    stringSetPreferencesKey("always_allow"),
)

class SettingsRepository(private val dataStore: DataStore<Preferences>) {
    private object Keys {
        val theme = stringPreferencesKey("theme")
        val fontScale = stringPreferencesKey("font_scale")
        val favorites = stringPreferencesKey("favorites") // "\n"-joined to keep order
        val hidden = stringSetPreferencesKey("hidden")
        val cloudProvider = stringPreferencesKey("cloud_provider")
        val useCloud = booleanPreferencesKey("use_cloud")
        val backgroundUri = stringPreferencesKey("background_uri")
        val voiceReply = booleanPreferencesKey("voice_reply")
        val voiceHandsFree = booleanPreferencesKey("voice_hands_free")
        val voiceAlwaysSpeak = booleanPreferencesKey("voice_always_speak")
        val voiceHindi = booleanPreferencesKey("voice_hindi")
        val voiceSpeakerId = intPreferencesKey("voice_speaker_id")
        val voiceSpeed = floatPreferencesKey("voice_speed")
        val talkHintShown = booleanPreferencesKey("talk_hint_shown")
    }

    val settings: Flow<LauncherSettings> = dataStore.data.map { p ->
        LauncherSettings(
            theme = p[Keys.theme].toEnum(Theme.GLASS),
            fontScale = p[Keys.fontScale].toEnum(FontScale.MEDIUM),
            favorites = p.favorites(),
            hidden = p[Keys.hidden] ?: emptySet(),
            cloudProvider = p[Keys.cloudProvider].toEnum(CloudProvider.NONE),
            useCloud = p[Keys.useCloud] ?: true,
            backgroundUri = p[Keys.backgroundUri],
            voiceReply = p[Keys.voiceReply] ?: true,
            voiceHandsFree = p[Keys.voiceHandsFree] ?: false,
            voiceAlwaysSpeak = p[Keys.voiceAlwaysSpeak] ?: false,
            voiceHindi = p[Keys.voiceHindi] ?: false,
            voiceSpeakerId = (p[Keys.voiceSpeakerId] ?: 0).coerceAtLeast(0),
            voiceSpeed = (p[Keys.voiceSpeed] ?: 1.0f).coerceIn(MIN_VOICE_SPEED, MAX_VOICE_SPEED),
            talkHintShown = p[Keys.talkHintShown] ?: false,
        )
    }

    /** Returns false if already [MAX_FAVORITES] or [id] is already a favourite. */
    suspend fun addFavorite(id: String): Boolean {
        var added = false
        edit { p ->
            val cur = p.favorites()
            if (cur.size < MAX_FAVORITES && id !in cur) {
                p[Keys.favorites] = (cur + id).joinToString("\n")
                added = true
            }
        }
        return added
    }

    suspend fun removeFavorite(id: String) {
        edit { p -> p[Keys.favorites] = p.favorites().filter { it != id }.joinToString("\n") }
    }

    suspend fun moveFavorite(from: Int, to: Int) {
        edit { p ->
            val cur = p.favorites().toMutableList()
            if (from in cur.indices && to in cur.indices) {
                cur.add(to, cur.removeAt(from))
                p[Keys.favorites] = cur.joinToString("\n")
            }
        }
    }

    suspend fun setHidden(id: String, hidden: Boolean) {
        edit { p ->
            val cur = p[Keys.hidden] ?: emptySet()
            p[Keys.hidden] = if (hidden) cur + id else cur - id
        }
    }

    suspend fun setTheme(theme: Theme) { edit { it[Keys.theme] = theme.name } }
    suspend fun setFontScale(scale: FontScale) { edit { it[Keys.fontScale] = scale.name } }
    suspend fun setCloudProvider(provider: CloudProvider) { edit { it[Keys.cloudProvider] = provider.name } }
    suspend fun setUseCloud(use: Boolean) { edit { it[Keys.useCloud] = use } }
    suspend fun setVoiceReply(enabled: Boolean) { edit { it[Keys.voiceReply] = enabled } }
    suspend fun setVoiceHandsFree(enabled: Boolean) { edit { it[Keys.voiceHandsFree] = enabled } }
    suspend fun setVoiceAlwaysSpeak(enabled: Boolean) { edit { it[Keys.voiceAlwaysSpeak] = enabled } }
    suspend fun setVoiceHindi(enabled: Boolean) { edit { it[Keys.voiceHindi] = enabled } }
    suspend fun setVoiceSpeakerId(id: Int) { edit { it[Keys.voiceSpeakerId] = id.coerceAtLeast(0) } }
    suspend fun setVoiceSpeed(speed: Float) {
        edit { it[Keys.voiceSpeed] = speed.coerceIn(MIN_VOICE_SPEED, MAX_VOICE_SPEED) }
    }
    suspend fun setTalkHintShown(shown: Boolean) { edit { it[Keys.talkHintShown] = shown } }

    /** null returns to the built-in backdrop. */
    suspend fun setBackgroundUri(uri: String?) {
        edit { if (uri == null) it.remove(Keys.backgroundUri) else it[Keys.backgroundUri] = uri }
    }

    /** Capped: installs from when the limit was 7 may still store more; the extras are dropped on next write. */
    private fun Preferences.favorites(): List<String> =
        this[Keys.favorites]?.split("\n")?.filter { it.isNotEmpty() }?.take(MAX_FAVORITES) ?: emptyList()

    /** Every write also drops [RETIRED_KEYS] and the agy-era provider value. */
    private suspend fun edit(block: (MutablePreferences) -> Unit) {
        dataStore.edit { p ->
            RETIRED_KEYS.forEach { p.remove(it) }
            if (p[Keys.cloudProvider] == LEGACY_TERMUX_PROVIDER) p.remove(Keys.cloudProvider)
            block(p)
        }
    }

    private inline fun <reified E : Enum<E>> String?.toEnum(default: E): E =
        enumValues<E>().firstOrNull { it.name == this } ?: default
}

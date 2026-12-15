package dev.draco.launcher.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dev.draco.launcher.agent.PermissionPolicy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The dock holds one row of favourites. */
const val MAX_FAVORITES = 5
const val MIN_VOICE_SPEED = 0.8f
const val MAX_VOICE_SPEED = 1.3f

private const val LEGACY_TERMUX_PROVIDER = "TERMUX_AGY"

/** Allow-list prefix for agent file-tool approvals: only scoped `tool:<name>@shared` keys are kept. */
private const val TOOL_PREFIX = "tool:"

/** Bare `tool:<name>` keys (retired) and anything the policy can't honour are dropped. */
private fun isStorableAllowKey(key: String): Boolean =
    key.isNotEmpty() &&
        key.none { it.isWhitespace() } &&
        (!key.startsWith(TOOL_PREFIX) || PermissionPolicy.isScopedToolKey(key))

class SettingsRepository(private val dataStore: DataStore<Preferences>) {
    private object Keys {
        val theme = stringPreferencesKey("theme")
        val fontScale = stringPreferencesKey("font_scale")
        val favorites = stringPreferencesKey("favorites") // "\n"-joined to keep order
        val hidden = stringSetPreferencesKey("hidden")
        val cloudProvider = stringPreferencesKey("cloud_provider")
        val useCloud = booleanPreferencesKey("use_cloud")
        val backgroundUri = stringPreferencesKey("background_uri")
        val brain = stringPreferencesKey("brain")
        val voiceReply = booleanPreferencesKey("voice_reply")
        val voiceHandsFree = booleanPreferencesKey("voice_hands_free")
        val voiceAlwaysSpeak = booleanPreferencesKey("voice_always_speak")
        val voiceHindi = booleanPreferencesKey("voice_hindi")
        val voiceSpeakerId = intPreferencesKey("voice_speaker_id")
        val voiceSpeed = floatPreferencesKey("voice_speed")
        val talkHintShown = booleanPreferencesKey("talk_hint_shown")
        val alwaysAllow = stringSetPreferencesKey("always_allow")
        val cloudAgent = booleanPreferencesKey("cloud_agent")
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
            brain = if (p.cloudAgent()) p.brain() else Brain.PHONE,
            cloudAgent = p.cloudAgent(),
            voiceReply = p[Keys.voiceReply] ?: true,
            voiceHandsFree = p[Keys.voiceHandsFree] ?: false,
            voiceAlwaysSpeak = p[Keys.voiceAlwaysSpeak] ?: false,
            voiceHindi = p[Keys.voiceHindi] ?: false,
            voiceSpeakerId = (p[Keys.voiceSpeakerId] ?: 0).coerceAtLeast(0),
            voiceSpeed = (p[Keys.voiceSpeed] ?: 1.0f).coerceIn(MIN_VOICE_SPEED, MAX_VOICE_SPEED),
            talkHintShown = p[Keys.talkHintShown] ?: false,
            alwaysAllow = p.alwaysAllow(),
        )
    }

    /** Returns false if already [MAX_FAVORITES] or [id] is already a favourite. */
    suspend fun addFavorite(id: String): Boolean {
        var added = false
        dataStore.edit { p ->
            val cur = p.favorites()
            if (cur.size < MAX_FAVORITES && id !in cur) {
                p[Keys.favorites] = (cur + id).joinToString("\n")
                added = true
            }
        }
        return added
    }

    suspend fun removeFavorite(id: String) {
        dataStore.edit { p -> p[Keys.favorites] = p.favorites().filter { it != id }.joinToString("\n") }
    }

    suspend fun moveFavorite(from: Int, to: Int) {
        dataStore.edit { p ->
            val cur = p.favorites().toMutableList()
            if (from in cur.indices && to in cur.indices) {
                cur.add(to, cur.removeAt(from))
                p[Keys.favorites] = cur.joinToString("\n")
            }
        }
    }

    suspend fun setHidden(id: String, hidden: Boolean) {
        dataStore.edit { p ->
            val cur = p[Keys.hidden] ?: emptySet()
            p[Keys.hidden] = if (hidden) cur + id else cur - id
        }
    }

    suspend fun setTheme(theme: Theme) { dataStore.edit { it[Keys.theme] = theme.name } }
    suspend fun setFontScale(scale: FontScale) { dataStore.edit { it[Keys.fontScale] = scale.name } }
    suspend fun setCloudProvider(provider: CloudProvider) {
        dataStore.edit { p ->
            // Keep a migrated brain once the legacy provider value is overwritten.
            if (p[Keys.brain] == null && p[Keys.cloudProvider] == LEGACY_TERMUX_PROVIDER) p[Keys.brain] = Brain.AGY.name
            p[Keys.cloudProvider] = provider.name
        }
    }
    suspend fun setUseCloud(use: Boolean) { dataStore.edit { it[Keys.useCloud] = use } }
    suspend fun setBrain(brain: Brain) {
        dataStore.edit { p ->
            // Keep derived cloudAgent enabled when an existing AGY user switches to Phone.
            if (p[Keys.cloudAgent] == null && p.cloudAgent()) p[Keys.cloudAgent] = true
            p[Keys.brain] = brain.name
        }
    }

    /** Turning the cloud agent off while AGY is selected switches the brain to PHONE. */
    suspend fun setCloudAgent(enabled: Boolean) {
        dataStore.edit { p ->
            if (!enabled && p.brain() == Brain.AGY) p[Keys.brain] = Brain.PHONE.name
            p[Keys.cloudAgent] = enabled
        }
    }
    suspend fun setVoiceReply(enabled: Boolean) { dataStore.edit { it[Keys.voiceReply] = enabled } }
    suspend fun setVoiceHandsFree(enabled: Boolean) { dataStore.edit { it[Keys.voiceHandsFree] = enabled } }
    suspend fun setVoiceAlwaysSpeak(enabled: Boolean) { dataStore.edit { it[Keys.voiceAlwaysSpeak] = enabled } }
    suspend fun setVoiceHindi(enabled: Boolean) { dataStore.edit { it[Keys.voiceHindi] = enabled } }
    suspend fun setVoiceSpeakerId(id: Int) { dataStore.edit { it[Keys.voiceSpeakerId] = id.coerceAtLeast(0) } }
    suspend fun setVoiceSpeed(speed: Float) {
        dataStore.edit { it[Keys.voiceSpeed] = speed.coerceIn(MIN_VOICE_SPEED, MAX_VOICE_SPEED) }
    }
    suspend fun setTalkHintShown(shown: Boolean) { dataStore.edit { it[Keys.talkHintShown] = shown } }

    /** Only single keys the policy honours: `prog:<p>` or a scoped `tool:<name>@shared` (see PermissionPolicy). */
    suspend fun addAlwaysAllow(key: String) {
        val clean = key.trim()
        if (!isStorableAllowKey(clean)) return
        dataStore.edit { p -> p[Keys.alwaysAllow] = p.alwaysAllow() + clean }
    }

    suspend fun removeAlwaysAllow(key: String) {
        val clean = key.trim()
        if (clean.isEmpty()) return
        dataStore.edit { p -> p[Keys.alwaysAllow] = p.alwaysAllow() - clean }
    }

    suspend fun clearAlwaysAllow() {
        dataStore.edit { it.remove(Keys.alwaysAllow) }
    }

    /** null returns to the built-in backdrop. */
    suspend fun setBackgroundUri(uri: String?) {
        dataStore.edit { if (uri == null) it.remove(Keys.backgroundUri) else it[Keys.backgroundUri] = uri }
    }

    /** Capped: installs from when the limit was 7 may still store more; the extras are dropped on next write. */
    private fun Preferences.favorites(): List<String> =
        this[Keys.favorites]?.split("\n")?.filter { it.isNotEmpty() }?.take(MAX_FAVORITES) ?: emptyList()

    /** Stored allow-list minus retired bare `tool:` keys, so stale file-tool approvals vanish. */
    private fun Preferences.alwaysAllow(): Set<String> =
        (this[Keys.alwaysAllow] ?: emptySet()).filterTo(LinkedHashSet(), ::isStorableAllowKey)

    /** Never stored until toggled: an install that already uses AGY keeps the cloud agent on. */
    private fun Preferences.cloudAgent(): Boolean = this[Keys.cloudAgent] ?: (brain() == Brain.AGY)

    /** Installs from before Stage 2 stored provider "TERMUX_AGY"; that now means brain AGY. */
    private fun Preferences.brain(): Brain {
        val stored = this[Keys.brain]
        if (stored == null && this[Keys.cloudProvider] == LEGACY_TERMUX_PROVIDER) return Brain.AGY
        return stored.toEnum(Brain.PHONE) // AUTO / ON_DEVICE / unknown → PHONE
    }

    private inline fun <reified E : Enum<E>> String?.toEnum(default: E): E =
        enumValues<E>().firstOrNull { it.name == this } ?: default
}

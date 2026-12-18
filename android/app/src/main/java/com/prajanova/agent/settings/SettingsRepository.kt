package com.prajanova.agent.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.prajanova.agent.brain.llm.LlmOptions
import com.prajanova.agent.brain.llm.LlmRequest
import com.prajanova.agent.voice.ListenSensitivity
import com.prajanova.agent.voice.VoicePacing
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The dock holds one row of favourites. */
const val MAX_FAVORITES = 5
const val MIN_VOICE_SPEED = 0.8f
const val MAX_VOICE_SPEED = 1.3f

/**
 * Keys of removed settings (agy brain, cloud agent, its allow-list, cloud provider and its on/off):
 * ignored on read, removed on the next write.
 */
private val RETIRED_KEYS = listOf(
    stringPreferencesKey("brain"),
    booleanPreferencesKey("cloud_agent"),
    stringSetPreferencesKey("always_allow"),
    stringPreferencesKey("cloud_provider"),
    booleanPreferencesKey("use_cloud"),
)

class SettingsRepository(private val dataStore: DataStore<Preferences>) {
    private object Keys {
        val theme = stringPreferencesKey("theme")
        val fontScale = stringPreferencesKey("font_scale")
        val favorites = stringPreferencesKey("favorites") // "\n"-joined to keep order
        val hidden = stringSetPreferencesKey("hidden")
        val backgroundUri = stringPreferencesKey("background_uri")
        val voiceReply = booleanPreferencesKey("voice_reply")
        val voiceHandsFree = booleanPreferencesKey("voice_hands_free")
        val voiceAlwaysSpeak = booleanPreferencesKey("voice_always_speak")
        val voiceHindi = booleanPreferencesKey("voice_hindi")
        // Not "voice_speaker_id": that held Kokoro speaker numbers, which mean nothing for Pocket.
        val voiceSpeakerId = intPreferencesKey("voice_pocket_speaker_id")
        val voiceSpeed = floatPreferencesKey("voice_speed")
        val voicePacing = stringPreferencesKey("voice_pacing")
        val voiceListenSensitivity = stringPreferencesKey("voice_listen_sensitivity")
        val voiceNoiseReduction = booleanPreferencesKey("voice_noise_reduction")
        val talkHintShown = booleanPreferencesKey("talk_hint_shown")
        val onboardingDone = booleanPreferencesKey("onboarding_done")
        val brainContext = intPreferencesKey("brain_context_tokens")
        val brainCpu = booleanPreferencesKey("brain_cpu")
        val brainTemperature = floatPreferencesKey("brain_temperature")
        val brainThinking = intPreferencesKey("brain_thinking_tokens")
    }

    val settings: Flow<LauncherSettings> = dataStore.data.map { p ->
        LauncherSettings(
            theme = p[Keys.theme].toEnum(Theme.GLASS),
            fontScale = p[Keys.fontScale].toEnum(FontScale.MEDIUM),
            favorites = p.favorites(),
            hidden = p[Keys.hidden] ?: emptySet(),
            backgroundUri = p[Keys.backgroundUri],
            voiceReply = p[Keys.voiceReply] ?: true,
            voiceHandsFree = p[Keys.voiceHandsFree] ?: false,
            voiceAlwaysSpeak = p[Keys.voiceAlwaysSpeak] ?: false,
            voiceHindi = p[Keys.voiceHindi] ?: false,
            voiceSpeakerId = (p[Keys.voiceSpeakerId] ?: 0).coerceAtLeast(0),
            voiceSpeed = (p[Keys.voiceSpeed] ?: 1.0f).coerceIn(MIN_VOICE_SPEED, MAX_VOICE_SPEED),
            voicePacing = p[Keys.voicePacing] ?: "NATURAL",
            voiceListenSensitivity = p[Keys.voiceListenSensitivity] ?: "NORMAL",
            voiceNoiseReduction = p[Keys.voiceNoiseReduction] ?: true,
            talkHintShown = p[Keys.talkHintShown] ?: false,
            onboardingDone = p[Keys.onboardingDone] ?: false,
            brain = LlmOptions(
                contextTokens = p[Keys.brainContext]?.takeIf { it in LlmOptions.CONTEXT_CHOICES } ?: LlmOptions.DEFAULT_CONTEXT_TOKENS,
                cpu = p[Keys.brainCpu] ?: false,
                // Stored in tenths' precision: rounding drops the float noise (0.7f reads as 0.699999988).
                temperature = p[Keys.brainTemperature]?.let { (it * 10).roundToInt() / 10.0 }?.coerceIn(0.0, LlmOptions.MAX_TEMPERATURE)
                    ?: LlmRequest.DEFAULT_TEMPERATURE,
                thinkingTokens = p[Keys.brainThinking]?.takeIf { it in LlmOptions.THINKING_CHOICES } ?: 0,
            ),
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
    suspend fun setVoiceReply(enabled: Boolean) { edit { it[Keys.voiceReply] = enabled } }
    suspend fun setVoiceHandsFree(enabled: Boolean) { edit { it[Keys.voiceHandsFree] = enabled } }
    suspend fun setVoiceAlwaysSpeak(enabled: Boolean) { edit { it[Keys.voiceAlwaysSpeak] = enabled } }
    suspend fun setVoiceHindi(enabled: Boolean) { edit { it[Keys.voiceHindi] = enabled } }
    suspend fun setVoiceSpeakerId(id: Int) { edit { it[Keys.voiceSpeakerId] = id.coerceAtLeast(0) } }
    suspend fun setVoiceSpeed(speed: Float) {
        edit { it[Keys.voiceSpeed] = speed.coerceIn(MIN_VOICE_SPEED, MAX_VOICE_SPEED) }
    }
    suspend fun setVoicePacing(pacing: VoicePacing) { edit { it[Keys.voicePacing] = pacing.name } }
    suspend fun setVoiceListenSensitivity(s: ListenSensitivity) { edit { it[Keys.voiceListenSensitivity] = s.name } }
    suspend fun setVoiceNoiseReduction(enabled: Boolean) { edit { it[Keys.voiceNoiseReduction] = enabled } }
    /** Use [com.prajanova.agent.AppGraph.setBrainOptions]: a new context length or processor also needs a model reload. */
    suspend fun setBrain(o: LlmOptions) {
        edit {
            it[Keys.brainContext] = o.contextTokens
            it[Keys.brainCpu] = o.cpu
            it[Keys.brainTemperature] = o.temperature.toFloat()
            it[Keys.brainThinking] = o.thinkingTokens
        }
    }
    suspend fun setTalkHintShown(shown: Boolean) { edit { it[Keys.talkHintShown] = shown } }
    suspend fun setOnboardingDone(done: Boolean) { edit { it[Keys.onboardingDone] = done } }

    /** null returns to the built-in backdrop. */
    suspend fun setBackgroundUri(uri: String?) {
        edit { if (uri == null) it.remove(Keys.backgroundUri) else it[Keys.backgroundUri] = uri }
    }

    /** Capped: installs from when the limit was 7 may still store more; the extras are dropped on next write. */
    private fun Preferences.favorites(): List<String> =
        this[Keys.favorites]?.split("\n")?.filter { it.isNotEmpty() }?.take(MAX_FAVORITES) ?: emptyList()

    /** Every write also drops [RETIRED_KEYS]. */
    private suspend fun edit(block: (MutablePreferences) -> Unit) {
        dataStore.edit { p ->
            RETIRED_KEYS.forEach { p.remove(it) }
            block(p)
        }
    }

    private inline fun <reified E : Enum<E>> String?.toEnum(default: E): E =
        enumValues<E>().firstOrNull { it.name == this } ?: default
}

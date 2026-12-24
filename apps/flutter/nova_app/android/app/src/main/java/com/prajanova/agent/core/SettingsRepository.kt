package com.prajanova.agent.core

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.prajanova.agent.voice.ListenSensitivity
import com.prajanova.agent.voice.VoicePacing
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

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
    stringPreferencesKey("favorites"),
    stringSetPreferencesKey("hidden"),
    booleanPreferencesKey("voice_always_speak"),
    booleanPreferencesKey("voice_hindi"),
)

class SettingsRepository(private val dataStore: DataStore<Preferences>) {
    private object Keys {
        val theme = stringPreferencesKey("theme")
        val fontScale = stringPreferencesKey("font_scale")
        val backgroundUri = stringPreferencesKey("background_uri")
        val voiceReply = booleanPreferencesKey("voice_reply")
        val voiceHandsFree = booleanPreferencesKey("voice_hands_free")
        // Not "voice_speaker_id": that held Kokoro speaker numbers, which mean nothing for Pocket.
        val voiceSpeakerId = intPreferencesKey("voice_pocket_speaker_id")
        val voiceSpeed = floatPreferencesKey("voice_speed")
        val voicePacing = stringPreferencesKey("voice_pacing")
        val voiceListenSensitivity = stringPreferencesKey("voice_listen_sensitivity")
        val voiceNoiseReduction = booleanPreferencesKey("voice_noise_reduction")
        val wakeWord = booleanPreferencesKey("wake_word")
        val wakeScreenOff = booleanPreferencesKey("wake_screen_off")
        val talkHintShown = booleanPreferencesKey("talk_hint_shown")
        val onboardingDone = booleanPreferencesKey("onboarding_done")
        // Legacy global brain keys: read only as a fallback for models with no per-model settings yet.
        val brainContext = intPreferencesKey("brain_context_tokens")
        val brainCpu = booleanPreferencesKey("brain_cpu")
        val brainTemperature = floatPreferencesKey("brain_temperature")
        val brainThinking = intPreferencesKey("brain_thinking_tokens")
        val hostedUrl = stringPreferencesKey("hosted_llm_url")
        val hostedModel = stringPreferencesKey("hosted_llm_model")
        val voiceBubble = booleanPreferencesKey("voice_bubble")
        val keepModelLoaded = booleanPreferencesKey("keep_model_loaded")
        val replyStats = booleanPreferencesKey("reply_stats")
        val hostedTypedChats = booleanPreferencesKey("hosted_typed_chats")
    }

    private fun brainContextKey(id: String) = intPreferencesKey("brain_context_tokens:$id")
    private fun brainCpuKey(id: String) = booleanPreferencesKey("brain_cpu:$id")
    private fun brainTemperatureKey(id: String) = floatPreferencesKey("brain_temperature:$id")
    private fun brainThinkingKey(id: String) = intPreferencesKey("brain_thinking_tokens:$id")

    private fun requireValidModelId(id: String) {
        require(MODEL_ID_REGEX.matches(id)) { "Invalid model id: $id" }
    }

    val settings: Flow<LauncherSettings> = dataStore.data.map { p ->
        LauncherSettings(
            theme = p[Keys.theme].toEnum(Theme.GLASS),
            fontScale = p[Keys.fontScale].toEnum(FontScale.MEDIUM),
            backgroundUri = p[Keys.backgroundUri],
            voiceReply = p[Keys.voiceReply] ?: true,
            voiceHandsFree = p[Keys.voiceHandsFree] ?: false,
            voiceSpeakerId = (p[Keys.voiceSpeakerId] ?: 0).coerceAtLeast(0),
            voiceSpeed = (p[Keys.voiceSpeed] ?: 1.0f).coerceIn(MIN_VOICE_SPEED, MAX_VOICE_SPEED),
            voicePacing = p[Keys.voicePacing] ?: "NATURAL",
            voiceListenSensitivity = p[Keys.voiceListenSensitivity] ?: "NORMAL",
            voiceNoiseReduction = p[Keys.voiceNoiseReduction] ?: true,
            wakeWord = p[Keys.wakeWord] ?: false,
            wakeScreenOff = p[Keys.wakeScreenOff] ?: true,
            talkHintShown = p[Keys.talkHintShown] ?: false,
            onboardingDone = p[Keys.onboardingDone] ?: false,
            hostedUrl = p[Keys.hostedUrl].orEmpty(),
            hostedModel = p[Keys.hostedModel].orEmpty(),
            voiceBubble = p[Keys.voiceBubble] ?: true,
            keepModelLoaded = p[Keys.keepModelLoaded] ?: true,
            replyStats = p[Keys.replyStats] ?: true,
            hostedTypedChats = p[Keys.hostedTypedChats] ?: false,
        )
    }

    fun brainFor(id: String): Flow<LlmOptions> {
        requireValidModelId(id)
        return dataStore.data.map { p ->
            val context = (p[brainContextKey(id)] ?: p[Keys.brainContext])
                ?.takeIf { it in LlmOptions.MIN_CONTEXT_TOKENS..LlmOptions.MAX_CONTEXT_TOKENS }
                ?: LlmOptions.DEFAULT_CONTEXT_TOKENS
            LlmOptions(
                contextTokens = context,
                cpu = p[brainCpuKey(id)] ?: p[Keys.brainCpu] ?: true,
                // Stored in tenths' precision: rounding drops the float noise (0.7f reads as 0.699999988).
                temperature = (p[brainTemperatureKey(id)] ?: p[Keys.brainTemperature])
                    ?.let { (it * 10).roundToInt() / 10.0 }
                    ?.coerceIn(0.0, LlmOptions.MAX_TEMPERATURE)
                    ?: LlmRequest.DEFAULT_TEMPERATURE,
                thinkingTokens = (p[brainThinkingKey(id)] ?: p[Keys.brainThinking])
                    ?.takeIf { it in 0..LlmOptions.maxThinking(context) }
                    ?: 0,
            )
        }
    }

    suspend fun setTheme(theme: Theme) { edit { it[Keys.theme] = theme.name } }
    suspend fun setFontScale(scale: FontScale) { edit { it[Keys.fontScale] = scale.name } }
    suspend fun setVoiceReply(enabled: Boolean) { edit { it[Keys.voiceReply] = enabled } }
    suspend fun setVoiceHandsFree(enabled: Boolean) { edit { it[Keys.voiceHandsFree] = enabled } }
    suspend fun setVoiceSpeakerId(id: Int) { edit { it[Keys.voiceSpeakerId] = id.coerceAtLeast(0) } }
    suspend fun setVoiceSpeed(speed: Float) {
        edit { it[Keys.voiceSpeed] = speed.coerceIn(MIN_VOICE_SPEED, MAX_VOICE_SPEED) }
    }
    suspend fun setVoicePacing(pacing: VoicePacing) { edit { it[Keys.voicePacing] = pacing.name } }
    suspend fun setVoiceListenSensitivity(s: ListenSensitivity) { edit { it[Keys.voiceListenSensitivity] = s.name } }
    suspend fun setVoiceNoiseReduction(enabled: Boolean) { edit { it[Keys.voiceNoiseReduction] = enabled } }
    suspend fun setWakeWord(enabled: Boolean) { edit { it[Keys.wakeWord] = enabled } }
    suspend fun setWakeScreenOff(enabled: Boolean) { edit { it[Keys.wakeScreenOff] = enabled } }
    /** Use [com.prajanova.agent.app.AppGraph.setBrainOptions]: a new context length or processor also needs a model reload. */
    suspend fun setBrainFor(id: String, o: LlmOptions) {
        requireValidModelId(id)
        edit {
            it[brainContextKey(id)] = o.contextTokens
            it[brainCpuKey(id)] = o.cpu
            it[brainTemperatureKey(id)] = o.temperature.toFloat()
            it[brainThinkingKey(id)] = o.thinkingTokens
        }
    }

    suspend fun clearBrainFor(id: String) {
        requireValidModelId(id)
        edit {
            it.remove(brainContextKey(id))
            it.remove(brainCpuKey(id))
            it.remove(brainTemperatureKey(id))
            it.remove(brainThinkingKey(id))
        }
    }
    suspend fun setVoiceBubble(enabled: Boolean) { edit { it[Keys.voiceBubble] = enabled } }
    suspend fun setKeepModelLoaded(enabled: Boolean) { edit { it[Keys.keepModelLoaded] = enabled } }
    suspend fun setReplyStats(enabled: Boolean) { edit { it[Keys.replyStats] = enabled } }
    suspend fun setHostedTypedChats(enabled: Boolean) { edit { it[Keys.hostedTypedChats] = enabled } }
    suspend fun setTalkHintShown(shown: Boolean) { edit { it[Keys.talkHintShown] = shown } }
    suspend fun setOnboardingDone(done: Boolean) { edit { it[Keys.onboardingDone] = done } }

    suspend fun setHostedConnection(url: String, model: String) {
        edit {
            it[Keys.hostedUrl] = url.trim()
            it[Keys.hostedModel] = model.trim()
        }
    }

    suspend fun clearHostedConnection() {
        edit {
            it.remove(Keys.hostedUrl)
            it.remove(Keys.hostedModel)
        }
    }

    /** null returns to the built-in backdrop. */
    suspend fun setBackgroundUri(uri: String?) {
        edit { if (uri == null) it.remove(Keys.backgroundUri) else it[Keys.backgroundUri] = uri }
    }

    /** Every write also drops [RETIRED_KEYS]. */
    private suspend fun edit(block: (MutablePreferences) -> Unit) {
        dataStore.edit { p ->
            RETIRED_KEYS.forEach { p.remove(it) }
            block(p)
        }
    }

    private inline fun <reified E : Enum<E>> String?.toEnum(default: E): E =
        enumValues<E>().firstOrNull { it.name == this } ?: default

    private companion object {
        val MODEL_ID_REGEX = Regex("^[A-Za-z0-9_-]+$")
    }
}

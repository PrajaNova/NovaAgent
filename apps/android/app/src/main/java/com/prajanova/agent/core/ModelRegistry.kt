package com.prajanova.agent.core

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.prajanova.agent.platform.security.SecretStore
import java.net.URI
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

sealed interface AddResult {
    data class Added(val model: LlmModel) : AddResult
    data class Invalid(val reason: String) : AddResult
}

sealed interface TokenChange {
    data object Keep : TokenChange
    data object Clear : TokenChange
    data class Set(val value: String) : TokenChange
}

/**
 * The phone-brain models: [BuiltInModels] in code, then models the owner added by link, stored as JSON
 * (key [MODELS]) with the active id (key [ACTIVE]) and built-in peak PSS overrides (key [PEAKS]) in the
 * `phone_brain_models` DataStore. Hugging Face tokens live only in [secrets] as `hf_token_<id>`, never in
 * the JSON. Entries that don't decode (say, from a newer app version) aren't listed but are written back
 * untouched; if the whole value isn't a JSON array, nothing writes to it.
 */
class ModelRegistry(
    private val store: DataStore<Preferences>,
    private val secrets: SecretStore,
    private val newId: () -> String = { UUID.randomUUID().toString().replace("-", "").take(8) },
) {
    /** Whether a model is downloaded and verified; set by the app (LlmModels needs this registry). Default: yes. */
    @Volatile var isInstalled: suspend (String) -> Boolean = { true }

    private val installs = MutableStateFlow(0)

    /** A model finished installing or was deleted: [active] reads [isInstalled] again. */
    fun installsChanged() {
        installs.update { it + 1 }
    }

    val models: Flow<List<LlmModel>> = store.data.map { builtIns(it) + added(it) }

    /**
     * A missing or unknown stored id reads as [BuiltInModels.DEFAULT]. Users still on an old default move to
     * it only once it is installed ([isInstalled]), so nobody is left without a model after an update:
     * - nothing stored (on LFM3 by default since 2026-12-23): LFM3 while it is installed and Omni isn't;
     * - a stored [QWEN_DEFAULT_ID] never picked again ([setActive] writes [DEFAULT_REV]; the 2026-12-22
     *   default was stored like a choice): Omni once installed, else LFM3 once installed, else Qwen 2B.
     * A model the user picked is kept.
     */
    val active: Flow<LlmModel> = combine(store.data, installs) { prefs, _ ->
        val stored = prefs[ACTIVE]
        val rev = prefs[DEFAULT_REV]
        val id = when {
            stored == null ->
                if (!isInstalled(BuiltInModels.DEFAULT.id) && isInstalled(LFM3_DEFAULT_ID)) LFM3_DEFAULT_ID else null
            stored == QWEN_DEFAULT_ID && rev == null -> when {
                isInstalled(BuiltInModels.DEFAULT.id) -> BuiltInModels.DEFAULT.id
                isInstalled(LFM3_DEFAULT_ID) -> LFM3_DEFAULT_ID
                else -> stored
            }
            else -> stored
        }
        val all = builtIns(prefs) + added(prefs)
        all.firstOrNull { it.id == id } ?: all.first { it.id == BuiltInModels.DEFAULT.id }
    }

    suspend fun add(
        url: String,
        name: String?,
        token: String?,
        minRamGb: Int? = null,
        sizeBytes: Long? = null,
        sha256: String? = null,
        maxContextTokens: Int? = null,
    ): AddResult {
        val link = url.trim()
        val fileName = ggufFileName(link)
            ?: return AddResult.Invalid("Use an https link to a .gguf file")
        var result: AddResult = AddResult.Invalid("Already added")
        store.edit { prefs ->
            val saved = saved(prefs) ?: return@edit run { result = AddResult.Invalid("Saved models can't be read") }
            val current = saved.models
            if ((BuiltInModels.all + current).any { it.url == link }) return@edit
            val displayName = name?.trim()?.takeIf { it.isNotEmpty() } ?: fileName
            val model = LlmModel(
                id = newId(),
                name = displayName,
                url = link,
                sha256 = sha256,
                sizeBytes = sizeBytes?.takeIf { it > 0 },
                minTotalRamGb = minRamGb?.takeIf { it > 0 },
                maxContextTokens = maxContextTokens?.takeIf { it > 0 },
            )
            prefs.save(saved, current + model)
            result = AddResult.Added(model)
        }
        val model = (result as? AddResult.Added)?.model
        if (model != null && !token.isNullOrBlank()) {
            try {
                setToken(model.id, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                remove(model.id)
                return AddResult.Invalid("Couldn't save the token")
            }
        }
        return result
    }

    /** No-op for built-ins and unknown ids. A blank [name] keeps the old one. */
    suspend fun update(id: String, name: String, token: TokenChange) {
        var found = false
        store.edit { prefs ->
            val saved = saved(prefs) ?: return@edit
            val current = saved.models
            if (current.none { it.id == id }) return@edit
            found = true
            prefs.save(
                saved,
                current.map { if (it.id == id) it.copy(name = name.trim().ifEmpty { it.name }) else it },
            )
        }
        if (!found) return
        when (token) {
            TokenChange.Keep -> Unit
            TokenChange.Clear -> setToken(id, null)
            is TokenChange.Set -> setToken(id, token.value)
        }
    }

    /** Drops an added model and its token; the active model falls back to [BuiltInModels.DEFAULT]. Built-ins stay. */
    suspend fun remove(id: String) {
        var removed = false
        store.edit { prefs ->
            val saved = saved(prefs) ?: return@edit
            if (saved.models.none { it.id == id }) return@edit
            removed = true
            prefs.save(saved, saved.models.filterNot { it.id == id })
            if (prefs[ACTIVE] == id) prefs.remove(ACTIVE)
        }
        if (removed) setToken(id, null)
    }

    /** Ignored for unknown ids. */
    suspend fun setActive(id: String) {
        store.edit { prefs ->
            if ((BuiltInModels.all + added(prefs)).any { it.id == id }) {
                prefs[ACTIVE] = id
                prefs[DEFAULT_REV] = DEFAULT_REV_NOW
            }
        }
    }

    /** Remembers the server's size for an added model (built-ins have theirs pinned). */
    suspend fun recordSize(id: String, bytes: Long) {
        store.edit { prefs ->
            val saved = saved(prefs) ?: return@edit
            if (saved.models.none { it.id == id }) return@edit
            prefs.save(saved, saved.models.map { if (it.id == id) it.copy(sizeBytes = bytes) else it })
        }
    }

    /** Records the app's PSS peak for [id] (and [vision] mode), keeping the max across runs (for both built-in and added models). */
    suspend fun recordPeak(id: String, bytes: Long, vision: Boolean = false) {
        if (bytes <= 0L) return
        store.edit { prefs ->
            if (BuiltInModels.all.any { it.id == id }) {
                val peaks = peaksOrNull(prefs) ?: return@edit
                val key = if (vision) "$id+vision" else id
                val prev = peaks[key]
                if (prev == null || bytes > prev) {
                    prefs[PEAKS] = json.encodeToString(peaks + (key to bytes))
                }
                return@edit
            }
            val saved = saved(prefs) ?: return@edit
            if (saved.models.none { it.id == id }) return@edit
            prefs.save(
                saved,
                saved.models.map {
                    if (it.id != id) {
                        it
                    } else if (vision) {
                        if (it.measuredVisionPeakBytes == null || bytes > it.measuredVisionPeakBytes) it.copy(measuredVisionPeakBytes = bytes) else it
                    } else {
                        if (it.measuredPeakBytes == null || bytes > it.measuredPeakBytes) it.copy(measuredPeakBytes = bytes) else it
                    }
                },
            )
        }
    }

    /** Rewrites [id]'s measured peaks (null forgets them): they belong to the context length and processor they were measured with. */
    suspend fun adjustPeaks(id: String, change: (Long) -> Long?) {
        store.edit { prefs ->
            peaksOrNull(prefs)?.let { peaks ->
                val updated = peaks.mapNotNull { (key, v) ->
                    if (key == id || key == "$id+vision") change(v)?.let { key to it } else key to v
                }.toMap()
                prefs[PEAKS] = json.encodeToString(updated)
            }
            saved(prefs)?.let { saved ->
                if (saved.models.none { it.id == id }) return@let
                prefs.save(
                    saved,
                    saved.models.map {
                        if (it.id != id) {
                            it
                        } else {
                            it.copy(
                                measuredPeakBytes = it.measuredPeakBytes?.let(change),
                                measuredVisionPeakBytes = it.measuredVisionPeakBytes?.let(change),
                            )
                        }
                    },
                )
            }
        }
    }

    /** Blocking (Keystore): call off the main thread. */
    fun token(id: String): String? = secrets.get(tokenName(id))

    /** This model's own token, else the owner's global one. Blocking (Keystore): call off the main thread. */
    fun downloadToken(id: String): String? =
        token(id)?.takeIf { it.isNotBlank() } ?: secrets.get(HfTokenStore.SECRET)?.trim()?.takeIf { it.isNotEmpty() }

    private suspend fun setToken(id: String, value: String?) =
        withContext(Dispatchers.IO) { secrets.set(tokenName(id), value) }

    private class Saved(val models: List<LlmModel>, val unreadable: List<JsonElement>)

    private fun builtIns(prefs: Preferences): List<LlmModel> {
        val peaks = peaksOrNull(prefs).orEmpty()
        return BuiltInModels.all.map { m ->
            val peak = peaks[m.id]?.takeIf { it > (m.measuredPeakBytes ?: 0L) }
            val visionPeak = peaks["${m.id}+vision"]?.takeIf { it > (m.measuredVisionPeakBytes ?: 0L) }
            if (peak != null || visionPeak != null) {
                m.copy(
                    measuredPeakBytes = peak ?: m.measuredPeakBytes,
                    measuredVisionPeakBytes = visionPeak ?: m.measuredVisionPeakBytes,
                )
            } else {
                m
            }
        }
    }

    private fun peaksOrNull(prefs: Preferences): Map<String, Long>? {
        val raw = prefs[PEAKS] ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, Long>>(raw) }.getOrNull()
    }

    private fun added(prefs: Preferences): List<LlmModel> = saved(prefs)?.models.orEmpty()

    /** Null when the stored value isn't a JSON array: writes must leave it alone. */
    private fun saved(prefs: Preferences): Saved? {
        val raw = prefs[MODELS] ?: return Saved(emptyList(), emptyList())
        val entries = runCatching { json.parseToJsonElement(raw) as JsonArray }.getOrNull() ?: return null
        val models = mutableListOf<LlmModel>()
        val unreadable = mutableListOf<JsonElement>()
        entries.forEach { entry ->
            runCatching { json.decodeFromJsonElement<LlmModel>(entry) }
                .onSuccess { models += it }
                .onFailure { unreadable += entry }
        }
        return Saved(models, unreadable)
    }

    private fun MutablePreferences.save(saved: Saved, models: List<LlmModel>) {
        this[MODELS] = json.encodeToString(JsonArray(models.map { json.encodeToJsonElement(it) } + saved.unreadable))
    }

    companion object {
        private val MODELS = stringPreferencesKey("models")
        private val ACTIVE = stringPreferencesKey("active_id")
        private val DEFAULT_REV = stringPreferencesKey("default_rev")
        private const val DEFAULT_REV_NOW = "omni"
        private const val QWEN_DEFAULT_ID = "qwen3_5_2b"
        private const val LFM3_DEFAULT_ID = "lfm3_1_7b"
        // Peaks measured under LiteRT-LM (key "peaks") are wrong for llama.cpp, which uses far less memory,
        // and one of them could flag the built-in model as too big. A new key makes the old values ignored.
        private val PEAKS = stringPreferencesKey("peaks_llamacpp")
        private val json = Json { ignoreUnknownKeys = true }

        private fun tokenName(id: String) = "hf_token_$id"

        /** The file name without `.gguf` for an https link whose path ends in `.gguf`, else null. */
        internal fun ggufFileName(link: String): String? {
            val uri = runCatching { URI(link) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrEmpty()) return null
            val file = uri.path.orEmpty().substringAfterLast('/')
            if (!file.endsWith(EXTENSION, ignoreCase = true) || file.length == EXTENSION.length) return null
            return file.dropLast(EXTENSION.length)
        }

        private const val EXTENSION = ".gguf"
    }
}

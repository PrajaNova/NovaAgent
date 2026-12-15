package dev.draco.launcher.brain.models

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.draco.launcher.security.SecretStore
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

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
 * (key [MODELS]) with the active id (key [ACTIVE]) in the `phone_brain_models` DataStore. Hugging Face
 * tokens live only in [secrets] as `hf_token_<id>`, never in the JSON.
 */
class ModelRegistry(
    private val store: DataStore<Preferences>,
    private val secrets: SecretStore,
    private val newId: () -> String = { UUID.randomUUID().toString().replace("-", "").take(8) },
) {
    val models: Flow<List<LlmModel>> = store.data.map { BuiltInModels.all + added(it) }

    /** A missing or unknown stored id reads as Qwen. */
    val active: Flow<LlmModel> = store.data.map { prefs ->
        val id = prefs[ACTIVE]
        (BuiltInModels.all + added(prefs)).firstOrNull { it.id == id } ?: BuiltInModels.QWEN
    }

    suspend fun add(url: String, name: String?, style: PromptStyle?, token: String?): AddResult {
        val link = url.trim()
        val fileName = litertlmFileName(link)
            ?: return AddResult.Invalid("Use an https link to a .litertlm file")
        var result: AddResult = AddResult.Invalid("Already added")
        store.edit { prefs ->
            val current = added(prefs)
            if ((BuiltInModels.all + current).any { it.url == link }) return@edit
            val displayName = name?.trim()?.takeIf { it.isNotEmpty() } ?: fileName
            val model = LlmModel(
                id = newId(),
                name = displayName,
                url = link,
                style = style ?: PromptStyle.guess("$link $displayName"),
            )
            prefs[MODELS] = json.encodeToString(current + model)
            result = AddResult.Added(model)
        }
        val model = (result as? AddResult.Added)?.model
        if (model != null && !token.isNullOrBlank()) setToken(model.id, token)
        return result
    }

    /** No-op for built-ins and unknown ids. A blank [name] keeps the old one. */
    suspend fun update(id: String, name: String, style: PromptStyle, token: TokenChange) {
        var found = false
        store.edit { prefs ->
            val current = added(prefs)
            if (current.none { it.id == id }) return@edit
            found = true
            prefs[MODELS] = json.encodeToString(
                current.map { if (it.id == id) it.copy(name = name.trim().ifEmpty { it.name }, style = style) else it },
            )
        }
        if (!found) return
        when (token) {
            TokenChange.Keep -> Unit
            TokenChange.Clear -> setToken(id, null)
            is TokenChange.Set -> setToken(id, token.value)
        }
    }

    /** Drops an added model and its token; the active model falls back to Qwen. Built-ins stay. */
    suspend fun remove(id: String) {
        var removed = false
        store.edit { prefs ->
            val current = added(prefs)
            if (current.none { it.id == id }) return@edit
            removed = true
            prefs[MODELS] = json.encodeToString(current.filterNot { it.id == id })
            if (prefs[ACTIVE] == id) prefs.remove(ACTIVE)
        }
        if (removed) setToken(id, null)
    }

    /** Ignored for unknown ids. */
    suspend fun setActive(id: String) {
        store.edit { prefs ->
            if ((BuiltInModels.all + added(prefs)).any { it.id == id }) prefs[ACTIVE] = id
        }
    }

    /** Remembers the server's size for an added model (built-ins have theirs pinned). */
    suspend fun recordSize(id: String, bytes: Long) {
        store.edit { prefs ->
            val current = added(prefs)
            if (current.none { it.id == id }) return@edit
            prefs[MODELS] = json.encodeToString(current.map { if (it.id == id) it.copy(sizeBytes = bytes) else it })
        }
    }

    /** Blocking (Keystore): call off the main thread. */
    fun token(id: String): String? = secrets.get(tokenName(id))

    private suspend fun setToken(id: String, value: String?) =
        withContext(Dispatchers.IO) { secrets.set(tokenName(id), value) }

    private fun added(prefs: Preferences): List<LlmModel> =
        prefs[MODELS]?.let { runCatching { json.decodeFromString<List<LlmModel>>(it) }.getOrNull() }.orEmpty()

    companion object {
        private val MODELS = stringPreferencesKey("models")
        private val ACTIVE = stringPreferencesKey("active_id")
        private val json = Json { ignoreUnknownKeys = true }

        private fun tokenName(id: String) = "hf_token_$id"

        /** The file name without `.litertlm` for an https link whose path ends in `.litertlm`, else null. */
        internal fun litertlmFileName(link: String): String? {
            val uri = runCatching { URI(link) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrEmpty()) return null
            val file = uri.path.orEmpty().substringAfterLast('/')
            if (!file.endsWith(EXTENSION, ignoreCase = true) || file.length == EXTENSION.length) return null
            return file.dropLast(EXTENSION.length)
        }

        private const val EXTENSION = ".litertlm"
    }
}

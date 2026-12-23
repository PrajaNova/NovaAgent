package com.prajanova.agent.core

import com.prajanova.agent.platform.security.SecretStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * The owner's Hugging Face token (Settings → Hugging Face token), used for every huggingface.co request so
 * gated models can be searched and downloaded. Encrypted in [SecretStore]; never logged or shown after saving.
 * A model's own token (added by link) wins over this one.
 */
class HfTokenStore(
    private val secrets: SecretStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _isSet = MutableStateFlow(false)
    val isSet: StateFlow<Boolean> = _isSet.asStateFlow()

    /** Reads whether a token is saved, for [isSet]. */
    suspend fun load() {
        _isSet.value = get() != null
    }

    suspend fun get(): String? = withContext(io) { blockingGet() }

    /** Blocking (Keystore): call off the main thread. */
    fun blockingGet(): String? = secrets.get(SECRET)?.trim()?.takeIf { it.isNotEmpty() }

    /** Trims spaces; null or blank removes the token. */
    suspend fun set(value: String?) {
        val v = value?.trim()?.takeIf { it.isNotEmpty() }
        withContext(io) { secrets.set(SECRET, v) }
        _isSet.value = v != null
    }

    companion object {
        const val SECRET = "hf_token"
    }
}

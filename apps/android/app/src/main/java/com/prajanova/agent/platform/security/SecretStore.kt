package com.prajanova.agent.platform.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import com.prajanova.agent.app.AppGraph

interface SecretStore {
    fun get(name: String): String?

    /** A null or blank [value] removes the stored secret. */
    fun set(name: String, value: String?)
}

/**
 * Secrets are encrypted with an AES-256-GCM key (alias [ALIAS]) that never leaves the AndroidKeyStore.
 * Each named entry in the private SharedPreferences file "keys" is `base64(iv + ciphertext)`.
 * Blocking (Keystore + disk): call off the main thread.
 */
class KeystoreSecretStore internal constructor(
    context: Context,
    private val keyOverride: (() -> SecretKey)?,
) : SecretStore {
    constructor(context: Context) : this(context, null)

    // Lazy: the store is built on the main thread in AppGraph.init; the first real use is off it.
    private val prefs: SharedPreferences by lazy {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    /** Removes the agy relay token and the cloud API keys of removed features. Blocking: call off the main thread. */
    fun clearRetired() {
        prefs.edit().apply { RETIRED.forEach(::remove) }.commit()
    }

    override fun get(name: String): String? {
        val stored = prefs.getString(name, null) ?: return null
        return try {
            val bytes = Base64.getDecoder().decode(stored)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            null // Keystore key lost or entry corrupt: the user has to enter it again.
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    override fun set(name: String, value: String?) {
        if (value.isNullOrBlank()) {
            prefs.edit().remove(name).commit()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        check(iv.size == IV_BYTES) { "unexpected IV size ${iv.size}" }
        val encoded = Base64.getEncoder().encodeToString(iv + cipher.doFinal(value.trim().toByteArray(Charsets.UTF_8)))
        prefs.edit().putString(name, encoded).commit()
    }

    @Synchronized
    private fun secretKey(): SecretKey {
        keyOverride?.let { return it() }
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "nova_api_key"
        const val PREFS = "keys"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        val RETIRED = listOf("relay_token", "GEMINI", "CLAUDE")
    }
}

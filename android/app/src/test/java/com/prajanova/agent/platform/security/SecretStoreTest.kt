package com.prajanova.agent.platform.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import javax.crypto.KeyGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SecretStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    // Robolectric has no AndroidKeyStore: a software AES key stands in for it.
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private fun store() = KeystoreSecretStore(context) { key }

    @Test
    fun roundTripsAndClears() {
        val store = store()
        store.set("hf_token_gemma", "hf_abc")
        assertEquals("hf_abc", store.get("hf_token_gemma"))
        assertEquals("hf_abc", store().get("hf_token_gemma"))
        assertNull(store.get("other"))
        store.set("hf_token_gemma", null)
        assertNull(store.get("hf_token_gemma"))
        store.set("hf_token_gemma", "x")
        store.set("hf_token_gemma", " ")
        assertNull(store.get("hf_token_gemma"))
    }

    @Test
    fun clearRetiredDeletesTheRelayTokenAndCloudKeys() {
        val prefs = context.getSharedPreferences("keys", Context.MODE_PRIVATE)
        prefs.edit().putString("relay_token", "r").putString("CLAUDE", "c").putString("GEMINI", "g").commit()
        val store = store()
        // Construction does no disk work (it runs on the main thread); the cleanup is explicit.
        assertTrue(prefs.contains("relay_token"))
        store.clearRetired()
        store.set("hf_token_a", "kept")

        assertFalse(prefs.contains("relay_token"))
        assertFalse(prefs.contains("CLAUDE"))
        assertFalse(prefs.contains("GEMINI"))
        assertEquals("kept", store().get("hf_token_a"))
    }
}

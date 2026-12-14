package dev.draco.launcher.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.draco.launcher.settings.CloudProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ApiKeyStoreTest {
    private val store = KeystoreApiKeyStore(InstrumentationRegistry.getInstrumentation().targetContext)

    @After fun clear() {
        store.set(CloudProvider.CLAUDE, null)
        store.set(CloudProvider.GEMINI, null)
    }

    @Test fun roundTripsAndClears() {
        store.set(CloudProvider.CLAUDE, "sk-x")
        assertEquals("sk-x", store.get(CloudProvider.CLAUDE))
        store.set(CloudProvider.CLAUDE, null)
        assertNull(store.get(CloudProvider.CLAUDE))
    }

    @Test fun providersAreSeparate() {
        store.set(CloudProvider.GEMINI, "g")
        assertNull(store.get(CloudProvider.CLAUDE))
        assertEquals("g", KeystoreApiKeyStore(InstrumentationRegistry.getInstrumentation().targetContext).get(CloudProvider.GEMINI))
        assertNull(store.get(CloudProvider.NONE))
    }
}

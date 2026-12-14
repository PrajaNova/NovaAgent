package dev.draco.launcher.agent.relay

import android.app.Application
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import dev.draco.launcher.security.KeystoreApiKeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class TermuxRelayStarterTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun missingTermuxReturnsNotInstalled() {
        val starter = TermuxRelayStarter(app)
        assertEquals(StartResult.NotInstalled, starter.start("abc", 8766))
    }

    @Test fun missingPermissionReturnsNoPermission() {
        @Suppress("DEPRECATION")
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = "com.termux" })
        val starter = TermuxRelayStarter(app)
        assertEquals(StartResult.NoPermission, starter.start("abc", 8766))
    }

    @Test fun grantedPermissionStartsRunCommandService() {
        @Suppress("DEPRECATION")
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = "com.termux" })
        shadowOf(app).grantPermissions(TermuxRelayStarter.PERMISSION_RUN_COMMAND)

        val starter = TermuxRelayStarter(app)
        val res = starter.start("deadbeef", 8766)

        assertEquals(StartResult.Started, res)
        val started = shadowOf(app).nextStartedService
        assertEquals(TermuxRelayStarter.ACTION_RUN_COMMAND, started.action)
        assertEquals("com.termux", started.component?.packageName)
        assertEquals(TermuxRelayStarter.SERVICE_RUN_COMMAND, started.component?.className)
        assertEquals(TermuxRelayStarter.RELAY_BIN_PATH, started.getStringExtra(TermuxRelayStarter.EXTRA_COMMAND_PATH))
        assertEquals(
            listOf("--token", "deadbeef", "--port", "8766"),
            started.getStringArrayExtra(TermuxRelayStarter.EXTRA_ARGUMENTS)?.toList(),
        )
        assertTrue(started.getBooleanExtra(TermuxRelayStarter.EXTRA_BACKGROUND, false))
    }

    @Test fun keystoreRelayTokenIsStableHexAndRotates() {
        val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store1 = KeystoreApiKeyStore(app) { key }
        val store2 = KeystoreApiKeyStore(app) { key }

        val first = store1.relayToken()
        assertEquals(64, first.length)
        assertTrue(first.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(first, store1.relayToken())
        assertEquals(first, store2.relayToken())

        val rotated = store1.rotateRelayToken()
        assertEquals(64, rotated.length)
        assertTrue(rotated.all { it in '0'..'9' || it in 'a'..'f' })
        assertNotEquals(first, rotated)
        assertEquals(rotated, store2.relayToken())
    }
}

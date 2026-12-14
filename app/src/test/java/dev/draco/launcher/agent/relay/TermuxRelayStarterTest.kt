package dev.draco.launcher.agent.relay

import android.app.Activity
import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInfo
import android.os.Build
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import dev.draco.launcher.security.KeystoreApiKeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    @Test fun grantedPermissionAttachesPendingIntentAndMapsExternalAppsOff() {
        @Suppress("DEPRECATION")
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = "com.termux" })
        shadowOf(app).grantPermissions(TermuxRelayStarter.PERMISSION_RUN_COMMAND)

        val starter = TermuxRelayStarter(app)
        assertEquals(StartResult.Started, starter.start("deadbeef", 8766))

        val started = shadowOf(app).nextStartedService
        @Suppress("DEPRECATION")
        val pendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            started.getParcelableExtra(TermuxRelayStarter.EXTRA_PENDING_INTENT, PendingIntent::class.java)
        } else {
            started.getParcelableExtra(TermuxRelayStarter.EXTRA_PENDING_INTENT)
        }
        assertNotNull(pendingIntent)

        val savedIntent = shadowOf(pendingIntent).savedIntent
        val callbackIntent = Intent(savedIntent).apply {
            putExtra(
                TermuxRelayStarter.EXTRA_PLUGIN_RESULT_BUNDLE,
                Bundle().apply {
                    putInt(TermuxRelayStarter.EXTRA_RESULT_ERR, 1)
                    putString(
                        TermuxRelayStarter.EXTRA_RESULT_ERRMSG,
                        "RunCommandService require allow-external-apps property to be set to true in ~/.termux/termux.properties file.",
                    )
                },
            )
        }
        TermuxResultReceiver().onReceive(app, callbackIntent)

        assertEquals(StartResult.ExternalAppsOff, starter.consumeLastResult())
        assertNull(starter.consumeLastResult())
    }

    @Test fun termuxResultReceiverMapsOtherErrorsAndSuccess() {
        @Suppress("DEPRECATION")
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = "com.termux" })
        shadowOf(app).grantPermissions(TermuxRelayStarter.PERMISSION_RUN_COMMAND)

        val starter = TermuxRelayStarter(app)
        assertEquals(StartResult.Started, starter.start("tok", 8766))
        val firstSaved = shadowOf(
            @Suppress("DEPRECATION")
            shadowOf(app).nextStartedService.getParcelableExtra<PendingIntent>(TermuxRelayStarter.EXTRA_PENDING_INTENT),
        ).savedIntent
        TermuxResultReceiver().onReceive(
            app,
            Intent(firstSaved).apply {
                putExtra(
                    TermuxRelayStarter.EXTRA_PLUGIN_RESULT_BUNDLE,
                    Bundle().apply {
                        putInt(TermuxRelayStarter.EXTRA_RESULT_ERR, 2)
                        putString(TermuxRelayStarter.EXTRA_RESULT_ERRMSG, "Executable not found")
                    },
                )
            },
        )
        val failed = starter.consumeLastResult()
        assertTrue(failed is StartResult.Failed)

        assertEquals(StartResult.Started, starter.start("tok", 8766))
        val secondSaved = shadowOf(
            @Suppress("DEPRECATION")
            shadowOf(app).nextStartedService.getParcelableExtra<PendingIntent>(TermuxRelayStarter.EXTRA_PENDING_INTENT),
        ).savedIntent
        TermuxResultReceiver().onReceive(
            app,
            Intent(secondSaved).apply {
                putExtra(
                    TermuxRelayStarter.EXTRA_PLUGIN_RESULT_BUNDLE,
                    Bundle().apply {
                        putInt(TermuxRelayStarter.EXTRA_RESULT_ERR, Activity.RESULT_OK)
                        putInt(TermuxRelayStarter.EXTRA_RESULT_EXIT_CODE, 0)
                    },
                )
            },
        )
        assertNull(starter.consumeLastResult())
    }

    @Test fun foregroundServiceStartNotAllowedMapsToFailed() {
        @Suppress("DEPRECATION")
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = "com.termux" })
        shadowOf(app).grantPermissions(TermuxRelayStarter.PERMISSION_RUN_COMMAND)

        val bgContext = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: Intent?): ComponentName? {
                throw ForegroundServiceStartNotAllowedException("background start blocked")
            }
        }
        val starter = TermuxRelayStarter(bgContext)
        val res = starter.start("tok", 8766)
        assertTrue(res is StartResult.Failed)
    }
}

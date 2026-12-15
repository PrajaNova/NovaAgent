package dev.draco.launcher.agent.tools

import android.Manifest
import android.app.Application
import android.content.Intent
import android.os.BatteryManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class DeviceInfoTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    private val snap = DeviceSnapshot(
        batteryPct = 82, charging = true, tempC = 31.5,
        freeBytes = 12L * 1024 * 1024 * 1024, totalBytes = 128L * 1024 * 1024 * 1024,
        ssid = "HomeNet", android = "16", model = "Samsung SM-S908E",
    )

    @Test fun describesEverything() {
        val t = snap.describe()
        for (part in listOf("82%", "charging", "31.5 °C", "12 GB free of 128 GB", "Wi-Fi: HomeNet", "Android 16", "Samsung SM-S908E")) {
            assertTrue("missing '$part' in: $t", part in t)
        }
    }

    @Test fun omitsUnknowns() {
        val t = snap.copy(ssid = null, tempC = null, charging = false).describe()
        assertFalse(t, "Wi-Fi" in t)
        assertFalse(t, "°C" in t)
        assertTrue(t, "not charging" in t)
    }

    @Test fun probeReadsBatteryStickyIntent() {
        @Suppress("DEPRECATION") // the only way to plant the battery sticky intent in Robolectric
        app.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_LEVEL, 40)
                .putExtra(BatteryManager.EXTRA_SCALE, 100)
                .putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_CHARGING)
                .putExtra(BatteryManager.EXTRA_TEMPERATURE, 287),
        )
        val s = AndroidDeviceProbe(app).snapshot()
        assertEquals(40, s.batteryPct)
        assertEquals(true, s.charging)
        assertEquals(28.7, s.tempC!!, 0.001)
    }

    @Test fun ssidOmittedWithoutLocationPermission() {
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertNull(AndroidDeviceProbe(app).snapshot().ssid)
    }
}

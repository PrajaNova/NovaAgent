package dev.draco.launcher.agent.tools

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import dev.draco.launcher.ui.chat.formatFileSize
import java.util.Locale

/** What device_info reports; null fields are unknown and left out. */
data class DeviceSnapshot(
    val batteryPct: Int?,
    val charging: Boolean?,
    val tempC: Double?,
    val freeBytes: Long?,
    val totalBytes: Long?,
    val ssid: String?,
    val android: String,
    val model: String,
)

fun interface DeviceProbe {
    fun snapshot(): DeviceSnapshot
}

fun DeviceSnapshot.describe(): String = buildList {
    batteryPct?.let { pct ->
        add("Battery $pct%" + when (charging) { true -> ", charging"; false -> ", not charging"; null -> "" })
    }
    tempC?.let { add("Battery temperature ${String.format(Locale.US, "%.1f", it)} °C") }
    if (freeBytes != null && totalBytes != null) add("Storage: ${formatFileSize(freeBytes)} free of ${formatFileSize(totalBytes)}")
    ssid?.let { add("Wi-Fi: $it") }
    add("Android $android, $model")
}.joinToString("\n")

/** Battery from the sticky ACTION_BATTERY_CHANGED, storage from StatFs, SSID only if location is already granted. */
class AndroidDeviceProbe(context: Context) : DeviceProbe {
    private val ctx = context.applicationContext

    override fun snapshot(): DeviceSnapshot {
        val battery = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val stat = sharedRoot()?.let { runCatching { StatFs(it.path) }.getOrNull() }
        return DeviceSnapshot(
            batteryPct = if (level >= 0 && scale > 0) level * 100 / scale else null,
            charging = if (status < 0) null else
                status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL,
            tempC = if (temp == Int.MIN_VALUE) null else temp / 10.0,
            freeBytes = stat?.availableBytes,
            totalBytes = stat?.totalBytes,
            ssid = ssid(),
            android = Build.VERSION.RELEASE,
            model = "${Build.MANUFACTURER.replaceFirstChar { it.titlecase(Locale.US) }} ${Build.MODEL}",
        )
    }

    /** Never requests location; Android hides the SSID without it. */
    private fun ssid(): String? {
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        val wifi = ctx.getSystemService(WifiManager::class.java) ?: return null
        // connectionInfo is deprecated, but its replacement needs an async NetworkCallback for one string.
        @Suppress("DEPRECATION")
        val raw = runCatching { wifi.connectionInfo?.ssid }.getOrNull() ?: return null
        return raw.removeSurrounding("\"").takeIf { it.isNotBlank() && it != WifiManager.UNKNOWN_SSID }
    }
}

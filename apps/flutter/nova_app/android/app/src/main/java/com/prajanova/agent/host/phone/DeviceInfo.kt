package com.prajanova.agent.host.phone

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import com.prajanova.agent.platform.attach.formatFileSize
import java.util.Locale

/** What device_info reports; null fields are unknown and left out. */
data class DeviceSnapshot(
    val batteryPct: Int?,
    val charging: Boolean?,
    val tempC: Double?,
    val freeBytes: Long?,
    val totalBytes: Long?,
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
    add("Android $android, $model")
}.joinToString("\n")

/** Battery from the sticky ACTION_BATTERY_CHANGED, storage from StatFs. */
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
            android = Build.VERSION.RELEASE,
            model = "${Build.MANUFACTURER.replaceFirstChar { it.titlecase(Locale.US) }} ${Build.MODEL}",
        )
    }
}

package com.prajanova.agent.host.phone

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.util.concurrent.TimeUnit
import rikka.shizuku.Shizuku

/** Shizuku's own permission name; a NeedsPermission card with it asks Shizuku on tap, never automatically. */
const val SHIZUKU_PERMISSION = "moe.shizuku.manager.permission.API_V23"
const val DND_ACCESS_GRANT = "nova.grant.DND_ACCESS"

val TOGGLE_SETTINGS = listOf("wifi", "bluetooth", "dark_mode", "mobile_data", "dnd", "rotation", "silent", "vibrate")

enum class ShizukuState { UNAVAILABLE, NOT_GRANTED, READY }

interface ShizukuAccess {
    fun state(): ShizukuState
    /** Runs [command] as the shell user; true if it exited 0. */
    fun run(command: List<String>): Boolean
    /** Shows Shizuku's own dialog. Only call from a user tap. */
    fun requestPermission(onResult: (Boolean) -> Unit)
}

fun toggleCommand(setting: String, on: Boolean): List<String> = when (setting) {
    "wifi" -> listOf("svc", "wifi", if (on) "enable" else "disable")
    "bluetooth" -> listOf("svc", "bluetooth", if (on) "enable" else "disable")
    "mobile_data" -> listOf("svc", "data", if (on) "enable" else "disable")
    "dark_mode" -> listOf("cmd", "uimode", "night", if (on) "yes" else "no")
    else -> throw IllegalArgumentException("unknown setting $setting")
}

/** The page to switch [setting] by hand when Shizuku can't. */
fun toggleSettingsIntent(setting: String): Intent = Intent(
    when (setting) {
        "wifi" -> Settings.Panel.ACTION_WIFI
        "mobile_data" -> Settings.Panel.ACTION_INTERNET_CONNECTIVITY
        "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
        "dnd" -> "android.settings.ZEN_MODE_PRIORITY_SETTINGS"
        "silent", "vibrate" -> Settings.ACTION_SOUND_SETTINGS
        else -> Settings.ACTION_DISPLAY_SETTINGS
    },
)

fun toggleLabel(setting: String): String = when (setting) {
    "wifi" -> "Wi-Fi"
    "bluetooth" -> "Bluetooth"
    "mobile_data" -> "Mobile data"
    "dnd" -> "Do Not Disturb"
    "rotation" -> "Auto-rotate"
    "silent" -> "Silent mode"
    "vibrate" -> "Vibrate"
    else -> "Dark mode"
}

/** Shizuku (or Sui) through its binder; the binder arrives via ShizukuProvider in the manifest. */
class RealShizuku : ShizukuAccess {
    override fun state(): ShizukuState = try {
        when {
            !Shizuku.pingBinder() || Shizuku.isPreV11() -> ShizukuState.UNAVAILABLE
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> ShizukuState.READY
            else -> ShizukuState.NOT_GRANTED
        }
    } catch (_: Throwable) {
        ShizukuState.UNAVAILABLE
    }

    override fun run(command: List<String>): Boolean = try {
        val process = NEW_PROCESS.invoke(null, command.toTypedArray(), null, null) as Process
        val done = process.waitFor(RUN_TIMEOUT_S, TimeUnit.SECONDS)
        if (!done) process.destroy()
        done && process.exitValue() == 0
    } catch (_: Throwable) {
        false
    }

    override fun requestPermission(onResult: (Boolean) -> Unit) {
        val listener = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                if (requestCode != REQUEST_CODE) return
                Shizuku.removeRequestPermissionResultListener(this)
                onResult(grantResult == PackageManager.PERMISSION_GRANTED)
            }
        }
        try {
            Shizuku.addRequestPermissionResultListener(listener, Handler(Looper.getMainLooper()))
            Shizuku.requestPermission(REQUEST_CODE)
        } catch (_: Throwable) {
            Shizuku.removeRequestPermissionResultListener(listener)
            onResult(false)
        }
    }

    private companion object {
        const val REQUEST_CODE = 7301
        const val RUN_TIMEOUT_S = 5L

        // ponytail: newProcess is private since API 13; a UserService (AIDL) is the supported way if this breaks.
        val NEW_PROCESS by lazy {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java,
            ).apply { isAccessible = true }
        }
    }
}

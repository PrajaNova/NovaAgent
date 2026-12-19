package com.prajanova.agent.host.phone

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.view.KeyEvent
import kotlin.math.roundToInt

/** System-level actions: notification shade, torch, media keys, brightness, volume and toggles. */
class SystemActions(
    context: Context,
    private val canWrite: () -> Boolean = { Settings.System.canWrite(context.applicationContext) },
    private val hasDnd: () -> Boolean = {
        (context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .isNotificationPolicyAccessGranted
    },
) {
    private val ctx = context.applicationContext

    /**
     * Opens the notification shade via the hidden `StatusBarManager.expandNotificationsPanel`
     * (needs `EXPAND_STATUS_BAR`). Returns false if the platform blocks or lacks it.
     */
    @SuppressLint("WrongConstant")
    fun expandNotifications(): Boolean = try {
        val statusBar = ctx.getSystemService("statusbar")
        if (statusBar == null) {
            false
        } else {
            statusBar.javaClass.getMethod("expandNotificationsPanel").invoke(statusBar)
            true
        }
    } catch (_: Throwable) {
        false
    }

    /** Switches the torch on the first camera with a flash unit. False if none or it fails. */
    fun setTorch(on: Boolean): Boolean = try {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
        if (id == null) {
            false
        } else {
            cm.setTorchMode(id, on)
            true
        }
    } catch (_: Throwable) {
        false
    }

    /** [action] is one of play, pause, next, previous. Unknown values are ignored. */
    fun mediaKey(action: String) {
        val code = when (action.lowercase()) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return
        }
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    fun canWriteSettings(): Boolean = canWrite()

    /** Current screen brightness as 0..100, or 50 if unreadable. */
    fun brightness(): Int = try {
        val raw = Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        (raw * 100.0 / 255.0).roundToInt().coerceIn(0, 100)
    } catch (_: Throwable) {
        50
    }

    /** Turns auto-brightness off and sets screen brightness to [percent] (clamped 0..100). */
    fun setBrightness(percent: Int): Boolean {
        if (!canWriteSettings()) return false
        val clamped = percent.coerceIn(0, 100)
        return try {
            Settings.System.putInt(
                ctx.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
            )
            Settings.System.putInt(
                ctx.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                (clamped * 255.0 / 100.0).roundToInt().coerceIn(0, 255),
            )
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Current stream volume as 0..100. */
    fun volume(stream: Int): Int {
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = audio.getStreamMaxVolume(stream).coerceAtLeast(1)
        return (audio.getStreamVolume(stream) * 100.0 / max).roundToInt().coerceIn(0, 100)
    }

    /** Sets [stream] volume to [percent] (clamped 0..100). */
    fun setVolume(stream: Int, percent: Int): Boolean = try {
        val clamped = percent.coerceIn(0, 100)
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = audio.getStreamMaxVolume(stream)
        val index = (clamped * max / 100.0).roundToInt().coerceIn(0, max)
        audio.setStreamVolume(stream, index, 0)
        true
    } catch (_: Throwable) {
        false
    }

    /** Steps [stream] volume by [delta] indices. */
    fun stepVolume(stream: Int, delta: Int): Boolean = try {
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = audio.getStreamMaxVolume(stream)
        val min = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) audio.getStreamMinVolume(stream) else 0
        val next = (audio.getStreamVolume(stream) + delta).coerceIn(min, max)
        audio.setStreamVolume(stream, next, 0)
        true
    } catch (_: Throwable) {
        false
    }

    fun hasDndAccess(): Boolean = hasDnd()

    fun setDnd(on: Boolean): Boolean {
        if (!hasDndAccess()) return false
        return try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.setInterruptionFilter(
                if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                else NotificationManager.INTERRUPTION_FILTER_ALL,
            )
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun setAutoRotate(on: Boolean): Boolean {
        if (!canWriteSettings()) return false
        return try {
            Settings.System.putInt(
                ctx.contentResolver,
                Settings.System.ACCELEROMETER_ROTATION,
                if (on) 1 else 0,
            )
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun setRinger(mode: Int): Boolean {
        if (!hasDndAccess()) return false
        return try {
            val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audio.ringerMode = mode
            true
        } catch (_: Throwable) {
            false
        }
    }
}

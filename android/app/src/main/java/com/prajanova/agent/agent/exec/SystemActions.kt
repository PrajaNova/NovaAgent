package com.prajanova.agent.agent.exec

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.view.KeyEvent

/** System-level actions: notification shade, torch and media keys. */
class SystemActions(context: Context) {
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
}

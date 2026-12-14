package dev.draco.launcher.agent.exec

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.view.KeyEvent

interface AssistantHandoff {
    fun askGemini(): Boolean
    fun sendToClaude(text: String): Boolean
}

/** System-level actions: notification shade, torch, media keys and handoff to other assistants. */
class SystemActions(context: Context) : AssistantHandoff {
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

    /** Opens the system assistant. False if none resolves. */
    override fun askGemini(): Boolean = start(Intent(Intent.ACTION_ASSIST))

    /** Shares [text] to the Claude app, or just opens it if [text] is blank or the send can't resolve. */
    override fun sendToClaude(text: String): Boolean {
        if (text.isNotBlank()) {
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, text)
                .setPackage(CLAUDE_PACKAGE)
            if (start(send)) return true
        }
        val launch = ctx.packageManager.getLaunchIntentForPackage(CLAUDE_PACKAGE) ?: return false
        return start(launch)
    }

    private fun start(intent: Intent): Boolean {
        if (intent.resolveActivity(ctx.packageManager) == null) return false
        return try {
            ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Throwable) {
            false
        }
    }

    private companion object {
        const val CLAUDE_PACKAGE = "com.anthropic.claude"
    }
}

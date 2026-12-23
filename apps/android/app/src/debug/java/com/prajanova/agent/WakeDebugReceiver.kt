package com.prajanova.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.app.VoiceService
import com.prajanova.agent.voice.models.VoiceModelId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Debug only: turns "Hey Nova" wake mode on or off, or dumps raw wake mic audio.
 * `adb shell am broadcast -n com.prajanova.agent/.WakeDebugReceiver --es wake on`
 * `adb shell am broadcast -n com.prajanova.agent/.WakeDebugReceiver --es wake off`
 * `adb shell am broadcast -n com.prajanova.agent/.WakeDebugReceiver --es wake dump`
 */
class WakeDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val mode = intent.getStringExtra("wake") ?: run {
            Log.w(TAG, "debug switch missing --es wake on|off|dump")
            return
        }
        val appContext = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                when (mode) {
                    "on" -> {
                        Log.i(TAG, "debug wake=on: saving setting")
                        AppGraph.settingsRepository.setWakeWord(true)
                        val ready = AppGraph.modelManager.ready(VoiceModelId.KWS_EN)
                        if (ready == null) {
                            Log.i(TAG, "debug wake=on: downloading KWS_EN")
                            AppGraph.modelManager.download(VoiceModelId.KWS_EN)
                            val after = AppGraph.modelManager.ready(VoiceModelId.KWS_EN)
                            Log.i(TAG, "debug wake=on: KWS_EN ready=${after != null}")
                        } else {
                            Log.i(TAG, "debug wake=on: KWS_EN already ready")
                        }
                        Log.i(TAG, "debug wake=on: starting VoiceService")
                        VoiceService.start(appContext)
                    }
                    "off" -> {
                        Log.i(TAG, "debug wake=off: saving setting")
                        AppGraph.settingsRepository.setWakeWord(false)
                        Log.i(TAG, "debug wake=off: stopping VoiceService")
                        VoiceService.stop(appContext)
                    }
                    "dump" -> {
                        VoiceService.dumpRawWake(appContext)
                    }
                    else -> Log.w(TAG, "debug switch ignored unknown wake=$mode")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "debug switch wake=$mode failed", t)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "NovaWake"
    }
}

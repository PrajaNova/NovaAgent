package com.prajanova.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import com.prajanova.agent.app.AppGraph

/**
 * Debug only: gives the voice bubble a command as if it had been heard, and logs the reply under `NovaSay`.
 * `adb shell "am broadcast -n com.prajanova.agent/.BubbleSayReceiver --es say 'scroll down'"`. Only adb holds the DUMP permission it asks for.
 * It can't approve anything: the tick still needs a tap.
 */
class BubbleSayReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val said = intent.getStringExtra("say") ?: return
        val bubble = AppGraph.bubbleController
        val chat = AppGraph.chatViewModel
        chat.setBubbleActive(true)
        val id = chat.submitFromVoice(said, null) ?: return
        val reply = chat.speechFlowFor(id) ?: return
        val t0 = System.nanoTime()
        CoroutineScope(Dispatchers.Main).launch {
            val text = reply.toList().joinToString("")
            Log.i("NovaSay", "\"$said\" ${(System.nanoTime() - t0) / 1_000_000}ms look=${bubble.look.value} reply=$text")
        }
    }
}

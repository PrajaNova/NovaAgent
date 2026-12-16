package dev.draco.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.draco.launcher.brain.llm.LlmRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch

/**
 * SPIKE (debug only): runs a fixed prompt set through the active model with the engine's native tool calling
 * and logs each raw result under `DracoSpike`. Never taps UI, never runs a tool.
 * `adb shell am broadcast -n dev.draco.launcher/.SpikeReceiver -a dev.draco.launcher.SPIKE [--ez native false]`
 */
class SpikeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val native = intent.getBooleanExtra("native", true)
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val slot = AppGraph.modelSlot
                val system = "You are Draco, the assistant built into this Android phone. Keep answers short. " +
                    "When the user asks for an action a tool can do, call the tool. Otherwise answer in plain text."
                for ((i, prompt) in PROMPTS.withIndex()) {
                    val t0 = System.nanoTime()
                    val out = try {
                        slot.generate(
                            LlmRequest(
                                system = system,
                                user = prompt,
                                tools = AppGraph.toolRegistry.specs,
                                nativeTools = native,
                                temperature = 0.0,
                            ),
                        ).toList().joinToString("")
                    } catch (e: Throwable) {
                        "ERROR ${e.message}"
                    }
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    Log.i("DracoSpike", "native=$native #$i ${ms}ms prompt=\"$prompt\" -> ${out.replace("\n", "\\n")}")
                }
                Log.i("DracoSpike", "native=$native finished ${PROMPTS.size} prompts")
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        val PROMPTS = listOf(
            "set a timer for 2 minutes",
            "show my screenshots",
            "what's the capital of France",
            "wake me up at 6:30 tomorrow",
            "turn on the flashlight",
            "how much battery do I have",
            "open Chrome",
            "remind me to buy milk tomorrow at 5pm",
            "call Mom",
            "write a note: pick up the parcel",
            "pause the music",
            "find my latest invoice pdf",
            "turn off wifi",
            "who wrote Hamlet",
            "take me to the nearest petrol pump",
            "explain what a CPU does in one sentence",
            "set a 10 minute timer for pasta",
            "open display settings",
            "text Raj that I'm running late",
            "what is 15 percent of 240",
        )
    }
}

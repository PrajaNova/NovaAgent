package dev.draco.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.draco.launcher.brain.Prompts
import dev.draco.launcher.brain.llm.LlmRequest
import java.time.LocalDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Debug only: scores LiteRT-LM tool calling on a fixed prompt set with the real tool subsets and system prompt.
 * `adb shell am broadcast -n dev.draco.launcher/.SpikeReceiver -a dev.draco.launcher.SPIKE [--es model <id>]`
 * Logs one line per prompt and a summary under `DracoSpike`. Never taps UI, never runs a tool.
 */
class SpikeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val mode = "litert"
        val image = intent.getStringExtra("image")
        if (image != null) {
            val pendingVision = goAsync()
            CoroutineScope(Dispatchers.Default).launch {
                try {
                    val question = intent.getStringExtra("ask") ?: "Which app is this screenshot from and what does it show? One sentence."
                    val t0 = System.nanoTime()
                    var first = -1L
                    val out = StringBuilder()
                    try {
                        AppGraph.modelSlot.generate(
                            LlmRequest(user = question, images = listOf(image), temperature = 0.0),
                        ).collect {
                            if (first < 0) first = (System.nanoTime() - t0) / 1_000_000
                            out.append(it)
                        }
                    } catch (e: Throwable) {
                        out.append("ERROR ${e.javaClass.simpleName}: ${e.message?.take(200)}")
                    }
                    Log.i("DracoSpike", "vision ttft=${first}ms total=${(System.nanoTime() - t0) / 1_000_000}ms image=$image -> ${out.toString().replace("\n", " ")}")
                } finally {
                    pendingVision.finish()
                }
            }
            return
        }
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val slot = AppGraph.modelSlot
                intent.getStringExtra("model")?.let {
                    AppGraph.modelRegistry.setActive(it)
                    slot.awaitSwitch()
                }
                var right = 0
                val ttfts = ArrayList<Long>()
                for ((i, case) in CASES.withIndex()) {
                    val offered = Prompts.toolsFor(AppGraph.toolRegistry.specs, case.prompt)
                    val request = LlmRequest(
                        system = Prompts.system(LocalDateTime.now(), offered),
                        user = case.prompt,
                        tools = offered,
                        temperature = 0.0,
                    )
                    val t0 = System.nanoTime()
                    var first = -1L
                    val out = StringBuilder()
                    try {
                        slot.generate(request).collect {
                            if (first < 0) first = (System.nanoTime() - t0) / 1_000_000
                            out.append(it)
                        }
                    } catch (e: Throwable) {
                        out.append("ERROR ${e.message?.take(120)}")
                    }
                    val text = out.toString().replace("\n", "\\n")
                    val tool = CALL.find(text)?.let { it.groupValues[1] }
                    val ok = tool == case.expected
                    if (ok) right++
                    if (first >= 0) ttfts += first
                    Log.i(
                        "DracoSpike",
                        "$mode #$i ${if (ok) "OK  " else "FAIL"} ttft=${first}ms tools=${offered.size} " +
                            "\"${case.prompt}\" expected=${case.expected} got=${tool ?: "text"} -> ${text.take(160)}",
                    )
                }
                Log.i(
                    "DracoSpike",
                    "$mode SUMMARY correct=$right/${CASES.size} medianTtft=${ttfts.sorted().getOrNull(ttfts.size / 2)}ms",
                )
            } finally {
                pending.finish()
            }
        }
    }

    private class Case(val prompt: String, val expected: String?)

    private companion object {
        // The app's wire text for a call: `<tool_call>{"name": "x", ...}</tool_call>`
        val CALL = Regex("""<tool_call>(?:\\n|\s)*\{\s*"name"\s*:\s*"([A-Za-z0-9_.-]+)"""")

        val CASES = listOf(
            Case("set a timer for 2 minutes", "set_timer"),
            Case("show my screenshots", "find_files"),
            Case("what's the capital of France", null),
            Case("wake me up at 6:30 tomorrow", "set_alarm"),
            Case("turn on the flashlight", "flashlight"),
            Case("how much battery do I have", "device_info"),
            Case("open Chrome", "open_app"),
            Case("remind me to buy milk tomorrow at 5pm", "remind"),
            Case("call Mom", "phone_call"),
            Case("write a note: pick up the parcel", "note"),
            Case("pause the music", "media"),
            Case("find my latest invoice pdf", "find_files"),
            Case("turn off wifi", "toggle"),
            Case("who wrote Hamlet", null),
            Case("take me to the nearest petrol pump", "navigate"),
            Case("explain what a CPU does in one sentence", null),
            Case("set a 10 minute timer for pasta", "set_timer"),
            Case("open display settings", "open_settings"),
            Case("text Raj that I'm running late", "message"),
            Case("what is 15 percent of 240", null),
        )
    }
}

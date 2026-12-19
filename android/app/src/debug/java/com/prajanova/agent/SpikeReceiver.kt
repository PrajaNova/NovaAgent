package com.prajanova.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.ActivityManager
import android.os.Debug
import android.util.Log
import com.prajanova.agent.core.Prompts
import com.prajanova.agent.host.llm.LiteRtEngineFactory
import com.prajanova.agent.host.llm.LiteRtEngine
import com.prajanova.agent.host.llm.LlmBackend
import com.prajanova.agent.core.LlmError
import com.prajanova.agent.core.LlmOptions
import com.prajanova.agent.core.LlmRequest
import com.prajanova.agent.core.ModelSlot
import com.prajanova.agent.core.ScheduledTask
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.prajanova.agent.app.AppGraph

/**
 * Debug only: scores LiteRT-LM tool calling on a fixed prompt set with the real tool subsets and system prompt.
 * `adb shell am broadcast -n com.prajanova.agent/.SpikeReceiver -a com.prajanova.agent.SPIKE [--es model <id>]`
 * Logs one line per prompt and a summary under `NovaSpike`. Never taps UI, never runs a tool.
 */
class SpikeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        intent.getStringExtra("chat")?.let { mode ->
            CoroutineScope(Dispatchers.Default).launch { LongChatTest.run(mode, intent.getIntExtra("turns", 60)) }
            return
        }
        // `--es task "give me my briefing"`: schedules it for the next minute, end to end; `--es task ""` deletes those again.
        intent.getStringExtra("task")?.let { request ->
            CoroutineScope(Dispatchers.Default).launch {
                val s = AppGraph.taskScheduler
                if (request.isEmpty()) return@launch s.tasks.first().filter { it.request.endsWith("[test]") }.forEach { s.delete(it.id) }
                val at = LocalDateTime.now().plusMinutes(1)
                s.add(ScheduledTask(request = "$request [test]", time = "%02d:%02d".format(at.hour, at.minute), days = "daily"))
            }
            return
        }
        val ctx = intent.getIntExtra("ctx", 0)
        if (ctx > 0) {
            CoroutineScope(Dispatchers.Default).launch { contextTest(context.applicationContext, ctx) }
            return
        }
        intent.getStringExtra("vision")?.let { v ->
            val vision = v == "on"
            val pendingVision = goAsync()
            CoroutineScope(Dispatchers.Default).launch {
                try {
                    visionTest(context.applicationContext, vision)
                } finally {
                    pendingVision.finish()
                }
            }
            return
        }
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
                    Log.i("NovaSpike", "vision ttft=${first}ms total=${(System.nanoTime() - t0) / 1_000_000}ms image=$image -> ${out.toString().replace("\n", " ")}")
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
                        "NovaSpike",
                        "$mode #$i ${if (ok) "OK  " else "FAIL"} ttft=${first}ms tools=${offered.size} " +
                            "\"${case.prompt}\" expected=${case.expected} got=${tool ?: "text"} -> ${text.take(160)}",
                    )
                }
                Log.i(
                    "NovaSpike",
                    "$mode SUMMARY correct=$right/${CASES.size} medianTtft=${ttfts.sorted().getOrNull(ttfts.size / 2)}ms",
                )
            } finally {
                pending.finish()
            }
        }
    }

    /**
     * `--ei ctx 32768`: loads the active model with that window in place of the app's own, then asks for a fact at the
     * start of ever longer texts. Logs load time, first-token time, the answer and memory per length.
     */
    private suspend fun contextTest(app: Context, ctx: Int) {
        fun log(s: String) { Log.i("NovaSpike", "ctx=$ctx $s") }
        fun mem(): String {
            val info = ActivityManager.MemoryInfo().also { app.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
            return "pss=${Debug.getPss() / 1024}MB free=${info.availMem / 1_048_576}MB low=${info.lowMemory}"
        }
        val file = AppGraph.llmModels.readyFile(AppGraph.modelRegistry.active.first().id) ?: return log("FAIL no model")
        AppGraph.modelSlot.evict(ModelSlot.EvictReason.SWITCH) {
            val thread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val cache = File(app.cacheDir, "litertlm-ctx")
            val llm = LiteRtEngine(LiteRtEngineFactory(cache, app.applicationInfo.nativeLibraryDir, thread), thread, { LlmOptions(contextTokens = ctx) }, listOf(LlmBackend.GPU))
            try {
                log("before ${mem()}")
                var t0 = System.nanoTime()
                fun ms() = (System.nanoTime() - t0) / 1_000_000
                llm.load(file)
                log("loaded backend=${llm.backend} ${ms()}ms ${mem()}")
                for (tokens in listOf(200, 1_500, 3_500, 7_000, 14_000, 28_000).filter { it + 300 < ctx }) {
                    val text = StringBuilder("The secret code word is PINEAPPLE.\n")
                    var n = 0
                    while (text.length < tokens * 3.4) text.append("Note ${++n}: the shop on street ${n * 7 % 90} opened at ${n % 12 + 1} and sold ${n * 13 % 100} items.\n")
                    t0 = System.nanoTime()
                    var first = -1L
                    val out = StringBuilder()
                    try {
                        llm.generate(LlmRequest(user = "$text\nWhat is the secret code word? Answer with the word only.", maxTokens = 32, temperature = 0.0)).collect {
                            if (first < 0) first = ms()
                            out.append(it)
                        }
                    } catch (e: LlmError) {
                        out.append("ERROR ${e.message?.take(200)}")
                    }
                    log("chars=${text.length} ttft=${first}ms total=${ms()}ms ${mem()} -> ${out.toString().trim().take(120)}")
                }
            } catch (e: Throwable) {
                log("FAIL ${e.javaClass.simpleName}: ${e.message?.take(300)} ${mem()}")
            } finally {
                llm.unload()
                cache.deleteRecursively()
                log("END ${mem()}")
            }
        }
    }

    /** `--es vision on|off`: unloads the active model, reloads it in that mode, and logs memory under `NovaBrain`. */
    private suspend fun visionTest(app: Context, vision: Boolean) {
        val model = AppGraph.modelRegistry.active.first()
        val file = AppGraph.llmModels.readyFile(model.id) ?: return Unit.also {
            Log.w("NovaSpike", "vision=$vision FAIL no model")
        }
        val opts = AppGraph.settingsRepository.brainFor(model.id).first().fitting(model.maxContextTokens)
        AppGraph.modelSlot.evict(ModelSlot.EvictReason.SWITCH) {
            val thread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val cache = File(app.cacheDir, "litertlm")
            val llm = LiteRtEngine(
                LiteRtEngineFactory(cache, app.applicationInfo.nativeLibraryDir, thread),
                thread,
                { opts },
                listOf(LlmBackend.GPU),
            )
            try {
                llm.load(file, vision = vision)
                AppGraph.logLoadMemory(model.id, llm.sees, opts.contextTokens)
            } finally {
                llm.unload()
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

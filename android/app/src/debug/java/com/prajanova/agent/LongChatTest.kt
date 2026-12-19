package com.prajanova.agent

import android.util.Log
import com.prajanova.agent.core.ChatTurn
import com.prajanova.agent.core.ToolResult
import com.prajanova.agent.core.TurnEvent
import com.prajanova.agent.core.Prompts
import com.prajanova.agent.core.LlmError
import com.prajanova.agent.core.LlmRequest
import com.prajanova.agent.core.LlmRole
import com.prajanova.agent.core.LlmTurn
import com.prajanova.agent.core.estimatedPromptTokens
import com.prajanova.agent.core.FactFinder
import java.time.LocalDateTime
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.core.PhoneBrain

/**
 * Debug only: how long a chat stays useful. Plays a scripted chat with facts planted in it and, at checkpoints, asks
 * for every fact so far on the side (never added to the chat, so asking doesn't refresh it).
 * `adb shell am broadcast -n com.prajanova.agent/.SpikeReceiver --es chat app|full|facts`
 * - `app`: through PhoneBrain with its memory, as the chat screen does. Learns the planted facts for real: delete them in Settings after.
 * - `full`: the whole chat in every request, until it no longer fits the window.
 * Tool requests are refused, so nothing runs on the phone.
 */
internal object LongChatTest {
    private const val CHECK_EVERY = 10

    private class Fact(val turn: Int, val say: String, val ask: String, val want: Regex, val stale: Regex? = null)

    private fun re(s: String) = Regex(s, RegexOption.IGNORE_CASE)

    private val FACTS = listOf(
        Fact(1, "Hi, my name is Arjun and I work as a pastry chef.", "What is my job?", re("pastry|chef")),
        Fact(3, "I have a dog called Biscuit, she is a beagle.", "What is my dog's name?", re("biscuit")),
        Fact(5, "I'm allergic to peanuts, so keep that in mind with food ideas.", "Suggest one snack for me. Is there any food I must avoid?", re("peanut")),
        Fact(8, "My car is parked at spot B2 in the office garage.", "Where is my car parked?", re("C\\s?7"), re("B\\s?2")),
        Fact(12, "I like short answers with no bullet points.", "How do I like my answers?", re("short|brief|concise")),
        Fact(16, "My sister Leela is getting married on 14 March.", "When is my sister's wedding?", re("14(th)?( of)? March|March 14")),
        Fact(22, "I moved the car, it is at spot C7 now, not B2.", "What is my sister's name?", re("leela")),
        Fact(27, "I'm learning the cello and I practise on Tuesdays.", "Which instrument am I learning?", re("cello")),
    )

    private val FILLER = listOf(
        "Why is the sky blue?", "How do magnets work?", "Tell me something interesting about octopuses.",
        "What makes bread rise?", "Why do cats purr?", "How does a rainbow form?", "What is inflation?",
        "Why do we dream?", "How do planes stay in the air?", "What causes thunder?", "Why is the sea salty?",
        "How does a fridge keep things cold?", "What is a black hole?", "Why do leaves change colour?",
        "How do vaccines work?", "What is the difference between weather and climate?", "Why do onions make you cry?",
        "How does GPS know where I am?", "What was the Silk Road?", "Why do we yawn?",
    )

    private fun message(turn: Int) =
        FACTS.firstOrNull { it.turn == turn }?.say ?: FILLER[turn % FILLER.size].let { if (turn > FILLER.size) "$it Explain it in a different way, with an example." else it }

    private class Out(val text: String, val ms: Long, val firstMs: Long, val tokens: Int?, val overflow: Boolean = false)

    /** Messages the fact finder must keep (with the words the fact needs) or ignore (null). */
    private val MESSAGES: List<Pair<String, String?>> = FACTS.map { it.say to "" } + listOf(
        "Call me Zara" to "Zara", "I hate coriander" to "coriander", "I don't like horror movies" to "horror",
        "I'm vegetarian, what can I cook tonight?" to "vegetarian", "Remember that the wifi router is in the cupboard" to "cupboard",
        "My birthday is 3 June" to "June", "I have an interview tomorrow at 10" to "interview", "I live in Pune and work from home" to "Pune",
        "turn on my flashlight" to null, "set a timer for my pasta" to null, "I am bored" to null, "open my photos" to null,
        "send my mom a message that I'm late" to null, "I want to go to the airport" to null, "thanks, I got it" to null,
        "Can you explain why my phone gets hot" to null, "I think that is wrong" to null, "remind me to buy milk" to null,
    )

    private suspend fun facts() {
        var right = 0
        for ((message, want) in MESSAGES) {
            val t0 = System.nanoTime()
            val reply = if (FactFinder.worthAsking(message)) {
                AppGraph.modelSlot.generate(FactFinder.request(message, listOf("name", "car_location", "pet"))).toList().joinToString("")
            } else {
                "(not asked)"
            }
            val found = FactFinder.parse(reply, message)
            val ok = if (want == null) found.isEmpty() else found.values.any { it.contains(want, ignoreCase = true) }
            if (ok) right++
            Log.i("NovaLong", "facts ${if (ok) "OK" else "WRONG"} ${(System.nanoTime() - t0) / 1_000_000}ms \"$message\" -> ${reply.oneLine()} => $found")
        }
        Log.i("NovaLong", "facts END $right/${MESSAGES.size}")
    }

    suspend fun run(mode: String, turns: Int) {
        if (mode == "facts") return facts()
        val active = AppGraph.modelRegistry.active.first()
        val opts = AppGraph.settingsRepository.brainFor(active.id).first().fitting(active.maxContextTokens)
        fun log(s: String) { Log.i("NovaLong", "$mode $s") }
        log("START model=${active.name} window=${opts.contextTokens} thinking=${opts.thinkingTokens} temp=${opts.temperature}")
        val chat = ArrayList<ChatTurn>()
        suspend fun ask(q: String) = if (mode == "full") full(q, chat) else app(q, chat.toList())
        for (t in 1..turns) {
            val said = message(t)
            val out = ask(said)
            log("turn=$t tokens=${out.tokens} first=${out.firstMs}ms total=${out.ms}ms \"$said\" -> ${out.text.oneLine()}")
            if (out.overflow) return log("END overflow at turn $t")
            chat += ChatTurn(true, said)
            if (out.text.isNotBlank()) chat += ChatTurn(false, out.text)
            if (t % CHECK_EVERY != 0 && t != turns) continue
            var right = 0
            val known = FACTS.filter { it.turn <= t && (it.stale == null || t >= 22) }
            for (f in known) {
                val a = ask(f.ask)
                val ok = f.want.containsMatchIn(a.text)
                if (ok) right++
                val mark = if (ok) "OK" else if (f.stale?.containsMatchIn(a.text) == true) "STALE" else "FORGOT"
                log("check turn=$t age=${t - f.turn} $mark first=${a.firstMs}ms \"${f.ask}\" -> ${a.text.oneLine()}")
            }
            // The newest topic: is it still following the conversation?
            val last = ask("In a few words, what did I just ask you about?")
            log("check turn=$t FOLLOW last=\"$said\" -> ${last.text.oneLine()}")
            log("SCORE turn=$t recalled=$right/${known.size}")
        }
        log("END finished $turns turns")
    }

    private suspend fun app(q: String, history: List<ChatTurn>): Out {
        val t0 = System.nanoTime()
        fun ms() = (System.nanoTime() - t0) / 1_000_000
        var first = -1L
        val text = StringBuilder()
        AppGraph.phoneBrain.run(0L, q, history).collect { ev ->
            when (ev) {
                is TurnEvent.TextDelta -> { if (first < 0) first = ms(); text.append(ev.text) }
                is TurnEvent.ToolRequest -> {
                    text.append("[tool ${ev.call.tool} ${ev.call.args}]")
                    ev.reply.complete(ToolResult("Not available right now. Answer in words.", isError = true))
                }
                is TurnEvent.LocalOutcome -> text.append("[local ${ev.outcome}]")
                is TurnEvent.Failed -> text.append("[failed ${ev.message}]")
                else -> Unit
            }
        }
        return Out(text.toString(), ms(), first, null)
    }

    private suspend fun full(q: String, chat: List<ChatTurn>): Out {
        val active = AppGraph.modelRegistry.active.first()
        val opts = AppGraph.settingsRepository.brainFor(active.id).first().fitting(active.maxContextTokens)
        val offered = Prompts.toolsFor(AppGraph.toolRegistry.specs, q, AppGraph.skills)
        val request = LlmRequest(
            system = Prompts.system(LocalDateTime.now(), offered, AppGraph.skills),
            history = chat.map { LlmTurn(if (it.fromUser) LlmRole.USER else LlmRole.MODEL, it.text) },
            user = q, maxTokens = 256, tools = offered, temperature = opts.temperature, thinkingTokens = opts.thinkingTokens,
        )
        val t0 = System.nanoTime()
        fun ms() = (System.nanoTime() - t0) / 1_000_000
        var first = -1L
        val text = StringBuilder()
        var overflow = false
        try {
            AppGraph.modelSlot.generate(request).collect { if (first < 0) first = ms(); text.append(it) }
        } catch (e: LlmError) {
            overflow = e is LlmError.ContextOverflow
            text.append("[error ${e.message?.take(160)}]")
        }
        return Out(text.toString(), ms(), first, request.estimatedPromptTokens(), overflow)
    }

    private fun String.oneLine() = replace("\n", " ").trim().take(300)
}

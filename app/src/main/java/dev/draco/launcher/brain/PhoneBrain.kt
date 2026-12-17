package dev.draco.launcher.brain

import dev.draco.launcher.agent.AgentEngine
import dev.draco.launcher.agent.AgentOutcome
import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.memory.ChatMemory
import dev.draco.launcher.agent.LocalParser
import dev.draco.launcher.agent.PhoneTurns
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.TurnAction
import dev.draco.launcher.agent.tools.ScheduleTask
import dev.draco.launcher.agent.TurnEvent
import dev.draco.launcher.agent.ToolResult
import dev.draco.launcher.brain.models.BuiltInModels
import dev.draco.launcher.brain.llm.LlmOptions
import dev.draco.launcher.brain.llm.LlmError
import dev.draco.launcher.brain.llm.LlmRequest
import dev.draco.launcher.brain.llm.LlmRole
import dev.draco.launcher.brain.llm.LlmTurn
import dev.draco.launcher.brain.llm.ModelSlot
import dev.draco.launcher.brain.llm.SlotState
import dev.draco.launcher.brain.llm.estimatedPromptTokens
import dev.draco.launcher.skills.Skill
import dev.draco.launcher.skills.SkillCatalog
import java.security.MessageDigest
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The phone brain: the local command parser first (instant, no AI), otherwise Qwen3 1.7B on the phone
 * through [slot]. Streams [TurnEvent.TextDelta]s and ends with [TurnEvent.Done] or [TurnEvent.Failed].
 *
 * - Context: facts about the user and a summary of the older chat ([ChatMemory]), then the last [HISTORY_TURNS]
 *   (twice that above a 2,048 window) chat turns; the oldest are dropped until system + history +
 *   input fit in the context window minus thinking and [maxTokens] (by [estimatedPromptTokens]).
 * - "Loading the phone brain…" ([LOADING]) is shown while the model isn't loaded yet.
 * - A reply with no visible text is retried once, then answered with [NO_ANSWER].
 * - Errors before any text: ContextOverflow → retry once with the older half of history dropped;
 *   GenerationFailed → retry once after a reload. Errors after text keep the text.
 * - Qwen not downloaded: a card pointing at Settings → Phone brain ([TurnAction.OPEN_PHONE_BRAIN_SETTINGS]);
 *   failed to load: a retryable error. Nothing falls back to another brain.
 * - Cancelling the collector (Stop / Home) cancels generation, and any tool card it is waiting on.
 *
 * Tools: a per-turn subset of [registry] is offered in the system prompt (Qwen3's `<tools>` block):
 * core tools plus those the user's words point at ([Prompts.toolsFor]), trimmed until [minFreeTokens] are
 * left after the reply. A reply with a `<tool_call>` (or a bare-JSON call; see [ToolCallFilter],
 * [ToolCallParser]) is never shown, nor is a made-up `<tool_response>`:
 * - Malformed calls are not run; the reply counts as text (empty → the usual retry once).
 * - Unknown tools or bad args (`ToolRegistry.validate`) are not run; the error is fed back once so the
 *   model can fix the call. [COULDNT] is shown only if it doesn't recover; a second invalid call ends the turn.
 * - Valid calls are normalized and sent as [TurnEvent.ToolRequest]: the chat runs
 *   harmless tools directly and shows a tap-guarded Confirm card for the rest. `requireConfirm` forces a
 *   card for [OUTWARD_TOOLS], for [WEB_TOOLS] once the chat quotes an attachment, and for every non-read-only tool once file or note contents have been fed
 *   back this turn or in a remembered tainted history turn (they could steer the model). The reply (or
 *   [AgentEngine.TOOL_TIMED_OUT] after [toolTimeoutMs], or [acceptedTimeoutMs] once a Confirm tap was
 *   accepted) goes back as Qwen's tool turn (`<tool_response>`, markup neutralised, capped at
 *   [resultLimit]). Only the newest screen stays in the prompt.
 * - An empty final reply shows the last tool's result (capped at [MAX_RESULT_CHARS]). Once a tool has
 *   run, failures aren't retryable.
 * - At most [MAX_TOOL_ROUNDS] calls per turn ([MAX_SKILL_ROUNDS] once a skill was read; skill_read itself is free twice); a further call ends the turn with [TOO_MANY_STEPS].
 */
class PhoneBrain(
    private val parser: LocalParser,
    private val slot: ModelSlot,
    private val clock: () -> LocalDateTime,
    /** Read once per turn. */
    private val options: suspend () -> LlmOptions = { LlmOptions() },
    private val maxTokens: Int = MAX_REPLY_TOKENS,
    private val registry: ToolRegistry = ToolRegistry(),
    private val toolTimeoutMs: Long = AgentEngine.TOOL_APPROVAL_TIMEOUT_MS,
    private val minFreeTokens: Int = MIN_FREE_TOKENS,
    private val acceptedTimeoutMs: Long = ACCEPTED_TIMEOUT_MS,
    /** Debug builds: the offered tools, the model's raw output and the parsed call, per round. */
    private val trace: (String) -> Unit = {},
    private val modelId: suspend () -> String = { BuiltInModels.QWEN.id },
    private val skills: SkillCatalog = SkillCatalog.EMPTY,
    private val screenTask: ScreenTask? = null,
    private val memory: ChatMemory? = null,
    /** False when the input isn't something the user just said (a scheduled task). */
    private val learns: Boolean = true,
) : PhoneTurns {
    /** Bounded LRU set of SHA-256 hashes of trimmed visible replies from tainted turns. */
    private val taintedReplies = object : LinkedHashMap<String, Unit>(MAX_TAINTED_REPLIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?): Boolean =
            size > MAX_TAINTED_REPLIES
    }
    /** Those of [taintedReplies] that quote an attachment; guarded by it. */
    private val attachmentReplies = HashSet<String>()

    override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> = flow {
        val now = clock()
        parser.parse(input, now)?.let { calls ->
            emit(TurnEvent.LocalOutcome(AgentOutcome.Actions(calls, Source.LOCAL)))
            emit(TurnEvent.Done)
            return@flow
        }
        // A switch in progress decides which model (and prompt style) this turn uses: wait for it first.
        slot.awaitSwitch()
        if (!slot.available()) {
            emit(unavailable(LlmError.NotDownloaded()))
            return@flow
        }
        val opts = options()
        // What prompt and reply share once the thinking budget is set aside.
        val window = opts.contextTokens - opts.thinkingTokens
        val maxTurns = if (opts.contextTokens > SMALL_CONTEXT) 2 * HISTORY_TURNS else HISTORY_TURNS
        val (notes, unsummarised) = memory?.split(history) ?: ("" to history)
        val known = Known(
            facts = sanitizeMarkup(memory?.facts(input, if (opts.contextTokens > SMALL_CONTEXT) MAX_FACTS_CHARS else MAX_FACTS_CHARS / 3).orEmpty()),
            summary = sanitizeMarkup(notes),
        )
        var offered = offeredTools(now, input, history, window, known)
        trace("turn=$turnId model=${modelId()} tools=${offered.joinToString(",") { it.name }}")
        // The skill read this turn (a second read replaces it): only its tools and skill_read may run.
        var activeSkill: Skill? = null
        var skillReads = 0
        // The user named an app that has a skill (YouTube, Maps, ...): start it now, a small model rarely reads it by itself.
        // Not when they want it repeated later: a skill would shut schedule_task out of this turn.
        skills.forApp(input)?.takeUnless { offered.any { it.name == ScheduleTask.spec.name } && ScheduleTask.triggers.containsMatchIn(input) }?.let { auto ->
            activeSkill = auto
            offered = withSkillTools(offered, auto, now, window, known)
            trace("turn=$turnId auto-skill=${auto.id} tools=${offered.joinToString(",") { it.name }}")
        }
        // This turn's tool exchange after the user's message: the model's call, then the result.
        val exchange = ArrayList<LlmTurn>()
        fun request(h: List<LlmTurn>): LlmRequest {
            val system = Prompts.system(now, offered, skills, activeSkill, known.facts, known.summary)
            return if (exchange.isEmpty()) {
                LlmRequest(system = system, history = h, user = input, maxTokens = maxTokens, tools = offered, temperature = opts.temperature, thinkingTokens = opts.thinkingTokens)
            } else {
                LlmRequest(
                    system = system,
                    history = h + LlmTurn(LlmRole.USER, input) + exchange.dropLast(1),
                    user = exchange.last().text,
                    userTool = exchange.last().tool,
                    maxTokens = maxTokens,
                    tools = offered,
                    temperature = opts.temperature,
                    thinkingTokens = opts.thinkingTokens,
                )
            }
        }
        var turns = fit(recent(unsummarised, maxTurns), window, ::request) ?: run {
            emit(TurnEvent.Failed(TOO_LONG, retryable = false))
            return@flow
        }
        var trimmed = false
        var reloading = false
        var retriedEmpty = false
        // Non-blank visible text reached the screen this turn (any round).
        var emitted = false
        var rounds = 0
        var refused = false
        // A tool has run this turn: a retry could repeat it, so failures are no longer retryable.
        var ranTool = false
        // File or note contents are in the context (this turn or a remembered history reply): later actions need a card.
        var tainted = unsummarised.any { !it.fromUser && isTaintedReply(it.text) }
        // The chat holds details from an attachment: a web request could carry them off the phone, so it needs a card.
        val holdsAttachment = history.any { !it.fromUser && isAttachmentReply(it.text) }
        // Shown if the model's last reply is empty: the last tool's result, or COULDNT after a refused call.
        var fallbackText: String? = null
        val visibleReply = StringBuilder()
        suspend fun emitText(delta: String) {
            emit(TurnEvent.TextDelta(delta))
            visibleReply.append(delta)
        }
        suspend fun say(text: String) {
            emitText(if (emitted) "\n" + text else text)
            emitted = true
        }
        try {
            while (true) {
                if (reloading || slot.state.value !is SlotState.Ready) emit(TurnEvent.Status(LOADING))
                // "shown": this attempt put text on screen; hidden <think> or tool-call output and whitespace don't
                // count, so such an attempt can still be retried. Leading whitespace-only chunks are dropped.
                var shown = false
                val think = ToolWire.thinkFilter()
                val fakeResults = ToolWire.fakeResultFilter()
                val calls = ToolWire.callFilter()
                suspend fun show(text: String) {
                    if (text.isEmpty() || (text.isBlank() && !shown)) return
                    // A later round's text starts on its own line.
                    emitText(if (!shown && emitted) "\n" + text.trimStart() else text)
                    shown = true
                    emitted = true
                }
                val error = try {
                    val raw = StringBuilder()
                    slot.generate(request(turns)).collect { chunk ->
                        raw.append(chunk)
                        show(calls.feed(fakeResults.feed(think.feed(chunk))))
                    }
                    trace("turn=$turnId raw=${raw.toString().replace("\n", "\\n")}")
                    show(calls.feed(fakeResults.feed(think.flush())))
                    show(calls.feed(fakeResults.flush()))
                    show(calls.flush())
                    null
                } catch (e: LlmError.ToolCallParse) {
                    // The engine couldn't read the model's call: no call, no text, so the usual retry-once applies.
                    trace("turn=$turnId toolCallParse=${e.raw.take(200)}")
                    null
                } catch (e: LlmError) {
                    e
                }
                if (error == null) {
                    val body = calls.call
                    val call = body?.let(ToolWire::parseCall)?.let { c ->
                        // A small model often calls the skill's id as if it were a tool: that means "read this skill".
                        when {
                            registry.spec(c.tool) == null && skills.get(c.tool) != null -> ToolCall("skill_read", mapOf("id" to c.tool))
                            // It also shortens the request; the user's own words are the task when they name the app.
                            c.tool == "use_app" && c.args["app"]?.let { it.isNotBlank() && input.contains(it, ignoreCase = true) } == true ->
                                c.copy(args = c.args + ("task" to input))
                            // Rewritten, it could read different things each morning.
                            c.tool == ScheduleTask.spec.name -> ScheduleTask.withoutWhen(input)?.let { c.copy(args = c.args + ("request" to it)) } ?: c
                            else -> c
                        }
                    }
                    if (body != null) trace("turn=$turnId call=${call?.tool} args=${call?.args} body=${body.take(200)}")
                    if (body != null && call != null) {
                        if (rounds == (if (activeSkill != null) MAX_SKILL_ROUNDS else MAX_TOOL_ROUNDS)) {
                            if (!shown) say(TOO_MANY_STEPS)
                            return@flow emit(TurnEvent.Done)
                        }
                        // Reading a skill is free (at most twice a turn); the skill's own calls get MAX_SKILL_ROUNDS.
                        if (call.tool != "skill_read" || ++skillReads > MAX_SKILL_READS) rounds++
                        val invalid = registry.validate(call)
                        val result = if (invalid != null) {
                            if (refused) {
                                if (!emitted) say(COULDNT)
                                return@flow emit(TurnEvent.Done)
                            }
                            refused = true
                            fallbackText = COULDNT
                            "Error: $invalid"
                        } else if (activeSkill != null && call.tool != "skill_read" && call.tool != "use_app" && call.tool !in activeSkill.tools) {
                            if (refused) {
                                if (!emitted) say(COULDNT)
                                return@flow emit(TurnEvent.Done)
                            }
                            refused = true
                            fallbackText = COULDNT
                            "Error: ${call.tool} is not part of skill ${activeSkill.id}"
                        } else {
                            val confirm = call.tool in OUTWARD_TOOLS || (holdsAttachment && call.tool in WEB_TOOLS) || (tainted && call.tool !in READ_ONLY_TOOLS)
                            val r = runTool(turnId, registry.normalize(call), confirm)
                            ranTool = true
                            if (call.tool == "use_app" && !r.isError && screenTask != null) {
                                tainted = true // the reply quotes the app's screen
                                say(
                                    screenTask.run(
                                        app = call.args.getValue("app"),
                                        goal = call.args.getValue("task"),
                                        status = { emit(TurnEvent.Status(it)) },
                                        approve = { !runTool(turnId, ToolCall("screen_confirm", mapOf("what" to it)), true).isError },
                                    ),
                                )
                                return@flow emit(TurnEvent.Done)
                            }
                            if (call.tool in TAINTING_TOOLS) tainted = true
                            if (call.tool == "skill_read" && !r.isError) {
                                skills.get(call.args["id"].orEmpty().trim())?.let { skill ->
                                    activeSkill = skill
                                    offered = withSkillTools(offered, skill, now, window, known)
                                    trace("turn=$turnId skill=${skill.id} tools=${offered.joinToString(",") { it.name }}")
                                }
                            }
                            fallbackText = if (r.isError) COULDNT else cap(r.text, MAX_RESULT_CHARS)
                            // A tool that knows its own answer (a counted list of files) speaks for itself: no second
                            // model call that could miscount, and the user sees only what the code checked.
                            val spec = registry.spec(call.tool)
                            val direct = if (!r.isError && spec?.directText == true) r.text.trim().ifEmpty { null }
                            else r.text.lineSequence().firstOrNull()
                                ?.takeIf { !r.isError && spec?.directReply == true && r.text.contains('\n') }
                            if (direct != null) {
                                say(direct)
                                return@flow emit(TurnEvent.Done)
                            }
                            if (r.isError) "Error: ${r.text}" else r.text
                        }
                        trace("turn=$turnId result=${result.take(160).replace("\n", "\\n")}")
                        if (call.tool == "read_screen") {
                            // Item numbers refer to the last read only, so older screens would mislead and cost room.
                            exchange.replaceAll { if (it.tool == "read_screen") it.copy(text = OLD_SCREEN) else it }
                        }
                        exchange += LlmTurn(LlmRole.MODEL, replayCall(call))
                        fun fed(limit: Int) = LlmTurn(
                            LlmRole.USER,
                            if (call.tool == "read_screen") capLines(result, limit) else cap(result, limit),
                            tool = sanitizeMarkup(call.tool),
                        )
                        var limit = resultLimit(call.tool, opts.contextTokens)
                        exchange += fed(limit)
                        // Dense text (digits, Hindi) takes more tokens per character: cut more until it fits.
                        while (limit > MAX_RESULT_CHARS && request(emptyList()).estimatedPromptTokens() + maxTokens > window) {
                            limit = (limit * 3 / 4).coerceAtLeast(MAX_RESULT_CHARS)
                            exchange[exchange.lastIndex] = fed(limit)
                        }
                        // The exchange grows: drop older chat to keep it in the window (overflow is handled below).
                        turns = fit(turns, window, ::request) ?: emptyList()
                        retriedEmpty = false
                        continue
                    }
                    if (shown) return@flow emit(TurnEvent.Done)
                    // Nothing visible (empty, whitespace, think-only or a broken call): retry once, then say so,
                    // never an empty card.
                    if (!retriedEmpty) {
                        retriedEmpty = true
                        continue
                    }
                    if (!emitted) emitText(fallbackText?.takeIf { it.isNotBlank() } ?: NO_ANSWER)
                    return@flow emit(TurnEvent.Done)
                }
                if (emitted) {
                    // Text is on screen: keep it. A full context mid-answer ends the answer, marked as cut short.
                    if (error is LlmError.ContextOverflow) {
                        emitText(CUT_SHORT)
                        return@flow emit(TurnEvent.Done)
                    }
                    return@flow emit(TurnEvent.Failed(GENERATION_FAILED, retryable = !ranTool))
                }
                val evicted = (error as? LlmError.GenerationFailed)?.cause as? ModelSlot.Evicted
                if (evicted?.reason == ModelSlot.EvictReason.SWITCH) {
                    return@flow emit(TurnEvent.Failed(GENERATION_FAILED, retryable = !ranTool))
                }
                // Deleted from Settings mid-turn: treat as not downloaded (no reload, no retry).
                val effective = if (evicted != null) LlmError.NotDownloaded() else error
                when (effective) {
                    is LlmError.ContextOverflow -> {
                        if (trimmed || turns.isEmpty()) {
                            return@flow emit(TurnEvent.Failed(if (turns.isEmpty()) TOO_LONG else TOO_LONG_CHAT, retryable = false))
                        }
                        trimmed = true
                        turns = clean(turns.takeLast(turns.size / 2))
                    }
                    // A turn may see up to two reloads: ModelSlot's own retry for a wedged engine, then this one.
                    is LlmError.ToolCallParse, is LlmError.NoVision -> return@flow emit(TurnEvent.Failed(GENERATION_FAILED, retryable = !ranTool))
                    is LlmError.GenerationFailed -> {
                        if (reloading) return@flow emit(TurnEvent.Failed(GENERATION_FAILED, retryable = !ranTool))
                        reloading = true
                        slot.requestReload()
                    }
                    is LlmError.NotDownloaded, is LlmError.LoadFailed, is LlmError.OutOfMemory, is LlmError.NotEnoughMemory ->
                        // Mid tool exchange: the generic failure, not retryable once a tool ran (it could repeat the action).
                        if (exchange.isNotEmpty()) {
                            return@flow emit(TurnEvent.Failed(GENERATION_FAILED, retryable = !ranTool))
                        } else {
                            return@flow emit(unavailable(effective))
                        }
                }
            }
        } finally {
            if (tainted && visibleReply.isNotBlank()) rememberTaintedReply(visibleReply.toString())
            if (learns) memory?.afterTurn(input, history, maxTurns) { it.trim() in NOT_MODEL_OUTPUT || isTaintedReply(it) }
        }
    }

    /** What the prompt says about the user and the older part of the chat; see [ChatMemory]. */
    private class Known(val facts: String, val summary: String)

    /**
     * The newest [max] real turns as model turns: status and error texts (never the model's own
     * words) are dropped, adjacent same-role turns merged, and a leading model turn dropped, so the
     * history alternates and starts with the user.
     */
    private fun recent(history: List<ChatTurn>, max: Int): List<LlmTurn> =
        clean(
            history
                .filter { it.text.isNotBlank() && (it.fromUser || it.text.trim() !in NOT_MODEL_OUTPUT) }
                .takeLast(max)
                .map { LlmTurn(if (it.fromUser) LlmRole.USER else LlmRole.MODEL, sanitizeMarkup(it.text)) },
        )

    private fun clean(turns: List<LlmTurn>): List<LlmTurn> {
        val merged = ArrayList<LlmTurn>()
        for (t in turns) {
            val last = merged.lastOrNull()
            if (last != null && last.role == t.role) {
                merged[merged.size - 1] = last.copy(text = last.text + "\n" + t.text)
            } else {
                merged += t
            }
        }
        while (merged.firstOrNull()?.role == LlmRole.MODEL) merged.removeAt(0)
        return merged
    }

    /**
     * Sends [call] as a [TurnEvent.ToolRequest] and waits for the chat's reply.
     * Unanswered after [toolTimeoutMs] closes the reply (so a late tap can't run it). Once the chat
     * accepts a Confirm tap, waits at most [acceptedTimeoutMs] for the tool to finish before timing out.
     * Cancel closes the reply too.
     */
    private suspend fun FlowCollector<TurnEvent>.runTool(turnId: Long, call: ToolCall, requireConfirm: Boolean): ToolResult {
        val reply = CompletableDeferred<ToolResult>()
        val accepted = CompletableDeferred<Unit>()
        try {
            emit(TurnEvent.ToolRequest(turnId, call, reply, requireConfirm, accepted))
            withTimeoutOrNull(toolTimeoutMs) {
                select<Unit> {
                    reply.onAwait {}
                    accepted.onAwait {}
                }
            }
            if (reply.isCompleted) return reply.await()
            if (accepted.isCompleted) {
                withTimeoutOrNull(acceptedTimeoutMs) { reply.await() }?.let { return it }
            }
            val timedOut = ToolResult(AgentEngine.TOOL_TIMED_OUT, isError = true)
            return if (reply.complete(timedOut)) timedOut else reply.await()
        } catch (e: CancellationException) {
            reply.complete(ToolResult(AgentEngine.USER_CANCELLED, isError = true))
            throw e
        }
    }

    /**
     * Core tools plus the ones the user's words point at (this message and their previous one), the
     * fewest dropped until the system prompt leaves [minFreeTokens] for input and history after the reply.
     */
    private fun offeredTools(
        now: LocalDateTime,
        input: String,
        history: List<ChatTurn>,
        window: Int,
        known: Known,
    ): List<ToolSpec> {
        val previous = history.lastOrNull { it.fromUser }?.text.orEmpty()
        var specs = Prompts.toolsFor(registry.specs, "$previous\n$input", skills)
        while (specs.isNotEmpty() && !fitsWith(now, specs, window, known)) specs = specs.dropLast(1)
        return specs
    }

    /** True when the system prompt with [specs] leaves [minFreeTokens] for input and history after the reply. */
    private fun fitsWith(now: LocalDateTime, specs: List<ToolSpec>, window: Int, known: Known) =
        LlmRequest(system = Prompts.system(now, specs, skills, facts = known.facts, summary = known.summary), tools = specs, user = "").estimatedPromptTokens() +
            maxTokens + minFreeTokens <= window

    /** [offered] plus the tools [skill] declares, one at a time, only while they still fit. */
    private fun withSkillTools(offered: List<ToolSpec>, skill: Skill, now: LocalDateTime, window: Int, known: Known): List<ToolSpec> {
        var specs = offered
        for (name in skill.tools) {
            if (specs.any { it.name == name }) continue
            val spec = registry.spec(name) ?: continue
            if (!fitsWith(now, specs + spec, window, known)) break
            specs = specs + spec
        }
        return specs
    }

    /** Formats [call] with markup neutralised and args trimmed to stay within [MAX_CALL_REPLAY_CHARS]. */
    private fun replayCall(call: ToolCall): String {
        val safe = ToolCall(sanitizeMarkup(call.tool), call.args.mapValues { (_, v) -> sanitizeMarkup(v) })
        val full = ToolWire.formatCall(safe)
        if (full.length <= MAX_CALL_REPLAY_CHARS) return full
        var budget = MAX_CALL_REPLAY_CHARS
        val trimmed = LinkedHashMap<String, String>(safe.args.size)
        for ((k, v) in safe.args) {
            val keep = minOf(v.length, budget)
            trimmed[k] = v.take(keep)
            budget -= keep
        }
        var out = ToolWire.formatCall(safe.copy(args = trimmed))
        while (out.length > MAX_CALL_REPLAY_CHARS) {
            val longest = trimmed.maxByOrNull { it.value.length }?.takeIf { it.value.isNotEmpty() } ?: break
            val excess = (out.length - MAX_CALL_REPLAY_CHARS).coerceAtLeast(1)
            trimmed[longest.key] = longest.value.dropLast(minOf(longest.value.length, excess))
            out = ToolWire.formatCall(safe.copy(args = trimmed))
        }
        return out
    }

    /** Neutralises markup and caps at [max] chars (with trailing "…" when cut). */
    private fun cap(text: String, max: Int): String {
        val safe = sanitizeMarkup(text)
        return if (safe.length <= max) safe else safe.take(max) + "…"
    }

    private fun rememberTaintedReply(text: String) {
        val hash = replyHash(text)
        synchronized(taintedReplies) { taintedReplies[hash] = Unit }
    }

    /** [text] was answered from an attachment ([dev.draco.launcher.attach.AttachmentTurn]): tainted, and not to leave the phone unasked. */
    internal fun rememberAttachmentReply(text: String) {
        rememberTaintedReply(text)
        val hash = replyHash(text)
        synchronized(taintedReplies) {
            attachmentReplies += hash
            attachmentReplies.retainAll(taintedReplies.keys)
        }
    }

    private fun isAttachmentReply(text: String): Boolean {
        val hash = replyHash(text)
        synchronized(taintedReplies) { return hash in attachmentReplies }
    }

    private fun isTaintedReply(text: String): Boolean {
        val hash = replyHash(text)
        synchronized(taintedReplies) { return taintedReplies[hash] != null }
    }

    private fun replyHash(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.trim().toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xff
                append(HEX[v ushr 4])
                append(HEX[v and 0x0f])
            }
        }
    }

    /** Drops the oldest turns until [request] fits; null when it doesn't fit even with no chat history. */
    private fun fit(turns: List<LlmTurn>, window: Int, request: (List<LlmTurn>) -> LlmRequest): List<LlmTurn>? {
        fun fits(h: List<LlmTurn>) = request(h).estimatedPromptTokens() + maxTokens <= window
        var h = turns
        while (h.isNotEmpty() && !fits(h)) h = clean(h.drop(1))
        return h.takeIf { fits(it) }
    }

    /** The card for a model that can't run ([error] is NotDownloaded / LoadFailed / OutOfMemory / NotEnoughMemory). */
    internal suspend fun unavailable(error: LlmError): TurnEvent.Failed =
        when (error) {
            is LlmError.NotDownloaded ->
                TurnEvent.Failed(DOWNLOAD_MESSAGE, retryable = false, action = TurnAction.OPEN_PHONE_BRAIN_SETTINGS)
            is LlmError.NotEnoughMemory -> TurnEvent.Failed(
                error.message ?: OUT_OF_MEMORY,
                retryable = true,
                action = TurnAction.USE_DEFAULT_MODEL.takeIf { modelId() != BuiltInModels.QWEN.id },
            )
            is LlmError.OutOfMemory -> TurnEvent.Failed(OUT_OF_MEMORY, retryable = true)
            is LlmError.LoadFailed -> TurnEvent.Failed(LOAD_FAILED, retryable = true)
            // Not routed here by run(); listed so a new error type must be placed deliberately.
            is LlmError.ContextOverflow, is LlmError.GenerationFailed, is LlmError.ToolCallParse, is LlmError.NoVision ->
                TurnEvent.Failed(GENERATION_FAILED, retryable = true)
        }

    companion object {
        const val HISTORY_TURNS = 6
        /**
         * Reply budget (~190 words). The tool subset keeps the system prompt small enough to leave at least
         * [MIN_FREE_TOKENS] of the smallest (2,048) window for input, history and tool exchanges.
         */
        const val MAX_REPLY_TOKENS = 256
        const val LOADING = "Loading the phone brain…"
        const val DOWNLOAD_MESSAGE = "Download the phone brain"
        const val LOAD_FAILED = "The phone brain couldn't start. Try again."
        const val OUT_OF_MEMORY = "Not enough memory for the phone brain. Close some apps and try again."
        const val GENERATION_FAILED = "The phone brain stopped unexpectedly. Try again."
        const val TOO_LONG = "That message is too long for the phone brain. Try a shorter one."
        const val TOO_LONG_CHAT = "This chat is too long for the phone brain. Start a new chat."
        const val CUT_SHORT = "…"
        const val NO_ANSWER = "I don't have an answer for that."
        const val COULDNT = "I couldn't do that."
        const val TOO_MANY_STEPS = "That needs more steps than I can take. Try a simpler request."
        const val MAX_TOOL_ROUNDS = 3
        const val MAX_SKILL_ROUNDS = 6
        const val MAX_SKILL_READS = 2

        /** Tool output fed back to the model at a 2,048 window (~240 tokens); see [resultLimit]. */
        const val MAX_RESULT_CHARS = 600

        /** The same for read_file, read_screen and fetch_page. */
        const val MAX_READ_CHARS = 2_000
        private const val SMALL_CONTEXT = 2_048

        /** Facts about the user in the prompt (~430 tokens); a third of it at a 2,048 window. */
        private const val MAX_FACTS_CHARS = 1_500

        /** Above 4 times the small window, more text mostly means a longer wait (about 1 s per 1,000 tokens). */
        private const val MAX_RESULT_SCALE = 4

        /** How much of [tool]'s output the model is given: grows with the window. */
        internal fun resultLimit(tool: String, contextTokens: Int): Int {
            val scale = (contextTokens / SMALL_CONTEXT).coerceIn(1, MAX_RESULT_SCALE)
            return when {
                tool == "skill_read" -> SkillCatalog.MAX_BODY_CHARS
                tool in LONG_TOOLS -> MAX_READ_CHARS * scale
                else -> MAX_RESULT_CHARS * scale
            }
        }
        private val LONG_TOOLS = setOf("read_file", "read_screen", "fetch_page")

        /** Replaces an earlier read_screen result once a newer one is in the prompt. */
        const val OLD_SCREEN = "(old screen, replaced by a newer read_screen)"

        /** The model's own call is replayed to it cut to this (the parser accepts longer bodies). */
        const val MAX_CALL_REPLAY_CHARS = 600

        /** Backstop wait for a tool to finish after a Confirm tap is accepted. */
        const val ACCEPTED_TIMEOUT_MS = 60_000L

        /** Tools are dropped from the prompt until this much is left for input and history after the reply. */
        const val MIN_FREE_TOKENS = 400
        private const val MAX_TAINTED_REPLIES = 32
        private const val HEX = "0123456789abcdef"

        /** Card-free whatever came before: they only read, or show a photo, video, audio file or PDF. */
        private val READ_ONLY_TOOLS = setOf("find_files", "read_file", "open_file", "list_notes", "device_info", "read_notifications", "read_screen", "compare_routes", "web_search", "read_calendar", "fetch_page", "skill_read")

        /** Their output is user data the model could be steered by; later actions in the turn need a card. */
        private val TAINTING_TOOLS = setOf("find_files", "read_file", "list_notes", "read_notifications", "read_screen", "compare_routes", "web_search", "read_calendar", "fetch_page")

        /** They send data off the phone or act in other apps, so a phone-brain call always needs a card. */
        private val OUTWARD_TOOLS = setOf("navigate", "use_app", "screen_confirm")

        private val WEB_TOOLS = setOf("web_search", "fetch_page")

        /** Status and error texts that can end up in chat history but were never the model's answer. */
        private val NOT_MODEL_OUTPUT = setOf(
            LOADING, DOWNLOAD_MESSAGE, LOAD_FAILED, OUT_OF_MEMORY, GENERATION_FAILED, TOO_LONG, TOO_LONG_CHAT, COULDNT, TOO_MANY_STEPS,
            AgentEngine.PHONE_FAILED, AgentEngine.STOPPED,
        )
    }
}

private val MARKUP = Regex("<(\\||/?tool_call|/?tool_response|/?untrusted|(?:turn|channel|tool)\\|)")

/** Neutralises chat-template and tool markup: "<" in those sequences becomes "‹". */
internal fun sanitizeMarkup(text: String): String = MARKUP.replace(text) { "‹" + it.value.substring(1) }

internal const val SCREEN_CUT = "(more items not shown)"

/** A screen outline made safe and cut to [max] chars at a whole item, telling the model there is more. */
internal fun capLines(text: String, max: Int): String {
    val safe = sanitizeMarkup(text)
    if (safe.length <= max) return safe
    return safe.take(max - SCREEN_CUT.length).substringBeforeLast('\n') + "\n" + SCREEN_CUT
}

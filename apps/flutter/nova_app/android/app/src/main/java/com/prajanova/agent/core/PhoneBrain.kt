package com.prajanova.agent.core

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.nova_ffi.AppSearchItem as FfiAppSearchItem
import uniffi.nova_ffi.ChatTurn as FfiChatTurn
import uniffi.nova_ffi.FfiHostedConfig
import uniffi.nova_ffi.KnownContext as FfiKnownContext
import uniffi.nova_ffi.LlmOptions as FfiLlmOptions
import uniffi.nova_ffi.PhoneHost as FfiPhoneHost
import uniffi.nova_ffi.ToolOutcome as FfiToolOutcome
import uniffi.nova_ffi.ToolResult as FfiToolResult
import uniffi.nova_ffi.TracesStore
import uniffi.nova_ffi.TurnAction as FfiTurnAction
import uniffi.nova_ffi.TurnBrain as RustTurnBrain
import uniffi.nova_ffi.TurnConfig as FfiTurnConfig
import uniffi.nova_ffi.TurnEvent as FfiTurnEvent
import uniffi.nova_ffi.TurnHandle as RustTurnHandle
import uniffi.nova_ffi.TurnListener as FfiTurnListener
import uniffi.nova_ffi.TurnSource as FfiTurnSource
import com.prajanova.agent.host.phone.ToolTexts
import com.prajanova.agent.platform.accessibility.ScreenTask
import com.prajanova.agent.platform.apps.AppEntry

/**
 * Thin Kotlin adapter over `nova-brain::turn::TurnBrain`.
 * All turn-loop decisions live in Rust; this class bridges coroutine/Flow I/O ([ModelSlot],
 * [ToolRequest] cards, [ChatMemory], [ScreenTask]) across UniFFI foreign traits.
 */
class PhoneBrain(
    private val slot: ModelSlot,
    private val clock: () -> LocalDateTime,
    private val apps: () -> List<AppEntry> = { emptyList() },
    /** Read once per turn. */
    private val options: suspend () -> LlmOptions = { LlmOptions() },
    private val maxContextTokens: suspend () -> Int? = { null },
    private val maxTokens: Int = MAX_REPLY_TOKENS,
    private val registry: ToolRegistry = ToolRegistry(),
    private val toolTimeoutMs: Long = AgentEngine.TOOL_APPROVAL_TIMEOUT_MS,
    private val minFreeTokens: Int = MIN_FREE_TOKENS,
    private val acceptedTimeoutMs: Long = ACCEPTED_TIMEOUT_MS,
    /** Debug builds: the offered tools, the model's raw output and the parsed call, per round. */
    private val trace: (String) -> Unit = {},
    private val modelId: suspend () -> String = { BuiltInModels.DEFAULT.id },
    private val skills: SkillCatalog = SkillCatalog.EMPTY,
    private val screenTask: ScreenTask? = null,
    private val memory: ChatMemory? = null,
    /** False when the input isn't something the user just said (a scheduled task). */
    private val learns: Boolean = true,
    private val source: FfiTurnSource = FfiTurnSource.BRAIN,
    private val hostedConfig: suspend () -> FfiHostedConfig? = { null },
    private val frontPackage: () -> String? = { null },
    private val traces: TracesStore? = null,
    private val isLocked: () -> Boolean = { false },
    /** The saved ✓✓ always-allow keys, read once per turn (`TurnConfig.allowList`) and for screen taps. */
    private val allowListKeys: () -> List<String> = { emptyList() },
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val rustBrain: RustTurnBrain = RustTurnBrain(),
) : PhoneTurns {

    override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> =
        run(turnId, input, history, hosted = false, source = null)

    override fun run(
        turnId: Long,
        input: String,
        history: List<ChatTurn>,
        hosted: Boolean,
        source: FfiTurnSource?,
    ): Flow<TurnEvent> = channelFlow {

        val events = Channel<TurnEvent>(Channel.UNLIMITED)
        val sync = RustSync()
        lateinit var handle: RustTurnHandle
        val cancelled = AtomicBoolean(false)
        val activeJobs = ConcurrentHashMap.newKeySet<Job>()
        // The turn's taint as the core reported it: a saved ✓✓ screen tap skips its card only while this is false.
        val turnTainted = AtomicBoolean(false)
        val allowKeys = allowListKeys()

        fun <T> runOnCaller(onCancel: () -> T, block: suspend () -> T): T =
            RustSync.runOnScope(
                scope = this,
                cancelled = { cancelled.get() },
                onCancel = {
                    handle.cancel()
                    onCancel()
                },
                registerJob = { job ->
                    activeJobs.add(job)
                    job.invokeOnCompletion { activeJobs.remove(job) }
                },
                block = block,
            )

        val effectiveSource = source ?: this@PhoneBrain.source
        val activeHosted = if (hosted && effectiveSource == FfiTurnSource.BRAIN) hostedConfig() else null
        val frontLabel = if (effectiveSource == FfiTurnSource.BUBBLE) {
            frontPackage()?.let { p -> this@PhoneBrain.apps().firstOrNull { it.packageName == p }?.label }
        } else {
            null
        }

        val host = object : FfiPhoneHost {
            override fun nowLocal(): String = formatNowLocal(clock(), zone())
            override fun apps(): List<FfiAppSearchItem> =
                this@PhoneBrain.apps().map { FfiAppSearchItem(it.id, it.label, it.searchKey, it.isWork) }
            override fun options(): FfiLlmOptions = if (activeHosted != null) {
                FfiLlmOptions(HOSTED_CONTEXT_TOKENS, 0.7, 0)
            } else {
                runOnCaller({ FfiLlmOptions(4_096, 0.7, 0) }) {
                    toFfiOptions(this@PhoneBrain.options(), this@PhoneBrain.maxContextTokens())
                }
            }
            override fun modelId(): String = activeHosted?.model
                ?: runOnCaller({ "" }) { this@PhoneBrain.modelId() }
            override fun knownContext(input: String, history: List<FfiChatTurn>, maxFactsChars: Int): FfiKnownContext =
                runOnCaller({ FfiKnownContext("", "", emptyList(), "") }) {
                    val ktHistory = history.map { it.toKt() }
                    val (notes, unsummarised) = memory?.split(ktHistory) ?: ("" to ktHistory)
                    val facts = memory?.facts(maxFactsChars).orEmpty()
                    FfiKnownContext(facts, notes, unsummarised.map { it.toFfi() }, frontLabel.orEmpty())
                }
            override fun runStep(turnId: Long, call: uniffi.nova_ffi.ToolCall, requireConfirm: Boolean): FfiToolResult {
                val stepDesc = AtomicReference<String?>(null)
                val r = runOnCaller({ ToolResult(AgentEngine.USER_CANCELLED, isError = true) }) {
                    runTool(events, turnId, call.toKt(), requireConfirm) { stepDesc.set(it) }
                }
                val outcome = when {
                    !r.isError -> FfiToolOutcome.COMPLETED
                    r.text == AgentEngine.TOOL_TIMED_OUT -> FfiToolOutcome.TIMED_OUT
                    r.text == AgentEngine.USER_CANCELLED -> FfiToolOutcome.DECLINED
                    else -> FfiToolOutcome.COMPLETED
                }
                return FfiToolResult(r.text, r.isError, outcome, stepDesc.get())
            }
            override fun runScreenTask(turnId: Long, app: String, goal: String): FfiToolResult? {
                val task = screenTask ?: return null
                if (this@PhoneBrain.isLocked()) {
                    return FfiToolResult(ToolTexts.UNLOCK_FIRST, true, FfiToolOutcome.COMPLETED, null)
                }
                return runOnCaller({ null }) {
                    val text = task.run(
                        app = app,
                        goal = goal,
                        status = { events.trySend(TurnEvent.Status(it)) },
                        approve = { !runTool(events, turnId, ToolCall("screen_confirm", mapOf("what" to it)), true).isError },
                        allowed = { tapApp, button ->
                            val call = ToolCall("screen_confirm", mapOf("app" to tapApp, "button" to button))
                            allowKeys.isNotEmpty() &&
                                CoreHolder.decideCall(call, allowKeys, turnTainted.get(), effectiveSource, tapApp) ==
                                uniffi.nova_ffi.Decision.RUN
                        },
                        approveTap = { card, tapApp, button ->
                            val call = ToolCall("screen_confirm", mapOf("what" to card, "app" to tapApp, "button" to button))
                            !runTool(events, turnId, call, true).isError
                        },
                    )
                    FfiToolResult(text, !task.lastOk, FfiToolOutcome.COMPLETED, null)
                }
            }
            override fun afterTurn(input: String, history: List<FfiChatTurn>, maxTurns: Int) {
                val ktHistory = history.map { it.toKt() }
                memory?.afterTurn(input, ktHistory, maxTurns) { rustBrain.shouldSkipSummary(it.toFfi()) }
            }
            override fun trace(msg: String) = this@PhoneBrain.trace(msg)
        }

        val listener = object : FfiTurnListener {
            override fun onEvent(event: FfiTurnEvent) {
                val ev = event.toKt()
                if (ev is TurnEvent.ReplyTainted) turnTainted.set(true)
                if (!cancelled.get()) events.trySend(ev)
            }
        }

        handle = RustTurnHandle(slot.rustSlot)
        val config = FfiTurnConfig(
            maxTokens = maxTokens,
            minFreeTokens = minFreeTokens,
            specs = registry.specs.map { it.toFfi() },
            skills = skills.skills.map { it.toFfi() },
            learns = learns,
            frontApp = frontLabel,
            allowList = allowKeys,
        )
        val ffiHistory = history.map { it.toFfi() }

        // Re-register this classloader's callback vtables in case a Robolectric SandboxClassLoader
        // initialized UniffiLib in the same JVM test worker and overwrote the global Rust vtable.
        uniffi.nova_ffi.uniffiCallbackInterfaceSlotHost.register(uniffi.nova_ffi.UniffiLib)
        uniffi.nova_ffi.uniffiCallbackInterfacePhoneHost.register(uniffi.nova_ffi.UniffiLib)
        uniffi.nova_ffi.uniffiCallbackInterfaceTokenSink.register(uniffi.nova_ffi.UniffiLib)
        uniffi.nova_ffi.uniffiCallbackInterfaceTurnListener.register(uniffi.nova_ffi.UniffiLib)

        val worker = Thread(
            {
                RustSync.withThread(sync) {
                    try {
                        rustBrain.runTurn(turnId, input, ffiHistory, config, host, slot.rustSlot, activeHosted, effectiveSource, listener, handle, traces)
                    } finally {
                        events.close()
                    }
                }
            },
            "nova-turn-$turnId",
        )
        worker.start()

        val scopeCompletion = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                cancelled.set(true)
                activeJobs.forEach { it.cancel() }
                handle.cancel()
            }
        }
        try {
            sync.awaitIdle()
            for (ev in events) {
                send(ev)
            }
        } finally {
            scopeCompletion?.dispose()
            cancelled.set(true)
            activeJobs.forEach { it.cancel() }
            handle.cancel()
            worker.join(1_000)
        }
    }

    private suspend fun runTool(
        out: SendChannel<TurnEvent>,
        turnId: Long,
        call: ToolCall,
        requireConfirm: Boolean,
        onDescription: ((String) -> Unit)? = null,
    ): ToolResult {
        val reply = CompletableDeferred<ToolResult>()
        val accepted = CompletableDeferred<Unit>()
        try {
            out.send(TurnEvent.ToolRequest(turnId, call, reply, requireConfirm, accepted, decidedByCore = true, onDescription = onDescription))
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

    internal suspend fun unavailable(error: LlmError): TurnEvent.Failed = when (error) {
        is LlmError.NotDownloaded ->
            TurnEvent.Failed(DOWNLOAD_MESSAGE, retryable = false, action = TurnAction.OPEN_PHONE_BRAIN_SETTINGS)
        is LlmError.NotEnoughMemory -> TurnEvent.Failed(
            error.message ?: OUT_OF_MEMORY,
            retryable = true,
            action = TurnAction.USE_DEFAULT_MODEL.takeIf { modelId() != BuiltInModels.DEFAULT.id },
        )
        is LlmError.OutOfMemory -> TurnEvent.Failed(OUT_OF_MEMORY, retryable = true)
        is LlmError.LoadFailed -> TurnEvent.Failed(LOAD_FAILED, retryable = true)
        is LlmError.ContextOverflow, is LlmError.GenerationFailed, is LlmError.ToolCallParse, is LlmError.NoVision ->
            TurnEvent.Failed(GENERATION_FAILED, retryable = true)
    }

    companion object {
        const val HISTORY_TURNS = 6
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
        const val MAX_RESULT_CHARS = 600
        const val MAX_READ_CHARS = 2_000
        const val OLD_SCREEN = "(old screen, replaced by a newer read_screen)"
        const val MAX_CALL_REPLAY_CHARS = 600
        const val HOSTED_CONTEXT_TOKENS = 32_000
        const val HOSTED_KEY_SECRET = "hosted_llm_key"
        const val ACCEPTED_TIMEOUT_MS = 60_000L
        const val MIN_FREE_TOKENS = 400
    }
}

internal fun toFfiOptions(o: LlmOptions, maxContextTokens: Int?): FfiLlmOptions {
    val fitted = o.fitting(maxContextTokens)
    return FfiLlmOptions(fitted.contextTokens, fitted.temperature, fitted.thinkingTokens, fitted.cpu)
}

private fun ChatTurn.toFfi(): FfiChatTurn = FfiChatTurn(fromUser, text, tainted, fromFile)

private fun FfiChatTurn.toKt(): ChatTurn = ChatTurn(fromUser, text, tainted, fromFile)

private fun FfiTurnEvent.toKt(): TurnEvent = when (this) {
    is FfiTurnEvent.Status -> TurnEvent.Status(text)
    is FfiTurnEvent.TextDelta -> TurnEvent.TextDelta(text)
    is FfiTurnEvent.ReplyTainted -> TurnEvent.ReplyTainted
    is FfiTurnEvent.Stats -> TurnEvent.Stats(stats)
    is FfiTurnEvent.Done -> TurnEvent.Done
    is FfiTurnEvent.Failed -> TurnEvent.Failed(
        message = message,
        retryable = retryable,
        action = when (action) {
            FfiTurnAction.OPEN_PHONE_BRAIN_SETTINGS -> TurnAction.OPEN_PHONE_BRAIN_SETTINGS
            FfiTurnAction.USE_DEFAULT_MODEL -> TurnAction.USE_DEFAULT_MODEL
            null -> null
        },
    )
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

/** ISO local datetime with the phone's UTC offset (e.g. `2026-12-24T18:00:00+08:00` or `...Z`). */
internal fun formatNowLocal(now: LocalDateTime, zone: ZoneId = ZoneId.systemDefault()): String =
    now.atZone(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

internal const val EMBED_ASSET = "embed/bge-small-en-v1.5-q8_0.gguf"
internal const val EMBED_FILE = "bge-small-en-v1.5-q8_0.gguf"
internal const val EMBED_CACHE_FILE = "embed_cache.db"

/**
 * Copies [assetPath] from [assets] into [dest] when [dest] is missing or its size differs from the asset.
 * Writes to a sibling `.part` file first so a failed copy never leaves a truncated file behind.
 */
internal fun copyAssetIfChanged(
    assets: android.content.res.AssetManager,
    assetPath: String,
    dest: java.io.File,
    assetSize: () -> Long = {
        try {
            assets.openFd(assetPath).use { it.length }
        } catch (_: Exception) {
            -1L
        }
    },
): java.io.File {
    val expectedSize = assetSize()
    if (dest.isFile && expectedSize > 0L && dest.length() == expectedSize) return dest
    dest.parentFile?.mkdirs()
    val tmp = java.io.File(dest.parentFile, "${dest.name}.part")
    try {
        assets.open(assetPath).use { input ->
            tmp.outputStream().use { output -> input.copyTo(output) }
        }
        if (!tmp.renameTo(dest)) {
            throw java.io.IOException("Could not move ${tmp.name} to ${dest.name}")
        }
    } finally {
        tmp.delete()
    }
    return dest
}

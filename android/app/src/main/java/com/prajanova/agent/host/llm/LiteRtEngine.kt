@file:OptIn(ExperimentalApi::class)

package com.prajanova.agent.host.llm

import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.LogSeverity
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.ToolCall
import com.prajanova.agent.core.ToolWire
import com.google.ai.edge.litertlm.tool
import com.prajanova.agent.core.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.prajanova.agent.core.GenTiming
import com.prajanova.agent.core.LlmError
import com.prajanova.agent.core.LlmOptions
import com.prajanova.agent.core.LlmRequest
import com.prajanova.agent.core.LlmRole
import com.prajanova.agent.core.LlmTurn
import com.prajanova.agent.core.LocalLlm
import com.prajanova.agent.core.ModelSlot
import com.prajanova.agent.core.PhoneBrain
import com.prajanova.agent.core.estimatedPromptTokens
import com.prajanova.agent.core.stopAt
import com.prajanova.agent.core.toGenerationError

enum class LlmBackend { NPU, GPU, CPU }

/**
 * SoCs the LiteRT-LM NPU page lists with NPU model builds (Qualcomm SM8750/SM8650/SM8550, MediaTek MT6989/MT6991).
 * NPU models are per-SoC files whose name carries the SoC (`..._sm8750.litertlm`); a generic model is never
 * tried on the NPU. ponytail: Google Tensor files are named differently and not covered yet.
 */
object NpuSupport {
    private val SOCS = setOf("sm8750", "sm8650", "sm8550", "mt6989", "mt6991")

    /** [socModel] (`Build.SOC_MODEL`) lowercased when it has an NPU path, else null. */
    fun socFor(socModel: String): String? = socModel.lowercase().takeIf { it in SOCS }
}

/** A loaded native model on one backend. [generate] is cold and cancellable; [close] frees it. */
interface LlmEngine : AutoCloseable {
    fun generate(request: LlmRequest): Flow<String>

    /** True once a cancelled generation failed to stop; the engine should be replaced. */
    val wedged: Boolean get() = false

    /** False when the model was loaded without its vision part. */
    val sees: Boolean get() = true

    /** Suspends until no native generation is running; false if that takes longer than [timeoutMs]. */
    suspend fun awaitIdle(timeoutMs: Long): Boolean = true
}

/**
 * Creates and initialises an engine with a [contextTokens] window (prompt + reply); blocking, throws when
 * the backend can't run the model.
 */
fun interface LlmEngineFactory {
    fun create(file: File, backend: LlmBackend, contextTokens: Int, vision: Boolean): LlmEngine
}

/**
 * [LocalLlm] on LiteRT-LM: tries [backends] in order (GPU, then CPU if GPU init throws).
 *
 * Use it only through [ModelSlot]: it doesn't guard [unload] against an in-flight generation (closing
 * the native engine mid-stream is unsafe); the slot never unloads while a generation is collected.
 *
 * - All native calls (init, conversation setup, close) run on [native]; use a single-thread dispatcher
 *   so a close always finishes before the next load starts. Generations are serialised.
 * - [options] is read at each load: the engine's window (prompt + thinking + reply) and whether to use only the CPU.
 *   Requests whose estimated prompt plus thinking and `maxTokens` exceed the window fail fast with [LlmError.ContextOverflow] before touching the engine.
 * - Errors from a generation are typed ([LlmError.GenerationFailed] / [LlmError.ContextOverflow]).
 * - An OutOfMemoryError at load aborts without trying CPU (CPU needs at least as much RAM).
 */
class LiteRtEngine(
    private val factory: LlmEngineFactory,
    private val native: CoroutineDispatcher,
    private val options: suspend () -> LlmOptions = { LlmOptions() },
    private val backends: List<LlmBackend> = listOf(LlmBackend.GPU, LlmBackend.CPU),
    private val log: (String) -> Unit = { Log.w(TAG, it) },
    private val timingLog: (String) -> Unit = { Log.i(TIMING_TAG, it) },
    private val clock: () -> Long = System::nanoTime,
    /** From [NpuSupport.socFor]; null (the default) means this device never tries the NPU. */
    private val npuSoc: String? = null,
) : LocalLlm {
    @Volatile private var engine: LlmEngine? = null
    @Volatile private var active: LlmBackend? = null
    @Volatile private var contextTokens = LlmOptions.DEFAULT_CONTEXT_TOKENS
    private val genLock = Mutex()
    private val closer = CoroutineScope(SupervisorJob() + native)
    @Volatile private var closing: Job? = null

    override val loaded: Boolean get() = engine != null
    override val backend: String get() = active?.name ?: "none"
    override val sees: Boolean get() = engine?.sees == true
    override val needsReload: Boolean get() = engine?.wedged == true
    val unloading: Boolean get() = closing?.isActive == true

    override suspend fun awaitClosed() {
        val pending = closing ?: return
        if (pending.isActive) {
            withTimeoutOrNull(UNLOAD_IDLE_TIMEOUT_MS) { pending.join() }
        }
    }

    override suspend fun load(file: File, vision: Boolean) = withContext(native) {
        if (engine != null) return@withContext
        awaitClosed()
        if (closing?.isActive == true) {
            throw LlmError.LoadFailed(backend, IllegalStateException("previous model still stopping"))
        }
        if (!file.isFile) throw LlmError.NotDownloaded()
        var failure: Throwable? = null
        val opts = options()
        val requestedTokens = opts.contextTokens
        contextTokens = requestedTokens
        val order = if (opts.cpu) listOf(LlmBackend.CPU) else if (npuSoc != null && npuSoc in file.name.lowercase()) listOf(LlmBackend.NPU) + backends else backends
        var failedOn = order.first()
        for (b in order) {
            try {
                val created = factory.create(file, b, requestedTokens, vision)
                active = b
                engine = created
                return@withContext
            } catch (e: OutOfMemoryError) {
                throw LlmError.OutOfMemory(e)
            } catch (e: Throwable) {
                if (e !== failure) failure?.let(e::addSuppressed)
                failure = e
                failedOn = b
                if (b != LlmBackend.CPU && requestedTokens > MIN_RETRY_CONTEXT_TOKENS) {
                    val smaller = (requestedTokens / 2).coerceAtLeast(MIN_RETRY_CONTEXT_TOKENS)
                    try {
                        val created = factory.create(file, b, smaller, vision)
                        contextTokens = smaller
                        active = b
                        engine = created
                        log("Phone brain: ${b.name} failed at $requestedTokens tokens, loaded at $smaller")
                        return@withContext
                    } catch (oom: OutOfMemoryError) {
                        throw LlmError.OutOfMemory(oom)
                    } catch (retryError: Throwable) {
                        // The engine may rethrow the same instance; a throwable can't suppress itself.
                        if (retryError !== failure) failure?.let(retryError::addSuppressed)
                        failure = retryError
                    }
                }
            }
        }
        throw LlmError.LoadFailed(failedOn.name, failure ?: IllegalStateException("no backends"))
    }

    override fun generate(request: LlmRequest): Flow<String> = flow<String> {
        val needed = request.estimatedPromptTokens() + request.maxTokens + request.thinkingTokens
        if (needed > contextTokens) throw LlmError.ContextOverflow(needed, contextTokens)
        genLock.withLock {
            val e = engine ?: throw IllegalStateException("LiteRtEngine is not loaded")
            if (e.wedged) {
                throw LlmError.GenerationFailed(IllegalStateException("A previous generation did not stop; reload needed"))
            }
            if (request.images.isNotEmpty() && !e.sees) throw LlmError.NoVision()
            val timing = GenTiming(clock, active?.name ?: "none", request.estimatedPromptTokens()).also { it.start() }
            var outcome = "done"
            try {
                // Errors cross flowOn as data, so text produced before an engine error isn't dropped from the
                // buffer; catch{} only sees engine errors, so collector exceptions pass through unwrapped.
                emitAll(
                    e.generate(request.wellFormed())
                        .map<String, Ev> { Ev.Text(it) }
                        .catch { emit(Ev.Fail(it)) }
                        .flowOn(native)
                        .transform {
                            when (it) {
                                is Ev.Text -> {
                                    timing.onChunk(it.text)
                                    emit(it.text)
                                }
                                is Ev.Fail -> throw it.error.toGenerationError()
                            }
                        },
                )
            } catch (c: CancellationException) {
                outcome = "ended-early" // stop string reached, or the caller cancelled
                throw c
            } catch (t: Throwable) {
                outcome = "error"
                throw t
            } finally {
                timingLog(timing.summary(outcome))
            }
        }
    }.stopAt(request.stop)

    /**
     * Drops the engine now and closes it once its last conversation is closed. If that takes longer than
     * [UNLOAD_IDLE_TIMEOUT_MS] it is logged once and the close keeps waiting (never closed under a live
     * generation, never leaked for good once native stops).
     */
    override fun unload() {
        val e = engine ?: return
        engine = null
        active = null
        val prev = closing
        closing = closer.launch {
            prev?.join()
            if (!e.awaitIdle(UNLOAD_IDLE_TIMEOUT_MS)) {
                log("Phone brain: engine still generating ${UNLOAD_IDLE_TIMEOUT_MS} ms after unload; closing it when it stops")
                e.awaitIdle(Long.MAX_VALUE)
            }
            closeQuietly(e)
        }
    }

    private sealed interface Ev {
        class Text(val text: String) : Ev
        class Fail(val error: Throwable) : Ev
    }

    companion object {
        /** How long an unload waits for a running generation before logging (it keeps waiting after). */
        const val UNLOAD_IDLE_TIMEOUT_MS = 30_000L
        private const val MIN_RETRY_CONTEXT_TOKENS = 2048
    }
}

private const val TAG = "PhoneBrain"
private const val TIMING_TAG = "NovaTiming"

/** The real factory: a LiteRT-LM [Engine] per backend, with GPU program caching in [cacheDir]. */
class LiteRtEngineFactory(
    private val cacheDir: File,
    private val nativeLibraryDir: String? = null,
    private val native: CoroutineDispatcher,
    private val log: (String) -> Unit = { Log.w(TAG, it) },
) : LlmEngineFactory {
    override fun create(file: File, backend: LlmBackend, contextTokens: Int, vision: Boolean): LlmEngine {
        val be = when (backend) {
            LlmBackend.NPU -> if (nativeLibraryDir != null) Backend.NPU(nativeLibraryDir) else Backend.NPU()
            LlmBackend.GPU -> Backend.GPU()
            LlmBackend.CPU -> Backend.CPU()
        }
        Engine.setNativeMinLogSeverity(LogSeverity.ERROR) // hides the per-tensor kv_cache warnings
        cacheDir.mkdirs()
        // Multi-token prediction: the doc recommends it for all tasks on the GPU backend; set before initialize().
        ExperimentalFlags.enableSpeculativeDecoding = backend == LlmBackend.GPU
        // Vision (images in a prompt) on the GPU backend; a model without it, or a vision init failure, loads text-only.
        fun open(vision: Boolean): Engine {
            val e = Engine(
                EngineConfig(
                    modelPath = file.path,
                    backend = be,
                    visionBackend = if (vision) Backend.GPU() else null,
                    maxNumTokens = contextTokens,
                    maxNumImages = if (vision) 1 else null,
                    cacheDir = cacheDir.path,
                ),
            )
            try {
                e.initialize()
            } catch (t: Throwable) {
                closeQuietly(e)
                throw t
            }
            return e
        }
        var sees = false
        val engine = if (vision && backend == LlmBackend.GPU) {
            try {
                open(vision = true).also {
                    sees = true
                    log("Phone brain: loaded with vision")
                }
            } catch (t: Throwable) {
                if (t is OutOfMemoryError) throw t
                log("Phone brain: vision init failed (${t.message?.take(100)}); loading text-only")
                open(vision = false)
            }
        } else {
            open(vision = false)
        }
        return LiteRtLoadedEngine(engine, CoroutineScope(SupervisorJob() + native), log, sees)
    }
}

/** The slice of a native conversation that [conversationFlow] drives (adapted from LiteRT-LM's Conversation). */
interface NativeConversation : AutoCloseable {
    /** Starts generating a reply to [user]; [listener] is called on native threads. May throw. */
    fun send(user: String, listener: Listener)

    /** Asks native generation to stop; it then reports [Listener.onDone] or [Listener.onError]. */
    fun cancel()

    interface Listener {
        fun onText(text: String)
        fun onDone()
        fun onError(error: Throwable)
    }
}

/** How long to wait for native generation to stop after a cancel before declaring it wedged. */
internal const val CANCEL_GRACE_MS = 2_000L

/**
 * Tracks an engine's live generations and whether one refused to stop. A generation is live until its
 * conversation is closed (not merely until native reports done), so the engine never closes before its
 * last conversation.
 */
class GenerationTracker {
    private val live = mutableSetOf<CompletableDeferred<Unit>>()

    @Volatile var wedged: Boolean = false
        private set

    /** Registers a generation; it stops being live when [closed] completes. */
    fun track(closed: CompletableDeferred<Unit>) {
        synchronized(live) { live += closed }
        closed.invokeOnCompletion { synchronized(live) { live -= closed } }
    }

    fun markWedged() {
        wedged = true
    }

    suspend fun awaitIdle(timeoutMs: Long): Boolean {
        val running = synchronized(live) { live.toList() }.filter { !it.isCompleted }
        if (running.isEmpty()) return true
        return withTimeoutOrNull(timeoutMs) { running.forEach { it.await() } } != null
    }
}

/**
 * Streams one reply from the conversation that [open] creates. The conversation is never closed under a
 * live native generation: it closes right away if setup or send throws, or once native reports done/error.
 * If a cancelled generation hasn't stopped after [graceMs], the engine is marked wedged in [tracker]
 * (logged) and the close is left to a job in [detached] that runs when native finally reports done.
 * The generation stays live in [tracker] until the conversation is closed. Errors are typed via [toGenerationError].
 */
internal fun conversationFlow(
    open: () -> NativeConversation,
    user: String,
    tracker: GenerationTracker,
    detached: CoroutineScope,
    graceMs: Long = CANCEL_GRACE_MS,
    log: (String) -> Unit,
): Flow<String> = callbackFlow {
    val conversation = try {
        open()
    } catch (e: Throwable) {
        throw e.toGenerationError()
    }
    val finished = AtomicBoolean(false)
    val done = CompletableDeferred<Unit>()
    val closed = CompletableDeferred<Unit>()
    tracker.track(closed)
    try {
        try {
            conversation.send(
                user,
                object : NativeConversation.Listener {
                    override fun onText(text: String) {
                        if (text.isNotEmpty()) trySend(text)
                    }

                    override fun onDone() {
                        finished.set(true)
                        done.complete(Unit)
                        channel.close()
                    }

                    override fun onError(error: Throwable) {
                        finished.set(true)
                        done.complete(Unit)
                        channel.close(error.toGenerationError())
                    }
                },
            )
        } catch (e: Throwable) {
            finished.set(true)
            done.complete(Unit)
            if (e is CancellationException) throw e
            throw e.toGenerationError()
        }
        awaitClose { if (!finished.get()) conversation.cancel() }
    } finally {
        // Close only after native generation has actually stopped.
        withContext(NonCancellable) {
            if (withTimeoutOrNull(graceMs) { done.await() } != null) {
                closeQuietly(conversation)
                closed.complete(Unit)
            } else {
                tracker.markWedged()
                log("Phone brain: generation did not stop within $graceMs ms of cancel; engine needs a reload")
                detached.launch {
                    done.await()
                    closeQuietly(conversation)
                    closed.complete(Unit)
                }
                // No throw: this runs on the cancel path, and a non-cancellation exception from a cancelled
                // collector would crash it. The next generate on this engine fails with GenerationFailed.
            }
        }
    }
    // Native callbacks must never block or drop text: buffer everything for a slow collector.
}.buffer(Channel.UNLIMITED)

/** One [Engine]; each generation is a fresh Conversation seeded with the system prompt and history. */
private class LiteRtLoadedEngine(
    private val engine: Engine,
    private val detached: CoroutineScope,
    private val log: (String) -> Unit,
    override val sees: Boolean,
) : LlmEngine {
    private val tracker = GenerationTracker()

    override val wedged: Boolean get() = tracker.wedged

    override suspend fun awaitIdle(timeoutMs: Long): Boolean = tracker.awaitIdle(timeoutMs)

    override fun generate(request: LlmRequest): Flow<String> = conversationFlow(
        open = { LiteRtConversation(engine.createConversation(config(request)), request.userTool, request.images) },
        user = request.user,
        tracker = tracker,
        detached = detached,
        log = log,
    )

    override fun close() = engine.close()

    private fun config(request: LlmRequest) = ConversationConfig(
        systemInstruction = request.system?.let { Contents.of(it) },
        initialMessages = request.history.map(::historyMessage),
        tools = request.tools.map { tool(SpecTool(it)) },
        samplerConfig = sampler(request.temperature),
        automaticToolCalling = false,
        maxOutputToken = request.maxTokens + request.thinkingTokens, // the engine counts thinking as output
        thinkingConfig = if (request.thinkingTokens > 0) ThinkingConfig(true, request.thinkingTokens) else ThinkingConfig(false),
    )

    private fun sampler(temperature: Double) =
        if (temperature <= 0.0) {
            SamplerConfig(topK = 1, topP = 1.0, temperature = 1.0, seed = 0)
        } else {
            SamplerConfig(topK = 20, topP = 0.8, temperature = temperature, seed = 0)
        }
}

/** A past turn as the engine's message: a replayed tool call or result keeps its structure. */
private fun historyMessage(turn: LlmTurn): Message = when (turn.role) {
    LlmRole.USER ->
        if (turn.tool != null) toolResponse(turn.tool, turn.text) else Message.user(turn.text)
    LlmRole.MODEL -> {
        val call = ToolWire.parseCallTurn(turn.text)
        if (call != null) {
            Message.model(Contents.of(""), listOf(ToolCall(call.tool, call.args)), emptyMap())
        } else {
            Message.model(turn.text)
        }
    }
}

private fun toolResponse(name: String, text: String): Message =
    Message.tool(Contents.of(Content.ToolResponse(name, text)))

private class LiteRtConversation(
    private val conversation: Conversation,
    private val userTool: String? = null,
    private val images: List<String> = emptyList(),
) : NativeConversation {
    override fun send(user: String, listener: NativeConversation.Listener) {
        val message = when {
            userTool != null -> toolResponse(userTool, user)
            images.isNotEmpty() -> Message.user(Contents.of(images.map { Content.ImageFile(it) } + Content.Text(user)))
            else -> Message.user(user)
        }
        conversation.sendMessageAsync(
            message,
            object : MessageCallback {
                override fun onMessage(message: Message) {
                    // The engine's structured call becomes the app's one wire text (see ToolWire).
                    for (c in message.toolCalls) listener.onText(ToolWire.callText(c.name, c.arguments))
                    listener.onText(message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text })
                }

                override fun onDone() = listener.onDone()

                override fun onError(throwable: Throwable) = listener.onError(throwable)
            },
        )
    }

    override fun cancel() = conversation.cancelProcess()

    override fun close() = conversation.close()
}

/** Describes one of our tools to the engine; never executed here (the app runs tools itself). */
private class SpecTool(private val spec: ToolSpec) : OpenApiTool {
    override fun getToolDescriptionJsonString(): String = spec.toOpenApiJson()

    override fun execute(paramsJsonString: String): String = "{}"
}

private fun closeQuietly(c: AutoCloseable) {
    try {
        c.close()
    } catch (_: Exception) {
        // Best effort: a failed native close must not crash the caller.
    }
}

@file:OptIn(ExperimentalApi::class)

package dev.draco.launcher.brain.llm

import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class LlmBackend { GPU, CPU }

/** A loaded native model on one backend. [generate] is cold and cancellable; [close] frees it. */
interface LlmEngine : AutoCloseable {
    fun generate(request: LlmRequest): Flow<String>
}

/**
 * Creates and initialises an engine with a [contextTokens] window (prompt + reply); blocking, throws when
 * the backend can't run the model.
 */
fun interface LlmEngineFactory {
    fun create(file: File, backend: LlmBackend, contextTokens: Int): LlmEngine
}

/**
 * [LocalLlm] on LiteRT-LM: tries [backends] in order (GPU, then CPU if GPU init throws). Thinking is off.
 *
 * Use it only through [ModelSlot]: it doesn't guard [unload] against an in-flight generation (closing
 * the native engine mid-stream is unsafe); the slot never unloads while a generation is collected.
 *
 * - All native calls (init, conversation setup, close) run on [native]; use a single-thread dispatcher
 *   so a close always finishes before the next load starts. Generations are serialised.
 * - [contextTokens] is the engine's window (prompt + reply). Requests whose estimated prompt plus
 *   `maxTokens` exceed it fail fast with [LlmError.ContextOverflow] before touching the engine.
 * - Errors from a generation are typed ([LlmError.GenerationFailed] / [LlmError.ContextOverflow]).
 * - An OutOfMemoryError at load aborts without trying CPU (CPU needs at least as much RAM).
 */
class LiteRtLlm(
    private val factory: LlmEngineFactory,
    private val native: CoroutineDispatcher,
    private val contextTokens: Int = DEFAULT_CONTEXT_TOKENS,
    private val backends: List<LlmBackend> = listOf(LlmBackend.GPU, LlmBackend.CPU),
) : LocalLlm {
    @Volatile private var engine: LlmEngine? = null
    @Volatile private var active: LlmBackend? = null
    private val genLock = Mutex()
    private val closer = CoroutineScope(SupervisorJob() + native)

    override val loaded: Boolean get() = engine != null
    override val backend: String get() = active?.name ?: "none"

    override suspend fun load(file: File) = withContext(native) {
        if (engine != null) return@withContext
        if (!file.isFile) throw LlmError.NotDownloaded()
        var failure: Throwable? = null
        var failedOn = backends.first()
        for (b in backends) {
            try {
                val created = factory.create(file, b, contextTokens)
                active = b
                engine = created
                return@withContext
            } catch (e: OutOfMemoryError) {
                throw LlmError.OutOfMemory(e)
            } catch (e: Throwable) {
                failure?.let(e::addSuppressed)
                failure = e
                failedOn = b
            }
        }
        throw LlmError.LoadFailed(failedOn.name, failure ?: IllegalStateException("no backends"))
    }

    override fun generate(request: LlmRequest): Flow<String> = flow<String> {
        val needed = request.estimatedPromptTokens() + request.maxTokens
        if (needed > contextTokens) throw LlmError.ContextOverflow(needed, contextTokens)
        genLock.withLock {
            val e = engine ?: throw IllegalStateException("LiteRtLlm is not loaded")
            // catch{} only sees upstream (engine) errors, so collector exceptions pass through unwrapped.
            emitAll(e.generate(request).flowOn(native).catch { throw it.toGenerationError() })
        }
    }.stopAt(request.stop)

    override fun unload() {
        val e = engine ?: return
        engine = null
        active = null
        closer.launch { closeQuietly(e) }
    }

    companion object {
        /**
         * The window measured in the speed test. LiteRT-LM takes any `maxNumTokens` (an Int in
         * EngineConfig); the dynamic Qwen3 file isn't fixed to one size. 4096 doubles the KV cache, which
         * is roughly 28 layers × 8 KV heads × 128 dims × 2 (K and V) ≈ 57k values per token, or ≈ 0.45 GB
         * (fp32) / 0.23 GB (fp16) extra at 4096. Re-measure load time and RAM on the device before raising it.
         */
        const val DEFAULT_CONTEXT_TOKENS = 2048
    }
}

/** The real factory: a LiteRT-LM [Engine] per backend, with GPU program caching in [cacheDir]. */
class LiteRtEngineFactory(
    private val cacheDir: File,
    private val log: (String) -> Unit = { Log.w(TAG, it) },
) : LlmEngineFactory {
    override fun create(file: File, backend: LlmBackend, contextTokens: Int): LlmEngine {
        val be = when (backend) {
            LlmBackend.GPU -> Backend.GPU()
            LlmBackend.CPU -> Backend.CPU()
        }
        cacheDir.mkdirs()
        val engine = Engine(
            EngineConfig(modelPath = file.path, backend = be, maxNumTokens = contextTokens, cacheDir = cacheDir.path),
        )
        try {
            engine.initialize()
        } catch (t: Throwable) {
            closeQuietly(engine)
            throw t
        }
        return LiteRtEngine(engine, log)
    }

    private companion object {
        const val TAG = "PhoneBrain"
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

/** How long to wait for native generation to stop after a cancel before closing anyway. */
internal const val CANCEL_GRACE_MS = 2_000L

/**
 * Streams one reply from the conversation that [open] creates. The conversation is always closed: right
 * away if setup or send throws, after native reports done/error otherwise, or after [graceMs] if a
 * cancelled generation never reports back (logged). Errors are typed via [toGenerationError].
 */
internal fun conversationFlow(
    open: () -> NativeConversation,
    user: String,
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
        // Close only after native generation has actually stopped (or the grace period ran out).
        withContext(NonCancellable) {
            if (withTimeoutOrNull(graceMs) { done.await() } == null) {
                log("Phone brain: generation did not stop within $graceMs ms of cancel; closing anyway")
            }
            closeQuietly(conversation)
        }
    }
    // Native callbacks must never block or drop text: buffer everything for a slow collector.
}.buffer(Channel.UNLIMITED)

/** One [Engine]; each generation is a fresh Conversation seeded with the system prompt and history. */
private class LiteRtEngine(private val engine: Engine, private val log: (String) -> Unit) : LlmEngine {
    override fun generate(request: LlmRequest): Flow<String> = conversationFlow(
        open = { LiteRtConversation(engine.createConversation(config(request))) },
        user = request.user,
        log = log,
    )

    override fun close() = engine.close()

    private fun config(request: LlmRequest) = ConversationConfig(
        systemInstruction = request.system?.let { Contents.of(it) },
        initialMessages = request.history.map {
            when (it.role) {
                LlmRole.USER -> Message.user(it.text)
                LlmRole.MODEL -> Message.model(it.text)
            }
        },
        samplerConfig = sampler(request.temperature),
        maxOutputToken = request.maxTokens,
        thinkingConfig = ThinkingConfig(false),
    )

    private fun sampler(temperature: Double) =
        if (temperature <= 0.0) {
            SamplerConfig(topK = 1, topP = 1.0, temperature = 1.0, seed = 0)
        } else {
            SamplerConfig(topK = 20, topP = 0.8, temperature = temperature, seed = 0)
        }
}

private class LiteRtConversation(private val conversation: Conversation) : NativeConversation {
    override fun send(user: String, listener: NativeConversation.Listener) {
        conversation.sendMessageAsync(
            user,
            object : MessageCallback {
                override fun onMessage(message: Message) {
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

private fun closeQuietly(c: AutoCloseable) {
    try {
        c.close()
    } catch (_: Exception) {
        // Best effort: a failed native close must not crash the caller.
    }
}

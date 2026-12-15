@file:OptIn(ExperimentalApi::class)

package dev.draco.launcher.brain.llm

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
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

/** Creates and initialises an engine; blocking, throws when the backend can't run the model. */
fun interface LlmEngineFactory {
    fun create(file: File, backend: LlmBackend): LlmEngine
}

/**
 * [LocalLlm] on LiteRT-LM: tries [backends] in order (GPU, then CPU if GPU init throws). Thinking is off.
 * All native calls (init, conversation setup, close) run on [native]; use a single-thread dispatcher so
 * a close always finishes before the next load starts. Generations are serialised (one at a time).
 * An OutOfMemoryError aborts without trying CPU (CPU needs at least as much RAM).
 */
class LiteRtLlm(
    private val factory: LlmEngineFactory,
    private val native: CoroutineDispatcher,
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
                val created = factory.create(file, b)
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
        genLock.withLock {
            val e = engine ?: throw IllegalStateException("LiteRtLlm is not loaded")
            emitAll(e.generate(request).flowOn(native))
        }
    }.stopAt(request.stop)

    override fun unload() {
        val e = engine ?: return
        engine = null
        active = null
        closer.launch { closeQuietly(e) }
    }
}

/** The real factory: a LiteRT-LM [Engine] per backend, with GPU program caching in [cacheDir]. */
class LiteRtEngineFactory(
    private val cacheDir: File,
    private val maxNumTokens: Int = MAX_NUM_TOKENS,
) : LlmEngineFactory {
    override fun create(file: File, backend: LlmBackend): LlmEngine {
        val be = when (backend) {
            LlmBackend.GPU -> Backend.GPU()
            LlmBackend.CPU -> Backend.CPU()
        }
        cacheDir.mkdirs()
        val engine = Engine(
            EngineConfig(modelPath = file.path, backend = be, maxNumTokens = maxNumTokens, cacheDir = cacheDir.path),
        )
        try {
            engine.initialize()
        } catch (t: Throwable) {
            closeQuietly(engine)
            throw t
        }
        return LiteRtEngine(engine)
    }

    companion object {
        /** Context window (prompt + reply), as measured in the speed test. */
        const val MAX_NUM_TOKENS = 2048
    }
}

/** One [Engine]; each generation is a fresh Conversation seeded with the system prompt and history. */
private class LiteRtEngine(private val engine: Engine) : LlmEngine {
    override fun generate(request: LlmRequest): Flow<String> = callbackFlow {
        val conversation = engine.createConversation(
            ConversationConfig(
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
            ),
        )
        val finished = AtomicBoolean(false)
        val done = CompletableDeferred<Unit>()
        conversation.sendMessageAsync(
            request.user,
            object : MessageCallback {
                override fun onMessage(message: Message) {
                    val text = message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                    if (text.isNotEmpty()) trySend(text)
                }

                override fun onDone() {
                    finished.set(true)
                    done.complete(Unit)
                    channel.close()
                }

                override fun onError(throwable: Throwable) {
                    finished.set(true)
                    done.complete(Unit)
                    channel.close(throwable)
                }
            },
        )
        try {
            awaitClose { if (!finished.get()) conversation.cancelProcess() }
        } finally {
            // Close only after native generation has actually stopped.
            withContext(NonCancellable) {
                withTimeoutOrNull(CANCEL_GRACE_MS) { done.await() }
                closeQuietly(conversation)
            }
        }
        // Native callbacks must never block or drop text: buffer everything for a slow collector.
    }.buffer(Channel.UNLIMITED)

    override fun close() = engine.close()

    private fun sampler(temperature: Double) =
        if (temperature <= 0.0) {
            SamplerConfig(topK = 1, topP = 1.0, temperature = 1.0, seed = 0)
        } else {
            SamplerConfig(topK = 20, topP = 0.8, temperature = temperature, seed = 0)
        }

    private companion object {
        const val CANCEL_GRACE_MS = 2_000L
    }
}

private fun closeQuietly(c: AutoCloseable) {
    try {
        c.close()
    } catch (_: Exception) {
        // Best effort: a failed native close must not crash the caller.
    }
}

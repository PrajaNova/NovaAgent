package com.prajanova.agent.core

import com.prajanova.agent.host.llm.LlmEngineFactory

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import com.prajanova.agent.host.llm.LlmBackend
import com.prajanova.agent.host.llm.LlmEngine
import com.prajanova.agent.host.llm.NativeConversation

/** Emits [tokens] with [gapMs] of virtual time between them; [endless] repeats forever. Records cancellation. */
class TokenScript(
    private val tokens: List<String>,
    private val gapMs: Long = 10,
    private val endless: Boolean = false,
    private val failWith: Throwable? = null,
) {
    var emitted = 0
        private set
    var cancelled = false
        private set
    var completed = false
        private set

    fun flow(): Flow<String> = flow {
        try {
            do {
                for (t in tokens) {
                    delay(gapMs)
                    emitted++
                    emit(t)
                }
            } while (endless)
            failWith?.let { throw it }
            completed = true
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        }
    }
}

/** A runtime engine for one backend; [script] decides what generate() streams. */
class FakeEngine(val backend: LlmBackend, private val script: () -> TokenScript) : LlmEngine {
    var closed = false
        private set
    val requests = mutableListOf<LlmRequest>()
    var lastScript: TokenScript? = null
        private set

    override var wedged = false
    override var sees = true

    /** Completes when the "native" side has no generation running; complete by default. */
    var idle: CompletableDeferred<Unit> = CompletableDeferred(Unit)

    override fun generate(request: LlmRequest): Flow<String> {
        requests += request
        return script().also { lastScript = it }.flow()
    }

    override suspend fun awaitIdle(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) { idle.await() } != null

    override fun close() {
        closed = true
    }
}

class FakeEngineFactory(
    private val failures: Map<LlmBackend, Throwable> = emptyMap(),
    private val script: () -> TokenScript = { TokenScript(listOf("Hello", " world")) },
    private val failOn: (LlmBackend, Int) -> Throwable? = { b, _ -> failures[b] },
) : LlmEngineFactory {
    val attempts = mutableListOf<LlmBackend>()
    val contexts = mutableListOf<Int>()
    val visions = mutableListOf<Boolean>()
    val engines = mutableListOf<FakeEngine>()

    override fun create(file: File, backend: LlmBackend, contextTokens: Int, vision: Boolean): LlmEngine {
        attempts += backend
        contexts += contextTokens
        visions += vision
        failOn(backend, contextTokens)?.let { throw it }
        return FakeEngine(backend, script).apply { sees = vision }.also { engines += it }
    }
}

/** A [LocalLlm] that takes [loadMs] of virtual time to load and can be told to fail. */
class FakeLlm(
    private val loadMs: Long = 1_000,
    var loadError: Throwable? = null,
    var script: () -> TokenScript = { TokenScript(listOf("Hi", " there")) },
    var routerScript: () -> TokenScript = { TokenScript(emptyList()) },
    var supportsVision: Boolean = true,
) : LocalLlm {
    var loads = 0
        private set
    val loadVisions = mutableListOf<Boolean>()
    var unloads = 0
        private set
    var lastScript: TokenScript? = null
        private set
    var loadedFile: File? = null
        private set
    val requests = mutableListOf<LlmRequest>()
    val routerRequests = mutableListOf<LlmRequest>()

    @Volatile override var loaded: Boolean = false
        private set
    override var sees: Boolean = false
        private set
    override var needsReload: Boolean = false
    override val backend: String get() = if (loaded) "GPU" else "none"
    var closeGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var closing: Boolean = false
        private set

    override suspend fun load(file: File, vision: Boolean) {
        loads++
        loadVisions += vision
        delay(loadMs)
        loadError?.let { throw it }
        loadedFile = file
        sees = vision && supportsVision
        loaded = true
    }

    override fun generate(request: LlmRequest): Flow<String> {
        check(loaded) { "not loaded" }
        if (request.images.isNotEmpty() && !sees) throw LlmError.NoVision()
        if (request.system?.startsWith(ROUTER_MARKER) == true) {
            routerRequests += request
            return routerScript().flow()
        }
        requests += request
        return script().also { lastScript = it }.flow()
    }

    companion object {
        const val ROUTER_MARKER = "Route the user's message. Output ONLY one line:"
    }

    override fun unload() {
        unloads++
        loaded = false
        sees = false
        needsReload = false
        if (closeGate != null) closing = true
    }

    override suspend fun awaitClosed() {
        closeGate?.await()
        closing = false
    }
}

/** A scripted native conversation for [conversationFlow]. */
class FakeConversation(
    private val sendError: Throwable? = null,
    private val onSend: (NativeConversation.Listener) -> Unit = {},
    private val ignoresCancel: Boolean = false,
) : NativeConversation {
    var listener: NativeConversation.Listener? = null
        private set
    var cancels = 0
        private set
    var closed = false
        private set

    override fun send(user: String, listener: NativeConversation.Listener) {
        sendError?.let { throw it }
        this.listener = listener
        onSend(listener)
    }

    override fun cancel() {
        cancels++
        if (!ignoresCancel) listener?.onDone()
    }

    override fun close() {
        closed = true
    }
}

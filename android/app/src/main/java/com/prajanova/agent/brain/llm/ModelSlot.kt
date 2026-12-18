package com.prajanova.agent.brain.llm

import com.prajanova.agent.core.toFfi
import com.prajanova.agent.core.toKt
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import uniffi.nova_ffi.CancelToken as FfiCancelToken
import uniffi.nova_ffi.EvictReason as FfiEvictReason
import uniffi.nova_ffi.FfiLlmException
import uniffi.nova_ffi.LlmRequest as FfiLlmRequest
import uniffi.nova_ffi.LlmRole as FfiLlmRole
import uniffi.nova_ffi.LlmTurn as FfiLlmTurn
import uniffi.nova_ffi.ModelEngine as FfiModelEngine
import uniffi.nova_ffi.ModelSlot as RustModelSlot
import uniffi.nova_ffi.SlotHost as FfiSlotHost
import uniffi.nova_ffi.SlotState as FfiSlotState
import uniffi.nova_ffi.TokenSink as FfiTokenSink

/** What the phone brain's model slot is doing (drives "Loading the phone brain…" and error cards). */
sealed interface SlotState {
    data object Unloaded : SlotState
    data object Loading : SlotState
    data class Ready(val backend: String) : SlotState
    data class Failed(val error: LlmError) : SlotState
}

/**
 * Thin Kotlin adapter over `nova-brain::llm::ModelSlot`.
 * All state-machine rules (leases, generations, eviction, vision reload, idle/background unload,
 * wedged retry, first-reply hook) live in Rust; this class bridges coroutine/Flow I/O.
 */
class ModelSlot(
    private val modelFile: suspend () -> File?,
    private val llm: LocalLlm,
    scope: CoroutineScope,
    foreground: Boolean,
    private val backgroundUnloadMs: Long = BACKGROUND_UNLOAD_MS,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val gate: suspend (File, Boolean) -> LlmError? = { _, _ -> null },
    private val onLoaded: suspend (File, Boolean) -> Unit = { _, _ -> },
    private val afterFirstReply: suspend (File, Boolean) -> Unit = { _, _ -> },
) {
    private val jobs = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val timerLock = Any()
    private var unloadTimer: Job? = null

    private val _state = MutableStateFlow<SlotState>(SlotState.Unloaded)
    val state: StateFlow<SlotState> = _state.asStateFlow()

    private val switches = MutableStateFlow(0)
    private val genJobs = ConcurrentHashMap<ULong, Job>()
    private val genFutures = ConcurrentHashMap<ULong, CompletableFuture<Unit>>()
    private val lastLoadError = AtomicReference<Throwable?>(null)
    private val lastGenError = AtomicReference<Throwable?>(null)

    private val engine = object : FfiModelEngine {
        override fun isLoaded(): Boolean = llm.loaded
        override fun backend(): String = llm.backend
        override fun needsReload(): Boolean = llm.needsReload

        override fun load(path: String, vision: Boolean) {
            try {
                RustSync.runOnScope(
                    scope = jobs,
                    onCancel = { throw CancellationException("Load cancelled") },
                    onError = { lastLoadError.set(it) },
                ) {
                    llm.load(File(path), vision)
                }
            } catch (e: FfiLlmException) {
                throw e
            } catch (t: Throwable) {
                lastLoadError.set(t)
                throw t.toLoadFfiException(llm.backend)
            }
        }

        override fun generate(genId: ULong, req: FfiLlmRequest, sink: FfiTokenSink) {
            try {
                RustSync.runOnScope(
                    scope = jobs,
                    onCancel = {
                        throw FfiLlmException.GenerationFailed(
                            evictedSwitch = false,
                            evictedDelete = false,
                            detail = "Cancelled",
                        )
                    },
                    onError = { lastGenError.set(it) },
                    registerFuture = { genFutures[genId] = it },
                    registerJob = { genJobs[genId] = it },
                ) {
                    try {
                        llm.generate(req.toKt()).collect { chunk -> sink.onChunk(chunk) }
                    } finally {
                        genJobs.remove(genId)
                        genFutures.remove(genId)
                    }
                }
            } catch (e: FfiLlmException) {
                throw e
            } catch (t: Throwable) {
                lastGenError.set(t)
                throw (t as? LlmError)?.toFfiException()
                    ?: FfiLlmException.GenerationFailed(
                        evictedSwitch = false,
                        evictedDelete = false,
                        detail = t.message.orEmpty(),
                    )
            }
        }

        override fun cancelGeneration(genId: ULong) {
            genJobs.remove(genId)?.cancel()
            genFutures.remove(genId)?.completeExceptionally(CancellationException("Cancelled"))
        }

        override fun unload() {
            llm.unload()
        }

        override fun awaitClosed() {
            RustSync.runOnScope(scope = jobs, onCancel = {}) {
                llm.awaitClosed()
            }
        }
    }

    private val host = object : FfiSlotHost {
        override fun modelFile(): String? = try {
            RustSync.runOnScope(
                scope = jobs,
                dispatcher = io,
                onCancel = { null },
                onError = { lastLoadError.set(it) },
            ) {
                this@ModelSlot.modelFile()?.path
            }
        } catch (e: FfiLlmException) {
            throw e
        } catch (t: Throwable) {
            lastLoadError.set(t)
            throw t.toLoadFfiException(llm.backend)
        }

        override fun gate(path: String, vision: Boolean) {
            val err = try {
                RustSync.runOnScope(
                    scope = jobs,
                    dispatcher = io,
                    onCancel = { null },
                    onError = { lastLoadError.set(it) },
                ) {
                    gate.invoke(File(path), vision)
                }
            } catch (e: FfiLlmException) {
                throw e
            } catch (t: Throwable) {
                lastLoadError.set(t)
                throw t.toLoadFfiException(llm.backend)
            }
            if (err != null) {
                lastLoadError.set(err)
                throw err.toFfiException()
            }
        }

        override fun onLoaded(path: String, vision: Boolean) {
            try {
                RustSync.runOnScope(scope = jobs, dispatcher = io, onCancel = {}) {
                    try {
                        onLoaded.invoke(File(path), vision)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
            }
        }

        override fun afterFirstReply(path: String, vision: Boolean) {
            try {
                RustSync.runOnScope(scope = jobs, dispatcher = io, onCancel = {}) {
                    try {
                        afterFirstReply.invoke(File(path), vision)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
            }
        }

        override fun onStateChanged(state: FfiSlotState) {
            if (state is FfiSlotState.Loading) {
                lastLoadError.set(null)
            }
            _state.value = state.toKt(lastLoadError.get())
        }

        override fun onSwitchingChanged(switching: UInt) {
            switches.value = switching.toInt()
        }

        override fun scheduleUnload(delayMs: ULong, token: ULong) {
            synchronized(timerLock) {
                unloadTimer?.cancel()
                unloadTimer = jobs.launch {
                    delay(delayMs.toLong())
                    runWorker("nova-slot-unload") {
                        rustSlot.onUnloadTimer(token)
                    }
                }
            }
        }

        override fun cancelUnload() {
            synchronized(timerLock) {
                unloadTimer?.cancel()
                unloadTimer = null
            }
        }

        override fun setParked(parked: Boolean) {
            RustSync.parkCurrent(if (parked) +1 else -1)
        }
    }

    init {
        registerCallbacks()
    }

    internal val rustSlot: RustModelSlot = RustModelSlot(
        engine = engine,
        host = host,
        foreground = foreground,
        backgroundUnloadMs = backgroundUnloadMs.toULong(),
    )

    /**
     * Streams a reply, loading the model first if needed. Throws [LlmError] when it can't load.
     * If the model turns out wedged (a previous cancelled generation never stopped) and the generation
     * fails before emitting anything, the lease is released and retaken once, which reloads the model.
     */
    fun generate(request: LlmRequest): Flow<String> = channelFlow {
        registerCallbacks()
        val cancelToken = FfiCancelToken()
        val sync = RustSync()
        var closedBySlot = false
        val sink = object : FfiTokenSink {
            override fun onChunk(chunk: String) {
                trySend(chunk)
            }
        }
        val worker = Thread(
            {
                RustSync.withThread(sync) {
                    try {
                        lastGenError.set(null)
                        rustSlot.generate(request.toFfi(), sink, cancelToken)
                        closedBySlot = true
                        close()
                    } catch (e: FfiLlmException) {
                        closedBySlot = true
                        close(e.toKt(lastLoadError.get(), lastGenError.get()))
                    } catch (t: Throwable) {
                        closedBySlot = true
                        close(t)
                    }
                }
            },
            "nova-slot-gen",
        )
        worker.start()
        sync.awaitIdle()
        awaitClose {
            if (!closedBySlot) {
                cancelToken.cancel()
                rustSlot.cancelToken(cancelToken)
            }
        }
    }

    /**
     * Unloads the model now and keeps it out while [block] runs (e.g. deleting or switching the model).
     */
    suspend fun <T> evict(reason: EvictReason, block: suspend () -> T): T {
        registerCallbacks()
        val ffiReason = reason.toFfi()
        runWorker("nova-slot-evict-begin") {
            rustSlot.evictBegin(ffiReason)
        }
        return try {
            block()
        } finally {
            rustSlot.evictEnd(ffiReason)
        }
    }

    /**
     * Returns once no switch to another model is in progress, so a turn reads the new active model.
     */
    suspend fun awaitSwitch() {
        switches.first { it == 0 }
    }

    /**
     * True when the model is loaded or its file is present (a generation can try to load it).
     */
    suspend fun available(): Boolean {
        registerCallbacks()
        return runWorker("nova-slot-avail") {
            rustSlot.available()
        }
    }

    /** Unloads and reloads the model before its next use (as soon as no generation holds it). */
    fun requestReload() = rustSlot.requestReload()

    /** Loads the model now (e.g. while showing "Loading the phone brain…"). Throws [LlmError]. */
    suspend fun warmUp() {
        registerCallbacks()
        runWorker("nova-slot-warmup") {
            try {
                lastLoadError.set(null)
                rustSlot.warmUp()
            } catch (e: FfiLlmException) {
                throw e.toKt(lastLoadError.get(), null)
            }
        }
    }

    fun onForeground() = rustSlot.onForeground()

    fun onBackground() = rustSlot.onBackground()

    private suspend fun <T> runWorker(name: String, block: () -> T): T {
        val sync = RustSync()
        val done = CompletableDeferred<T>()
        Thread(
            {
                RustSync.withThread(sync) {
                    try {
                        done.complete(block())
                    } catch (t: Throwable) {
                        done.completeExceptionally(t)
                    }
                }
            },
            name,
        ).start()
        sync.awaitIdle()
        return done.await()
    }

    private fun registerCallbacks() {
        uniffi.nova_ffi.uniffiCallbackInterfaceModelEngine.register(uniffi.nova_ffi.UniffiLib)
        uniffi.nova_ffi.uniffiCallbackInterfaceSlotHost.register(uniffi.nova_ffi.UniffiLib)
        uniffi.nova_ffi.uniffiCallbackInterfaceTokenSink.register(uniffi.nova_ffi.UniffiLib)
    }

    enum class EvictReason { SWITCH, DELETE }

    /** Why a generation stopped: [evict] switched or removed the model. */
    internal class Evicted(val reason: EvictReason) :
        CancellationException(
            if (reason == EvictReason.SWITCH) "The phone brain was switched" else "The phone brain was removed",
        )

    companion object {
        /** Unload after this long idle in the background. */
        const val BACKGROUND_UNLOAD_MS = 2 * 60 * 1_000L
    }
}

private fun ModelSlot.EvictReason.toFfi(): FfiEvictReason = when (this) {
    ModelSlot.EvictReason.SWITCH -> FfiEvictReason.SWITCH
    ModelSlot.EvictReason.DELETE -> FfiEvictReason.DELETE
}

private fun FfiSlotState.toKt(loadError: Throwable?): SlotState = when (this) {
    is FfiSlotState.Unloaded -> SlotState.Unloaded
    is FfiSlotState.Loading -> SlotState.Loading
    is FfiSlotState.Ready -> SlotState.Ready(backend)
    is FfiSlotState.Failed -> SlotState.Failed(error.toKt(loadError, null))
}

private fun FfiLlmException.toKt(loadError: Throwable?, genError: Throwable?): LlmError = when (this) {
    is FfiLlmException.NotDownloaded -> (loadError as? LlmError.NotDownloaded) ?: LlmError.NotDownloaded()
    is FfiLlmException.NotEnoughMemory -> (loadError as? LlmError.NotEnoughMemory)
        ?: LlmError.NotEnoughMemory("", 0L, 0L)
    is FfiLlmException.OutOfMemory -> (loadError as? LlmError.OutOfMemory)
        ?: LlmError.OutOfMemory(loadError)
    is FfiLlmException.LoadFailed -> (loadError as? LlmError.LoadFailed)
        ?: LlmError.LoadFailed("", loadError ?: IllegalStateException(detail))
    is FfiLlmException.ContextOverflow -> (genError as? LlmError.ContextOverflow)
        ?: LlmError.ContextOverflow(null, null, genError)
    is FfiLlmException.NoVision -> (genError as? LlmError.NoVision) ?: LlmError.NoVision()
    is FfiLlmException.ToolCallParse -> (genError as? LlmError.ToolCallParse)
        ?: LlmError.ToolCallParse(raw, genError ?: IllegalStateException(raw))
    is FfiLlmException.GenerationFailed -> when {
        evictedSwitch -> LlmError.GenerationFailed(ModelSlot.Evicted(ModelSlot.EvictReason.SWITCH))
        evictedDelete -> LlmError.GenerationFailed(ModelSlot.Evicted(ModelSlot.EvictReason.DELETE))
        else -> (genError as? LlmError.GenerationFailed)
            ?: LlmError.GenerationFailed(genError ?: IllegalStateException(detail))
    }
}

private fun Throwable.toLoadFfiException(backend: String): FfiLlmException = when (this) {
    is LlmError -> toFfiException()
    is OutOfMemoryError -> FfiLlmException.OutOfMemory()
    else -> FfiLlmException.LoadFailed(detail = message ?: backend)
}

private fun LlmError.toFfiException(): FfiLlmException = when (this) {
    is LlmError.NotDownloaded -> FfiLlmException.NotDownloaded()
    is LlmError.LoadFailed -> FfiLlmException.LoadFailed(detail = message.orEmpty())
    is LlmError.NotEnoughMemory -> FfiLlmException.NotEnoughMemory(detail = message)
    is LlmError.OutOfMemory -> FfiLlmException.OutOfMemory()
    is LlmError.ContextOverflow -> FfiLlmException.ContextOverflow()
    is LlmError.NoVision -> FfiLlmException.NoVision()
    is LlmError.ToolCallParse -> FfiLlmException.ToolCallParse(raw)
    is LlmError.GenerationFailed -> {
        val reason = (cause as? ModelSlot.Evicted)?.reason
        FfiLlmException.GenerationFailed(
            evictedSwitch = reason == ModelSlot.EvictReason.SWITCH,
            evictedDelete = reason == ModelSlot.EvictReason.DELETE,
            detail = message.orEmpty(),
        )
    }
}

private fun LlmRequest.toFfi(): FfiLlmRequest = FfiLlmRequest(
    system = system,
    history = history.map { FfiLlmTurn(if (it.role == LlmRole.USER) FfiLlmRole.USER else FfiLlmRole.MODEL, it.text, it.tool) },
    user = user,
    maxTokens = maxTokens,
    stop = stop,
    temperature = temperature,
    tools = tools.map { it.toFfi() },
    userTool = userTool,
    images = images,
    thinkingTokens = thinkingTokens,
)

private fun FfiLlmRequest.toKt() = LlmRequest(
    system = system,
    history = history.map { LlmTurn(if (it.role == FfiLlmRole.USER) LlmRole.USER else LlmRole.MODEL, it.text, it.tool) },
    user = user,
    maxTokens = maxTokens,
    stop = stop,
    temperature = temperature,
    tools = tools.map { it.toKt() },
    userTool = userTool,
    images = images,
    thinkingTokens = thinkingTokens,
)

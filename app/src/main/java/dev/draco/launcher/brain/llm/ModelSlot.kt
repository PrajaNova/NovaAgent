package dev.draco.launcher.brain.llm

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the phone brain's model slot is doing (drives "Loading the phone brain…" and error cards). */
sealed interface SlotState {
    data object Unloaded : SlotState
    data object Loading : SlotState
    data class Ready(val backend: String) : SlotState
    data class Failed(val error: LlmError) : SlotState
}

/**
 * Holds the phone brain's one model ([llm]) and decides when it is in memory:
 * - Lazy: nothing loads until the first [generate]/[warmUp]. Concurrent callers share one load, and a
 *   cancelled caller doesn't abort it (it runs in [scope]).
 * - Stays loaded while the app is in the foreground (warm load is ~6.6 s, cold ~12 s).
 * - After [onBackground], unloads once it has been idle for [BACKGROUND_UNLOAD_MS]; [onForeground]
 *   cancels that. Never unloads mid-generation: the timer restarts when the last generation ends.
 * - [modelFile] (disk I/O) always runs on [io].
 * - Failures are typed [LlmError]s: [LlmError.NotDownloaded] when [modelFile] returns null,
 *   [LlmError.OutOfMemory], or [LlmError.LoadFailed] (including a [modelFile] that throws). The next
 *   use retries. Generation errors come from [llm], typed by it (GenerationFailed / ContextOverflow).
 */
class ModelSlot(
    private val modelFile: suspend () -> File?,
    private val llm: LocalLlm,
    scope: CoroutineScope,
    foreground: Boolean,
    private val backgroundUnloadMs: Long = BACKGROUND_UNLOAD_MS,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val jobs = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val lock = Any()

    // Guarded by [lock].
    private var foreground = foreground
    private var active = 0
    private var transition: Deferred<Unit>? = null
    private var unloadTimer: Job? = null
    private var timerToken = 0L
    private var reloadRequested = false

    private val _state = MutableStateFlow<SlotState>(SlotState.Unloaded)
    val state: StateFlow<SlotState> = _state.asStateFlow()

    /**
     * Streams a reply, loading the model first if needed. Throws [LlmError] when it can't load.
     * If the model turns out wedged (a previous cancelled generation never stopped) and the generation
     * fails before emitting anything, the lease is released and retaken once, which reloads the model.
     */
    fun generate(request: LlmRequest): Flow<String> = flow {
        var retried = false
        while (true) {
            val model = lease()
            var emitted = false
            try {
                model.generate(request).collect {
                    emitted = true
                    emit(it)
                }
                return@flow
            } catch (e: LlmError.GenerationFailed) {
                if (emitted || retried || !model.needsReload) throw e
                retried = true
            } finally {
                release()
            }
        }
    }

    /**
     * True when the model is loaded or its file is present (a generation can try to load it). A
     * [modelFile] that throws counts as available, so the generation reports the real typed error.
     */
    suspend fun available(): Boolean =
        llm.loaded || try {
            withContext(io) { modelFile() } != null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            true
        }

    /** Unloads and reloads the model before its next use (as soon as no generation holds it). */
    fun requestReload() = synchronized(lock) {
        reloadRequested = true
    }

    /** Loads the model now (e.g. while showing "Loading the phone brain…"). Throws [LlmError]. */
    suspend fun warmUp() {
        lease()
        release()
    }

    fun onForeground() = synchronized(lock) {
        foreground = true
        cancelUnloadTimer()
    }

    fun onBackground() = synchronized(lock) {
        foreground = false
        scheduleUnloadIfIdle()
    }

    private suspend fun lease(): LocalLlm {
        while (true) {
            val pending = synchronized(lock) {
                cancelUnloadTimer()
                val t = transition
                when {
                    t != null -> t
                    // A wedged (or reload-requested) model is swapped for a fresh one before anyone uses it again.
                    llm.loaded && (llm.needsReload || reloadRequested) && active == 0 -> {
                        reloadRequested = false
                        newUnload().also { transition = it }
                    }
                    llm.loaded -> {
                        active++
                        return llm
                    }
                    else -> {
                        reloadRequested = false // a fresh load is the reload
                        newTransition { load() }.also { transition = it }
                    }
                }
            }
            pending.start()
            pending.await()
        }
    }

    private fun release() = synchronized(lock) {
        active--
        scheduleUnloadIfIdle()
    }

    private suspend fun load() {
        _state.value = SlotState.Loading
        try {
            val file = withContext(io) { modelFile() } ?: throw LlmError.NotDownloaded()
            llm.load(file)
            _state.value = SlotState.Ready(llm.backend)
        } catch (e: CancellationException) {
            _state.value = SlotState.Unloaded
            throw e
        } catch (e: Throwable) {
            // Anything, including a ModelManager I/O error, ends in a typed Failed state, never stuck Loading.
            val error = when (e) {
                is LlmError -> e
                is OutOfMemoryError -> LlmError.OutOfMemory(e)
                else -> LlmError.LoadFailed(llm.backend, e)
            }
            _state.value = SlotState.Failed(error)
            throw error
        }
    }

    /** A lazily started load/unload in [jobs]; clears itself from [transition] when done. */
    private fun newTransition(block: suspend () -> Unit): Deferred<Unit> {
        lateinit var self: Deferred<Unit>
        self = jobs.async(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                synchronized(lock) {
                    if (transition === self) transition = null
                    scheduleUnloadIfIdle()
                }
            }
        }
        return self
    }

    /** Call with [lock] held. */
    private fun scheduleUnloadIfIdle() {
        if (foreground || active > 0 || transition != null || !llm.loaded) return
        cancelUnloadTimer()
        val token = timerToken
        unloadTimer = jobs.launch {
            delay(backgroundUnloadMs)
            unloadIfIdle(token)
        }
    }

    /** Call with [lock] held. */
    private fun cancelUnloadTimer() {
        timerToken++
        unloadTimer?.cancel()
        unloadTimer = null
    }

    /** [token] guards against a timer that already finished its delay when it was cancelled/rescheduled. */
    private suspend fun unloadIfIdle(token: Long) {
        val ctx = currentCoroutineContext()
        val t = synchronized(lock) {
            ctx.ensureActive()
            if (token != timerToken) return
            unloadTimer = null
            if (foreground || active > 0 || transition != null || !llm.loaded) return
            newUnload().also { transition = it }
        }
        t.start()
    }

    private fun newUnload(): Deferred<Unit> = newTransition {
        try {
            llm.unload()
        } catch (_: Exception) {
            // The model is dropped either way; a failed native free must not wedge the slot.
        }
        _state.value = SlotState.Unloaded
    }

    companion object {
        /** Unload after this long idle in the background. */
        const val BACKGROUND_UNLOAD_MS = 2 * 60 * 1_000L
    }
}

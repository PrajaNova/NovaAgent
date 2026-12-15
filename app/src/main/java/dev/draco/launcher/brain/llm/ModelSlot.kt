package dev.draco.launcher.brain.llm

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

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
 * - Failures are typed [LlmError]s: [LlmError.NotDownloaded] when [modelFile] returns null,
 *   [LlmError.OutOfMemory], or [LlmError.LoadFailed]. The next use retries.
 */
class ModelSlot(
    private val modelFile: suspend () -> File?,
    private val llm: LocalLlm,
    scope: CoroutineScope,
    foreground: Boolean,
    private val backgroundUnloadMs: Long = BACKGROUND_UNLOAD_MS,
) {
    private val jobs = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val lock = Any()

    // Guarded by [lock].
    private var foreground = foreground
    private var active = 0
    private var transition: Deferred<Unit>? = null
    private var unloadTimer: Job? = null

    private val _state = MutableStateFlow<SlotState>(SlotState.Unloaded)
    val state: StateFlow<SlotState> = _state.asStateFlow()

    /** Streams a reply, loading the model first if needed. Throws [LlmError] when it can't load. */
    fun generate(request: LlmRequest): Flow<String> = flow {
        val model = lease()
        try {
            emitAll(model.generate(request))
        } finally {
            release()
        }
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
                if (t == null && llm.loaded) {
                    active++
                    return llm
                }
                t ?: newTransition { load() }.also { transition = it }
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
            val file = modelFile() ?: throw LlmError.NotDownloaded()
            try {
                llm.load(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: LlmError) {
                throw e
            } catch (e: OutOfMemoryError) {
                throw LlmError.OutOfMemory(e)
            } catch (e: Throwable) {
                throw LlmError.LoadFailed(llm.backend, e)
            }
            _state.value = SlotState.Ready(llm.backend)
        } catch (e: LlmError) {
            _state.value = SlotState.Failed(e)
            throw e
        } catch (e: CancellationException) {
            _state.value = SlotState.Unloaded
            throw e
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
        unloadTimer = jobs.launch {
            delay(backgroundUnloadMs)
            unloadIfIdle()
        }
    }

    /** Call with [lock] held. */
    private fun cancelUnloadTimer() {
        unloadTimer?.cancel()
        unloadTimer = null
    }

    private fun unloadIfIdle() {
        val t = synchronized(lock) {
            unloadTimer = null
            if (foreground || active > 0 || transition != null || !llm.loaded) return
            newTransition {
                try {
                    llm.unload()
                } catch (_: Exception) {
                    // The model is dropped either way; a failed native free must not wedge the slot.
                }
                _state.value = SlotState.Unloaded
            }.also { transition = it }
        }
        t.start()
    }

    companion object {
        /** Unload after this long idle in the background. */
        const val BACKGROUND_UNLOAD_MS = 2 * 60 * 1_000L
    }
}

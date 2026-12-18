package com.prajanova.agent.brain.llm

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Coordinates a Rust worker thread with a Kotlin coroutine caller (including single-threaded
 * `TestDispatcher`s): while Rust is executing, [awaitIdle] blocks until Rust either finishes or
 * parks in [runOnScope] waiting for a Kotlin `suspend` callback.
 */
internal class RustSync {
    private val lock = Object()
    private var busy = true
    private var parked = 0

    fun park(delta: Int) {
        synchronized(lock) {
            parked += delta
            busy = parked == 0
            lock.notifyAll()
        }
    }

    fun markFinished() {
        synchronized(lock) {
            busy = false
            lock.notifyAll()
        }
    }

    fun awaitIdle() {
        synchronized(lock) {
            while (busy) {
                lock.wait()
            }
        }
    }

    companion object {
        private val current = ThreadLocal<RustSync?>()

        fun parkCurrent(delta: Int) {
            current.get()?.park(delta)
        }

        inline fun <T> withThread(sync: RustSync, block: () -> T): T {
            val prev = current.get()
            current.set(sync)
            return try {
                block()
            } finally {
                current.set(prev)
                sync.markFinished()
            }
        }

        fun <T> runOnScope(
            scope: CoroutineScope,
            dispatcher: CoroutineDispatcher? = null,
            cancelled: () -> Boolean = { false },
            onCancel: () -> T,
            onError: ((Throwable) -> Unit)? = null,
            registerFuture: ((CompletableFuture<T>) -> Unit)? = null,
            registerJob: ((kotlinx.coroutines.Job) -> Unit)? = null,
            block: suspend () -> T,
        ): T {
            if (cancelled()) return onCancel()
            val sync = current.get()
            val result = CompletableFuture<T>()
            registerFuture?.invoke(result)
            val job = if (dispatcher != null) {
                scope.launch(dispatcher) {
                    try {
                        val value = block()
                        sync?.park(-1)
                        result.complete(value)
                        sync?.awaitIdle()
                    } catch (t: Throwable) {
                        sync?.park(-1)
                        result.completeExceptionally(t)
                        if (!cancelled() && t !is CancellationException) {
                            sync?.awaitIdle()
                        }
                    }
                }
            } else {
                scope.launch {
                    try {
                        val value = block()
                        sync?.park(-1)
                        result.complete(value)
                        sync?.awaitIdle()
                    } catch (t: Throwable) {
                        sync?.park(-1)
                        result.completeExceptionally(t)
                        if (!cancelled() && t !is CancellationException) {
                            sync?.awaitIdle()
                        }
                    }
                }
            }
            registerJob?.invoke(job)
            if (cancelled()) job.cancel()
            job.invokeOnCompletion { err ->
                if (err != null && !result.isDone) {
                    sync?.park(-1)
                    result.completeExceptionally(err)
                }
            }
            sync?.park(+1)
            return try {
                result.get()
            } catch (e: CancellationException) {
                onCancel()
            } catch (e: ExecutionException) {
                val cause = e.cause ?: e
                if (cause is CancellationException) {
                    onCancel()
                } else {
                    onError?.invoke(cause)
                    throw cause
                }
            } catch (e: InterruptedException) {
                onCancel()
            }
        }
    }
}

package com.prajanova.agent.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RustSyncTest {
    private val workerWorkMs = 2_000L

    private data class ScenarioResult(
        val followUpDelayMs: Long,
        val workerHadFinishedBeforeFollowUp: Boolean,
    )

    private fun runScenario(sync: RustSync): ScenarioResult {
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-single-dispatcher") }
        val dispatcher = executor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val callbackReturnedAt = AtomicLong(-1L)
        val followUpRanAt = AtomicLong(-1L)
        val workerFinished = AtomicBoolean(false)
        val workerHadFinishedBeforeFollowUp = AtomicBoolean(false)
        val followUpRan = CountDownLatch(1)
        val workerDone = CountDownLatch(1)
        val callbackResult = AtomicLong(-1L)

        val worker = Thread(
            {
                RustSync.withThread(sync) {
                    val value = RustSync.runOnScope(
                        scope = scope,
                        onCancel = { -1L },
                    ) {
                        // Queue another task on the same single-threaded dispatcher right as the
                        // callback returns; it can only run once the callback coroutine yields/exits.
                        scope.launch {
                            followUpRanAt.set(System.nanoTime())
                            workerHadFinishedBeforeFollowUp.set(workerFinished.get())
                            followUpRan.countDown()
                        }
                        callbackReturnedAt.set(System.nanoTime())
                        42L
                    }
                    callbackResult.set(value)
                    Thread.sleep(workerWorkMs)
                    workerFinished.set(true)
                }
                workerDone.countDown()
            },
            "fake-rust-worker",
        )
        worker.start()

        try {
            assertTrue("follow-up coroutine did not run", followUpRan.await(5, TimeUnit.SECONDS))
            assertTrue("worker thread did not finish", workerDone.await(5, TimeUnit.SECONDS))
            assertEquals(42L, callbackResult.get())
            val followUpDelayMs = TimeUnit.NANOSECONDS.toMillis(followUpRanAt.get() - callbackReturnedAt.get())
            return ScenarioResult(followUpDelayMs, workerHadFinishedBeforeFollowUp.get())
        } finally {
            scope.cancel()
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun defaultSyncDoesNotBlockDispatcherWhileWorkerKeepsRunning() {
        val result = runScenario(RustSync())
        assertTrue(
            "expected follow-up coroutine within 200 ms of callback return, got ${result.followUpDelayMs} ms",
            result.followUpDelayMs < 200L,
        )
    }

    @Test
    fun waitAfterCallbackHoldsDispatcherUntilWorkerFinishes() {
        val result = runScenario(RustSync(waitAfterCallback = true))
        assertTrue(
            "expected follow-up coroutine to wait until worker finished",
            result.workerHadFinishedBeforeFollowUp,
        )
    }
}

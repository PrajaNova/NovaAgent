package com.prajanova.agent.brain.llm

import java.util.Locale

/**
 * Times one generation for logcat (`adb logcat -s NovaTiming`): time to first chunk, total time and
 * decode speed. Chunks are what the runtime streams, roughly one token each; the rate is chunks/s after
 * the first. [start] runs when the model begins work on the prompt (after waiting for other generations).
 */
class GenTiming(
    private val clock: () -> Long,
    private val backend: String,
    private val promptTokens: Int,
) {
    private var startedAt = 0L
    private var firstAt = -1L
    private var lastAt = 0L
    private var chunks = 0
    private var chars = 0

    fun start() {
        startedAt = clock()
        lastAt = startedAt
    }

    fun onChunk(text: String) {
        lastAt = clock()
        if (firstAt < 0) firstAt = lastAt
        chunks++
        chars += text.length
    }

    fun summary(outcome: String): String {
        val end = clock()
        val ttft = if (firstAt < 0) "-" else "${(firstAt - startedAt) / NS_PER_MS}ms"
        val rate = if (chunks < 2 || lastAt <= firstAt) {
            "-"
        } else {
            String.format(Locale.US, "%.1fchunks/s", (chunks - 1) * NS_PER_S / (lastAt - firstAt))
        }
        return "gen backend=$backend promptTok~$promptTokens ttft=$ttft total=${(end - startedAt) / NS_PER_MS}ms " +
            "chunks=$chunks chars=$chars decode=$rate outcome=$outcome"
    }

    private companion object {
        const val NS_PER_MS = 1_000_000L
        const val NS_PER_S = 1_000_000_000.0
    }
}

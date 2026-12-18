package com.prajanova.agent.brain.llm

import com.prajanova.agent.brain.models.LlmModel
import java.io.File
import kotlin.math.ceil

/**
 * Refuses a model load when free memory is short, so Android doesn't kill the launcher with the model.
 * Need: the model's measured peak, else its pinned estimate, else file size × [DEFAULT_LOAD_FACTOR];
 * a load needs that plus [reserveBytes] free. Real [availBytes] is `ActivityManager.MemoryInfo.availMem`.
 */
class MemoryGate(
    private val availBytes: () -> Long,
    private val totalBytes: () -> Long,
    private val reserveBytes: Long = RESERVE_BYTES,
) {
    /** Estimates are for a 2,048-token window, so a bigger [contextTokens] adds to them; a measured peak already includes it. */
    fun need(model: LlmModel, fileBytes: Long, contextTokens: Int = ESTIMATE_CONTEXT, vision: Boolean = false): Long {
        val measured = if (vision) model.measuredVisionPeakBytes else model.measuredPeakBytes
        return measured ?: ((model.memoryBytes ?: (fileBytes * DEFAULT_LOAD_FACTOR).toLong()) +
            (contextTokens - ESTIMATE_CONTEXT).coerceAtLeast(0) * LlmOptions.BYTES_PER_CONTEXT_TOKEN)
    }

    /** Null when the load may go ahead. Blocking (file size): call off the main thread. */
    fun check(model: LlmModel, file: File, contextTokens: Int = ESTIMATE_CONTEXT, vision: Boolean = false): LlmError.NotEnoughMemory? {
        val wanted = need(model, file.length(), contextTokens, vision) + reserveBytes
        val free = availBytes()
        return if (free >= wanted) null else LlmError.NotEnoughMemory(model.name, wanted, free)
    }

    /** The phone has less RAM than the model's stated minimum. Total RAM is rounded up to the marketed GB (a 8 GB phone reports ~7.4). */
    fun belowMinRam(model: LlmModel): Boolean {
        val min = model.minTotalRamGb ?: return false
        return ceil(totalBytes() / 1_000_000_000.0) < min
    }

    /** For the pre-download warning: below the model's minimum RAM, or it would take more than half the phone's RAM. */
    fun likelyTooBig(model: LlmModel, sizeBytes: Long): Boolean =
        belowMinRam(model) || need(model, sizeBytes) > totalBytes() * 0.5

    companion object {
        // ponytail: a guess until plan Task 1 measures models on the phone; measured peaks replace it per model.
        const val DEFAULT_LOAD_FACTOR = 1.5
        const val ESTIMATE_CONTEXT = 2_048
        const val RESERVE_BYTES = 512L * 1024 * 1024
    }
}

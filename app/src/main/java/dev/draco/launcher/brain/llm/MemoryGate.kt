package dev.draco.launcher.brain.llm

import dev.draco.launcher.brain.models.LlmModel
import java.io.File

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
    fun need(model: LlmModel, fileBytes: Long): Long =
        model.measuredPeakBytes ?: model.memoryBytes ?: (fileBytes * DEFAULT_LOAD_FACTOR).toLong()

    /** Null when the load may go ahead. Blocking (file size): call off the main thread. */
    fun check(model: LlmModel, file: File): LlmError.NotEnoughMemory? {
        val wanted = need(model, file.length()) + reserveBytes
        val free = availBytes()
        return if (free >= wanted) null else LlmError.NotEnoughMemory(model.name, wanted, free)
    }

    /** For the pre-download warning: the model would take more than half the phone's RAM. */
    fun likelyTooBig(model: LlmModel, sizeBytes: Long): Boolean = need(model, sizeBytes) > totalBytes() * 0.5

    companion object {
        // ponytail: a guess until plan Task 1 measures models on the phone; measured peaks replace it per model.
        const val DEFAULT_LOAD_FACTOR = 1.5
        const val RESERVE_BYTES = 512L * 1024 * 1024
    }
}

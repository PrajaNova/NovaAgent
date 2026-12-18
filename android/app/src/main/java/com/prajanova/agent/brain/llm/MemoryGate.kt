package com.prajanova.agent.brain.llm

import com.prajanova.agent.brain.models.LlmModel
import java.io.File
import uniffi.nova_ffi.ModelMemorySpec as FfiModelMemorySpec
import uniffi.nova_ffi.belowMinRam as ffiBelowMinRam
import uniffi.nova_ffi.likelyTooBig as ffiLikelyTooBig
import uniffi.nova_ffi.memoryCheck as ffiMemoryCheck
import uniffi.nova_ffi.memoryNeed as ffiMemoryNeed

/**
 * Thin Kotlin adapter over `nova-brain::llm` memory-gate functions.
 * Refuses a model load when free memory is short, so Android doesn't kill the launcher with the model.
 */
class MemoryGate(
    private val availBytes: () -> Long,
    private val totalBytes: () -> Long,
    private val reserveBytes: Long = RESERVE_BYTES,
) {
    /** Estimates are for a 2,048-token window, so a bigger [contextTokens] adds to them; a measured peak already includes it. */
    fun need(model: LlmModel, fileBytes: Long, contextTokens: Int = ESTIMATE_CONTEXT, vision: Boolean = false): Long =
        ffiMemoryNeed(model.toFfiSpec(), fileBytes, contextTokens, vision)

    /** Null when the load may go ahead. Blocking (file size): call off the main thread. */
    fun check(model: LlmModel, file: File, contextTokens: Int = ESTIMATE_CONTEXT, vision: Boolean = false): LlmError.NotEnoughMemory? {
        val refusal = ffiMemoryCheck(model.toFfiSpec(), file.length(), contextTokens, vision, availBytes(), reserveBytes)
            ?: return null
        return LlmError.NotEnoughMemory(refusal.modelName, refusal.needBytes, refusal.freeBytes)
    }

    /** The phone has less RAM than the model's stated minimum. Total RAM is rounded up to the marketed GB (a 8 GB phone reports ~7.4). */
    fun belowMinRam(model: LlmModel): Boolean =
        ffiBelowMinRam(model.toFfiSpec(), totalBytes())

    /** For the pre-download warning: below the model's minimum RAM, or it would take more than half the phone's RAM. */
    fun likelyTooBig(model: LlmModel, sizeBytes: Long): Boolean =
        ffiLikelyTooBig(model.toFfiSpec(), sizeBytes, totalBytes())

    private fun LlmModel.toFfiSpec() = FfiModelMemorySpec(
        name = name,
        memoryBytes = memoryBytes,
        measuredPeakBytes = measuredPeakBytes,
        measuredVisionPeakBytes = measuredVisionPeakBytes,
        minTotalRamGb = minTotalRamGb,
    )

    companion object {
        // ponytail: a guess until plan Task 1 measures models on the phone; measured peaks replace it per model.
        const val DEFAULT_LOAD_FACTOR = 1.5
        const val ESTIMATE_CONTEXT = 2_048
        const val RESERVE_BYTES = 512L * 1024 * 1024
    }
}

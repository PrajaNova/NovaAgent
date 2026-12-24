package com.prajanova.agent.core

import java.io.File
import uniffi.nova_ffi.ModelMemorySpec as FfiModelMemorySpec
import uniffi.nova_ffi.belowMinRam as ffiBelowMinRam
import uniffi.nova_ffi.likelyTooBig as ffiLikelyTooBig
import uniffi.nova_ffi.maxDeltaNetParametersForRam as ffiMaxDeltaNetParametersForRam
import uniffi.nova_ffi.maxParametersForRam as ffiMaxParametersForRam
import uniffi.nova_ffi.maxRecommendedParametersForRam as ffiMaxRecommendedParametersForRam
import uniffi.nova_ffi.memoryCheck as ffiMemoryCheck
import uniffi.nova_ffi.memoryNeed as ffiMemoryNeed
import uniffi.nova_ffi.recommendedFile as ffiRecommendedFile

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

    /** Largest parameter count a Q4-class model can have on a device with [totalRamBytes] (0 if unknown/too small). */
    fun maxParametersForRam(totalRamBytes: Long = totalBytes()): Long =
        ffiMaxParametersForRam(totalRamBytes)

    /** Largest parameter count whose Q4_0 estimate fits the recommendation budget (total RAM / 4). */
    fun maxRecommendedParametersForRam(totalRamBytes: Long = totalBytes()): Long =
        ffiMaxRecommendedParametersForRam(totalRamBytes)

    /** Largest parameter count for a delta-net model running on the CPU on a device with [totalRamBytes]. */
    fun maxDeltaNetParametersForRam(totalRamBytes: Long = totalBytes()): Long =
        ffiMaxDeltaNetParametersForRam(totalRamBytes)

    /** Returns the recommended GGUF file name for this phone, or null if the model is not recommended. */
    fun recommendedFile(
        architecture: String?,
        parameterCount: Long?,
        files: List<String>,
        totalRamBytes: Long = totalBytes(),
        deltaNetCpuOnly: Boolean = true,
    ): String? = ffiRecommendedFile(
        totalRamBytes = totalRamBytes,
        deltaNetCpuOnly = deltaNetCpuOnly,
        architecture = architecture,
        parameterCount = parameterCount,
        fileNames = files,
    )

    /** Memory a model may use right now: what is available less the reserve the gate keeps. */
    fun freeBytes(): Long = (availBytes() - reserveBytes).coerceAtLeast(0L)

    /** True when [model] at [contextTokens] fits in currently available memory and meets minimum RAM. */
    fun fits(model: LlmModel, contextTokens: Int, sizeBytes: Long = model.sizeBytes ?: 0L): Boolean {
        if (belowMinRam(model)) return false
        val hasSize = model.measuredPeakBytes != null || model.memoryBytes != null || sizeBytes > 0L
        if (!hasSize) return true
        return availBytes() >= need(model, sizeBytes, contextTokens) + reserveBytes
    }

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

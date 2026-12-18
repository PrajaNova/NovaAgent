package com.prajanova.agent.brain.models

import kotlinx.serialization.Serializable

/**
 * A `.litertlm` phone-brain model. [sha256] is set only for built-ins; [sizeBytes] once the server reports it.
 * Memory need (see `MemoryGate`): [measuredPeakBytes] (app PSS after a first reply on this phone), else the
 * pinned estimate [memoryBytes], else file size × a default factor.
 */
@Serializable
data class LlmModel(
    val id: String,
    val name: String,
    val url: String,
    val sha256: String? = null,
    val sizeBytes: Long? = null,
    val builtIn: Boolean = false,
    val memoryBytes: Long? = null,
    val measuredPeakBytes: Long? = null,
    val measuredVisionPeakBytes: Long? = null,
    /** Phone RAM (marketed GB) below which the model is unlikely to fit; null when unknown. */
    val minTotalRamGb: Int? = null,
    /** The longest context the model file takes; null when unknown (LiteRT-LM reports 4,096 even for files that run at 32k). */
    val maxContextTokens: Int? = null,
)

/** Folder under `files/voice/`. Qwen keeps the folder existing installs already have. */
val LlmModel.folder: String
    get() = llmFolder(id)

internal fun llmFolder(id: String): String = if (id == BuiltInModels.QWEN.id) "llm_qwen3_1_7b" else "llm_$id"

object BuiltInModels {
    val QWEN = LlmModel(
        id = "qwen3_1_7b",
        name = "Qwen3 1.7B",
        url = "https://huggingface.co/litert-community/Qwen3-1.7B/resolve/" +
            "3e71fdc616e563401dead2e0992fbf39c79390f6/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm",
        sha256 = "2a72330b504a6596d53a2c00923c57173b10f1b83e6a541213ffec08d1fc5de8",
        sizeBytes = 977_184_032L,
        builtIn = true,
        minTotalRamGb = 6,
        maxContextTokens = 4_096,
        memoryBytes = 3_300_000_000L, // ~3.0 GB PSS measured on the S22 Ultra, plus margin

    )

    val GEMMA_E2B = LlmModel(
        id = "gemma4_e2b",
        name = "Gemma 4 E2B",
        url = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/" +
            "ee5aff3ceb300961612fa38b314dd4ff8dfabea0/gemma-4-E2B-it.litertlm",
        sha256 = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415",
        sizeBytes = 2_481_831_936L,
        builtIn = true,
        minTotalRamGb = 8,
        memoryBytes = 4_300_000_000L, // 4.0 GB PSS measured on the S22 Ultra with vision loaded, plus margin
    )

    val all: List<LlmModel> = listOf(GEMMA_E2B, QWEN)
    val DEFAULT = GEMMA_E2B
}

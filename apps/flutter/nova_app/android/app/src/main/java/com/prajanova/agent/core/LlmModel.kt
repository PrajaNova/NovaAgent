package com.prajanova.agent.core

import kotlinx.serialization.Serializable

/**
 * A `.gguf` phone-brain model. [sha256] is set only for built-ins; [sizeBytes] once the server reports it.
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
    /** The longest context the model file takes; null when unknown. */
    val maxContextTokens: Int? = null,
    val summary: String? = null,
    val vision: Boolean = false,
    val tools: Boolean = false,
    val architecture: String? = null,
    val parameterCount: Long? = null,
)

/** Folder under `files/voice/`. */
val LlmModel.folder: String
    get() = llmFolder(id)

internal fun llmFolder(id: String): String = "llm_$id"

object BuiltInModels {
    /** The default (owner, 2026-12-23). Runs on the CPU unless the user picks the GPU in Model settings. */
    val LFM3_1_7B = LlmModel(
        id = "lfm3_1_7b",
        name = "LFM3 1.7B",
        url = "https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/" +
            "cd0c74c575b5c416f3011b5b4c298077f26ca8c2/LFM3-1.7B-QAD-Q4_0.gguf",
        sha256 = "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452",
        sizeBytes = 1_049_615_680L,
        builtIn = true,
        minTotalRamGb = 6,
        maxContextTokens = 4_096,
        memoryBytes = 2_000_000_000L, // estimate (file 1.05 GB + KV cache); not measured on the S22 yet
        summary = "Fast everyday chat and local tool calling.",
        vision = false,
        tools = true,
    )

    /** The old default: ~19 tok/s decode on the S22 CPU. On the S22 GPU it is correct but slow (~1 tok/s: one op runs on the CPU). */
    val QWEN35_2B = LlmModel(
        id = "qwen3_5_2b",
        name = "Qwen3.5 2B",
        url = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/" +
            "f6d5376be1edb4d416d56da11e5397a961aca8ae/Qwen3.5-2B-Q4_0.gguf",
        sha256 = "cd70221bebaee0503e0f6717e174250cd7825aa88438b3aabec9ad55731d9bb1",
        sizeBytes = 1_214_873_856L,
        builtIn = true,
        minTotalRamGb = 6,
        maxContextTokens = 4_096,
        memoryBytes = 2_600_000_000L, // ~2.26 GB PSS measured after a tool turn on the S22 Ultra (4,096 context), plus margin
        summary = "Fast everyday chat and local tool calling.",
        vision = false,
        tools = true,
        architecture = "qwen35",
        parameterCount = 2_160_000_000L,
    )

    val QWEN35_4B = LlmModel(
        id = "qwen3_5_4b",
        name = "Qwen3.5 4B",
        url = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/" +
            "e87f176479d0855a907a41277aca2f8ee7a09523/Qwen3.5-4B-Q4_0.gguf",
        sha256 = "298fcb5fe7a77ccc79745ae24751560c5ac56874caff4bb39b1f2055bd72b8bb",
        sizeBytes = 2_583_221_408L,
        builtIn = true,
        minTotalRamGb = 8,
        maxContextTokens = 4_096,
        memoryBytes = 3_900_000_000L, // ~3.5 GB measured at 4,096 context on the S22 Ultra, plus margin
        summary = "Balanced everyday chat and local tool calling.",
        vision = false,
        tools = true,
        architecture = "qwen35",
        parameterCount = 4_590_000_000L,
    )

    val all: List<LlmModel> = listOf(LFM3_1_7B, QWEN35_2B, QWEN35_4B)
    val DEFAULT = LFM3_1_7B
}

/** A curated `.gguf` entry shown in the Models → Marketplace tab. */
data class MarketplaceEntry(
    val model: LlmModel,
    val summary: String,
)

/** Curated Hugging Face `.gguf` models available to add with one tap. */
object ModelMarketplace {
    val all: List<MarketplaceEntry> = emptyList()
}

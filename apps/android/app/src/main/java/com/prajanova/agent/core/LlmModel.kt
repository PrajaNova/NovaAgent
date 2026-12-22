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
)

/** Folder under `files/voice/`. */
val LlmModel.folder: String
    get() = llmFolder(id)

internal fun llmFolder(id: String): String = "llm_$id"

object BuiltInModels {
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
    )

    val all: List<LlmModel> = listOf(QWEN35_4B)
    val DEFAULT = QWEN35_4B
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

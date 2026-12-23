package com.prajanova.agent.core

import kotlinx.serialization.Serializable

/** An extra file a model needs next to it, pinned by SHA-256 (the vision/audio projector). */
@Serializable
data class ModelFile(val url: String, val sha256: String, val sizeBytes: Long)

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
    /** The projector that lets the model hear, see and speak; saved as `mmproj.gguf` in the model's folder. */
    val projector: ModelFile? = null,
    /** Hears and speaks itself through its projector (LFM3-Omni); a vision-only projector doesn't. */
    val nativeVoice: Boolean = false,
)

/** Bytes to download: the model plus its projector; null while the model's size is unknown. */
/** The model hears and speaks itself ([LlmModel.nativeVoice]); otherwise voice uses the voice pack. */
val LlmModel.hearsAndSpeaks: Boolean get() = nativeVoice

val LlmModel.downloadBytes: Long?
    get() = sizeBytes?.let { it + (projector?.sizeBytes ?: 0L) }

/** Folder under `files/voice/`. */
val LlmModel.folder: String
    get() = llmFolder(id)

internal fun llmFolder(id: String): String = "llm_$id"

object BuiltInModels {
    /**
     * The default (owner, 2026-12-24): one model hears, thinks, sees and speaks through its projector.
     * Runs on the CPU on the S22 (2.9 GB peak with the projector, measured with llama.cpp tools).
     */
    val LFM3_OMNI_2B = LlmModel(
        id = "lfm3_omni_2b",
        name = "LFM3 Omni 2B",
        url = "https://huggingface.co/LiquidAI/LFM3-Omni-2B-GGUF/resolve/" +
            "d508b88f08a5b4286f2d2805a6a8d69a0ff44c72/LFM3-Omni-2B-Q4_0.gguf",
        sha256 = "6d2273a383b92dd7c5db0eb4c8dfeae13e805b485a6621c4b391ae179c2b5f28",
        sizeBytes = 1_049_617_920L,
        builtIn = true,
        minTotalRamGb = 6,
        maxContextTokens = 4_096,
        memoryBytes = 3_200_000_000L, // ~2.92 GB peak measured on the S22 Ultra (model + projector), plus margin
        summary = "Listens, talks, reads pictures and calls tools, all on the phone.",
        vision = true,
        tools = true,
        nativeVoice = true,
        projector = ModelFile(
            url = "https://huggingface.co/LiquidAI/LFM3-Omni-2B-GGUF/resolve/" +
                "d508b88f08a5b4286f2d2805a6a8d69a0ff44c72/mmproj-LFM3-Omni-2B-Q8_0.gguf",
            sha256 = "8a25f9d1931244429de404fccacfb7fb933970a36aa5688d2f5069f29c6b27b1",
            sizeBytes = 506_842_528L,
        ),
    )

    /** The 2026-12-23 default, now a text-only option. Not a delta-net model, so the backend rule in `runtime-llamacpp` leaves it on the GPU. */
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

    /** The old default: on the S22 it runs on the CPU (Qwen3.5 can't use the GPU there) at ~19 tok/s decode. */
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

    val all: List<LlmModel> = listOf(LFM3_OMNI_2B, LFM3_1_7B, QWEN35_2B, QWEN35_4B)

    /** Needs the least memory: a memory refusal on any other model offers it (`TurnAction.USE_DEFAULT_MODEL`). */
    val LIGHTEST: LlmModel = LFM3_1_7B
    val DEFAULT = LFM3_OMNI_2B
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

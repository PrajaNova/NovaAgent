package com.prajanova.agent.core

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
    val summary: String? = null,
    val vision: Boolean = false,
    val tools: Boolean = false,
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
        summary = "Compact model for fast everyday chat and tool calling.",
        tools = true,
    )

    val GEMMA_E2B = LlmModel(
        id = "gemma4_e2b",
        name = "Gemma 4 E2B",
        url = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/" +
            "c6a1202a829ddd234650c1adaebfa7215c935c8b/gemma-4-E2B-it-gpu.litertlm",
        // Google's GPU build: on the S22 it used 0.4 GB less memory and wrote ~20% faster than gemma-4-E2B-it.litertlm.
        sha256 = "3128b3d7ac7f261fce24d69fb25f1c6138be9abda54f54d6693c759564121396",
        sizeBytes = 2_386_877_044L,
        builtIn = true,
        minTotalRamGb = 8,
        memoryBytes = 4_300_000_000L, // 4.0 GB PSS measured on the S22 Ultra with vision loaded, plus margin
        summary = "Fast everyday chat, image understanding, and local tool calling.",
        vision = true,
        tools = true,
    )

    val all: List<LlmModel> = listOf(GEMMA_E2B, QWEN)
    val DEFAULT = GEMMA_E2B
}

/** A curated `.litertlm` entry shown in the Models → Marketplace tab. */
data class MarketplaceEntry(
    val model: LlmModel,
    val summary: String,
)

/** Curated Hugging Face `litert-community` `.litertlm` models available to add with one tap. */
object ModelMarketplace {
    val all: List<MarketplaceEntry> = listOf(
        MarketplaceEntry(
            model = LlmModel(
                id = "qwen3_5_0_8b",
                name = "Qwen3.5 0.8B",
                url = "https://huggingface.co/litert-community/Qwen3.5-0.8B/resolve/" +
                    "3c9bcc8abb15bb26e89ed2b046b9cc800a606760/Qwen3.5-0.8B_mixed48_h1024.litertlm",
                sha256 = "61c65dbcaa86461184df1b60a82941c5d3e65fb535411d1b2192ccf222e98b35",
                sizeBytes = 486_539_264L,
                minTotalRamGb = 4,
                maxContextTokens = 4_096,
                tools = true,
            ),
            summary = "Ultra-lightweight Qwen3.5 for fast replies on low-RAM phones.",
        ),
        MarketplaceEntry(
            model = LlmModel(
                id = "qwen3_5_2b",
                name = "Qwen3.5 2B",
                url = "https://huggingface.co/litert-community/Qwen3.5-2B/resolve/" +
                    "35ec147741659e16b156be7b46c35b2a624cb80a/Qwen3.5-2B_int8_gpu_composite_v0200.litertlm",
                sha256 = "3310d2c2694c7a452e07100802d0e47bd19586be597ad2c3ff8af2cfcce17de7",
                sizeBytes = 2_042_986_496L,
                minTotalRamGb = 8,
                maxContextTokens = 4_096,
                tools = true,
            ),
            summary = "GPU-accelerated Qwen3.5 2B for balanced everyday chats.",
        ),
        MarketplaceEntry(
            model = LlmModel(
                id = "qwen3_5_4b",
                name = "Qwen3.5 4B",
                url = "https://huggingface.co/litert-community/Qwen3.5-4B/resolve/" +
                    "fbb2224ddec0ae5e4c834547c2e2fc326736477a/Qwen3.5-4B_mixed_int4_gpu_composite_v0200.litertlm",
                sha256 = "50bdbc9196d24b427e8b36175bec357dcb5200986f331f5ecd77ded009c187ef",
                sizeBytes = 2_698_231_808L,
                minTotalRamGb = 8,
                maxContextTokens = 4_096,
                tools = true,
            ),
            summary = "Higher-capacity Qwen3.5 4B quantized for on-device GPU inference.",
        ),
        MarketplaceEntry(
            model = LlmModel(
                id = "smollm3_3b",
                name = "SmolLM3 3B",
                url = "https://huggingface.co/litert-community/SmolLM3-3B/resolve/" +
                    "31b930cf81cb1dbb99154d225989706d6468a26e/SmolLM3-3B_q4_block32_ekv4096.litertlm",
                sha256 = "7ff3bf595a29cc8784d0cb6f68325922e70c2e5f3ac2e0050eb6a0bd5290468c",
                sizeBytes = 2_004_664_320L,
                minTotalRamGb = 6,
                maxContextTokens = 4_096,
                tools = true,
            ),
            summary = "Hugging Face SmolLM3 3B compact instruction model.",
        ),
        MarketplaceEntry(
            model = LlmModel(
                id = "ministral3_3b",
                name = "Ministral 3 3B",
                url = "https://huggingface.co/litert-community/Ministral-3-3B-Instruct-2512/resolve/" +
                    "32e7883df33998e60fa31f6ea8bc6ca7da0c4891/Ministral-3-3B-Instruct-2512_q4_block32_ekv4096.litertlm",
                sha256 = "2e01bdbef438c1a57da21cfc9c040b271b563c0f77b8b7d1907a6154f962d0f1",
                sizeBytes = 2_342_895_616L,
                minTotalRamGb = 8,
                maxContextTokens = 4_096,
                tools = true,
            ),
            summary = "Mistral AI Ministral 3 3B Instruct for edge devices.",
        ),
        MarketplaceEntry(
            model = LlmModel(
                id = "phi4_mini",
                name = "Phi-4 Mini",
                url = "https://huggingface.co/litert-community/Phi-4-mini-instruct/resolve/" +
                    "56afc01737f19f1b3fc9713be1f9cc859e4684b6/Phi-4-mini-instruct_multi-prefill-seq_q8_ekv4096.litertlm",
                sha256 = "7764d4deb53800578307be33039476b38a6c370fff71bedb3c0552563e23ab02",
                sizeBytes = 3_910_090_752L,
                minTotalRamGb = 12,
                maxContextTokens = 4_096,
                tools = true,
            ),
            summary = "Microsoft Phi-4 Mini Instruct (3.8B) for reasoning and chat.",
        ),
    )
}

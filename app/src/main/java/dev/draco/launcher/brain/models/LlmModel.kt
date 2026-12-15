package dev.draco.launcher.brain.models

import kotlinx.serialization.Serializable

/** How tools, tool calls and thinking markup are written for a model family. */
enum class PromptStyle {
    QWEN,
    GEMMA,
    ;

    companion object {
        /** Gemma-style when the link or name mentions "gemma", else Qwen-style. */
        fun guess(text: String): PromptStyle = if (text.contains("gemma", ignoreCase = true)) GEMMA else QWEN
    }
}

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
    val style: PromptStyle,
    val sha256: String? = null,
    val sizeBytes: Long? = null,
    val builtIn: Boolean = false,
    val memoryBytes: Long? = null,
    val measuredPeakBytes: Long? = null,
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
        style = PromptStyle.QWEN,
        sha256 = "2a72330b504a6596d53a2c00923c57173b10f1b83e6a541213ffec08d1fc5de8",
        sizeBytes = 977_184_032L,
        builtIn = true,
        memoryBytes = 3_300_000_000L, // ~3.0 GB PSS measured on the S22 Ultra, plus margin

    )

    val all: List<LlmModel> = listOf(QWEN)
}

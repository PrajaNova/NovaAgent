package dev.draco.launcher.voice.models

/**
 * Identifiers for on-device models managed by [ModelManager]: the voice models plus the phone brain LLM.
 * (The "Voice" name predates the LLM; the catalog and manager are model-agnostic.)
 */
enum class VoiceModelId {
    VAD,
    ASR_WHISPER_BASE,
    ASR_WHISPER_SMALL,
    TTS_KOKORO_EN,

    /** Phone brain: Qwen3 1.7B for LiteRT-LM (single `.litertlm` file). */
    LLM_QWEN3_1_7B,
}

/**
 * Static metadata and integrity pin for a downloadable model. [archive] = false means the download is the
 * model file itself, installed as `<dir>/<fileName>`.
 */
data class VoiceModelSpec(
    val id: VoiceModelId,
    val url: String,
    val sha256: String,
    val archive: Boolean,
    val keep: List<Regex>,
    val approxBytes: Long,
    val license: String,
) {
    /** Name of the installed file for a single-file ([archive] = false) model: the URL's last path segment. */
    val fileName: String
        get() = url.substringBefore('?').substringAfterLast('/').ifEmpty { "model.bin" }
}

/**
 * Pinned catalog: voice models hosted under k2-fsa/sherpa-onnx releases, and the phone brain LLM from
 * litert-community on Hugging Face (URL pinned to a repo commit; SHA-256 verified after download).
 */
object VoiceModels {
    val defaults: Set<VoiceModelId> = setOf(
        VoiceModelId.VAD,
        VoiceModelId.ASR_WHISPER_BASE,
        VoiceModelId.TTS_KOKORO_EN,
    )

    val all: List<VoiceModelSpec> = listOf(
        VoiceModelSpec(
            id = VoiceModelId.VAD,
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.int8.onnx",
            sha256 = "c36d490aff5ab924ca6c7aeec4d8f6bd3d22db6fa17611b9c5b17eae58ac3a20",
            archive = false,
            keep = listOf(Regex("""silero_vad\.int8\.onnx$""")),
            approxBytes = 212_860L,
            license = "MIT",
        ),
        VoiceModelSpec(
            id = VoiceModelId.ASR_WHISPER_BASE,
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-base.tar.bz2",
            sha256 = "911b2083efd7c0dca2ac3b358b75222660dc09fb716d64fbfc417ba6c99ff3de",
            archive = true,
            keep = listOf(
                Regex("""(?:^|/)base-(?:encoder|decoder)\.int8\.onnx$"""),
                Regex("""(?:^|/)base-tokens\.txt$"""),
            ),
            approxBytes = 207_557_382L,
            license = "MIT",
        ),
        VoiceModelSpec(
            id = VoiceModelId.ASR_WHISPER_SMALL,
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-small.tar.bz2",
            sha256 = "486a46afbb7ba798507190ffe02fea2dd726049af212e774537efac6afb210a6",
            archive = true,
            keep = listOf(
                Regex("""(?:^|/)small-(?:encoder|decoder)\.int8\.onnx$"""),
                Regex("""(?:^|/)small-tokens\.txt$"""),
            ),
            approxBytes = 639_387_718L,
            license = "MIT",
        ),
        VoiceModelSpec(
            id = VoiceModelId.TTS_KOKORO_EN,
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-multi-lang-v1_0.tar.bz2",
            sha256 = "72c347230107ef8a31098ec4d468a605244beef5f1ed00db97efa13518800653",
            archive = true,
            keep = listOf(
                Regex("""(?:^|/)model\.int8\.onnx$"""),
                Regex("""(?:^|/)voices\.bin$"""),
                Regex("""(?:^|/)tokens\.txt$"""),
                Regex("""(?:^|/)lexicon.*\.txt$"""),
            ),
            approxBytes = 132_353_410L,
            license = "Apache-2.0",
        ),
        VoiceModelSpec(
            id = VoiceModelId.LLM_QWEN3_1_7B,
            url = "https://huggingface.co/litert-community/Qwen3-1.7B/resolve/" +
                "3e71fdc616e563401dead2e0992fbf39c79390f6/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm",
            sha256 = "2a72330b504a6596d53a2c00923c57173b10f1b83e6a541213ffec08d1fc5de8",
            archive = false,
            keep = listOf(Regex("""\.litertlm$""")),
            approxBytes = 977_184_032L,
            license = "Apache-2.0",
        ),
    )

    /** Settings → Voice rows: everything but the phone brain LLM, which has its own section. */
    val voice: List<VoiceModelSpec> = all.filter { it.id != VoiceModelId.LLM_QWEN3_1_7B }

    val byId: Map<VoiceModelId, VoiceModelSpec> = all.associateBy { it.id }

    operator fun get(id: VoiceModelId): VoiceModelSpec = byId.getValue(id)
}

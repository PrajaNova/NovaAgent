package com.prajanova.agent.voice.models


/** Identifiers for the on-device voice models managed by [ModelManager]. */
enum class VoiceModelId {
    VAD,
    ASR_WHISPER_BASE,
    ASR_WHISPER_SMALL,
    TTS_POCKET_EN,
    /** Not a voice model: finds the right part of a long attached file (Settings → Phone brain). */
    DOC_SEARCH,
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

/** Pinned catalog: voice models from k2-fsa/sherpa-onnx releases and Hugging Face (SHA-256 verified after download). */
object VoiceModels {
    val defaults: Set<VoiceModelId> = setOf(
        VoiceModelId.VAD,
        VoiceModelId.ASR_WHISPER_BASE,
        VoiceModelId.TTS_POCKET_EN,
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
            id = VoiceModelId.TTS_POCKET_EN,
            url = "https://huggingface.co/litert-community/pocket-tts/resolve/03f949ec418ccd4d153008f7ef9c58c754cc0616/pocket_tts_en_int8.litertlm",
            sha256 = "465e0083cd61188772aed76160b07af0dcf59057497d7659f43f3f2b13a174a1",
            archive = false,
            keep = listOf(Regex("""pocket_tts_en_int8\.litertlm$""")),
            approxBytes = 162_766_856L,
            license = "CC-BY-4.0",
        ),
        VoiceModelSpec(
            id = VoiceModelId.DOC_SEARCH,
            url = "https://huggingface.co/litert-community/embeddinggemma-2-text-270m-litert-lm/resolve/9be6e8b90982095dc05c2bd162e4b954ee4dbac7/embeddinggemma-2-text-270m.litertlm",
            sha256 = "2d079ee2f6f066b1f368e8d7c819f55214eaef1d0513b312321901f30ab286fb",
            archive = false,
            keep = listOf(Regex("""embeddinggemma-2-text-270m\.litertlm$""")),
            approxBytes = 164_626_432L,
            license = "Apache-2.0",
        ),
    )

    val byId: Map<VoiceModelId, VoiceModelSpec> = all.associateBy { it.id }

    operator fun get(id: VoiceModelId): VoiceModelSpec = byId.getValue(id)
}

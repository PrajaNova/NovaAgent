package com.prajanova.agent.voice.models


/** Identifiers for the on-device voice models managed by [ModelManager]. */
enum class VoiceModelId {
    VAD,
    KWS_EN,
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
    /**
     * NovaAgent's voice pack: Silero VAD, which finds where speech starts and ends. LFM3-Omni does the
     * listening and speaking itself (2026-12-24).
     */
    val pack: Set<VoiceModelId> = setOf(VoiceModelId.VAD)

    val defaults: Set<VoiceModelId> = pack

    /** Legacy directory names under `filesDir/voice/` from older releases, deleted on startup. */
    val legacyDirs: Set<String> = setOf(
        "asr_whisper_base",
        "asr_whisper_small",
        "tts_pocket_en",
        "asr_moonshine_base_en",
        "tts_supertonic_en",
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
            id = VoiceModelId.KWS_EN,
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2",
            sha256 = "f170013b4716e41b62b9bfd809687c207cef798ef9bc6534d524e17af9b6561a",
            archive = true,
            keep = listOf(
                Regex("""(?:^|/)encoder-epoch-12-avg-2-chunk-16-left-64\.int8\.onnx$"""),
                Regex("""(?:^|/)decoder-epoch-12-avg-2-chunk-16-left-64\.int8\.onnx$"""),
                Regex("""(?:^|/)joiner-epoch-12-avg-2-chunk-16-left-64\.int8\.onnx$"""),
                Regex("""(?:^|/)tokens\.txt$"""),
            ),
            approxBytes = 17_626_723L,
            license = "Apache-2.0",
        ),
    )

    val byId: Map<VoiceModelId, VoiceModelSpec> = all.associateBy { it.id }

    operator fun get(id: VoiceModelId): VoiceModelSpec = byId.getValue(id)
}

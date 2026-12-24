package com.prajanova.agent.voice.models


/** Identifiers for the on-device voice models managed by [ModelManager]. */
enum class VoiceModelId {
    VAD,
    ASR_MOONSHINE_BASE_EN,
    TTS_SUPERTONIC_EN,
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
     * Needed by every voice engine: Silero VAD, which finds where speech starts and ends. A model with its
     * own voice (LFM3-Omni) listens and speaks itself.
     */
    val pack: Set<VoiceModelId> = setOf(VoiceModelId.VAD)

    /** The voice pack engine, for models without their own voice or when chosen: Moonshine listens, Supertonic speaks. */
    val speechPack: Set<VoiceModelId> = setOf(VoiceModelId.ASR_MOONSHINE_BASE_EN, VoiceModelId.TTS_SUPERTONIC_EN)

    val defaults: Set<VoiceModelId> = pack

    /** Legacy directory names under `filesDir/voice/` from older releases, deleted on startup. */
    val legacyDirs: Set<String> = setOf(
        "asr_whisper_base",
        "asr_whisper_small",
        "tts_pocket_en",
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
            id = VoiceModelId.ASR_MOONSHINE_BASE_EN,
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-moonshine-base-en-quantized-2026-02-27.tar.bz2",
            sha256 = "43232c1d13013d37317163baec3135bd771a186a4356f28c889bab453bb0e891",
            archive = true,
            keep = listOf(
                Regex("""(?:^|/)encoder_model\.ort$"""),
                Regex("""(?:^|/)decoder_model_merged\.ort$"""),
                Regex("""(?:^|/)tokens\.txt$"""),
            ),
            approxBytes = 111_266_225L,
            license = "MIT",
        ),
        VoiceModelSpec(
            id = VoiceModelId.TTS_SUPERTONIC_EN,
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2",
            sha256 = "82fa96f91c4ef8abaae3a14a3f4153facf88bed821d1f7331cec2700f432c427",
            archive = true,
            keep = listOf(
                Regex("""(?:^|/)(?:duration_predictor|text_encoder|vector_estimator|vocoder)\.int8\.onnx$"""),
                Regex("""(?:^|/)tts\.json$"""),
                Regex("""(?:^|/)unicode_indexer\.bin$"""),
                Regex("""(?:^|/)voice\.bin$"""),
            ),
            approxBytes = 128_774_318L,
            license = "OpenRAIL-M",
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

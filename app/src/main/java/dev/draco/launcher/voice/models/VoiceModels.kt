package dev.draco.launcher.voice.models

/** Identifiers for on-device voice models managed by [ModelManager]. */
enum class VoiceModelId {
    VAD,
    ASR_WHISPER_BASE,
    ASR_WHISPER_SMALL,
    TTS_KOKORO_EN,
    TTS_PIPER_EN_LIGHT,
    TTS_PIPER_HI,
}

/** Static metadata and integrity pin for a downloadable voice model. */
data class VoiceModelSpec(
    val id: VoiceModelId,
    val url: String,
    val sha256: String,
    val archive: Boolean,
    val keep: List<Regex>,
    val approxBytes: Long,
    val license: String,
)

/** Pinned catalog of voice models hosted under k2-fsa/sherpa-onnx releases. */
object VoiceModels {
    val defaults: Set<VoiceModelId> = setOf(
        VoiceModelId.VAD,
        VoiceModelId.ASR_WHISPER_BASE,
        VoiceModelId.TTS_KOKORO_EN,
        VoiceModelId.TTS_PIPER_HI,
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
                Regex("""(?:^|/)espeak-ng-data/.+"""),
            ),
            approxBytes = 132_353_410L,
            license = "Apache-2.0",
        ),
        VoiceModelSpec(
            id = VoiceModelId.TTS_PIPER_EN_LIGHT,
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-en_US-ljspeech-medium-int8.tar.bz2",
            sha256 = "24dc3bd77dd48c291e52c297878d3437c9492f245d823d7f6a06c4bbb67f4b6b",
            archive = true,
            keep = listOf(
                Regex("""(?:^|/)[^/]+\.onnx$"""),
                Regex("""(?:^|/)tokens\.txt$"""),
                Regex("""(?:^|/)espeak-ng-data/.+"""),
            ),
            approxBytes = 21_090_429L,
            license = "Public Domain (Piper MIT)",
        ),
        VoiceModelSpec(
            id = VoiceModelId.TTS_PIPER_HI,
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-hi_IN-pratham-medium-int8.tar.bz2",
            sha256 = "20f568c56207c13b9a0d9478aec8b7d1449122e618aeebc7211f6abc942b58b7",
            archive = true,
            keep = listOf(
                Regex("""(?:^|/)[^/]+\.onnx$"""),
                Regex("""(?:^|/)tokens\.txt$"""),
                Regex("""(?:^|/)espeak-ng-data/.+"""),
            ),
            approxBytes = 20_987_965L,
            license = "CC BY-NC-SA 4.0",
        ),
    )

    val byId: Map<VoiceModelId, VoiceModelSpec> = all.associateBy { it.id }

    operator fun get(id: VoiceModelId): VoiceModelSpec = byId.getValue(id)
}

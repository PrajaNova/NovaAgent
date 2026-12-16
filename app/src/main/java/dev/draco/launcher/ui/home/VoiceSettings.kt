package dev.draco.launcher.ui.home

import dev.draco.launcher.voice.models.ModelState
import dev.draco.launcher.voice.models.VoiceModelActions
import dev.draco.launcher.voice.models.VoiceModelId
import dev.draco.launcher.voice.models.VoiceModelSpec
import dev.draco.launcher.voice.models.VoiceModels
import dev.draco.launcher.voice.ListenSensitivity
import dev.draco.launcher.voice.VoicePacing
import java.util.Locale

enum class ModelAction { DOWNLOAD, CANCEL, DELETE, RETRY, NONE }

/** Display label for a pacing preset shown in Settings → Voice. */
fun pacingLabel(p: VoicePacing): String = when (p) {
    VoicePacing.TIGHT -> "Tight"
    VoicePacing.NATURAL -> "Natural"
    VoicePacing.RELAXED -> "Relaxed"
}

/** Display label for a listening-sensitivity preset shown in Settings → Voice. */
fun sensitivityLabel(s: ListenSensitivity): String = when (s) {
    ListenSensitivity.QUICK -> "Quick"
    ListenSensitivity.NORMAL -> "Normal"
    ListenSensitivity.PATIENT -> "Patient"
}

data class VoiceModelRow(
    val id: VoiceModelId,
    val title: String,
    val subtitle: String,
    val sizeLabel: String,
    val isDefault: Boolean,
    val state: ModelState,
)

data class KokoroVoice(
    val id: Int,
    val code: String,
    val label: String,
    val accent: String,
)

data class VoiceLicenseItem(
    val name: String,
    val license: String,
    val detail: String,
)

/** Kokoro v1.0 English speaker IDs (0–27 in voices.bin). */
object KokoroVoices {
    val english: List<KokoroVoice> = listOf(
        KokoroVoice(0, "af_alloy", "Alloy", "US F"),
        KokoroVoice(1, "af_aoede", "Aoede", "US F"),
        KokoroVoice(2, "af_bella", "Bella", "US F"),
        KokoroVoice(3, "af_heart", "Heart", "US F"),
        KokoroVoice(4, "af_jessica", "Jessica", "US F"),
        KokoroVoice(5, "af_kore", "Kore", "US F"),
        KokoroVoice(6, "af_nicole", "Nicole", "US F"),
        KokoroVoice(7, "af_nova", "Nova", "US F"),
        KokoroVoice(8, "af_river", "River", "US F"),
        KokoroVoice(9, "af_sarah", "Sarah", "US F"),
        KokoroVoice(10, "af_sky", "Sky", "US F"),
        KokoroVoice(11, "am_adam", "Adam", "US M"),
        KokoroVoice(12, "am_echo", "Echo", "US M"),
        KokoroVoice(13, "am_eric", "Eric", "US M"),
        KokoroVoice(14, "am_fenrir", "Fenrir", "US M"),
        KokoroVoice(15, "am_liam", "Liam", "US M"),
        KokoroVoice(16, "am_michael", "Michael", "US M"),
        KokoroVoice(17, "am_onyx", "Onyx", "US M"),
        KokoroVoice(18, "am_puck", "Puck", "US M"),
        KokoroVoice(19, "am_santa", "Santa", "US M"),
        KokoroVoice(20, "bf_alice", "Alice", "UK F"),
        KokoroVoice(21, "bf_emma", "Emma", "UK F"),
        KokoroVoice(22, "bf_isabella", "Isabella", "UK F"),
        KokoroVoice(23, "bf_lily", "Lily", "UK F"),
        KokoroVoice(24, "bm_daniel", "Daniel", "UK M"),
        KokoroVoice(25, "bm_fable", "Fable", "UK M"),
        KokoroVoice(26, "bm_george", "George", "UK M"),
        KokoroVoice(27, "bm_lewis", "Lewis", "UK M"),
    )

    fun byId(id: Int): KokoroVoice = english.firstOrNull { it.id == id } ?: english.first()
}

/** Pure state and action helpers for the Settings → Voice section. */
object VoiceSettings {
    fun modelRows(
        catalog: List<VoiceModelSpec>,
        states: Map<VoiceModelId, ModelState>,
    ): List<VoiceModelRow> = catalog.map { spec ->
        val (title, subtitle) = when (spec.id) {
            VoiceModelId.VAD -> "Voice activity detection" to "Silero VAD · Default"
            VoiceModelId.ASR_WHISPER_BASE -> "Speech recognition" to "Whisper base · Default"
            VoiceModelId.ASR_WHISPER_SMALL -> "Better Hindi recognition" to "Whisper small · Optional"
            VoiceModelId.TTS_KOKORO_EN -> "English voice" to "Kokoro v1.0 · Default"
        }
        VoiceModelRow(
            id = spec.id,
            title = title,
            subtitle = subtitle,
            sizeLabel = formatBytes(spec.approxBytes),
            isDefault = spec.id in VoiceModels.defaults,
            state = states[spec.id] ?: ModelState.Missing,
        )
    }

    fun actionFor(state: ModelState): ModelAction = when (state) {
        ModelState.Missing -> ModelAction.DOWNLOAD
        is ModelState.Downloading -> ModelAction.CANCEL
        ModelState.Extracting -> ModelAction.NONE
        is ModelState.Ready -> ModelAction.DELETE
        is ModelState.Failed -> ModelAction.RETRY
    }

    fun progressFor(state: ModelState): Float? = when (state) {
        is ModelState.Downloading ->
            if (state.total > 0L) (state.bytes.toFloat() / state.total.toFloat()).coerceIn(0f, 1f) else null
        else -> null
    }

    fun statusLabel(state: ModelState): String? = when (state) {
        ModelState.Missing -> null
        is ModelState.Downloading -> {
            val pct = progressFor(state)?.let { (it * 100).toInt() }
            if (pct != null) "${formatBytes(state.bytes)} / ${formatBytes(state.total)} ($pct%)"
            else "${formatBytes(state.bytes)} downloaded"
        }
        ModelState.Extracting -> "Extracting…"
        is ModelState.Ready -> "Downloaded"
        is ModelState.Failed -> state.reason
    }

    suspend fun triggerModelAction(actions: VoiceModelActions, id: VoiceModelId, state: ModelState) {
        when (actionFor(state)) {
            ModelAction.DOWNLOAD, ModelAction.RETRY -> actions.download(id)
            ModelAction.CANCEL, ModelAction.DELETE -> actions.delete(id)
            ModelAction.NONE -> Unit
        }
    }

    fun licenses(catalog: List<VoiceModelSpec>): List<VoiceLicenseItem> = buildList {
        add(VoiceLicenseItem("sherpa-onnx", "Apache-2.0", "On-device speech runtime (k2-fsa)"))
        add(VoiceLicenseItem("ONNX Runtime", "MIT", "Neural network inference engine"))
        for (spec in catalog) {
            val (name, detail) = when (spec.id) {
                VoiceModelId.VAD -> "Silero VAD" to "Voice activity detection model"
                VoiceModelId.ASR_WHISPER_BASE -> "OpenAI Whisper (base)" to "Multilingual speech recognition"
                VoiceModelId.ASR_WHISPER_SMALL -> "OpenAI Whisper (small)" to "Optional larger speech recognition"
                VoiceModelId.TTS_KOKORO_EN -> "Kokoro-82M (v1.0)" to "English text-to-speech model & lexicon"
            }
            add(VoiceLicenseItem(name, spec.license, detail))
        }
        add(VoiceLicenseItem("Qwen3 1.7B (LiteRT-LM)", "Apache-2.0", "On-device phone brain language model"))
        add(VoiceLicenseItem("Apache Commons Compress", "Apache-2.0", "Model archive extraction"))
    }

    fun formatBytes(bytes: Long): String {
        val mib = bytes / (1024.0 * 1024.0)
        return when {
            mib < 1.0 -> String.format(Locale.US, "%.1f MB", mib.coerceAtLeast(0.1))
            mib < 10.0 -> String.format(Locale.US, "%.1f MB", mib)
            else -> "${mib.toInt()} MB"
        }
    }
}

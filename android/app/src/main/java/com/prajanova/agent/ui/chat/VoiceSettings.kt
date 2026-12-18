package com.prajanova.agent.ui.chat

import com.prajanova.agent.core.ModelRow

import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.VoiceModelActions
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModelSpec
import com.prajanova.agent.voice.models.VoiceModels
import com.prajanova.agent.voice.ListenSensitivity
import com.prajanova.agent.voice.VoicePacing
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

data class VoiceLicenseItem(
    val name: String,
    val license: String,
    val detail: String,
)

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
            VoiceModelId.TTS_POCKET_EN -> "English voice" to "Pocket TTS · Default"
            VoiceModelId.DOC_SEARCH -> "Search in long files" to "EmbeddingGemma 2 · Optional"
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
        add(VoiceLicenseItem("MediaPipe Tasks", "Apache-2.0", "Text-to-speech runtime (Google)"))
        for (spec in catalog) {
            val (name, detail) = when (spec.id) {
                VoiceModelId.VAD -> "Silero VAD" to "Voice activity detection model"
                VoiceModelId.ASR_WHISPER_BASE -> "OpenAI Whisper (base)" to "Multilingual speech recognition"
                VoiceModelId.ASR_WHISPER_SMALL -> "OpenAI Whisper (small)" to "Optional larger speech recognition"
                VoiceModelId.TTS_POCKET_EN -> "Pocket TTS (Kyutai)" to "English text-to-speech model, converted to LiteRT"
                VoiceModelId.DOC_SEARCH -> "EmbeddingGemma 2 Text 270M" to "Finds the right part of long attached files"
            }
            add(VoiceLicenseItem(name, spec.license, detail))
        }
        add(VoiceLicenseItem("Gemma 4 E2B (LiteRT-LM)", "Apache-2.0", "On-device phone brain language model"))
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

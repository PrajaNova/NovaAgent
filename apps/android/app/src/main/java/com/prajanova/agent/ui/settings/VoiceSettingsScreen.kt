package com.prajanova.agent.ui.settings

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.core.MAX_VOICE_SPEED
import com.prajanova.agent.core.MIN_VOICE_SPEED
import com.prajanova.agent.core.SettingsRepository
import com.prajanova.agent.ui.chat.WakeToggleController
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import com.prajanova.agent.ui.models.ModelDownloadProgress
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import com.prajanova.agent.ui.models.NovaButtonStyle
import com.prajanova.agent.ui.models.NovaDialog
import com.prajanova.agent.ui.models.NovaDivider
import com.prajanova.agent.ui.models.NovaPillButton
import com.prajanova.agent.ui.models.NovaSlider
import com.prajanova.agent.voice.ListenSensitivity
import com.prajanova.agent.voice.VoiceEngineChoice
import com.prajanova.agent.voice.VoicePacing
import com.prajanova.agent.voice.VoiceRoute
import com.prajanova.agent.voice.voiceRoute
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.PackState
import com.prajanova.agent.voice.tts.SupertonicVoices
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun VoiceSettingsScreen(
    settings: LauncherSettings,
    repo: SettingsRepository,
    packState: PackState = PackState.Missing,
    speechPackState: PackState = PackState.Missing,
    /** The active model has its own voice (LFM3-Omni). */
    nativeVoice: Boolean = true,
    kwsState: ModelState = ModelState.Missing,
    isKwsReady: suspend () -> Boolean = { kwsState is ModelState.Ready },
    onDownloadPack: () -> Unit = {},
    onDeletePack: () -> Unit = {},
    onDownloadSpeechPack: () -> Unit = {},
    onDeleteSpeechPack: () -> Unit = {},
    onDownloadKws: suspend () -> ModelState = { ModelState.Missing },
    onStartWake: () -> Unit = {},
    onStopWake: () -> Unit = {},
    onPreviewVoice: suspend (LauncherSettings) -> Unit,
    actionScope: CoroutineScope = rememberCoroutineScope(),
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var voiceMenuOpen by remember { mutableStateOf(false) }
    var confirmRemovePack by remember { mutableStateOf(false) }
    var confirmRemoveSpeechPack by remember { mutableStateOf(false) }
    var engineMenuOpen by remember { mutableStateOf(false) }
    val engineChoice = VoiceEngineChoice.fromName(settings.voiceEngine)
    val rows = voiceSettingsRows(engineChoice, nativeVoice, speechPackState)
    val selectedSpeaker = SupertonicVoices.clamp(settings.voiceSpeakerId)

    lateinit var wakeToggle: WakeToggleController
    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            actionScope.launch { wakeToggle.setEnabled(true) }
        }
    }
    wakeToggle = remember(context, repo, isKwsReady, onDownloadKws, onStartWake, onStopWake) {
        WakeToggleController(
            hasMicPermission = { hasPermission(context, Manifest.permission.RECORD_AUDIO) },
            requestMicPermission = { micPermLauncher.launch(Manifest.permission.RECORD_AUDIO) },
            hasOverlayPermission = { isAccessibilityServiceEnabled(context) },
            requestOverlayPermission = { openAccessibilitySettings(context) },
            isKwsReady = isKwsReady,
            downloadKws = onDownloadKws,
            saveWakeWord = { enabled -> repo.setWakeWord(enabled) },
            startWakeService = onStartWake,
            stopWakeService = onStopWake,
        )
    }
    val wakeDownloading = kwsState is ModelState.Downloading || kwsState is ModelState.Extracting
    val (wakeSubtitle, wakeSubtitleColor) = wakeSubtitle(kwsState)

    ModelsScaffold {
        ModelsHeader(title = "Voice settings", onBack = onBack)

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SettingsCard {
                VoicePackRow(
                    title = "Voice detection",
                    sizeText = "< 1 MB",
                    packState = packState,
                    onDownload = onDownloadPack,
                    onRequestRemove = { confirmRemovePack = true },
                )
            }

            SettingsCard {
                Box(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clickable(role = Role.Button) { engineMenuOpen = true }
                            .padding(horizontal = 24.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(text = "Voice engine", style = NovaType.bodyMd, color = NovaColors.onSurface)
                            Text(
                                text = engineSubtitle(engineChoice, nativeVoice),
                                style = NovaType.labelSm,
                                color = NovaColors.onSurfaceVariant,
                            )
                        }
                    }
                    SettingsRadioMenu(
                        expanded = engineMenuOpen,
                        onDismiss = { engineMenuOpen = false },
                        options = VoiceEngineChoice.entries,
                        selected = engineChoice,
                        label = { it.label() },
                        onSelect = { choice -> scope.launch { repo.setVoiceEngine(choice) } },
                    )
                }
                if (rows.speechPack) {
                    NovaDivider()
                    VoicePackRow(
                        title = "Voice pack",
                        sizeText = "≈ 240 MB",
                        packState = speechPackState,
                        onDownload = onDownloadSpeechPack,
                        onRequestRemove = { confirmRemoveSpeechPack = true },
                        subtitle = "Moonshine listens, Supertonic speaks",
                    )
                }
            }

            SettingsCard {
                SettingsToggleRow(
                    label = "Speak replies",
                    checked = settings.voiceReply,
                    onCheckedChange = { scope.launch { repo.setVoiceReply(it) } },
                )
                NovaDivider()
                SettingsToggleRow(
                    label = "Hands-free",
                    checked = settings.voiceHandsFree,
                    onCheckedChange = { scope.launch { repo.setVoiceHandsFree(it) } },
                )
                NovaDivider()
                SettingsToggleRow(
                    label = "Hey Nova",
                    subtitle = wakeSubtitle,
                    subtitleColor = wakeSubtitleColor,
                    checked = settings.wakeWord,
                    enabled = !wakeDownloading,
                    onCheckedChange = { enabled -> actionScope.launch { wakeToggle.setEnabled(enabled) } },
                )
                if (settings.wakeWord) {
                    NovaDivider()
                    SettingsToggleRow(
                        label = "Also with screen off",
                        checked = settings.wakeScreenOff,
                        onCheckedChange = { scope.launch { repo.setWakeScreenOff(it) } },
                    )
                }
                NovaDivider()
                Box(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clickable(role = Role.Button) { voiceMenuOpen = true }
                            .padding(horizontal = 24.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 16.dp)) {
                            Text(
                                text = "English voice",
                                style = NovaType.bodyMd,
                                color = NovaColors.onSurface,
                            )
                            Text(
                                text = if (rows.packVoice) {
                                    SupertonicVoices.label(selectedSpeaker)
                                } else {
                                    voiceLabel(settings.voiceName)
                                },
                                style = NovaType.labelSm,
                                color = NovaColors.onSurfaceVariant,
                            )
                        }
                        NovaPillButton(
                            text = "Hear it",
                            onClick = { scope.launch { onPreviewVoice(settings) } },
                            style = NovaButtonStyle.Tonal,
                            leadingIcon = GlassIcons.VolumeUp,
                        )
                    }
                    if (rows.packVoice) {
                        SettingsRadioMenu(
                            expanded = voiceMenuOpen,
                            onDismiss = { voiceMenuOpen = false },
                            options = SupertonicVoices.indices,
                            selected = selectedSpeaker,
                            label = { SupertonicVoices.label(it) },
                            onSelect = { index -> scope.launch { repo.setVoiceSpeakerId(index) } },
                        )
                    } else {
                        SettingsRadioMenu(
                            expanded = voiceMenuOpen,
                            onDismiss = { voiceMenuOpen = false },
                            options = LauncherSettings.VOICES,
                            selected = settings.voiceName,
                            label = ::voiceLabel,
                            onSelect = { name -> scope.launch { repo.setVoiceName(name) } },
                        )
                    }
                }
            }

            SettingsCard {
                if (rows.packVoice) {
                    SpeedSliderRow(
                        speed = settings.voiceSpeed,
                        onSave = { value -> scope.launch { repo.setVoiceSpeed(value) } },
                    )
                    NovaDivider()
                }
                val savedPacing = remember(settings.voicePacing) { VoicePacing.fromName(settings.voicePacing) }
                StopSliderRow(
                    label = "Pause between sentences",
                    selectedIndex = savedPacing.ordinal,
                    options = VoicePacing.entries.map { it.label() },
                    onSaveIndex = { idx -> scope.launch { repo.setVoicePacing(VoicePacing.entries[idx]) } },
                )
                NovaDivider()

                val savedSensitivity = remember(settings.voiceListenSensitivity) {
                    ListenSensitivity.fromName(settings.voiceListenSensitivity)
                }
                StopSliderRow(
                    label = "Listening sensitivity",
                    selectedIndex = savedSensitivity.ordinal,
                    options = ListenSensitivity.entries.map { it.label() },
                    onSaveIndex = { idx ->
                        scope.launch { repo.setVoiceListenSensitivity(ListenSensitivity.entries[idx]) }
                    },
                )
                NovaDivider()

                SettingsToggleRow(
                    label = "Reduce background noise",
                    checked = settings.voiceNoiseReduction,
                    onCheckedChange = { scope.launch { repo.setVoiceNoiseReduction(it) } },
                )
            }
        }
    }

    if (confirmRemoveSpeechPack) {
        NovaDialog(
            title = "Remove voice pack?",
            message = "Voice with models that have no voice of their own needs it. You can download it again later.",
            onDismiss = { confirmRemoveSpeechPack = false },
            dismissText = "Cancel",
            confirmText = "Remove",
            onConfirm = {
                confirmRemoveSpeechPack = false
                onDeleteSpeechPack()
            },
            destructiveConfirm = true,
        )
    }

    if (confirmRemovePack) {
        NovaDialog(
            title = "Remove voice detection?",
            message = "Voice needs it. You can download it again later.",
            onDismiss = { confirmRemovePack = false },
            dismissText = "Cancel",
            confirmText = "Remove",
            onConfirm = {
                confirmRemovePack = false
                onDeletePack()
            },
            destructiveConfirm = true,
        )
    }
}

@Composable
private fun VoicePackRow(
    title: String,
    sizeText: String,
    packState: PackState,
    onDownload: () -> Unit,
    onRequestRemove: () -> Unit,
    subtitle: String = "Offline, on this phone",
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = NovaType.bodyMd,
                    color = NovaColors.onSurface,
                )
                when (packState) {
                    PackState.Missing, PackState.UpdateAvailable -> Text(
                        text = "$subtitle ($sizeText)",
                        style = NovaType.labelSm,
                        color = NovaColors.onSurfaceVariant,
                    )
                    is PackState.Downloading -> {
                        val pct = if (packState.total > 0L) {
                            ((packState.bytes * 100L) / packState.total).toInt().coerceIn(0, 100)
                        } else {
                            null
                        }
                        Text(
                            text = if (pct != null) "Downloading… $pct%" else "Downloading…",
                            style = NovaType.labelSm.copy(fontFeatureSettings = "tnum"),
                            color = NovaColors.onSurfaceVariant,
                        )
                    }
                    PackState.Ready -> Text(
                        text = "Ready",
                        style = NovaType.labelSm,
                        color = NovaColors.accent,
                    )
                    is PackState.Failed -> Text(
                        text = packState.reason.userMessage(),
                        style = NovaType.labelSm,
                        color = NovaColors.destructive,
                    )
                }
            }

            when (packState) {
                PackState.Missing, PackState.UpdateAvailable -> NovaPillButton(
                    text = "Download ($sizeText)",
                    onClick = onDownload,
                    style = NovaButtonStyle.Primary,
                    leadingIcon = GlassIcons.Download,
                )
                is PackState.Downloading -> Unit
                PackState.Ready -> NovaPillButton(
                    text = "Remove",
                    onClick = onRequestRemove,
                    style = NovaButtonStyle.DestructiveInCard,
                    leadingIcon = GlassIcons.Delete,
                )
                is PackState.Failed -> NovaPillButton(
                    text = "Retry",
                    onClick = onDownload,
                    style = NovaButtonStyle.Outlined,
                )
            }
        }

        if (packState is PackState.Downloading) {
            val pct = if (packState.total > 0L) {
                ((packState.bytes * 100L) / packState.total).toInt().coerceIn(0, 100)
            } else {
                null
            }
            ModelDownloadProgress(percent = pct)
        }
    }
}

/** Which voice rows Settings shows. */
internal data class VoiceSettingsRows(
    /** The voice pack's download row: needed on the pack route, or already on the phone (so it can be removed). */
    val speechPack: Boolean,
    /** Supertonic's voice and speed in place of the model's own voice. */
    val packVoice: Boolean,
)

internal fun voiceSettingsRows(choice: VoiceEngineChoice, nativeVoice: Boolean, speechPack: PackState): VoiceSettingsRows {
    val pack = voiceRoute(choice, nativeVoice) == VoiceRoute.PACK
    return VoiceSettingsRows(speechPack = pack || speechPack !is PackState.Missing, packVoice = pack)
}

private fun VoiceEngineChoice.label(): String = when (this) {
    VoiceEngineChoice.AUTO -> "Auto"
    VoiceEngineChoice.PACK -> "Voice pack"
}

private fun engineSubtitle(choice: VoiceEngineChoice, nativeVoice: Boolean): String = when {
    choice == VoiceEngineChoice.PACK -> "Voice pack: Moonshine and Supertonic"
    nativeVoice -> "Auto: the model's own voice"
    else -> "Auto: this model has no voice, so the voice pack"
}

@Composable
private fun SpeedSliderRow(
    speed: Float,
    onSave: (Float) -> Unit,
) {
    var draft by remember(speed) { mutableFloatStateOf(speed) }
    VoiceSliderRow(
        label = "Speed",
        valueText = formatSpeed(draft),
        valueColor = NovaColors.onSurface,
        value = draft,
        onValueChange = { raw ->
            draft = ((raw * 20f).roundToInt() / 20f).coerceIn(MIN_VOICE_SPEED, MAX_VOICE_SPEED)
        },
        onValueChangeFinished = { onSave(draft) },
        valueRange = MIN_VOICE_SPEED..MAX_VOICE_SPEED,
        steps = 9,
    )
}

private fun formatSpeed(speed: Float): String =
    String.format(Locale.US, "%.2f×", speed).replace("0×", "×")

/** How a voice name shows in Settings. */
internal fun voiceLabel(name: String): String = name.replaceFirstChar { it.uppercase() }

@Composable
private fun StopSliderRow(
    label: String,
    selectedIndex: Int,
    options: List<String>,
    onSaveIndex: (Int) -> Unit,
) {
    val maxIndex = options.lastIndex.coerceAtLeast(0)
    var draftIndex by remember(selectedIndex) { mutableIntStateOf(selectedIndex.coerceIn(0, maxIndex)) }
    val shown = options[draftIndex]

    VoiceSliderRow(
        label = label,
        valueText = shown,
        valueColor = NovaColors.onSurfaceVariant,
        value = draftIndex.toFloat(),
        onValueChange = { raw -> draftIndex = raw.roundToInt().coerceIn(0, maxIndex) },
        onValueChangeFinished = { onSaveIndex(draftIndex) },
        valueRange = 0f..maxIndex.toFloat(),
        steps = (maxIndex - 1).coerceAtLeast(0),
    )
}

@Composable
private fun VoiceSliderRow(
    label: String,
    valueText: String,
    valueColor: Color,
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = NovaType.bodyMd,
                color = NovaColors.onSurface,
                modifier = Modifier.weight(1f).padding(end = 16.dp),
            )
            Text(
                text = valueText,
                style = NovaType.labelLg.copy(fontFeatureSettings = "tnum"),
                color = valueColor,
            )
        }
        NovaSlider(
            value = value,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = valueRange,
            steps = steps,
            modifier = Modifier.semantics {
                contentDescription = label
                stateDescription = valueText
            },
        )
    }
}

private fun wakeSubtitle(state: ModelState): Pair<String, Color> = when (state) {
    is ModelState.Downloading -> {
        val pct = if (state.total > 0L) {
            ((state.bytes * 100L) / state.total).toInt().coerceIn(0, 100)
        } else {
            null
        }
        val text = if (pct != null) "Downloading… $pct%" else "Downloading…"
        text to NovaColors.onSurfaceVariant
    }
    ModelState.Extracting -> "Extracting…" to NovaColors.onSurfaceVariant
    is ModelState.Failed -> state.reason.ifBlank { "Download failed. Try again." } to NovaColors.destructive
    ModelState.Missing, is ModelState.Ready -> "Say Hey Nova to start talking" to NovaColors.onSurfaceVariant
}

private fun VoicePacing.label(): String = when (this) {
    VoicePacing.TIGHT -> "Short"
    VoicePacing.NATURAL -> "Normal"
    VoicePacing.RELAXED -> "Long"
}

private fun ListenSensitivity.label(): String = when (this) {
    ListenSensitivity.QUICK -> "Fast"
    ListenSensitivity.NORMAL -> "Medium"
    ListenSensitivity.PATIENT -> "Patient"
}

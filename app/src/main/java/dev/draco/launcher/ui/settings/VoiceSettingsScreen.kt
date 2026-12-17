package dev.draco.launcher.ui.settings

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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.draco.launcher.settings.LauncherSettings
import dev.draco.launcher.settings.MAX_VOICE_SPEED
import dev.draco.launcher.settings.MIN_VOICE_SPEED
import dev.draco.launcher.settings.SettingsRepository
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.models.DracoButtonStyle
import dev.draco.launcher.ui.models.DracoDivider
import dev.draco.launcher.ui.models.DracoPillButton
import dev.draco.launcher.ui.models.DracoSlider
import dev.draco.launcher.ui.models.ModelsHeader
import dev.draco.launcher.ui.models.ModelsScaffold
import dev.draco.launcher.ui.theme.DracoColors
import dev.draco.launcher.ui.theme.DracoType
import dev.draco.launcher.voice.ListenSensitivity
import dev.draco.launcher.voice.VoicePacing
import dev.draco.launcher.voice.tts.PocketVoices
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

@Composable
internal fun VoiceSettingsScreen(
    settings: LauncherSettings,
    repo: SettingsRepository,
    onPreviewVoice: suspend (LauncherSettings) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var voiceMenuOpen by remember { mutableStateOf(false) }
    val selectedVoiceIndex = settings.voiceSpeakerId.coerceIn(0, PocketVoices.ids.lastIndex)
    val selectedVoice = PocketVoices.byId(selectedVoiceIndex)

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
                SettingsToggleRow(
                    label = "Speak replies",
                    checked = settings.voiceReply,
                    onCheckedChange = { scope.launch { repo.setVoiceReply(it) } },
                )
                DracoDivider()
                SettingsToggleRow(
                    label = "Always speak replies",
                    checked = settings.voiceAlwaysSpeak,
                    onCheckedChange = { scope.launch { repo.setVoiceAlwaysSpeak(it) } },
                )
                DracoDivider()
                SettingsToggleRow(
                    label = "Hands-free",
                    checked = settings.voiceHandsFree,
                    onCheckedChange = { scope.launch { repo.setVoiceHandsFree(it) } },
                )
                DracoDivider()
                SettingsToggleRow(
                    label = "Hindi speech",
                    checked = settings.voiceHindi,
                    onCheckedChange = { scope.launch { repo.setVoiceHindi(it) } },
                )
                DracoDivider()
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
                                style = DracoType.bodyMd,
                                color = DracoColors.onSurface,
                            )
                            Text(
                                text = PocketVoices.label(selectedVoice),
                                style = DracoType.labelSm,
                                color = DracoColors.onSurfaceVariant,
                            )
                        }
                        DracoPillButton(
                            text = "Hear it",
                            onClick = { scope.launch { onPreviewVoice(settings) } },
                            style = DracoButtonStyle.Tonal,
                            leadingIcon = GlassIcons.VolumeUp,
                        )
                    }
                    SettingsRadioMenu(
                        expanded = voiceMenuOpen,
                        onDismiss = { voiceMenuOpen = false },
                        options = PocketVoices.ids.indices.toList(),
                        selected = selectedVoiceIndex,
                        label = { PocketVoices.label(PocketVoices.byId(it)) },
                        onSelect = { index -> scope.launch { repo.setVoiceSpeakerId(index) } },
                    )
                }
            }

            SettingsCard {
                SpeedSliderRow(
                    speed = settings.voiceSpeed,
                    onSave = { value -> scope.launch { repo.setVoiceSpeed(value) } },
                )
                DracoDivider()

                val savedPacing = remember(settings.voicePacing) { VoicePacing.fromName(settings.voicePacing) }
                StopSliderRow(
                    label = "Pause between sentences",
                    selectedIndex = savedPacing.ordinal,
                    options = VoicePacing.entries.map { it.label() },
                    onSaveIndex = { idx -> scope.launch { repo.setVoicePacing(VoicePacing.entries[idx]) } },
                )
                DracoDivider()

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
                DracoDivider()

                SettingsToggleRow(
                    label = "Reduce background noise",
                    checked = settings.voiceNoiseReduction,
                    onCheckedChange = { scope.launch { repo.setVoiceNoiseReduction(it) } },
                )
            }
        }
    }
}

@Composable
private fun SpeedSliderRow(
    speed: Float,
    onSave: (Float) -> Unit,
) {
    var draft by remember(speed) { mutableFloatStateOf(speed) }
    val valueText = formatSpeed(draft)

    VoiceSliderRow(
        label = "Speed",
        valueText = valueText,
        valueColor = DracoColors.onSurface,
        value = draft,
        onValueChange = { raw ->
            draft = ((raw * 20f).roundToInt() / 20f).coerceIn(MIN_VOICE_SPEED, MAX_VOICE_SPEED)
        },
        onValueChangeFinished = { onSave(draft) },
        valueRange = MIN_VOICE_SPEED..MAX_VOICE_SPEED,
        steps = 9,
    )
}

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
        valueColor = DracoColors.onSurfaceVariant,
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
                style = DracoType.bodyMd,
                color = DracoColors.onSurface,
                modifier = Modifier.weight(1f).padding(end = 16.dp),
            )
            Text(
                text = valueText,
                style = DracoType.labelLg.copy(fontFeatureSettings = "tnum"),
                color = valueColor,
            )
        }
        DracoSlider(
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

private fun formatSpeed(speed: Float): String =
    String.format(Locale.US, "%.2f×", speed).replace("0×", "×")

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

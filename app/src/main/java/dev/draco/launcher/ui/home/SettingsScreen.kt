package dev.draco.launcher.ui.home

import android.content.Intent
import android.provider.Settings
import dev.draco.launcher.voice.ListenSensitivity
import dev.draco.launcher.voice.VoicePacing
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import dev.draco.launcher.settings.FontScale
import dev.draco.launcher.settings.LauncherSettings
import dev.draco.launcher.settings.MAX_VOICE_SPEED
import dev.draco.launcher.settings.MIN_VOICE_SPEED
import dev.draco.launcher.settings.SettingsRepository
import dev.draco.launcher.settings.Theme
import dev.draco.launcher.ui.glass.Backdrop
import dev.draco.launcher.ui.glass.GlassCard
import dev.draco.launcher.ui.glass.GlassChip
import dev.draco.launcher.ui.glass.PillButton
import dev.draco.launcher.ui.theme.LocalGlass
import dev.draco.launcher.voice.models.ModelState
import dev.draco.launcher.voice.models.VoiceModelActions
import dev.draco.launcher.voice.models.VoiceModelId
import dev.draco.launcher.voice.models.VoiceModels
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: LauncherSettings,
    repo: SettingsRepository,
    phoneBrain: PhoneBrainSettings,
    scrollToPhoneBrain: Int = 0,
    onClose: () -> Unit,
    voiceModels: VoiceModelActions? = null,
    onPreviewVoice: (suspend (LauncherSettings) -> Unit)? = null,
) {
    val g = LocalGlass.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val phoneBrainRequester = remember { BringIntoViewRequester() }
    LaunchedEffect(scrollToPhoneBrain) {
        if (scrollToPhoneBrain > 0) phoneBrainRequester.bringIntoView()
    }

    Box(Modifier.fillMaxSize()) {
        Backdrop(settings.theme, settings.backgroundUri, Modifier.fillMaxSize())
        Column(
            Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Settings", color = g.fg, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                PillButton("Done", onClick = onClose, primary = false)
            }

            PhoneBrainSection(phoneBrain, Modifier.bringIntoViewRequester(phoneBrainRequester))

            SectionCard("Appearance") {
                Text("Theme", color = g.fgMuted, fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Theme.entries.forEach { t ->
                        GlassChip(
                            text = t.name.lowercase().replaceFirstChar { it.uppercase() },
                            selected = settings.theme == t,
                            onClick = { scope.launch { repo.setTheme(t) } },
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text("Font size", color = g.fgMuted, fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FontScale.entries.forEach { f ->
                        GlassChip(
                            text = f.name.lowercase().replaceFirstChar { it.uppercase() },
                            selected = settings.fontScale == f,
                            onClick = { scope.launch { repo.setFontScale(f) } },
                        )
                    }
                }
            }

            SectionCard("Voice") {
                ToggleRow(
                    label = "Speak replies",
                    checked = settings.voiceReply,
                    onCheckedChange = { v -> scope.launch { repo.setVoiceReply(v) } },
                )
                Spacer(Modifier.height(8.dp))
                ToggleRow(
                    label = "Hands-free",
                    checked = settings.voiceHandsFree,
                    onCheckedChange = { v -> scope.launch { repo.setVoiceHandsFree(v) } },
                )
                Spacer(Modifier.height(8.dp))
                ToggleRow(
                    label = "Always speak replies",
                    checked = settings.voiceAlwaysSpeak,
                    onCheckedChange = { v -> scope.launch { repo.setVoiceAlwaysSpeak(v) } },
                )
                Spacer(Modifier.height(8.dp))
                ToggleRow(
                    label = "Hindi speech",
                    checked = settings.voiceHindi,
                    onCheckedChange = { v -> scope.launch { repo.setVoiceHindi(v) } },
                )

                Spacer(Modifier.height(14.dp))
                var voicesExpanded by remember { mutableStateOf(false) }
                val selectedVoice = remember(settings.voiceSpeakerId) { KokoroVoices.byId(settings.voiceSpeakerId) }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("English voice", color = g.fg, fontSize = 14.sp)
                        Text("${selectedVoice.label} · ${selectedVoice.accent}", color = g.fgMuted, fontSize = 12.sp)
                    }
                    PillButton(
                        text = if (voicesExpanded) "Hide" else "Change",
                        onClick = { voicesExpanded = !voicesExpanded },
                        primary = false,
                    )
                }
                if (voicesExpanded) {
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (voice in KokoroVoices.english) {
                            GlassChip(
                                text = "${voice.label} (${voice.accent})",
                                selected = voice.id == selectedVoice.id,
                                onClick = { scope.launch { repo.setVoiceSpeakerId(voice.id) } },
                            )
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
                var speedDraft by remember(settings.voiceSpeed) { mutableStateOf(settings.voiceSpeed) }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Speed", color = g.fg, fontSize = 14.sp)
                    Text(
                        String.format(Locale.US, "%.2f×", speedDraft).replace("0×", "×"),
                        color = g.fgMuted,
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Slider(
                    value = speedDraft,
                    onValueChange = { raw ->
                        speedDraft = ((raw * 20f).roundToInt() / 20f).coerceIn(MIN_VOICE_SPEED, MAX_VOICE_SPEED)
                    },
                    onValueChangeFinished = {
                        scope.launch { repo.setVoiceSpeed(speedDraft) }
                    },
                    valueRange = MIN_VOICE_SPEED..MAX_VOICE_SPEED,
                    steps = 9,
                    colors = SliderDefaults.colors(
                        thumbColor = g.accent,
                        activeTrackColor = g.accent,
                        inactiveTrackColor = g.circle,
                    ),
                )

                if (onPreviewVoice != null) {
                    Spacer(Modifier.height(12.dp))
                    PillButton(
                        text = "Hear it",
                        onClick = { scope.launch { onPreviewVoice(settings) } },
                        primary = false,
                    )
                }

                Spacer(Modifier.height(14.dp))
                Text("Pacing", color = g.fg, fontSize = 14.sp)
                Text("Pause between sentences", color = g.fgMuted, fontSize = 12.sp)
                Spacer(Modifier.height(8.dp))
                val pacing = remember(settings.voicePacing) { VoicePacing.fromName(settings.voicePacing) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (option in VoicePacing.entries) {
                        GlassChip(
                            text = pacingLabel(option),
                            selected = option == pacing,
                            onClick = { scope.launch { repo.setVoicePacing(option) } },
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))
                Text("Listening sensitivity", color = g.fg, fontSize = 14.sp)
                Text("How long a pause ends your turn", color = g.fgMuted, fontSize = 12.sp)
                Spacer(Modifier.height(8.dp))
                val sensitivity = remember(settings.voiceListenSensitivity) {
                    ListenSensitivity.fromName(settings.voiceListenSensitivity)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (option in ListenSensitivity.entries) {
                        GlassChip(
                            text = sensitivityLabel(option),
                            selected = option == sensitivity,
                            onClick = { scope.launch { repo.setVoiceListenSensitivity(option) } },
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))
                ToggleRow(
                    label = "Reduce background noise",
                    checked = settings.voiceNoiseReduction,
                    onCheckedChange = { v -> scope.launch { repo.setVoiceNoiseReduction(v) } },
                )

                if (voiceModels != null) {
                    Spacer(Modifier.height(10.dp))
                    Text("On-device models", color = g.fgMuted, fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    val statesById = VoiceModels.all.associate { spec ->
                        val st by voiceModels.state(spec.id).collectAsState()
                        spec.id to st
                    }
                    val rows = VoiceSettings.modelRows(VoiceModels.all, statesById)
                    val anyDefaultMissing = VoiceModels.defaults.any { statesById[it] !is ModelState.Ready }
                    if (anyDefaultMissing) {
                        PillButton(
                            text = "Download default models",
                            onClick = { scope.launch { voiceModels.downloadDefaults() } },
                            primary = true,
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    for (row in rows) {
                        VoiceModelRowView(
                            row = row,
                            onAction = { scope.launch { VoiceSettings.triggerModelAction(voiceModels, row.id, row.state) } },
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                }

                var licensesExpanded by remember { mutableStateOf(false) }
                PillButton(
                    text = if (licensesExpanded) "Hide open-source licenses" else "Open-source licenses",
                    onClick = { licensesExpanded = !licensesExpanded },
                    primary = false,
                )
                if (licensesExpanded) {
                    Spacer(Modifier.height(10.dp))
                    for (item in VoiceSettings.licenses(VoiceModels.all)) {
                        Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                            Text(
                                "${item.name} — ${item.license}",
                                color = g.fg,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(item.detail, color = g.fgMuted, fontSize = 12.sp)
                        }
                    }
                }
            }

            SectionCard("Launcher") {
                PillButton(
                    text = "Set as default home app",
                    onClick = {
                        try {
                            ctx.startActivity(Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        } catch (_: Throwable) {
                        }
                    },
                    primary = false,
                )
            }
        }
    }
}

/** Settings → Phone brain: the model registry (see [PhoneBrainModelList]). */
@Composable
private fun PhoneBrainSection(phoneBrain: PhoneBrainSettings, modifier: Modifier = Modifier) {
    SectionCard("Phone brain", modifier) {
        PhoneBrainModelList(phoneBrain)
    }
}

@Composable
private fun VoiceModelRowView(row: VoiceModelRow, onAction: () -> Unit) {
    val g = LocalGlass.current
    val action = VoiceSettings.actionFor(row.state)
    val status = VoiceSettings.statusLabel(row.state)
    val progress = VoiceSettings.progressFor(row.state)
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                Text(row.title, color = g.fg, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text("${row.subtitle} · ${row.sizeLabel}", color = g.fgMuted, fontSize = 12.sp)
                if (status != null) {
                    Text(
                        status,
                        color = if (row.state is ModelState.Failed) Color(0xFFE5484D) else g.fgMuted,
                        fontSize = 12.sp,
                    )
                }
            }
            if (action != ModelAction.NONE) {
                val label = when (action) {
                    ModelAction.DOWNLOAD -> "Download"
                    ModelAction.CANCEL -> "Cancel"
                    ModelAction.DELETE -> "Delete"
                    ModelAction.RETRY -> "Retry"
                    ModelAction.NONE -> ""
                }
                PillButton(
                    text = label,
                    onClick = onAction,
                    primary = action == ModelAction.DOWNLOAD || action == ModelAction.RETRY,
                )
            }
        }
        if (row.state is ModelState.Downloading || row.state is ModelState.Extracting) {
            Spacer(Modifier.height(6.dp))
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
                    color = g.accent,
                    trackColor = g.circle,
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
                    color = g.accent,
                    trackColor = g.circle,
                )
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val g = LocalGlass.current
    GlassCard(modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(title, color = g.fg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val g = LocalGlass.current
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = g.fg, fontSize = 14.sp, modifier = Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

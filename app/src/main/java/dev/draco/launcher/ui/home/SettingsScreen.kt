package dev.draco.launcher.ui.home

import android.widget.Toast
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
import dev.draco.launcher.brain.llm.LlmOptions
import dev.draco.launcher.memory.ChatMemory
import dev.draco.launcher.schedule.TaskScheduler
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
import dev.draco.launcher.voice.tts.PocketVoices
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: LauncherSettings,
    repo: SettingsRepository,
    phoneBrain: PhoneBrainSettings,
    memory: ChatMemory,
    tasks: TaskScheduler,
    scrollToPhoneBrain: Int = 0,
    onClose: () -> Unit,
    onBrainOptions: suspend (LlmOptions) -> Unit,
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

            PhoneBrainSection(phoneBrain, voiceModels, Modifier.bringIntoViewRequester(phoneBrainRequester))

            val rows by phoneBrain.rows.collectAsState()
            SectionCard("Model settings") {
                BrainOptionsView(settings.brain, rows.firstOrNull { it.active }?.model?.maxContextTokens) { o -> scope.launch { onBrainOptions(o) } }
            }

            SectionCard("Memory") {
                val memories by remember { memory.memories }.collectAsState(emptyList())
                Text(
                    if (memories.isEmpty()) "Nothing yet. Tell Draco about yourself in the chat." else "What Draco has learned from what you said. Kept on this phone.",
                    color = g.fgMuted,
                    fontSize = 12.sp,
                )
                for (m in memories) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(m.text, color = g.fg, fontSize = 14.sp, modifier = Modifier.weight(1f).padding(end = 12.dp))
                        PillButton("Delete", onClick = { scope.launch { memory.forget(m.key) } }, primary = false)
                    }
                }
            }

            SectionCard("Scheduled tasks") {
                val scheduled by remember { tasks.tasks }.collectAsState(emptyList())
                Text(
                    if (scheduled.isEmpty()) "Nothing yet. Try \"Every morning at 7 give me my briefing\" in the chat." else "Draco runs these by itself and sends the answer as a notification. They only read; they never send or change anything.",
                    color = g.fgMuted,
                    fontSize = 12.sp,
                )
                for (t in scheduled) {
                    Spacer(Modifier.height(14.dp))
                    Text("${t.whenText}: ${t.request}", color = g.fg, fontSize = 14.sp)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PillButton("Run now", onClick = {
                            tasks.runNow(t.id)
                            Toast.makeText(ctx, "Running. The answer will be a notification.", Toast.LENGTH_SHORT).show()
                        }, primary = false)
                        PillButton("Delete", onClick = { scope.launch { tasks.delete(t.id) } }, primary = false)
                    }
                }
            }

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
                val selectedVoice = PocketVoices.byId(settings.voiceSpeakerId)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("English voice", color = g.fg, fontSize = 14.sp)
                        Text(PocketVoices.label(selectedVoice), color = g.fgMuted, fontSize = 12.sp)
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
                        PocketVoices.ids.forEachIndexed { index, voice ->
                            GlassChip(
                                text = PocketVoices.label(voice),
                                selected = voice == selectedVoice,
                                onClick = { scope.launch { repo.setVoiceSpeakerId(index) } },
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
                    val catalog = VoiceModels.all.filter { it.id != VoiceModelId.DOC_SEARCH }
                    val statesById = catalog.associate { spec ->
                        val st by voiceModels.state(spec.id).collectAsState()
                        spec.id to st
                    }
                    val rows = VoiceSettings.modelRows(catalog, statesById)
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
private fun PhoneBrainSection(phoneBrain: PhoneBrainSettings, models: VoiceModelActions?, modifier: Modifier = Modifier) {
    SectionCard("Phone brain", modifier) {
        PhoneBrainModelList(phoneBrain)
        if (models != null) {
            val scope = rememberCoroutineScope()
            val state by models.state(VoiceModelId.DOC_SEARCH).collectAsState()
            val row = VoiceSettings.modelRows(listOf(VoiceModels[VoiceModelId.DOC_SEARCH]), mapOf(VoiceModelId.DOC_SEARCH to state)).single()
            Spacer(Modifier.height(14.dp))
            VoiceModelRowView(row, onAction = { scope.launch { VoiceSettings.triggerModelAction(models, row.id, row.state) } })
        }
    }
}

/** [saved] is what the owner picked; the chips show what the active model ([maxContext]) actually gets. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BrainOptionsView(saved: LlmOptions, maxContext: Int?, onChange: (LlmOptions) -> Unit) {
    val g = LocalGlass.current
    val o = saved.fitting(maxContext)

    @Composable
    fun <T> choices(title: String, note: String, options: List<T>, selected: T, label: (T) -> String, pick: (T) -> Unit) {
        Text(title, color = g.fg, fontSize = 14.sp)
        Text(note, color = g.fgMuted, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { GlassChip(text = label(it), selected = it == selected, onClick = { if (it != selected) pick(it) }) }
        }
        Spacer(Modifier.height(14.dp))
    }

    choices(
        "Context length", "How much the model can read at once. " + if (o.contextTokens == 16_384) "Uses about 1 GB more memory than 8k and may close other apps."
        else "Longer uses more memory.",
        LlmOptions.CONTEXT_CHOICES.filter { it <= (maxContext ?: Int.MAX_VALUE) }, o.contextTokens, { "${it / 1024}k" },
    ) { onChange(saved.copy(contextTokens = it)) }
    choices(
        "Run on", if (o.cpu) "Less memory, but slower. Can't look at pictures." else "Fastest. Falls back to the CPU if the GPU can't run the model.",
        listOf(false, true), o.cpu, { if (it) "CPU" else "GPU" },
    ) { onChange(saved.copy(cpu = it)) }
    choices(
        "Thinking", "Lets the model reason before it answers in chat. " +
            if (o.thinkingTokens == 0) "Off is fastest." else "Adds up to ${o.thinkingTokens / 25} seconds to each answer or tool step, more on the CPU.",
        LlmOptions.THINKING_CHOICES.filter { it <= LlmOptions.maxThinking(o.contextTokens) }, o.thinkingTokens,
        { if (it == 0) "Off" else "$it tokens" },
    ) { onChange(saved.copy(thinkingTokens = it)) }

    var draft by remember(saved.temperature) { mutableStateOf(saved.temperature.toFloat()) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text("Temperature", color = g.fg, fontSize = 14.sp)
        Text(String.format(Locale.US, "%.1f", draft), color = g.fgMuted, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
    }
    Text("Low is steadier and better for phone actions. High is more varied.", color = g.fgMuted, fontSize = 12.sp)
    val max = LlmOptions.MAX_TEMPERATURE.toFloat()
    Slider(
        value = draft,
        onValueChange = { draft = ((it * 10f).roundToInt() / 10f).coerceIn(0f, max) },
        onValueChangeFinished = { onChange(saved.copy(temperature = draft.toDouble())) },
        valueRange = 0f..max,
        steps = 14,
        colors = SliderDefaults.colors(thumbColor = g.accent, activeTrackColor = g.accent, inactiveTrackColor = g.circle),
    )
    if (saved != LlmOptions()) PillButton("Reset to defaults", onClick = { onChange(LlmOptions()) }, primary = false)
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

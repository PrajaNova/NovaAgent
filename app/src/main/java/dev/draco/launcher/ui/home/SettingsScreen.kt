package dev.draco.launcher.ui.home

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.draco.launcher.agent.AgentEngine
import dev.draco.launcher.agent.PermissionPolicy
import dev.draco.launcher.agent.relay.RelayManager
import dev.draco.launcher.agent.relay.RelayResetResult
import dev.draco.launcher.agent.relay.TermuxRelayStarter
import dev.draco.launcher.security.ApiKeyStore
import dev.draco.launcher.settings.Brain
import dev.draco.launcher.settings.CloudProvider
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: LauncherSettings,
    repo: SettingsRepository,
    keyStore: ApiKeyStore,
    relay: RelayManager,
    /** Stops the old relay, rotates the token, restarts the relay and drops the agent session. */
    onResetAgent: suspend () -> RelayResetResult,
    phoneBrain: PhoneBrainSettings,
    scrollToPhoneBrain: Int = 0,
    onClose: () -> Unit,
    voiceModels: VoiceModelActions? = null,
) {
    val g = LocalGlass.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var apiKeyDraft by remember(settings.cloudProvider) { mutableStateOf("") }
    val health by relay.health.collectAsState()
    val signedIn by relay.signedIn.collectAsState()
    // Re-read Termux install state and the RUN_COMMAND grant, and ping the relay, each time Settings resumes.
    var refresh by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val cloudAgent by rememberUpdatedState(settings.cloudAgent)
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            refresh++
            if (cloudAgent) relay.checkHealth(AgentEngine.AGENT)
        }
    }
    val runCommandLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        refresh++
    }
    val setupRows = remember(refresh, health, signedIn) {
        AgentSetup.rows(
            termuxInstalled = ctx.isTermuxInstalled(),
            runCommandGranted = ContextCompat.checkSelfPermission(ctx, TermuxRelayStarter.PERMISSION_RUN_COMMAND) ==
                PackageManager.PERMISSION_GRANTED,
            health = health,
            signedIn = signedIn,
        )
    }
    var resetNote by remember { mutableStateOf<String?>(null) }
    var resetting by remember { mutableStateOf(false) }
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

            SectionCard("Brain") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    settings.brainChoices.forEach { b ->
                        GlassChip(
                            text = brainLabel(b),
                            selected = settings.brain == b,
                            onClick = { scope.launch { repo.setBrain(b) } },
                        )
                    }
                }
            }

            SectionCard("Cloud agent (optional)") {
                ToggleRow(
                    label = "Cloud agent (agy)",
                    checked = settings.cloudAgent,
                    onCheckedChange = { v -> scope.launch { repo.setCloudAgent(v) } },
                )
                if (settings.cloudAgent) {
                    Spacer(Modifier.height(12.dp))
                    Text("Agent setup", color = g.fgMuted, fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    for (row in setupRows) {
                        SetupRowView(
                            row = row,
                            onFix = { fix ->
                                when (fix) {
                                    SetupFix.GetTermux -> Unit // handled by the row's own buttons
                                    is SetupFix.CopyCommand -> ctx.copyToClipboard(fix.command)
                                    SetupFix.RequestRunCommand ->
                                        runCommandLauncher.launch(TermuxRelayStarter.PERMISSION_RUN_COMMAND)
                                    SetupFix.StartRelay -> relay.warmUp(AgentEngine.AGENT)
                                    SetupFix.OpenTermux -> ctx.packageManager
                                        .getLaunchIntentForPackage(TermuxRelayStarter.TERMUX_PACKAGE)
                                        ?.let { ctx.tryStartActivity(it) }
                                }
                            },
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    PillButton(
                        text = "Reset agent connection",
                        onClick = {
                            if (!resetting) {
                                resetting = true
                                resetNote = "Resetting…"
                                scope.launch {
                                    resetNote = try {
                                        AgentSetup.resetMessage(onResetAgent())
                                    } finally {
                                        resetting = false
                                    }
                                }
                            }
                        },
                        primary = false,
                    )
                    resetNote?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, color = g.fgMuted, fontSize = 12.sp)
                    }
                }
            }

            SectionCard("Always allowed") {
                val keys = settings.alwaysAllow.sorted()
                if (keys.isEmpty()) {
                    Text("Nothing is always allowed. Agents ask each time.", color = g.fgMuted, fontSize = 13.sp)
                } else {
                    for (key in keys) {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val described = PermissionPolicy.describeAllowKey(key)
                            Text(
                                described,
                                color = g.fg,
                                fontSize = 13.sp,
                                fontFamily = if (described == key) FontFamily.Monospace else FontFamily.Default,
                                modifier = Modifier.weight(1f),
                            )
                            PillButton("Remove", onClick = { scope.launch { repo.removeAlwaysAllow(key) } }, primary = false)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    PillButton("Clear all", onClick = { scope.launch { repo.clearAlwaysAllow() } }, primary = false)
                }
            }

            SectionCard("On-device fallback cloud AI") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CloudProvider.entries.forEach { p ->
                        GlassChip(
                            text = when (p) {
                                CloudProvider.NONE -> "Off"
                                CloudProvider.GEMINI -> "Gemini"
                                CloudProvider.CLAUDE -> "Claude"
                            },
                            selected = settings.cloudProvider == p,
                            onClick = { scope.launch { repo.setCloudProvider(p) } },
                        )
                    }
                }
                if (settings.cloudProvider != CloudProvider.NONE) {
                    Spacer(Modifier.height(12.dp))
                    ToggleRow(
                        label = "Enable external AI backend",
                        checked = settings.useCloud,
                        onCheckedChange = { v -> scope.launch { repo.setUseCloud(v) } },
                    )
                }
                if (settings.cloudProvider == CloudProvider.GEMINI || settings.cloudProvider == CloudProvider.CLAUDE) {
                    Spacer(Modifier.height(10.dp))
                    Text("API key (stored encrypted)", color = g.fgMuted, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    InputField(
                        value = apiKeyDraft,
                        onValueChange = { apiKeyDraft = it },
                        placeholder = "Paste new API key…",
                        monospace = true,
                    )
                    Spacer(Modifier.height(10.dp))
                    PillButton(
                        text = "Save API Key",
                        onClick = {
                            val p = settings.cloudProvider
                            val k = apiKeyDraft.trim()
                            scope.launch {
                                withContext(Dispatchers.IO) { keyStore.set(p, k.ifEmpty { null }) }
                                apiKeyDraft = ""
                            }
                        },
                    )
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

                if (voiceModels != null) {
                    Spacer(Modifier.height(10.dp))
                    Text("On-device models", color = g.fgMuted, fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    val statesById = VoiceModels.voice.associate { spec ->
                        val st by voiceModels.state(spec.id).collectAsState()
                        spec.id to st
                    }
                    val rows = VoiceSettings.modelRows(VoiceModels.voice, statesById)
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

/** Settings → Phone brain: the Qwen model row (download / cancel / delete / retry) and the slot status. */
@Composable
private fun PhoneBrainSection(phoneBrain: PhoneBrainSettings, modifier: Modifier = Modifier) {
    val g = LocalGlass.current
    val row by phoneBrain.row.collectAsState()
    val status by phoneBrain.status.collectAsState()
    val prompt by phoneBrain.prompt.collectAsState()
    SectionCard("Phone brain", modifier) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(PHONE_BRAIN_MODEL_LABEL, color = g.fg, fontSize = 14.sp)
                Spacer(Modifier.height(2.dp))
                Text(
                    when (val r = row) {
                        ModelRow.NotDownloaded -> "Not downloaded"
                        is ModelRow.Downloading -> "Downloading ${r.percent}%"
                        ModelRow.Ready -> "Ready"
                        is ModelRow.Error -> "Error: ${r.message}"
                    },
                    color = if (row is ModelRow.Error) Color(0xFFE5484D) else g.fgMuted,
                    fontSize = 12.sp,
                )
            }
            when (row) {
                ModelRow.NotDownloaded -> PillButton("Download", onClick = phoneBrain::onDownload)
                is ModelRow.Downloading -> PillButton("Cancel", onClick = phoneBrain::onCancel, primary = false)
                ModelRow.Ready -> PillButton("Delete", onClick = phoneBrain::onDelete, primary = false)
                is ModelRow.Error -> PillButton("Retry", onClick = phoneBrain::onDownload)
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth()) {
            Text("Status", color = g.fgMuted, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(status, color = g.fg, fontSize = 13.sp)
        }
    }
    prompt?.let { p ->
        Dialog(onDismissRequest = phoneBrain::onDismissPrompt) {
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(18.dp)) {
                    Text(p.title, color = g.fg, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    Text(p.message, color = g.fgMuted, fontSize = 14.sp)
                    Spacer(Modifier.height(16.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        if (p == PhoneBrainPrompt.MeteredWarning) {
                            // Cancel is the safe default, so it's the primary button.
                            PillButton("Download anyway", onClick = phoneBrain::onConfirmMetered, primary = false)
                            PillButton("Cancel", onClick = phoneBrain::onDismissPrompt)
                        } else {
                            PillButton("OK", onClick = phoneBrain::onDismissPrompt)
                        }
                    }
                }
            }
        }
    }
}

/** One checklist row: state mark, title, and its fix button(s) when not OK. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SetupRowView(row: SetupRow, onFix: (SetupFix) -> Unit) {
    val g = LocalGlass.current
    val ctx = LocalContext.current
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val (mark, color) = when (row.state) {
                SetupState.OK -> "✓" to g.accent
                SetupState.NOT_OK -> "✕" to Color(0xFFE5484D)
                SetupState.UNKNOWN -> "?" to g.fgMuted
            }
            Box(
                Modifier.size(22.dp).clip(CircleShape).background(color),
                contentAlignment = Alignment.Center,
            ) {
                Text(mark, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.width(10.dp))
            Text(row.item.title, color = g.fg, fontSize = 14.sp, modifier = Modifier.weight(1f))
            if (row.state == SetupState.UNKNOWN) {
                Text("unknown", color = g.fgMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            }
        }
        val fix = row.fix ?: return@Column
        Spacer(Modifier.height(6.dp))
        Column(Modifier.padding(start = 32.dp)) {
            when (fix) {
                SetupFix.GetTermux -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton("Play Store", onClick = {
                        ctx.tryStartActivity(Intent(Intent.ACTION_VIEW, Uri.parse(TERMUX_PLAY_URL)))
                    }, primary = false)
                    PillButton("F-Droid", onClick = {
                        ctx.tryStartActivity(Intent(Intent.ACTION_VIEW, Uri.parse(TERMUX_FDROID_URL)))
                    }, primary = false)
                }
                is SetupFix.CopyCommand -> {
                    Text(
                        fix.command,
                        color = g.fg,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 15.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.Black.copy(alpha = 0.25f))
                            .padding(8.dp),
                    )
                    Spacer(Modifier.height(6.dp))
                    PillButton("Copy command", onClick = { onFix(fix) }, primary = false)
                }
                SetupFix.RequestRunCommand -> PillButton("Allow", onClick = { onFix(fix) }, primary = false)
                SetupFix.StartRelay -> PillButton("Start relay", onClick = { onFix(fix) }, primary = false)
                SetupFix.OpenTermux -> PillButton("Open Termux", onClick = { onFix(fix) }, primary = false)
            }
        }
    }
}

private const val TERMUX_PLAY_URL = "https://play.google.com/store/apps/details?id=com.termux"
private const val TERMUX_FDROID_URL = "https://f-droid.org/packages/com.termux/"

private fun Context.isTermuxInstalled(): Boolean = try {
    packageManager.getPackageInfo(TermuxRelayStarter.TERMUX_PACKAGE, PackageManager.PackageInfoFlags.of(0))
    true
} catch (_: PackageManager.NameNotFoundException) {
    false
}

private fun Context.copyToClipboard(text: String) {
    val cm = getSystemService(ClipboardManager::class.java) ?: return
    cm.setPrimaryClip(ClipData.newPlainText("Termux command", text))
}

private fun Context.tryStartActivity(intent: Intent) {
    try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
    } catch (_: SecurityException) {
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

@Composable
private fun InputField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    monospace: Boolean = false,
) {
    val g = LocalGlass.current
    GlassCard(light = true, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            if (value.isEmpty()) {
                Text(
                    placeholder,
                    color = g.onLightCard.copy(alpha = 0.5f),
                    fontSize = 13.sp,
                    fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                cursorBrush = SolidColor(g.onLightCard),
                textStyle = TextStyle(
                    color = g.onLightCard,
                    fontSize = 13.sp,
                    fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

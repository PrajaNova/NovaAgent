package dev.draco.launcher.ui.home

import android.content.Intent
import android.provider.Settings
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.draco.launcher.AppGraph
import dev.draco.launcher.security.ApiKeyStore
import dev.draco.launcher.settings.CloudProvider
import dev.draco.launcher.settings.FontScale
import dev.draco.launcher.settings.LauncherSettings
import dev.draco.launcher.settings.SettingsRepository
import dev.draco.launcher.settings.Theme
import dev.draco.launcher.ui.glass.Backdrop
import dev.draco.launcher.ui.glass.GlassCard
import dev.draco.launcher.ui.glass.GlassChip
import dev.draco.launcher.ui.glass.PillButton
import dev.draco.launcher.ui.theme.LocalGlass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: LauncherSettings,
    repo: SettingsRepository,
    keyStore: ApiKeyStore,
    onClose: () -> Unit,
) {
    val g = LocalGlass.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var urlDraft by remember(settings.termuxAgyUrl) { mutableStateOf(settings.termuxAgyUrl) }
    var apiKeyDraft by remember(settings.cloudProvider) { mutableStateOf("") }
    var bridgeStatus by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }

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

            SectionCard("AI Agent Backend") {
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
                                CloudProvider.TERMUX_AGY -> "Antigravity (Termux)"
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
                if (settings.cloudProvider == CloudProvider.TERMUX_AGY) {
                    Spacer(Modifier.height(8.dp))
                    ToggleRow(
                        label = "Route AI requests straight to Antigravity (skip Nano)",
                        checked = settings.preferTermuxAgy,
                        onCheckedChange = { v -> scope.launch { repo.setPreferTermuxAgy(v) } },
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("Termux ACP bridge URL", color = g.fgMuted, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    InputField(
                        value = urlDraft,
                        onValueChange = { urlDraft = it },
                        placeholder = "http://127.0.0.1:8765",
                        monospace = true,
                    )
                    Spacer(Modifier.height(10.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PillButton(
                            text = if (testing) "Testing…" else "Save & Test Bridge",
                            onClick = {
                                if (testing) return@PillButton
                                testing = true
                                bridgeStatus = null
                                scope.launch {
                                    repo.setTermuxAgyUrl(urlDraft)
                                    val res = AppGraph.testTermuxBridge(urlDraft)
                                    bridgeStatus = res.fold(
                                        onSuccess = { "Connected: $it" },
                                        onFailure = { "Not reachable: ${it.message ?: "start draco-agy-bridge in Termux"}" },
                                    )
                                    testing = false
                                }
                            },
                        )
                    }
                    bridgeStatus?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, color = g.fgMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    }
                } else if (settings.cloudProvider == CloudProvider.GEMINI || settings.cloudProvider == CloudProvider.CLAUDE) {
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

            SectionCard("Voice Mode") {
                ToggleRow(
                    label = "Speak replies for voice prompts",
                    checked = settings.voiceReply,
                    onCheckedChange = { v -> scope.launch { repo.setVoiceReply(v) } },
                )
                Spacer(Modifier.height(8.dp))
                ToggleRow(
                    label = "Hands-free follow-up listening",
                    checked = settings.voiceHandsFree,
                    onCheckedChange = { v -> scope.launch { repo.setVoiceHandsFree(v) } },
                )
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

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    val g = LocalGlass.current
    GlassCard(Modifier.fillMaxWidth()) {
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

package com.prajanova.agent.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.core.SettingsRepository
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.models.NovaDivider
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import com.prajanova.agent.core.FontScale
import com.prajanova.agent.core.Memory
import com.prajanova.agent.core.Theme

@Composable
internal fun SettingsScreen(
    settings: LauncherSettings,
    repo: SettingsRepository,
    onBack: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenConnectLlm: () -> Unit,
    onOpenHfToken: () -> Unit,
    hfTokenSet: StateFlow<Boolean>,
    onOpenMemory: () -> Unit,
    onOpenVoice: () -> Unit,
    onOpenPhoneControls: () -> Unit,
    onOpenLicenses: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val tokenSet by hfTokenSet.collectAsState()
    var textSizeMenuOpen by remember { mutableStateOf(false) }

    ModelsScaffold {
        ModelsHeader(title = "Settings", onBack = onBack)

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SettingsCard {
                SettingsRow(
                    label = "Account",
                    leadingIcon = GlassIcons.Person,
                    enabled = false,
                    onClick = {},
                )
                NovaDivider()
                SettingsRow(
                    label = "Usage and cost",
                    leadingIcon = GlassIcons.Schedule,
                    enabled = false,
                    onClick = {},
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SettingsSectionLabel("Preferences")
                SettingsCard {
                    SettingsRow(
                        label = "Marketplace",
                        leadingIcon = GlassIcons.Storefront,
                        onClick = onOpenModels,
                    )
                    NovaDivider()
                    SettingsRow(
                        label = "Connect local LLM",
                        leadingIcon = GlassIcons.Dns,
                        onClick = onOpenConnectLlm,
                    )
                    NovaDivider()
                    SettingsRow(
                        label = "Hugging Face token",
                        leadingIcon = GlassIcons.Key,
                        valueText = if (tokenSet) "Set" else "Not set",
                        onClick = onOpenHfToken,
                    )
                    NovaDivider()
                    SettingsRow(
                        label = "Notifications",
                        leadingIcon = GlassIcons.Notifications,
                        enabled = false,
                        onClick = {},
                    )
                    NovaDivider()
                    SettingsRow(
                        label = "Memory",
                        leadingIcon = GlassIcons.Psychology,
                        onClick = onOpenMemory,
                    )
                    NovaDivider()
                    SettingsRow(
                        label = "Theme",
                        leadingIcon = GlassIcons.DarkMode,
                        valueText = "Dark",
                        trailingIcon = GlassIcons.UnfoldMore,
                        enabled = false,
                        onClick = {},
                    )
                    NovaDivider()
                    Box(Modifier.fillMaxWidth()) {
                        SettingsRow(
                            label = "Text size",
                            leadingIcon = GlassIcons.FormatSize,
                            onClick = { textSizeMenuOpen = true },
                        )
                        SettingsRadioMenu(
                            expanded = textSizeMenuOpen,
                            onDismiss = { textSizeMenuOpen = false },
                            options = FontScale.entries,
                            selected = settings.fontScale,
                            label = { it.label() },
                            onSelect = { scale -> scope.launch { repo.setFontScale(scale) } },
                        )
                    }
                    NovaDivider()
                    SettingsRow(
                        label = "Voice",
                        leadingIcon = GlassIcons.Waveform,
                        onClick = onOpenVoice,
                    )
                    NovaDivider()
                    SettingsRow(
                        label = "Phone controls",
                        leadingIcon = GlassIcons.Smartphone,
                        onClick = onOpenPhoneControls,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsSectionLabel("Privacy")
                SettingsCard {
                    SettingsRow(
                        label = "Chat history",
                        leadingIcon = GlassIcons.History,
                        enabled = false,
                        onClick = {},
                    )
                }
                SettingsCard {
                    SettingsRow(
                        label = "Delete my data",
                        leadingIcon = GlassIcons.Delete,
                        destructive = true,
                        enabled = false,
                        onClick = {},
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SettingsSectionLabel("About")
                SettingsCard {
                    SettingsRow(
                        label = "Open-source licences",
                        leadingIcon = GlassIcons.Description,
                        onClick = onOpenLicenses,
                    )
                }
            }
        }
    }
}

private fun FontScale.label(): String = when (this) {
    FontScale.SMALL -> "Small"
    FontScale.MEDIUM -> "Medium"
    FontScale.LARGE -> "Large"
}

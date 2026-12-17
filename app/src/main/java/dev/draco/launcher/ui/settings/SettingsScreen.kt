package dev.draco.launcher.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.draco.launcher.settings.FontScale
import dev.draco.launcher.settings.LauncherSettings
import dev.draco.launcher.settings.SettingsRepository
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.models.DracoDivider
import dev.draco.launcher.ui.models.ModelsHeader
import dev.draco.launcher.ui.models.ModelsScaffold
import kotlinx.coroutines.launch

@Composable
internal fun SettingsScreen(
    settings: LauncherSettings,
    repo: SettingsRepository,
    onBack: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenVoice: () -> Unit,
    onOpenPhoneControls: () -> Unit,
    onOpenLicenses: () -> Unit,
) {
    val scope = rememberCoroutineScope()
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
                DracoDivider()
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
                        label = "Models",
                        leadingIcon = GlassIcons.Tune,
                        onClick = onOpenModels,
                    )
                    DracoDivider()
                    SettingsRow(
                        label = "Notifications",
                        leadingIcon = GlassIcons.Notifications,
                        enabled = false,
                        onClick = {},
                    )
                    DracoDivider()
                    SettingsRow(
                        label = "Memory",
                        leadingIcon = GlassIcons.Psychology,
                        onClick = onOpenMemory,
                    )
                    DracoDivider()
                    SettingsRow(
                        label = "Theme",
                        leadingIcon = GlassIcons.DarkMode,
                        valueText = "Dark",
                        trailingIcon = GlassIcons.UnfoldMore,
                        enabled = false,
                        onClick = {},
                    )
                    DracoDivider()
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
                    DracoDivider()
                    SettingsRow(
                        label = "Voice",
                        leadingIcon = GlassIcons.Waveform,
                        onClick = onOpenVoice,
                    )
                    DracoDivider()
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

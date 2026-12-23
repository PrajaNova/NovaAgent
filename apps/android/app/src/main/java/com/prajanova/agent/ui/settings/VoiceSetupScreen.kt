package com.prajanova.agent.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import com.prajanova.agent.ui.models.ModelDownloadProgress
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import com.prajanova.agent.ui.models.NovaButtonStyle
import com.prajanova.agent.ui.models.NovaPillButton
import com.prajanova.agent.voice.models.PackState

@Composable
internal fun VoiceSetupScreen(
    packState: PackState,
    onDownload: () -> Unit,
    onReady: () -> Unit,
    onNotNow: () -> Unit,
) {
    BackHandler(onBack = onNotNow)

    LaunchedEffect(packState) {
        if (packState is PackState.Ready) {
            onReady()
        }
    }

    ModelsScaffold {
        ModelsHeader(title = "", onBack = onNotNow)

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Turn on voice",
                    style = NovaType.headlineMd,
                    color = NovaColors.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = "NovaAgent downloads its voice detection once (< 1 MB). It works offline after that.",
                    style = NovaType.bodyMd,
                    color = NovaColors.onSurfaceVariant,
                )
            }

            when (packState) {
                is PackState.Downloading -> {
                    val percent = if (packState.total > 0L) {
                        ((packState.bytes * 100L) / packState.total).toInt().coerceIn(0, 100)
                    } else {
                        null
                    }
                    SettingsCard {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = if (percent != null) "Downloading… $percent%" else "Downloading…",
                                style = NovaType.bodyMd,
                                color = NovaColors.onSurface,
                            )
                            ModelDownloadProgress(percent = percent)
                        }
                    }
                }
                is PackState.Failed -> {
                    SettingsCard {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = packState.reason.userMessage(),
                                style = NovaType.bodyMd,
                                color = NovaColors.destructive,
                            )
                        }
                    }
                }
                PackState.Missing,
                PackState.UpdateAvailable,
                PackState.Ready,
                -> Unit
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NovaPillButton(
                text = "Not now",
                onClick = onNotNow,
                style = NovaButtonStyle.Outlined,
                modifier = Modifier.weight(1f),
            )
            when (packState) {
                is PackState.Downloading -> NovaPillButton(
                    text = "Downloading…",
                    onClick = {},
                    enabled = false,
                    style = NovaButtonStyle.Primary,
                    modifier = Modifier.weight(1f),
                )
                is PackState.Failed -> NovaPillButton(
                    text = "Retry",
                    onClick = onDownload,
                    style = NovaButtonStyle.Primary,
                    modifier = Modifier.weight(1f),
                )
                else -> NovaPillButton(
                    text = "Download (< 1 MB)",
                    onClick = onDownload,
                    style = NovaButtonStyle.Primary,
                    leadingIcon = GlassIcons.Download,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

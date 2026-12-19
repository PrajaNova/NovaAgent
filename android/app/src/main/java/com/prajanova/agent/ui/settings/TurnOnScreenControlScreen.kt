package com.prajanova.agent.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import com.prajanova.agent.ui.models.NovaButtonStyle
import com.prajanova.agent.ui.models.NovaPillButton

@Composable
internal fun TurnOnScreenControlScreen(
    onContinue: () -> Unit,
    onNotNow: () -> Unit,
) {
    BackHandler(onBack = onNotNow)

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
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Turn on screen control",
                    style = NovaType.headlineMd,
                    color = NovaColors.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = "Let NovaAgent tap and type inside apps when you ask it to finish a task.",
                    style = NovaType.bodyMd,
                    color = NovaColors.onSurfaceVariant,
                )
            }

            SettingsCard {
                Column(
                    Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(
                        text = "What NovaAgent can see and do",
                        style = NovaType.titleMd,
                        color = NovaColors.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ScreenControlBullet(
                            icon = GlassIcons.Visibility,
                            tint = NovaColors.accent,
                            text = "Read what's on your screen while a task is running.",
                        )
                        ScreenControlBullet(
                            icon = GlassIcons.TouchApp,
                            tint = NovaColors.accent,
                            text = "Tap buttons, scroll, and type into fields for you.",
                        )
                    }
                }
            }

            SettingsCard {
                Column(
                    Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(
                        text = "What it will never do",
                        style = NovaType.titleMd,
                        color = NovaColors.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ScreenControlBullet(
                            icon = GlassIcons.Block,
                            tint = NovaColors.destructive,
                            text = "Never enter passwords or complete a payment without you.",
                        )
                        ScreenControlBullet(
                            icon = GlassIcons.Block,
                            tint = NovaColors.destructive,
                            text = "Never run in the background without showing a live panel.",
                        )
                    }
                }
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
            NovaPillButton(
                text = "Continue",
                onClick = onContinue,
                style = NovaButtonStyle.Primary,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ScreenControlBullet(
    icon: ImageVector,
    tint: Color,
    text: String,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp),
        )
        Text(
            text = text,
            style = NovaType.bodyMd,
            color = NovaColors.onSurfaceVariant,
        )
    }
}

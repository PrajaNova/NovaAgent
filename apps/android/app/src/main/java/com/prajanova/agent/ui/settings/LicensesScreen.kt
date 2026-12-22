package com.prajanova.agent.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.prajanova.agent.ui.chat.VoiceSettings
import com.prajanova.agent.ui.models.NovaDivider
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import com.prajanova.agent.voice.models.VoiceModels

@Composable
internal fun LicensesScreen(
    onBack: () -> Unit,
) {
    val items = remember { VoiceSettings.licenses(VoiceModels.all) }

    ModelsScaffold {
        ModelsHeader(title = "Open-source licences", onBack = onBack)

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 16.dp),
        ) {
            SettingsCard {
                items.forEachIndexed { index, item ->
                    if (index > 0) NovaDivider()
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
                                text = item.name,
                                style = NovaType.bodyMd,
                                color = NovaColors.onSurface,
                                modifier = Modifier.weight(1f).padding(end = 16.dp),
                            )
                            Text(
                                text = item.license,
                                style = NovaType.labelLg,
                                color = NovaColors.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = item.detail,
                            style = NovaType.labelSm,
                            color = NovaColors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

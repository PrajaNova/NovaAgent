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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.prajanova.agent.core.HfTokenStore
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import com.prajanova.agent.ui.models.NovaButtonStyle
import com.prajanova.agent.ui.models.NovaPillButton
import kotlinx.coroutines.launch

/** Settings → Hugging Face token. The saved token is never shown again; typing replaces it. */
@Composable
internal fun HfTokenScreen(
    store: HfTokenStore,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val isSet by store.isSet.collectAsState()
    var token by remember { mutableStateOf("") }

    ModelsScaffold {
        ModelsHeader(
            title = "Hugging Face token",
            subtitle = if (isSet) "Set" else "Not set",
            onBack = onBack,
        )

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SettingsCard {
                Column(Modifier.padding(24.dp)) {
                    LlmInputField(
                        label = "Token",
                        helper = if (isSet) "A token is saved. Type a new one to replace it." else "A read token from huggingface.co/settings/tokens.",
                        value = token,
                        placeholder = "hf_…",
                        keyboardType = KeyboardType.Password,
                        isPassword = true,
                        onValueChange = { token = it },
                    )
                }
            }

            Text(
                text = "Lets NovaAgent download gated models. Accept each model's terms on huggingface.co first.",
                style = NovaType.labelSm,
                color = NovaColors.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            if (isSet) {
                NovaPillButton(
                    text = "Remove",
                    leadingIcon = GlassIcons.Delete,
                    style = NovaButtonStyle.Destructive,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        scope.launch {
                            store.set(null)
                            token = ""
                        }
                    },
                )
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NovaPillButton(
                text = "Cancel",
                style = NovaButtonStyle.Tonal,
                modifier = Modifier.weight(1f),
                onClick = onBack,
            )
            NovaPillButton(
                text = "Save",
                style = NovaButtonStyle.Primary,
                enabled = token.isNotBlank(),
                modifier = Modifier.weight(1f),
                onClick = {
                    scope.launch {
                        store.set(token)
                        token = ""
                        onBack()
                    }
                },
            )
        }
    }
}

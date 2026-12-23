package com.prajanova.agent.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.core.PhoneBrain
import com.prajanova.agent.core.SettingsRepository
import com.prajanova.agent.platform.security.SecretStore
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import com.prajanova.agent.ui.models.NovaButtonStyle
import com.prajanova.agent.ui.models.NovaDivider
import com.prajanova.agent.ui.models.NovaPillButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nova_ffi.FfiHostedConfig
import uniffi.nova_ffi.FfiHostedTest
import uniffi.nova_ffi.hostedTestConnection

private sealed interface TestStatus {
    data object Idle : TestStatus
    data object Testing : TestStatus
    data class Connected(val model: String) : TestStatus
    data class Error(val message: String) : TestStatus
}

@Composable
internal fun ConnectLocalLlmScreen(
    settings: LauncherSettings,
    repo: SettingsRepository,
    secretStore: SecretStore,
    onRemove: suspend () -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val hasExisting = settings.hostedUrl.isNotBlank() && settings.hostedModel.isNotBlank()

    var serverUrl by remember(settings.hostedUrl) { mutableStateOf(settings.hostedUrl) }
    var modelName by remember(settings.hostedModel) { mutableStateOf(settings.hostedModel) }
    var apiKey by remember { mutableStateOf("") }
    var storedKey by remember { mutableStateOf<String?>(null) }
    var keyEdited by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<TestStatus>(TestStatus.Idle) }

    LaunchedEffect(hasExisting) {
        val loaded = withContext(Dispatchers.IO) { secretStore.get(PhoneBrain.HOSTED_KEY_SECRET) }
        storedKey = loaded
        if (!keyEdited && !loaded.isNullOrEmpty()) {
            apiKey = maskKey(loaded)
        }
    }

    fun effectiveKey(): String? {
        val raw = if (keyEdited) apiKey.trim() else storedKey?.trim().orEmpty()
        return raw.ifEmpty { null }
    }

    ModelsScaffold {
        ModelsHeader(
            title = "Connect local LLM",
            subtitle = "OpenAI-compatible server",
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
                Column(
                    Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    LlmInputField(
                        label = "Server URL",
                        helper = "Base URL of your local OpenAI-compatible API.",
                        value = serverUrl,
                        placeholder = "http://127.0.0.1:1234/v1",
                        keyboardType = KeyboardType.Uri,
                        onValueChange = { serverUrl = it },
                    )
                    NovaDivider()
                    LlmInputField(
                        label = "Model name",
                        helper = "Exact model ID served by your local server.",
                        value = modelName,
                        placeholder = "qwen2.5-coder:7b",
                        keyboardType = KeyboardType.Text,
                        onValueChange = { modelName = it },
                    )
                }
            }

            SettingsCard {
                Column(
                    Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    LlmInputField(
                        label = "API key (optional)",
                        helper = "Leave blank if your local server needs no key.",
                        value = apiKey,
                        placeholder = "Optional bearer token",
                        keyboardType = KeyboardType.Password,
                        isPassword = true,
                        onValueChange = {
                            if (!keyEdited) {
                                keyEdited = true
                                apiKey = if (it.startsWith("••••")) it.removePrefix("••••") else it
                            } else {
                                apiKey = it
                            }
                        },
                    )
                    NovaDivider()
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            Modifier
                                .weight(1f)
                                .padding(end = 16.dp),
                        ) {
                            Text(
                                text = "Connection",
                                style = NovaType.bodyMd,
                                color = NovaColors.onSurface,
                            )
                            val (statusText, statusColor) = when (val s = status) {
                                TestStatus.Idle -> "Not tested yet" to NovaColors.onSurfaceVariant
                                TestStatus.Testing -> "Testing…" to NovaColors.onSurfaceVariant
                                is TestStatus.Connected -> "Connected to ${s.model}" to NovaColors.accent
                                is TestStatus.Error -> s.message to NovaColors.destructive
                            }
                            Text(
                                text = statusText,
                                style = NovaType.labelSm,
                                color = statusColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        NovaPillButton(
                            text = "Test",
                            leadingIcon = GlassIcons.WifiTethering,
                            style = NovaButtonStyle.Tonal,
                            enabled = status !is TestStatus.Testing,
                            onClick = {
                                val url = serverUrl.trim()
                                val model = modelName.trim()
                                if (url.isEmpty() || (model.isEmpty() && !isAnthropicUrl(url))) {
                                    status = TestStatus.Error("Enter both a server URL and model name")
                                    return@NovaPillButton
                                }
                                status = TestStatus.Testing
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        hostedTestConnection(
                                            FfiHostedConfig(
                                                baseUrl = url,
                                                model = model,
                                                apiKey = effectiveKey(),
                                            ),
                                        )
                                    }
                                    status = when (result) {
                                        is FfiHostedTest.Ok -> {
                                            if (modelName.isBlank()) modelName = result.model
                                            TestStatus.Connected(result.model)
                                        }
                                        is FfiHostedTest.Failed -> TestStatus.Error(result.message)
                                    }
                                }
                            },
                        )
                    }
                }
            }

            Text(
                text = "Chats with this model, including what NovaAgent reads for it, are sent to this server.",
                style = NovaType.labelSm,
                color = NovaColors.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            if (hasExisting) {
                NovaPillButton(
                    text = "Remove",
                    leadingIcon = GlassIcons.Delete,
                    style = NovaButtonStyle.Destructive,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        scope.launch {
                            onRemove()
                            onBack()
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
                text = "Connect",
                leadingIcon = GlassIcons.Link,
                style = NovaButtonStyle.Primary,
                modifier = Modifier.weight(1f),
                onClick = {
                    val url = serverUrl.trim()
                    val model = modelName.trim().ifEmpty {
                        if (isAnthropicUrl(url)) "claude-opus-5-5" else ""
                    }
                    if (url.isEmpty() || model.isEmpty()) {
                        status = TestStatus.Error("Enter both a server URL and model name")
                        return@NovaPillButton
                    }
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            if (keyEdited) {
                                secretStore.set(PhoneBrain.HOSTED_KEY_SECRET, apiKey.trim().ifEmpty { null })
                            }
                        }
                        repo.setHostedConnection(url, model)
                        onBack()
                    }
                },
            )
        }
    }
}

@Composable
internal fun LlmInputField(
    label: String,
    helper: String,
    value: String,
    placeholder: String,
    keyboardType: KeyboardType,
    isPassword: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column {
            Text(
                text = label,
                style = NovaType.bodyMd,
                color = NovaColors.onSurface,
            )
            Text(
                text = helper,
                style = NovaType.labelSm,
                color = NovaColors.onSurfaceVariant,
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .clip(CircleShape)
                .background(NovaColors.surfaceContainerHigh)
                .padding(horizontal = 16.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = NovaType.labelLg,
                    color = NovaColors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = NovaType.labelLg.copy(color = NovaColors.onSurface),
                cursorBrush = SolidColor(NovaColors.accent),
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private fun maskKey(key: String): String =
    if (key.length >= 4) "••••${key.takeLast(4)}" else "••••"

private fun isAnthropicUrl(url: String): Boolean =
    url.trim().lowercase().contains("api.anthropic.com")

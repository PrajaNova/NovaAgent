package dev.draco.launcher.ui.models

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.draco.launcher.brain.models.AddResult
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.home.PhoneBrainSettings
import dev.draco.launcher.ui.theme.DracoColors
import dev.draco.launcher.ui.theme.DracoType
import kotlinx.coroutines.launch

@Composable
internal fun AddModelScreen(
    phoneBrain: PhoneBrainSettings,
    onBack: () -> Unit,
    onAdded: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var link by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }
    var minRam by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    // Token is kept in memory only so it is never written to saved state.
    var token by remember { mutableStateOf("") }
    var showToken by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    // While saving, stay open so navigation cannot split saving the model and its token.
    BackHandler(enabled = busy) {}

    ModelsScaffold {
        Column(
            Modifier
                .fillMaxSize()
                .imePadding(),
        ) {
            ModelsHeader(
                title = "Add a model",
                onBack = { if (!busy) onBack() },
                backEnabled = !busy,
            )

            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                ModelFormField(
                    label = "Link",
                    value = link,
                    onValueChange = {
                        link = it
                        error = null
                    },
                    placeholder = "https://… (.litertlm file)",
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Next,
                    ),
                )

                ModelFormField(
                    label = "Name",
                    value = name,
                    onValueChange = { name = it },
                    placeholder = "Optional",
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                )

                ModelFormField(
                    label = "Minimum phone memory",
                    value = minRam,
                    onValueChange = { minRam = it.filter(Char::isDigit).take(2) },
                    placeholder = "Optional",
                    numeric = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Next,
                    ),
                    trailing = {
                        Text(
                            text = "GB",
                            style = DracoType.labelLg,
                            color = DracoColors.onSurfaceVariant,
                        )
                    },
                )

                ModelFormField(
                    label = "Hugging Face token",
                    value = token,
                    onValueChange = { token = it },
                    placeholder = "Optional",
                    visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                    // Never feed a token into keyboard suggestions or learned words.
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
                    trailing = {
                        Box(
                            Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.Button) { showToken = !showToken },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (showToken) GlassIcons.Visibility else GlassIcons.VisibilityOff,
                                contentDescription = if (showToken) "Hide token" else "Show token",
                                tint = DracoColors.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    },
                )

                error?.let { message ->
                    Text(
                        text = message,
                        style = DracoType.bodySm,
                        color = DracoColors.destructive,
                    )
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DracoPillButton(
                    text = "Cancel",
                    onClick = { if (!busy) onBack() },
                    style = DracoButtonStyle.Outlined,
                    enabled = !busy,
                    horizontalPadding = 24.dp,
                    modifier = Modifier.weight(1f),
                )
                DracoPillButton(
                    text = if (busy) "Adding…" else "Add",
                    onClick = {
                        if (busy) return@DracoPillButton
                        busy = true
                        scope.launch {
                            try {
                                when (
                                    val result = phoneBrain.onAdd(
                                        url = link,
                                        name = name.ifBlank { null },
                                        token = token.ifBlank { null },
                                        minRamGb = minRam.toIntOrNull(),
                                    )
                                ) {
                                    is AddResult.Added -> onAdded()
                                    is AddResult.Invalid -> error = result.reason
                                }
                            } finally {
                                busy = false
                            }
                        }
                    },
                    style = DracoButtonStyle.Primary,
                    enabled = !busy,
                    horizontalPadding = 24.dp,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ModelFormField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
    numeric: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    trailing: (@Composable () -> Unit)? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val borderColor = if (focused) DracoColors.accent else DracoColors.surfaceContainerHigh
    val textStyle = if (numeric) {
        DracoType.bodyMd.copy(color = DracoColors.onSurface, fontFeatureSettings = "tnum")
    } else {
        DracoType.bodyMd.copy(color = DracoColors.onSurface)
    }

    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = DracoType.labelLg,
            color = DracoColors.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Row(
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .clip(CardCornerShape)
                .background(DracoColors.surfaceContainer)
                .border(1.dp, borderColor, CardCornerShape)
                .padding(start = 16.dp, end = if (trailing != null) 4.dp else 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                Modifier
                    .weight(1f)
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    Text(
                        text = placeholder,
                        style = DracoType.bodyMd,
                        color = DracoColors.onSurfaceVariant,
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = textStyle,
                    cursorBrush = SolidColor(DracoColors.accent),
                    visualTransformation = visualTransformation,
                    keyboardOptions = keyboardOptions,
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { focused = it.isFocused },
                )
            }
            if (trailing != null) {
                Box(
                    Modifier.padding(end = if (numeric) 12.dp else 0.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    trailing()
                }
            }
        }
    }
}

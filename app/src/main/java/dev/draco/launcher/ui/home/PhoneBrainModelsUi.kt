package dev.draco.launcher.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import dev.draco.launcher.brain.models.AddResult
import dev.draco.launcher.brain.models.LlmModel
import dev.draco.launcher.brain.models.PromptStyle
import dev.draco.launcher.brain.models.TokenChange
import dev.draco.launcher.ui.glass.GlassCard
import dev.draco.launcher.ui.glass.GlassChip
import dev.draco.launcher.ui.glass.PillButton
import dev.draco.launcher.ui.theme.LocalGlass
import kotlinx.coroutines.launch

private val ErrorRed = Color(0xFFE5484D)

/** Settings → Phone brain body: every model in the registry, "Add a model", the active model's status, dialogs. */
@Composable
internal fun PhoneBrainModelList(phoneBrain: PhoneBrainSettings) {
    val g = LocalGlass.current
    val rows by phoneBrain.rows.collectAsState()
    val status by phoneBrain.status.collectAsState()
    val prompt by phoneBrain.prompt.collectAsState()
    val notice by phoneBrain.notice.collectAsState()
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ModelRowUi?>(null) }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        for (row in rows) {
            ModelRowView(
                row = row,
                onDownload = { phoneBrain.onDownload(row.model.id) },
                onCancel = { phoneBrain.onCancel(row.model.id) },
                onDelete = { phoneBrain.onDelete(row.model.id) },
                onUse = { phoneBrain.onUse(row.model.id) },
                onEdit = { editing = row },
                onRemove = { phoneBrain.onRemove(row.model.id) },
            )
        }
        notice?.let { Text(it, color = ErrorRed, fontSize = 13.sp) }
        PillButton("Add a model", onClick = { adding = true }, primary = false)
        Row(Modifier.fillMaxWidth()) {
            Text("Status", color = g.fgMuted, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(status, color = g.fg, fontSize = 13.sp)
        }
    }

    prompt?.let { p ->
        val name = rows.firstOrNull { it.model.id == p.modelId() }?.model?.name.orEmpty()
        PhoneBrainPromptDialog(p, name, phoneBrain)
    }
    if (adding) AddModelDialog(phoneBrain, onDone = { adding = false })
    editing?.let { row -> EditModelDialog(row, phoneBrain, onDone = { editing = null }) }
}

@Composable
private fun ModelRowView(
    row: ModelRowUi,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onUse: () -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    val g = LocalGlass.current
    val model = row.model
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(model.name, color = g.fg, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(2.dp))
                Text(
                    listOfNotNull(model.sizeBytes?.let(::formatModelSize), stateLabel(row.row)).joinToString(" · "),
                    color = if (row.row is ModelRow.Error) ErrorRed else g.fgMuted,
                    fontSize = 12.sp,
                )
                memoryLabel(row)?.let { Text(it, color = g.fgMuted, fontSize = 12.sp) }
                if (row.maybeTooBig) Text(MAY_NOT_FIT, color = ErrorRed, fontSize = 12.sp)
            }
            when (row.row) {
                ModelRow.NotDownloaded -> PillButton("Download", onClick = onDownload)
                is ModelRow.Downloading -> PillButton("Cancel", onClick = onCancel, primary = false)
                ModelRow.Ready -> PillButton("Delete", onClick = onDelete, primary = false)
                is ModelRow.Error -> PillButton("Retry", onClick = onDownload)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            // Only a downloaded model can be used; the active one shows as selected.
            if (row.active) {
                GlassChip("In use", selected = true, onClick = {})
            } else if (row.row == ModelRow.Ready) {
                GlassChip("Use", selected = false, onClick = onUse)
            }
            if (!model.builtIn) {
                GlassChip("Edit", selected = false, onClick = onEdit)
                GlassChip("Remove", selected = false, onClick = onRemove)
            }
        }
    }
}

private fun stateLabel(row: ModelRow): String = when (row) {
    ModelRow.NotDownloaded -> "Not downloaded"
    is ModelRow.Downloading -> "Downloading ${row.percent}%"
    ModelRow.Ready -> "Ready"
    is ModelRow.Error -> "Error: ${row.message}"
}

private fun memoryLabel(row: ModelRowUi): String? {
    row.model.measuredPeakBytes?.let { return "Used ${formatGb(it)} GB last time" }
    return row.memoryNeedBytes?.let { "Needs about ${formatGb(it)} GB free" }
}

private fun PhoneBrainPrompt.modelId(): String? = when (this) {
    PhoneBrainPrompt.LowSpace -> null
    is PhoneBrainPrompt.MaybeTooBig -> id
    is PhoneBrainPrompt.MeteredWarning -> id
    is PhoneBrainPrompt.ConfirmRemove -> id
}

@Composable
private fun PhoneBrainPromptDialog(p: PhoneBrainPrompt, name: String, phoneBrain: PhoneBrainSettings) {
    val (title, message) = when (p) {
        PhoneBrainPrompt.LowSpace -> "Not enough space" to "Free up storage for this model, then try again."
        is PhoneBrainPrompt.MaybeTooBig -> "Large model" to "$MAY_NOT_FIT. You can still download it and try."
        is PhoneBrainPrompt.MeteredWarning -> "Download on mobile data?" to "$name is a large download. Wi-Fi is better."
        is PhoneBrainPrompt.ConfirmRemove -> "Remove $name?" to "Its downloaded file is deleted too."
    }
    GlassDialog(title, message, onDismiss = phoneBrain::onDismissPrompt) {
        // Cancel is the safe default, so it's the primary button.
        when (p) {
            PhoneBrainPrompt.LowSpace -> PillButton("OK", onClick = phoneBrain::onDismissPrompt)
            is PhoneBrainPrompt.MaybeTooBig, is PhoneBrainPrompt.MeteredWarning -> {
                PillButton("Download anyway", onClick = phoneBrain::onConfirmDownload, primary = false)
                PillButton("Cancel", onClick = phoneBrain::onDismissPrompt)
            }
            is PhoneBrainPrompt.ConfirmRemove -> {
                PillButton("Remove", onClick = phoneBrain::onConfirmRemove, primary = false)
                PillButton("Cancel", onClick = phoneBrain::onDismissPrompt)
            }
        }
    }
}

@Composable
private fun AddModelDialog(phoneBrain: PhoneBrainSettings, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var link by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf<PromptStyle?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val style = picked ?: PromptStyle.guess("$link $name")
    // While saving, the dialog stays: closing it would cancel the save between the model and its token.
    GlassDialog("Add a model", "A download link to a .litertlm file.", onDismiss = { if (!busy) onDone() }, body = {
        LabeledField(
            "Link", link, { link = it; error = null },
            placeholder = "https://…/model.litertlm", keyboardType = KeyboardType.Uri,
        )
        LabeledField("Name (optional)", name, { name = it })
        LabeledField("Hugging Face token (optional)", token, { token = it }, secret = true)
        StylePicker(style) { picked = it }
        error?.let { Text(it, color = ErrorRed, fontSize = 13.sp) }
    }) {
        PillButton("Cancel", onClick = { if (!busy) onDone() }, primary = false)
        PillButton(
            if (busy) "Adding…" else "Add",
            onClick = {
                if (busy) return@PillButton
                busy = true
                scope.launch {
                    try {
                        when (val r = phoneBrain.onAdd(link, name.ifBlank { null }, style, token.ifBlank { null })) {
                            is AddResult.Added -> onDone()
                            is AddResult.Invalid -> error = r.reason
                        }
                    } finally {
                        busy = false
                    }
                }
            },
        )
    }
}

@Composable
private fun EditModelDialog(row: ModelRowUi, phoneBrain: PhoneBrainSettings, onDone: () -> Unit) {
    val g = LocalGlass.current
    val model: LlmModel = row.model
    var name by remember { mutableStateOf(model.name) }
    var style by remember { mutableStateOf(model.style) }
    var newToken by remember { mutableStateOf("") }
    var clearToken by remember { mutableStateOf(false) }
    GlassDialog("Edit model", model.url, onDismiss = onDone, body = {
        LabeledField("Name", name, { name = it })
        StylePicker(style) { style = it }
        if (row.hasToken && !clearToken) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Token saved", color = g.fgMuted, fontSize = 13.sp)
                GlassChip("Clear", selected = false, onClick = { clearToken = true })
            }
        }
        LabeledField(if (row.hasToken) "New token (optional)" else "Hugging Face token (optional)", newToken, { newToken = it }, secret = true)
    }) {
        PillButton("Cancel", onClick = onDone, primary = false)
        PillButton("Save", onClick = {
            val change = when {
                newToken.isNotBlank() -> TokenChange.Set(newToken.trim())
                clearToken -> TokenChange.Clear
                else -> TokenChange.Keep
            }
            phoneBrain.onEdit(model.id, name, style, change)
            onDone()
        })
    }
}

@Composable
private fun StylePicker(style: PromptStyle, onPick: (PromptStyle) -> Unit) {
    val g = LocalGlass.current
    Column {
        Text("Prompt style", color = g.fgMuted, fontSize = 12.sp)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GlassChip("Qwen-style", selected = style == PromptStyle.QWEN, onClick = { onPick(PromptStyle.QWEN) })
            GlassChip("Gemma-style", selected = style == PromptStyle.GEMMA, onClick = { onPick(PromptStyle.GEMMA) })
        }
    }
}

@Composable
private fun LabeledField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    placeholder: String = "",
    secret: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    val g = LocalGlass.current
    val shape = RoundedCornerShape(10.dp)
    Column {
        Text(label, color = g.fgMuted, fontSize = 12.sp)
        Spacer(Modifier.height(6.dp))
        Box(
            Modifier.fillMaxWidth().clip(shape).background(g.lightCard).border(1.dp, g.cardBorder, shape)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, color = g.fgMuted, fontSize = 14.sp)
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                textStyle = TextStyle(color = g.onLightCard, fontSize = 14.sp),
                cursorBrush = SolidColor(g.accent),
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                // A token must not reach the keyboard's suggestions or learned words.
                keyboardOptions = if (secret) {
                    KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
                } else {
                    KeyboardOptions(keyboardType = keyboardType)
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun GlassDialog(
    title: String,
    message: String,
    onDismiss: () -> Unit,
    body: (@Composable () -> Unit)? = null,
    buttons: @Composable () -> Unit,
) {
    val g = LocalGlass.current
    Dialog(onDismissRequest = onDismiss) {
        GlassCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, color = g.fg, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text(message, color = g.fgMuted, fontSize = 14.sp)
                body?.invoke()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    buttons()
                }
            }
        }
    }
}

/** Shown on a row and in the big-model warning before a download. */
const val MAY_NOT_FIT = "This model may not fit in this phone's memory"


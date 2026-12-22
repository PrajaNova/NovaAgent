package com.prajanova.agent.ui.chat

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.prajanova.agent.ui.design.GlassChip
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.GlassPill
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import com.prajanova.agent.ui.design.LocalGlass
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** What the attach menu needs from the chat. */
class AttachActions(
    /** Where the camera app should write a scan. */
    val newScan: () -> Uri,
    val attach: (String) -> Unit,
    val remove: () -> Unit,
    val summarise: () -> Unit,
)

// Some file apps don't know .md and report it as plain bytes; anything unreadable is refused with a message.
private val FILE_TYPES = arrayOf("application/pdf", "text/*", "application/json", "application/octet-stream")

/** Above the agent bar: the attached file (or why it couldn't be attached), and the plus sheet while [menuOpen]. */
@Composable
fun AttachRow(
    state: HomeUiState,
    menuOpen: Boolean,
    onMenuClose: () -> Unit,
    actions: AttachActions,
    modifier: Modifier = Modifier,
    onMakeWidget: () -> Unit = {},
    onCreateImages: () -> Unit = {},
    onCreateVideo: () -> Unit = {},
    onCreateMusic: () -> Unit = {},
    onDeepResearch: () -> Unit = {},
) {
    val photo = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let { actions.attach(it.toString()) } }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { actions.attach(it.toString()) } }
    // Saved: Android may stop NovaAgent while the camera app is open.
    var scan by rememberSaveable { mutableStateOf<String?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        scan?.takeIf { taken }?.let(actions.attach)
        scan = null
    }
    fun launchPicker(launch: () -> Unit) {
        try { launch() } catch (_: ActivityNotFoundException) {}
    }
    fun launchCamera() {
        launchPicker { actions.newScan().let { scan = it.toString(); camera.launch(it) } }
    }
    if (menuOpen) {
        PlusMenuSheet(
            onDismiss = onMenuClose,
            onPhotos = { launchPicker { photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) } },
            onCamera = ::launchCamera,
            onFiles = { launchPicker { file.launch(FILE_TYPES) } },
            onScanPaper = ::launchCamera,
            onMakeWidget = onMakeWidget,
            onCreateImages = onCreateImages,
            onCreateVideo = onCreateVideo,
            onCreateMusic = onCreateMusic,
            onDeepResearch = onDeepResearch,
        )
    }
    val g = LocalGlass.current
    val pillText = state.attachError ?: state.attachment?.takeIf { !state.attachmentIsNew && !state.attaching }?.label
    val showSummarise = state.attachment != null && state.attachmentIsNew && !state.attaching
    if (pillText != null || showSummarise) {
        Row(
            modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (pillText != null) {
                GlassPill(modifier = Modifier.weight(1f, fill = false), contentPadding = PaddingValues(start = 14.dp, end = 2.dp)) {
                    Text(
                        pillText,
                        color = g.fg,
                        fontSize = 13.sp,
                        maxLines = if (state.attachError != null) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Box(
                        Modifier.size(40.dp).clickable(role = Role.Button, onClick = actions.remove),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            GlassIcons.Close,
                            contentDescription = if (state.attachError != null) "Dismiss" else "Remove attachment",
                            tint = g.fg,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
            if (showSummarise) GlassChip("Summarise", selected = true, onClick = actions.summarise)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlusMenuSheet(
    onDismiss: () -> Unit,
    onPhotos: () -> Unit,
    onCamera: () -> Unit,
    onFiles: () -> Unit,
    onScanPaper: () -> Unit,
    onMakeWidget: () -> Unit,
    onCreateImages: () -> Unit,
    onCreateVideo: () -> Unit,
    onCreateMusic: () -> Unit,
    onDeepResearch: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun closeAndRun(after: () -> Unit) {
        if (busy) return
        busy = true
        // Run in finally so a tap interrupting sheetState.hide() still closes the sheet and fires once.
        scope.launch {
            try {
                sheetState.hide()
            } finally {
                if (scope.isActive) {
                    onDismiss()
                    after()
                }
            }
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = NovaColors.surfaceContainer,
        contentColor = NovaColors.onSurface,
        tonalElevation = 0.dp,
        scrimColor = NovaColors.surface.copy(alpha = 0.6f),
        contentWindowInsets = { WindowInsets.navigationBars },
        dragHandle = {
            Box(
                Modifier
                    .padding(top = 16.dp, bottom = 20.dp)
                    .size(width = 40.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(NovaColors.onSurfaceVariant.copy(alpha = 0.4f)),
            )
        },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Max),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PlusTile(GlassIcons.PhotoLibrary, "Photos", { closeAndRun(onPhotos) }, Modifier.weight(1f))
                PlusTile(GlassIcons.PhotoCamera, "Camera", { closeAndRun(onCamera) }, Modifier.weight(1f))
                PlusTile(GlassIcons.Folder, "Files", { closeAndRun(onFiles) }, Modifier.weight(1f))
                PlusTile(GlassIcons.DocumentScanner, "Scan paper", { closeAndRun(onScanPaper) }, Modifier.weight(1f))
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PlusActionRow(
                    icon = GlassIcons.Widgets,
                    title = "Make a widget",
                    subtitle = "Put it on your home screen",
                    onClick = { closeAndRun(onMakeWidget) },
                )
                PlusActionRow(
                    icon = GlassIcons.Image,
                    title = "Create images",
                    subtitle = "Draw and edit",
                    onClick = { closeAndRun(onCreateImages) },
                )
                PlusActionRow(
                    icon = GlassIcons.Movie,
                    title = "Create video",
                    subtitle = "Short clips from words",
                    onClick = { closeAndRun(onCreateVideo) },
                )
                PlusActionRow(
                    icon = GlassIcons.MusicNote,
                    title = "Create music",
                    subtitle = "Make audio tracks",
                    onClick = { closeAndRun(onCreateMusic) },
                )
                PlusActionRow(
                    icon = GlassIcons.NoteAdd,
                    title = "Canvas",
                    subtitle = "Write, code or make slides",
                    enabled = false,
                )
                PlusActionRow(
                    icon = GlassIcons.TravelExplore,
                    title = "Deep research",
                    subtitle = "A full report with sources",
                    onClick = { closeAndRun(onDeepResearch) },
                )
            }
        }
    }
}

@Composable
private fun PlusTile(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxHeight()
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(28.dp))
            .background(NovaColors.surfaceContainerHigh)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = NovaColors.onSurface,
            modifier = Modifier.size(20.dp),
        )
        Text(
            label,
            style = NovaType.labelSm,
            color = NovaColors.onSurface,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun PlusActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    enabled: Boolean = true,
    onClick: () -> Unit = {},
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = NovaColors.onSurface,
            modifier = Modifier.size(20.dp),
        )
        Column {
            Text(
                title,
                style = NovaType.bodyLg,
                color = NovaColors.onSurface,
            )
            Text(
                subtitle,
                style = NovaType.labelSm,
                color = NovaColors.onSurfaceVariant,
            )
        }
    }
}

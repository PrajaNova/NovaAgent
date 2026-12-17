package dev.draco.launcher.ui.home

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.draco.launcher.ui.glass.GlassChip
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.glass.GlassPill
import dev.draco.launcher.ui.theme.LocalGlass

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

/** Above the agent bar: the attach menu while [menuOpen], then the attached file, or why it couldn't be attached. */
@Composable
fun AttachRow(state: HomeUiState, menuOpen: Boolean, onMenuClose: () -> Unit, actions: AttachActions, modifier: Modifier = Modifier) {
    val photo = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let { actions.attach(it.toString()) } }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { actions.attach(it.toString()) } }
    // Saved: Android may stop Draco while the camera app is open.
    var scan by rememberSaveable { mutableStateOf<String?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        scan?.takeIf { taken }?.let(actions.attach)
        scan = null
    }
    fun open(launch: () -> Unit) {
        onMenuClose()
        try { launch() } catch (_: ActivityNotFoundException) {}
    }
    val g = LocalGlass.current
    if (menuOpen) {
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GlassChip("Photo", selected = false, onClick = {
                open { photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            })
            GlassChip("File", selected = false, onClick = { open { file.launch(FILE_TYPES) } })
            GlassChip("Scan paper", selected = false, onClick = {
                open { actions.newScan().let { scan = it.toString(); camera.launch(it) } }
            })
        }
    }
    val text = state.attachError ?: if (state.attaching) "Opening the file…" else state.attachment?.label
    if (text != null) {
        Row(
            modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassPill(modifier = Modifier.weight(1f, fill = false), contentPadding = PaddingValues(start = 14.dp, end = 2.dp)) {
                Text(
                    text,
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
            if (state.attachmentIsNew && !state.attaching) GlassChip("Summarise", selected = true, onClick = actions.summarise)
        }
    }
}

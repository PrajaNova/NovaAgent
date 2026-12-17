package dev.draco.launcher.ui.library

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.models.CardCornerShape
import dev.draco.launcher.ui.models.DracoButtonStyle
import dev.draco.launcher.ui.models.DracoPillButton
import dev.draco.launcher.ui.models.ModelsHeader
import dev.draco.launcher.ui.models.ModelsScaffold
import dev.draco.launcher.ui.theme.DracoColors
import dev.draco.launcher.ui.theme.DracoType

internal data class LibraryContent(
    val documents: List<LibraryDocument> = emptyList(),
    val widgets: List<LibraryWidget> = emptyList(),
    val media: List<LibraryMedia> = emptyList(),
) {
    val isEmpty: Boolean get() = documents.isEmpty() && widgets.isEmpty() && media.isEmpty()
}

internal data class LibraryDocument(
    val title: String,
    val kind: String,
    val icon: ImageVector,
)

internal data class LibraryWidget(
    val title: String,
    val value: String,
    val icon: ImageVector,
    val color: Color,
)

internal sealed interface LibraryMedia {
    data class Image(val bitmap: ImageBitmap? = null, val description: String? = null) : LibraryMedia
    data class Video(val bitmap: ImageBitmap? = null, val description: String? = null) : LibraryMedia
    data class Music(val title: String) : LibraryMedia
}

@Composable
internal fun LibraryScreen(
    content: LibraryContent,
    onMenu: () -> Unit,
    onCreateSomething: () -> Unit,
) {
    ModelsScaffold {
        ModelsHeader(
            title = "Library",
            onBack = onMenu,
            navigationIcon = GlassIcons.Menu,
            navigationDescription = "Open menu",
        )

        if (content.isEmpty) {
            EmptyLibraryState(
                onCreateSomething = onCreateSomething,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        } else {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                if (content.documents.isNotEmpty()) {
                    LibrarySection("Documents") {
                        LibraryGrid(items = content.documents, columns = 2) { doc ->
                            LibraryDocumentCard(doc)
                        }
                    }
                }
                if (content.widgets.isNotEmpty()) {
                    LibrarySection("Widgets") {
                        LibraryGrid(items = content.widgets, columns = 2) { widget ->
                            LibraryWidgetCard(widget)
                        }
                    }
                }
                if (content.media.isNotEmpty()) {
                    LibrarySection("Images, video and music") {
                        LibraryGrid(items = content.media, columns = 3) { item ->
                            LibraryMediaTile(item)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyLibraryState(
    onCreateSomething: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier.padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Box(
                Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(DracoColors.surfaceContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    GlassIcons.Shelves,
                    contentDescription = null,
                    tint = DracoColors.onSurfaceVariant,
                    modifier = Modifier.size(26.dp),
                )
            }

            Column(
                Modifier.widthIn(max = 280.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "Nothing here yet",
                    style = DracoType.titleMd,
                    color = DracoColors.onSurface,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = "Images, widgets, and documents you make with Draco will appear here.",
                    style = DracoType.bodyMd,
                    color = DracoColors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }

            DracoPillButton(
                text = "Create something",
                onClick = onCreateSomething,
                style = DracoButtonStyle.Primary,
                horizontalPadding = 24.dp,
            )
        }
    }
}

@Composable
private fun LibrarySection(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = DracoType.titleMd,
                color = DracoColors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() },
            )
            Box(
                Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .clip(CircleShape)
                    .clickable(enabled = false, role = Role.Button, onClick = {})
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "See all",
                    style = DracoType.labelLg,
                    color = DracoColors.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        content()
    }
}

@Composable
private fun <T> LibraryGrid(
    items: List<T>,
    columns: Int,
    itemContent: @Composable (T) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in items.chunked(columns)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (item in row) {
                    Box(Modifier.weight(1f)) {
                        itemContent(item)
                    }
                }
                repeat(columns - row.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun LibraryDocumentCard(doc: LibraryDocument) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(CardCornerShape)
            .background(DracoColors.surfaceContainer)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            doc.icon,
            contentDescription = null,
            tint = DracoColors.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = doc.title,
            style = DracoType.labelLg,
            color = DracoColors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = doc.kind,
            style = DracoType.labelSm,
            color = DracoColors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun LibraryWidgetCard(widget: LibraryWidget) {
    Column(
        Modifier
            .fillMaxWidth()
            .height(112.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(widget.color)
            .padding(16.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = widget.title,
                style = DracoType.labelLg,
                color = DracoColors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(
                widget.icon,
                contentDescription = null,
                tint = DracoColors.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = widget.value,
            style = DracoType.headlineMd.copy(fontFeatureSettings = "tnum"),
            color = DracoColors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun LibraryMediaTile(item: LibraryMedia) {
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(24.dp))
            .background(DracoColors.surfaceContainer),
    ) {
        when (item) {
            is LibraryMedia.Image -> MediaThumbnail(
                bitmap = item.bitmap,
                description = item.description,
                fallbackIcon = GlassIcons.Image,
            )
            is LibraryMedia.Video -> {
                MediaThumbnail(
                    bitmap = item.bitmap,
                    description = item.description,
                    fallbackIcon = GlassIcons.Movie,
                )
                Icon(
                    GlassIcons.PlayCircle,
                    contentDescription = if (item.bitmap == null) item.description else null,
                    tint = DracoColors.onSurface,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .size(18.dp),
                )
            }
            is LibraryMedia.Music -> Column(
                Modifier
                    .fillMaxSize()
                    .padding(8.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Icon(
                    GlassIcons.MusicNote,
                    contentDescription = null,
                    tint = DracoColors.accent,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = item.title,
                    style = DracoType.labelSm,
                    color = DracoColors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun MediaThumbnail(
    bitmap: ImageBitmap?,
    description: String?,
    fallbackIcon: ImageVector,
) {
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = description,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    } else {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(
                fallbackIcon,
                contentDescription = description,
                tint = DracoColors.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

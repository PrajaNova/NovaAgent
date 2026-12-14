package dev.draco.launcher.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.draco.launcher.apps.AppEntry

/** Long-press menu for an app. Place inside the same Box as the item it anchors to. */
@Composable
fun AppMenu(
    app: AppEntry,
    expanded: Boolean,
    isFavorite: Boolean,
    canAddFavorite: Boolean,
    isHidden: Boolean,
    onDismiss: () -> Unit,
    onToggleFavorite: (AppEntry) -> Unit,
    onToggleHidden: (AppEntry) -> Unit,
    onAppInfo: (AppEntry) -> Unit,
    onUninstall: (AppEntry) -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        MenuItem(
            if (isFavorite) "Remove from favourites" else "Add to favourites",
            enabled = isFavorite || canAddFavorite,
        ) { onDismiss(); onToggleFavorite(app) }
        MenuItem(if (isHidden) "Unhide" else "Hide") { onDismiss(); onToggleHidden(app) }
        MenuItem("App info") { onDismiss(); onAppInfo(app) }
        MenuItem("Uninstall") { onDismiss(); onUninstall(app) }
    }
}

@Composable
private fun MenuItem(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(label) }, enabled = enabled, onClick = onClick)
}

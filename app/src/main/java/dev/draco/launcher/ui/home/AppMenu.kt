package dev.draco.launcher.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.ui.glass.AppIcon
import dev.draco.launcher.ui.glass.GlassCard
import dev.draco.launcher.ui.glass.Tag
import dev.draco.launcher.ui.theme.LocalGlass

/**
 * The single long-press menu for an app, drawn over everything as a glass sheet near the bottom.
 * Tapping outside dismisses it. Back is handled by the caller.
 */
@Composable
fun AppMenu(
    app: AppEntry,
    isFavorite: Boolean,
    canAddFavorite: Boolean,
    isHidden: Boolean,
    onDismiss: () -> Unit,
    onToggleFavorite: (AppEntry) -> Unit,
    onToggleHidden: (AppEntry) -> Unit,
    onAppInfo: (AppEntry) -> Unit,
    onUninstall: (AppEntry) -> Unit,
) {
    val g = LocalGlass.current
    GlassMenuSheet(onDismiss = onDismiss) {
        Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(g.circle), contentAlignment = Alignment.Center) {
                AppIcon(app, size = 24.dp)
            }
            Spacer(Modifier.width(14.dp))
            Text(
                app.label,
                color = g.fg,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (app.isWork) Tag("work", Modifier.padding(start = 8.dp))
            if (isHidden) Tag("hidden", Modifier.padding(start = 8.dp))
        }
        MenuItem(
            if (isFavorite) "Remove from favourites" else "Add to favourites",
            enabled = isFavorite || canAddFavorite,
        ) { onDismiss(); onToggleFavorite(app) }
        MenuItem(if (isHidden) "Unhide" else "Hide") { onDismiss(); onToggleHidden(app) }
        MenuItem("App info") { onDismiss(); onAppInfo(app) }
        MenuItem("Uninstall") { onDismiss(); onUninstall(app) }
    }
}

/** Long-press menu for the home agent bar: Ask Gemini, Send to Claude, Settings. */
@Composable
fun BarMenu(
    onDismiss: () -> Unit,
    onAskGemini: () -> Unit,
    onSendToClaude: () -> Unit,
    onSettings: () -> Unit,
) {
    GlassMenuSheet(onDismiss = onDismiss) {
        MenuItem("Ask Gemini") { onDismiss(); onAskGemini() }
        MenuItem("Send to Claude") { onDismiss(); onSendToClaude() }
        MenuItem("Settings") { onDismiss(); onSettings() }
    }
}

@Composable
private fun GlassMenuSheet(
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.35f))
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)
            // Should the keyboard still be up (it is hidden when the menu opens), stay above it.
            .imePadding(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        GlassCard(
            Modifier
                .navigationBarsPadding()
                .padding(16.dp)
                .fillMaxWidth()
                // Swallow taps on the card so they don't dismiss.
                .clickable(remember { MutableInteractionSource() }, indication = null) {},
        ) {
            Column(Modifier.padding(vertical = 12.dp), content = content)
        }
    }
}

@Composable
private fun MenuItem(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val g = LocalGlass.current
    Text(
        label,
        color = if (enabled) g.fg else g.fgMuted.copy(alpha = 0.4f),
        fontSize = 16.sp,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
    )
}

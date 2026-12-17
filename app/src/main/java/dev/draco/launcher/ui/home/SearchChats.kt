package dev.draco.launcher.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.theme.DracoColors
import dev.draco.launcher.ui.theme.DracoGlow
import dev.draco.launcher.ui.theme.DracoType

/** Full-screen chat search: results at the top, search field anchored above the keyboard. */
@Composable
internal fun SearchChats(
    chats: List<ChatEntry>,
    onBack: () -> Unit,
    onSelectChat: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val queryState = rememberTextFieldState()
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        try { focusRequester.requestFocus() } catch (_: IllegalStateException) {}
        keyboard?.show()
    }

    val query = queryState.text.toString().trim()
    val filtered = if (query.isEmpty()) {
        chats
    } else {
        chats.filter { it.title.contains(query, ignoreCase = true) }
    }

    Box(
        modifier
            .fillMaxSize()
            .background(DracoColors.surface)
            .consumeTouches(),
    ) {
        DracoGlow(Modifier.align(Alignment.BottomCenter))

        Column(
            Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
                .padding(horizontal = 24.dp, vertical = 16.dp),
        ) {
            Column(Modifier.weight(1f).fillMaxWidth()) {
                Text(
                    text = if (query.isEmpty()) "Chats" else "Results",
                    style = DracoType.labelLg,
                    color = DracoColors.onSurfaceVariant,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(8.dp))

                if (filtered.isEmpty()) {
                    Box(
                        Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text(
                            if (chats.isEmpty() && query.isEmpty()) "No chats yet" else "No chats found",
                            style = DracoType.bodyMd,
                            color = DracoColors.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(filtered) { chat ->
                            SearchResultRow(chat = chat, onClick = onSelectChat)
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 48.dp)
                        .clip(CircleShape)
                        .background(DracoColors.surfaceContainer)
                        .pointerInput(Unit) {
                            detectTapGestures {
                                try { focusRequester.requestFocus() } catch (_: IllegalStateException) {}
                                keyboard?.show()
                            }
                        }
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        GlassIcons.Search,
                        contentDescription = null,
                        tint = DracoColors.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                    BasicTextField(
                        state = queryState,
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(focusRequester),
                        textStyle = DracoType.bodyLg.copy(color = DracoColors.onSurface),
                        cursorBrush = SolidColor(DracoColors.primary),
                        lineLimits = TextFieldLineLimits.SingleLine,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        onKeyboardAction = { keyboard?.hide() },
                        decorator = { inner ->
                            Box(contentAlignment = Alignment.CenterStart) {
                                if (queryState.text.isEmpty()) {
                                    Text(
                                        "Search chats",
                                        style = DracoType.bodyLg,
                                        color = DracoColors.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                inner()
                            }
                        },
                    )
                }

                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(DracoColors.surfaceContainer)
                        .clickable(role = Role.Button) {
                            if (queryState.text.isNotEmpty()) {
                                queryState.clearText()
                            } else {
                                onBack()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        GlassIcons.Close,
                        contentDescription = if (queryState.text.isEmpty()) "Close search" else "Clear search",
                        tint = DracoColors.onSurface,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchResultRow(
    chat: ChatEntry,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(28.dp))
            .clickable(role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(
                GlassIcons.ChatBubble,
                contentDescription = null,
                tint = DracoColors.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Text(
                chat.title,
                style = DracoType.bodyLg,
                color = DracoColors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            chat.dateLabel,
            style = DracoType.labelSm.copy(fontFeatureSettings = "tnum"),
            color = DracoColors.onSurfaceVariant,
        )
    }
}

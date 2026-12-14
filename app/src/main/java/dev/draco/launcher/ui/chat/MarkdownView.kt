package dev.draco.launcher.ui.chat

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.draco.launcher.ui.theme.GlassTokens
import dev.draco.launcher.ui.theme.LocalGlass
import kotlinx.coroutines.delay

/** Renders parsed [MdBlock] elements using the launcher's glass colors and typography. */
@Composable
fun MarkdownView(blocks: List<MdBlock>, modifier: Modifier = Modifier) {
    val g = LocalGlass.current
    val context = LocalContext.current

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (block in blocks) {
            when (block) {
                is MdBlock.Paragraph -> RichSpansText(
                    spans = block.spans,
                    color = g.fg,
                    fontSize = 15.sp,
                    lineHeight = 21.sp,
                    glass = g,
                    context = context,
                )

                is MdBlock.Heading -> {
                    val (size, lineHeight) = when (block.level) {
                        1 -> 20.sp to 26.sp
                        2 -> 18.sp to 24.sp
                        3 -> 16.sp to 22.sp
                        else -> 15.sp to 21.sp
                    }
                    RichSpansText(
                        spans = block.spans,
                        color = g.fg,
                        fontSize = size,
                        lineHeight = lineHeight,
                        fontWeight = if (block.level == 1) FontWeight.Bold else FontWeight.SemiBold,
                        glass = g,
                        context = context,
                    )
                }

                is MdBlock.Bullet -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (item in block.items) {
                        Row(verticalAlignment = Alignment.Top) {
                            Text(
                                "•",
                                color = g.fgMuted,
                                fontSize = 15.sp,
                                lineHeight = 21.sp,
                                modifier = Modifier.padding(end = 8.dp),
                            )
                            RichSpansText(
                                spans = item,
                                color = g.fg,
                                fontSize = 15.sp,
                                lineHeight = 21.sp,
                                glass = g,
                                context = context,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                is MdBlock.Numbered -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    block.items.forEachIndexed { idx, item ->
                        Row(verticalAlignment = Alignment.Top) {
                            Text(
                                "${block.start + idx}.",
                                color = g.fgMuted,
                                fontSize = 15.sp,
                                lineHeight = 21.sp,
                                modifier = Modifier.padding(end = 8.dp),
                            )
                            RichSpansText(
                                spans = item,
                                color = g.fg,
                                fontSize = 15.sp,
                                lineHeight = 21.sp,
                                glass = g,
                                context = context,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                is MdBlock.Code -> CodeBlockView(
                    lang = block.lang,
                    text = block.text,
                    glass = g,
                    context = context,
                )

                is MdBlock.Quote -> Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            val stroke = 3.dp.toPx()
                            drawLine(
                                color = g.accent,
                                start = Offset(stroke / 2f, 0f),
                                end = Offset(stroke / 2f, size.height),
                                strokeWidth = stroke,
                            )
                        }
                        .padding(start = 12.dp),
                ) {
                    RichSpansText(
                        spans = block.spans,
                        color = g.fgMuted,
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        glass = g,
                        context = context,
                    )
                }

                MdBlock.Rule -> HorizontalDivider(
                    color = g.cardBorder,
                    thickness = 1.dp,
                )
            }
        }
    }
}

@Composable
private fun CodeBlockView(
    lang: String?,
    text: String,
    glass: GlassTokens,
    context: Context,
) {
    val shape = RoundedCornerShape(12.dp)
    var copied by remember(text) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1500L)
            copied = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(glass.circle)
            .border(1.dp, glass.circleBorder, shape),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = lang?.takeIf { it.isNotBlank() } ?: "code",
                color = glass.fgMuted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (copied) "Copied" else "Copy",
                color = if (copied) glass.accent else glass.fgMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable(role = Role.Button) {
                        context.copyCode(text)
                        copied = true
                    }
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
        HorizontalDivider(color = glass.circleBorder, thickness = 1.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Text(
                text = text,
                color = glass.fg,
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
                lineHeight = 18.sp,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun RichSpansText(
    spans: List<MdSpan>,
    color: Color,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    glass: GlassTokens,
    context: Context,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight? = null,
) {
    val annotated = remember(spans, glass, context) {
        buildAnnotatedString {
            appendSpans(spans, glass, context)
        }
    }
    Text(
        text = annotated,
        color = color,
        fontSize = fontSize,
        lineHeight = lineHeight,
        fontWeight = fontWeight,
        modifier = modifier,
    )
}

private fun AnnotatedString.Builder.appendSpans(
    spans: List<MdSpan>,
    glass: GlassTokens,
    context: Context,
) {
    for (span in spans) {
        when (span) {
            is MdSpan.Text -> append(span.s)
            is MdSpan.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                appendSpans(span.children, glass, context)
            }
            is MdSpan.Italic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendSpans(span.children, glass, context)
            }
            is MdSpan.InlineCode -> withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    background = glass.circle,
                ),
            ) {
                append(span.s)
            }
            is MdSpan.Link -> {
                if (isSafeHttpUrl(span.url)) {
                    withLink(
                        LinkAnnotation.Url(
                            url = span.url,
                            styles = TextLinkStyles(
                                style = SpanStyle(
                                    color = glass.accent,
                                    textDecoration = TextDecoration.Underline,
                                ),
                            ),
                            linkInteractionListener = { openHttpUrl(context, span.url) },
                        ),
                    ) {
                        append(span.text)
                    }
                } else {
                    append(span.text)
                }
            }
        }
    }
}

internal fun isSafeHttpUrl(url: String): Boolean {
    val trimmed = url.trim()
    return trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
}

private fun openHttpUrl(context: Context, url: String) {
    if (!isSafeHttpUrl(url)) return
    val uri = Uri.parse(url.trim())
    val scheme = uri.scheme?.lowercase()
    if (scheme != "http" && scheme != "https") return
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
    } catch (_: SecurityException) {
    }
}

private fun Context.copyCode(text: String) {
    val cm = getSystemService(ClipboardManager::class.java) ?: return
    cm.setPrimaryClip(ClipData.newPlainText("Code", text))
}

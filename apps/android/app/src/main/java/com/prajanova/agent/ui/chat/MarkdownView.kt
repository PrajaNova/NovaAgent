package com.prajanova.agent.ui.chat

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import kotlinx.coroutines.delay
import com.prajanova.agent.voice.MdBlock
import com.prajanova.agent.voice.MdBlockList
import com.prajanova.agent.voice.MdSpan

@Immutable
private data class SpanList(val items: List<MdSpan>)

/** Renders parsed [MdBlockList] elements using NovaAgent colors and typography. */
@Composable
fun MarkdownView(blocks: MdBlockList, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        for (block in blocks.items) {
            when (block) {
                is MdBlock.Paragraph -> RichSpansText(
                    spans = SpanList(block.spans),
                    style = NovaType.bodyMd,
                    color = NovaColors.onSurface,
                )

                is MdBlock.Heading -> {
                    val style = when (block.level) {
                        1 -> NovaType.titleLg
                        2 -> NovaType.titleMd
                        else -> NovaType.bodyMd.copy(fontWeight = FontWeight.Medium)
                    }
                    RichSpansText(
                        spans = SpanList(block.spans),
                        style = style,
                        color = NovaColors.onSurface,
                    )
                }

                is MdBlock.Bullet -> {
                    val circleOffset = with(LocalDensity.current) {
                        ((NovaType.bodyMd.lineHeight.toDp() - 6.dp) / 2f).coerceAtLeast(0.dp)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (item in block.items) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Box(
                                    Modifier
                                        .padding(top = circleOffset)
                                        .size(6.dp)
                                        .border(1.dp, NovaColors.onSurface, CircleShape),
                                )
                                RichSpansText(
                                    spans = SpanList(item),
                                    style = NovaType.bodyMd,
                                    color = NovaColors.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }

                is MdBlock.Numbered -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    block.items.forEachIndexed { idx, item ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Text(
                                text = "${block.start + idx}.",
                                style = NovaType.bodyMd,
                                color = NovaColors.onSurfaceVariant,
                            )
                            RichSpansText(
                                spans = SpanList(item),
                                style = NovaType.bodyMd,
                                color = NovaColors.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                is MdBlock.Code -> CodeBlockView(
                    lang = block.lang,
                    text = block.text,
                )

                is MdBlock.Quote -> Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            val stroke = 3.dp.toPx()
                            drawLine(
                                color = NovaColors.accent,
                                start = Offset(stroke / 2f, 0f),
                                end = Offset(stroke / 2f, size.height),
                                strokeWidth = stroke,
                            )
                        }
                        .padding(start = 12.dp),
                ) {
                    RichSpansText(
                        spans = SpanList(block.spans),
                        style = NovaType.bodyMd,
                        color = NovaColors.onSurfaceVariant,
                    )
                }

                is MdBlock.Table -> TableView(block)

                MdBlock.Rule -> HorizontalDivider(
                    color = NovaColors.surfaceContainerHigh,
                    thickness = 1.dp,
                )
            }
        }
    }
}

@Composable
private fun TableView(table: MdBlock.Table) {
    val colCount = table.header.size
    if (colCount == 0) return
    val scrollColumns = colCount > 3
    val colWeights = remember(table) {
        if (scrollColumns) {
            null
        } else {
            FloatArray(colCount) { col ->
                var longest = longestWordLength(table.header[col])
                for (row in table.rows) {
                    val cell = row.getOrNull(col) ?: continue
                    longest = maxOf(longest, longestWordLength(cell))
                }
                longest.coerceIn(6, 14).toFloat()
            }
        }
    }

    @Composable
    fun TableRow(cells: List<List<MdSpan>>, isHeader: Boolean) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) {
            for (col in 0 until colCount) {
                val cell = cells.getOrElse(col) { emptyList() }
                val widthModifier = if (colWeights != null) {
                    Modifier.weight(colWeights[col])
                } else {
                    Modifier.width(120.dp)
                }
                val cellModifier = widthModifier.padding(
                    top = 8.dp,
                    bottom = 8.dp,
                    end = if (col < colCount - 1) 8.dp else 0.dp,
                )
                val style = if (isHeader || col == 0) NovaType.labelLg else NovaType.bodyMd
                RichSpansText(
                    spans = SpanList(cell),
                    style = style,
                    color = NovaColors.onSurface,
                    modifier = cellModifier,
                )
            }
        }
    }

    val body: @Composable () -> Unit = {
        Column(
            modifier = if (scrollColumns) Modifier.width(120.dp * colCount) else Modifier.fillMaxWidth(),
        ) {
            TableRow(cells = table.header, isHeader = true)
            HorizontalDivider(color = NovaColors.surfaceContainerHigh, thickness = 1.dp)
            for (row in table.rows) {
                TableRow(cells = row, isHeader = false)
                HorizontalDivider(color = NovaColors.surfaceContainerHigh, thickness = 1.dp)
            }
        }
    }

    if (scrollColumns) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
        ) {
            body()
        }
    } else {
        body()
    }
}

private fun longestWordLength(spans: List<MdSpan>): Int {
    val sb = StringBuilder()
    appendPlainText(spans, sb)
    var max = 0
    var cur = 0
    for (i in 0 until sb.length) {
        if (sb[i].isWhitespace()) {
            if (cur > max) max = cur
            cur = 0
        } else {
            cur++
        }
    }
    return maxOf(max, cur)
}

private fun appendPlainText(spans: List<MdSpan>, out: StringBuilder) {
    for (span in spans) {
        when (span) {
            is MdSpan.Text -> out.append(span.s)
            is MdSpan.Bold -> appendPlainText(span.children, out)
            is MdSpan.Italic -> appendPlainText(span.children, out)
            is MdSpan.InlineCode -> out.append(span.s)
            is MdSpan.Link -> out.append(span.text)
        }
    }
}

@Composable
private fun CodeBlockView(
    lang: String?,
    text: String,
) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(12.dp)
    var copyTick by remember(text) { mutableIntStateOf(0) }
    val copied = copyTick > 0

    LaunchedEffect(copyTick) {
        if (copyTick > 0) {
            delay(1500L)
            copyTick = 0
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(NovaColors.surfaceContainerHigh),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = lang?.takeIf { it.isNotBlank() } ?: "code",
                color = NovaColors.onSurfaceVariant,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (copied) "Copied" else "Copy",
                color = if (copied) NovaColors.accent else NovaColors.onSurfaceVariant,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable(role = Role.Button) {
                        context.copyCode(text)
                        copyTick++
                    }
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
        HorizontalDivider(color = NovaColors.surfaceContainer, thickness = 1.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Text(
                text = text,
                color = NovaColors.onSurface,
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
    spans: SpanList,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val annotated = remember(spans, context) {
        buildAnnotatedString {
            appendSpans(spans.items, context)
        }
    }
    Text(
        text = annotated,
        style = style,
        color = color,
        modifier = modifier,
    )
}

private fun AnnotatedString.Builder.appendSpans(
    spans: List<MdSpan>,
    context: Context,
) {
    for (span in spans) {
        when (span) {
            is MdSpan.Text -> append(span.s)
            is MdSpan.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.Medium)) {
                appendSpans(span.children, context)
            }
            is MdSpan.Italic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendSpans(span.children, context)
            }
            is MdSpan.InlineCode -> withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    background = NovaColors.surfaceContainerHigh,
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
                                    color = NovaColors.accent,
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

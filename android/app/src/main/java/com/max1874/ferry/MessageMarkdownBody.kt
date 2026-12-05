package com.max1874.ferry

import android.content.ActivityNotFoundException
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal data class MarkdownLinkBounds(val url: String, val bounds: Rect)
internal data class MarkdownBlockBounds(
    val position: LayoutBoundsHolder,
    val links: List<MarkdownLinkBounds>,
    val clips: List<LayoutBoundsHolder>,
)

/** Link-card admission follows actual laid-out link labels, including a horizontally scrolled table's clip. */
internal class MarkdownGeometry {
    val blocks = mutableStateMapOf<Int, MarkdownBlockBounds>()

    fun visible(url: String, viewport: LayoutBoundsHolder): Boolean {
        val outer = viewport.bounds?.boundsInRoot ?: return false
        return blocks.values.any { block ->
            val origin = block.position.bounds?.positionInRoot ?: return@any false
            var clip = outer
            for (holder in block.clips) {
                val next = holder.bounds?.boundsInRoot ?: return@any false
                clip = clip.intersect(next)
            }
            if (clip.width <= 0f || clip.height <= 0f) return@any false
            block.links.any { link ->
                val range = link.bounds
                link.url == url && range.top + origin.y < clip.bottom && range.bottom + origin.y > clip.top &&
                    range.left + origin.x < clip.right && range.right + origin.x > clip.left
            }
        }
    }
}

private val LocalMarkdownClips = staticCompositionLocalOf<List<LayoutBoundsHolder>> { emptyList() }

@Composable
internal fun MarkdownMessageBody(document: MessageMarkdown, display: DisplayOptions, interactive: Boolean,
                                 geometry: MarkdownGeometry? = null, failed: (Boolean) -> Unit = {}) {
    val handler = LocalUriHandler.current
    val report by rememberUpdatedState(failed)
    val open = remember(handler, document) {
        { url: String ->
            report(false)
            try { handler.openUri(url) }
            catch (_: IllegalArgumentException) { report(true) }
            catch (_: ActivityNotFoundException) { report(true) }
            catch (_: SecurityException) { report(true) }
        }
    }
    key(document) {
        MarkdownBlocks(document.blocks, display, interactive, geometry, open, 0)
    }
}

@Composable
private fun MarkdownBlocks(blocks: List<MarkdownBlock>, display: DisplayOptions, interactive: Boolean,
                           geometry: MarkdownGeometry?, open: (String) -> Unit, depth: Int, tight: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(if (tight) 2.dp else 8.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MarkdownBlock.Prose -> {
                    val scale = when (block.heading) { 1 -> 1.7f; 2 -> 1.5f; 3 -> 1.3f; 4 -> 1.15f; 5 -> 1.05f; else -> 1f }
                    MarkdownTextLeaf(block.id, block.content, display, interactive, geometry, open,
                        modifier = if (block.heading != 0) Modifier.semantics { heading() } else Modifier,
                        scale = scale, bold = block.heading != 0)
                }
                is MarkdownBlock.Code -> Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = .75f)) {
                    Column(Modifier.padding(10.dp)) {
                        if (block.language.isNotEmpty()) Text(block.language, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(block.text, Modifier.horizontalScroll(rememberScrollState()),
                            fontFamily = FontFamily.Monospace, fontSize = display.size.sp.sp,
                            lineHeight = (display.size.sp + 7).sp, softWrap = false)
                    }
                }
                is MarkdownBlock.Quote -> if (depth < 4) Row(Modifier.height(IntrinsicSize.Min)) {
                    Box(Modifier.width(3.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outlineVariant))
                    Box(Modifier.padding(start = 10.dp)) {
                        MarkdownBlocks(block.children, display, interactive, geometry, open, depth + 1)
                    }
                } else {
                    // Keep deep content legible on narrow screens after the visible indentation budget is used.
                    MarkdownBlocks(block.children, display, interactive, geometry, open, depth + 1)
                }
                is MarkdownBlock.Listing -> Column(verticalArrangement = Arrangement.spacedBy(if (block.tight) 2.dp else 8.dp)) {
                    block.items.forEach { item ->
                        if (depth < 4) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            MarkdownMarker(item, display)
                            Box(Modifier.weight(1f, fill = false)) {
                                MarkdownBlocks(item.children, display, interactive, geometry, open, depth + 1, block.tight)
                            }
                        } else Column {
                            MarkdownMarker(item, display)
                            MarkdownBlocks(item.children, display, interactive, geometry, open, depth + 1, block.tight)
                        }
                    }
                }
                is MarkdownBlock.Table -> MarkdownTable(block, display, interactive, geometry, open)
                MarkdownBlock.Rule -> HorizontalDivider(Modifier.padding(vertical = 4.dp))
            }
        }
    }
}

@Composable
private fun MarkdownMarker(item: MarkdownListItem, display: DisplayOptions) {
    Text(markdownListMarker(item), Modifier.widthIn(min = 24.dp).then(
        if (item.checked != null) Modifier.semantics {
            role = Role.Checkbox
            stateDescription = if (item.checked) "Completed task" else "Incomplete task"
        } else Modifier),
        fontSize = display.size.sp.sp, lineHeight = (display.size.sp + 7).sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun MarkdownTable(table: MarkdownBlock.Table, display: DisplayOptions, interactive: Boolean,
                          geometry: MarkdownGeometry?, open: (String) -> Unit) {
    val clip = remember { LayoutBoundsHolder() }
    val columns = table.rows.maxOfOrNull { it.size } ?: return
    // Normal tables use readable, wrapping cells. Extremely wide tables still stay inside Compose's layout bounds.
    val cellWidth = minOf(160f, 10_000f / columns).dp
    val clips = LocalMarkdownClips.current + clip
    Box(Modifier.fillMaxWidth().layoutBounds(clip)) {
        CompositionLocalProvider(LocalMarkdownClips provides clips) {
            Column(Modifier.horizontalScroll(rememberScrollState())) {
                table.rows.forEach { row ->
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        row.forEach { cell ->
                            Box(Modifier.width(cellWidth).fillMaxHeight()
                                .background(if (cell.header) MaterialTheme.colorScheme.surface.copy(alpha = .6f)
                                    else androidx.compose.ui.graphics.Color.Transparent)
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant).padding(8.dp)) {
                                MarkdownTextLeaf(cell.id, cell.content, display, interactive, geometry, open,
                                    Modifier.fillMaxWidth(), bold = cell.header, align = when (cell.alignment) {
                                        MarkdownAlignment.Left -> TextAlign.Start
                                        MarkdownAlignment.Center -> TextAlign.Center
                                        MarkdownAlignment.Right -> TextAlign.End
                                    })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MarkdownTextLeaf(id: Int, content: MarkdownContent, display: DisplayOptions, interactive: Boolean,
                             geometry: MarkdownGeometry?, open: (String) -> Unit, modifier: Modifier = Modifier,
                             scale: Float = 1f, bold: Boolean = false, align: TextAlign = TextAlign.Start) {
    val colors = MaterialTheme.colorScheme
    val styled = remember(content, colors, interactive, open) {
        AnnotatedString.Builder(content.text).apply {
            for (span in content.styles) addStyle(when (span.kind) {
                MarkdownStyleKind.Strong -> SpanStyle(fontWeight = FontWeight.Bold)
                MarkdownStyleKind.Emphasis -> SpanStyle(fontStyle = FontStyle.Italic)
                MarkdownStyleKind.Strike -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                MarkdownStyleKind.Code -> SpanStyle(fontFamily = FontFamily.Monospace, background = colors.surface.copy(alpha = .65f))
            }, span.start, span.end)
            val linkStyle = SpanStyle(color = colors.primary)
            for (link in content.links) {
                addStyle(SpanStyle(textDecoration = TextDecoration.Underline), link.start, link.end)
                if (interactive) addLink(LinkAnnotation.Url(link.url, TextLinkStyles(linkStyle)) { open(link.url) }, link.start, link.end)
                else addStyle(linkStyle, link.start, link.end)
            }
            for (strike in content.styles.filter { it.kind == MarkdownStyleKind.Strike }) for (link in content.links) {
                val start = maxOf(strike.start, link.start)
                val end = minOf(strike.end, link.end)
                if (start < end) addStyle(SpanStyle(textDecoration = TextDecoration.combine(listOf(
                    TextDecoration.LineThrough, TextDecoration.Underline))), start, end)
            }
        }.toAnnotatedString()
    }
    val position = remember { LayoutBoundsHolder() }
    val clips = LocalMarkdownClips.current
    var layout by remember(content) { mutableStateOf<TextLayoutResult?>(null) }
    // Enabling previews may not change text metrics. Reuse the actual last layout when the registry becomes active.
    DisposableEffect(geometry, id, layout, clips) {
        val measured = layout
        val entry = if (measured == null) null else MarkdownBlockBounds(position, content.links.filter { it.preview }.map { link ->
            MarkdownLinkBounds(link.url, measured.getPathForRange(link.start, link.end).getBounds())
        }, clips)
        if (geometry != null && entry != null && entry.links.isNotEmpty()) geometry.blocks[id] = entry
        onDispose { if (geometry != null && geometry.blocks[id] == entry) geometry.blocks.remove(id) }
    }
    Text(styled, modifier.layoutBounds(position), fontSize = (display.size.sp * scale).sp,
        lineHeight = ((display.size.sp + 7) * scale).sp, fontWeight = if (bold) FontWeight.Bold else null,
        textAlign = align, onTextLayout = { layout = it })
}

package com.max1874.ferry

import org.commonmark.ext.autolink.AutolinkExtension
import org.commonmark.ext.autolink.AutolinkType
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.*
import org.commonmark.parser.Parser
import java.net.URI
import java.net.URISyntaxException
import java.util.ArrayDeque

/** Rendering data only. The posted source remains the authority for Copy, editing, search and forwarding. */
internal data class MessageMarkdown(val blocks: List<MarkdownBlock>, val literalFallback: Boolean = false) {
    fun links(): List<MarkdownLink> = buildList {
        fun visit(block: MarkdownBlock) {
            when (block) {
                is MarkdownBlock.Prose -> addAll(block.content.links)
                is MarkdownBlock.Quote -> block.children.forEach(::visit)
                is MarkdownBlock.Listing -> block.items.forEach { it.children.forEach(::visit) }
                is MarkdownBlock.Table -> block.rows.forEach { row -> row.forEach { addAll(it.content.links) } }
                is MarkdownBlock.Code, MarkdownBlock.Rule -> Unit
            }
        }
        blocks.forEach(::visit)
    }
}

internal sealed interface MarkdownBlock {
    data class Prose(val id: Int, val content: MarkdownContent, val heading: Int = 0) : MarkdownBlock
    data class Code(val id: Int, val text: String, val language: String = "") : MarkdownBlock
    data class Quote(val children: List<MarkdownBlock>) : MarkdownBlock
    data class Listing(val items: List<MarkdownListItem>, val tight: Boolean) : MarkdownBlock
    data class Table(val rows: List<List<MarkdownCell>>) : MarkdownBlock
    data object Rule : MarkdownBlock
}
internal data class MarkdownListItem(val marker: String, val checked: Boolean?, val children: List<MarkdownBlock>)
internal fun markdownListMarker(item: MarkdownListItem): String {
    val checked = item.checked ?: return item.marker
    return (if (item.marker == "•") "" else item.marker + " ") + if (checked) "☑" else "☐"
}
internal data class MarkdownCell(val id: Int, val content: MarkdownContent, val header: Boolean, val alignment: MarkdownAlignment)
internal enum class MarkdownAlignment { Left, Center, Right }
internal data class MarkdownContent(val text: String, val styles: List<MarkdownStyle> = emptyList(), val links: List<MarkdownLink> = emptyList())
internal data class MarkdownStyle(val start: Int, val end: Int, val kind: MarkdownStyleKind)
internal enum class MarkdownStyleKind { Strong, Emphasis, Strike, Code }
internal data class MarkdownLink(val start: Int, val end: Int, val url: String, val preview: Boolean = true)

internal const val MARKDOWN_MAX_BYTES = 64 * 1024
internal const val MARKDOWN_MAX_DEPTH = 64
internal const val MARKDOWN_MAX_NODES = 8192

private val messageMarkdownParser: Parser = Parser.builder().extensions(listOf(
    AutolinkExtension.builder().linkTypes(AutolinkType.URL, AutolinkType.WWW).build(),
    StrikethroughExtension.create(), TablesExtension.create(), TaskListItemsExtension.create(),
)).maxOpenBlockParsers(MARKDOWN_MAX_DEPTH + 1).maxInlineNesting(MARKDOWN_MAX_DEPTH + 1).build()

/** No HTML engine, remote images, host resolution, or network request is involved in parsing. */
internal fun parseMessageMarkdown(source: String): MessageMarkdown {
    fun literal() = MessageMarkdown(listOf(MarkdownBlock.Prose(0, MarkdownContent(source))), literalFallback = true)
    if (source.length > MARKDOWN_MAX_BYTES || source.toByteArray(Charsets.UTF_8).size > MARKDOWN_MAX_BYTES) return literal()
    return try {
        val root = messageMarkdownParser.parse(source)
        if (!withinMarkdownBounds(root)) literal() else MarkdownConverter().document(root)
    } catch (_: RuntimeException) {
        literal()
    } catch (_: StackOverflowError) {
        // Keep the complete source readable if a future parser regression defeats its own nesting limit.
        literal()
    }
}

private fun withinMarkdownBounds(root: Node): Boolean {
    val waiting = ArrayDeque<Pair<Node, Int>>()
    waiting.add(root to 0)
    var count = 0
    while (waiting.isNotEmpty()) {
        val (node, depth) = waiting.removeLast()
        if (++count > MARKDOWN_MAX_NODES || depth > MARKDOWN_MAX_DEPTH) return false
        var child = node.firstChild
        while (child != null) {
            waiting.add(child to depth + 1)
            child = child.next
        }
    }
    return true
}

/** Explicit actions keep the same http(s)-only boundary as plain message links, including LAN addresses. */
internal fun safeMarkdownDestination(value: String): String? {
    if (value.isEmpty() || value.length > 4096 || value.toByteArray(Charsets.UTF_8).size > 4096 || value.any {
        it.isWhitespace() || it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
    }) return null
    val uri = try { URI(value) } catch (_: URISyntaxException) { return null }
    if (!uri.scheme.equals("http", true) && !uri.scheme.equals("https", true)) return null
    if (uri.host.isNullOrEmpty() || uri.rawUserInfo != null || uri.port !in -1..65535 || '%' in uri.rawAuthority) return null
    return value
}

/** Cards still need the server's existing literal token admission. Markdown cannot create a new fetch target. */
internal fun markdownPreviewLinks(source: String, document: MessageMarkdown): List<MessageLink> {
    if (document.literalFallback) return emptyList()
    val visible = document.links().asSequence().filter { it.preview }.map { it.url }.toSet()
    return messageLinks(source).filter { it.url in visible }
}

private class MarkdownConverter {
    private var nextId = 0

    fun document(root: Node) = MessageMarkdown(blocks(root))

    private fun children(node: Node): List<Node> = buildList {
        var child = node.firstChild
        while (child != null) { add(child); child = child.next }
    }

    private fun blocks(parent: Node): List<MarkdownBlock> = children(parent).mapNotNull { node ->
        when (node) {
            is Paragraph -> MarkdownBlock.Prose(nextId++, inline(node))
            is Heading -> MarkdownBlock.Prose(nextId++, inline(node), node.level)
            is FencedCodeBlock -> MarkdownBlock.Code(nextId++, node.literal.removeSuffix("\n"), node.info.orEmpty().trim())
            is IndentedCodeBlock -> MarkdownBlock.Code(nextId++, node.literal.removeSuffix("\n"))
            is HtmlBlock -> MarkdownBlock.Prose(nextId++, MarkdownContent(node.literal.removeSuffix("\n")))
            is BlockQuote -> MarkdownBlock.Quote(blocks(node))
            is ListBlock -> {
                val start = (node as? OrderedList)?.markerStartNumber
                val delimiter = (node as? OrderedList)?.markerDelimiter ?: "."
                val items = children(node).filterIsInstance<ListItem>().mapIndexed { index, item ->
                    val task = children(item).filterIsInstance<TaskListItemMarker>().firstOrNull()
                    val marker = if (start == null) "•" else (start.toLong() + index).toString() + delimiter
                    MarkdownListItem(marker, task?.isChecked, blocks(item))
                }
                MarkdownBlock.Listing(items, node.isTight)
            }
            is TableBlock -> {
                val rows = children(node).flatMap(::children).filterIsInstance<TableRow>().map { row ->
                    children(row).filterIsInstance<TableCell>().map { cell ->
                        MarkdownCell(nextId++, inline(cell), cell.isHeader, when (cell.alignment) {
                            TableCell.Alignment.CENTER -> MarkdownAlignment.Center
                            TableCell.Alignment.RIGHT -> MarkdownAlignment.Right
                            else -> MarkdownAlignment.Left
                        })
                    }
                }
                MarkdownBlock.Table(rows)
            }
            is ThematicBreak -> MarkdownBlock.Rule
            is LinkReferenceDefinition, is TaskListItemMarker -> null
            else -> throw IllegalArgumentException("Unsupported Markdown block")
        }
    }

    private fun inline(parent: Node): MarkdownContent {
        val text = StringBuilder()
        val styles = mutableListOf<MarkdownStyle>()
        val links = mutableListOf<MarkdownLink>()
        var imageDepth = 0
        var linkDepth = 0
        fun styled(kind: MarkdownStyleKind, content: () -> Unit) {
            val start = text.length
            content()
            if (text.length > start) styles += MarkdownStyle(start, text.length, kind)
        }
        fun containsImage(node: Node): Boolean = node is Image || children(node).any(::containsImage)
        fun visit(node: Node) {
            when (node) {
                is Text -> text.append(node.literal)
                is SoftLineBreak, is HardLineBreak -> text.append('\n')
                is HtmlInline -> text.append(node.literal)
                is Code -> styled(MarkdownStyleKind.Code) { text.append(node.literal) }
                is StrongEmphasis -> styled(MarkdownStyleKind.Strong) { children(node).forEach(::visit) }
                is Emphasis -> styled(MarkdownStyleKind.Emphasis) { children(node).forEach(::visit) }
                is Strikethrough -> styled(MarkdownStyleKind.Strike) { children(node).forEach(::visit) }
                is Link -> {
                    val start = text.length
                    linkDepth++
                    children(node).forEach(::visit)
                    linkDepth--
                    val url = safeMarkdownDestination(node.destination)
                    if (url != null && text.length > start && imageDepth == 0 && linkDepth == 0)
                        links += MarkdownLink(start, text.length, url, preview = !containsImage(node))
                }
                is Image -> {
                    val start = text.length
                    text.append("Image: ")
                    val altStart = text.length
                    // Alt text is displayed; no image loader is created for this node.
                    imageDepth++
                    children(node).forEach(::visit)
                    imageDepth--
                    if (text.length == altStart) text.append("open image")
                    val url = safeMarkdownDestination(node.destination)
                    if (url != null && imageDepth == 0 && linkDepth == 0) links += MarkdownLink(start, text.length, url, preview = false)
                }
                is TaskListItemMarker, is LinkReferenceDefinition -> Unit
                else -> throw IllegalArgumentException("Unsupported Markdown inline")
            }
        }
        children(parent).forEach(::visit)
        return MarkdownContent(text.toString(), styles, links)
    }
}

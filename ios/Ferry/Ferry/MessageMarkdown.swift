import Foundation
import SwiftUI
import cmark_gfm
import cmark_gfm_extensions

/// Presentation only. The message payload remains the authority for editing, copying and forwarding.
struct MessageMarkdown {
    indirect enum Block: Equatable {
        case paragraph(AttributedString)
        case heading(Int, AttributedString)
        case code(String)
        case literal(String)
        case quote([Block])
        case list(start: Int?, tight: Bool, items: [Item])
        case table(columns: [Column], header: [AttributedString], rows: [[AttributedString]])
        case divider
    }

    struct Item: Equatable {
        let checked: Bool?
        let blocks: [Block]
    }

    enum Column: Equatable { case leading, center, trailing }

    static let maximumBytes = 65_536
    static let maximumDepth = 64
    static let maximumNodes = 8192
    let blocks: [Block]
    /// Only links actually rendered as links can authorize an existing raw-source preview candidate.
    let previewLinks: Set<String>
    let literalFallback: Bool

    init(_ source: String) {
        guard source.utf8.count <= Self.maximumBytes else {
            blocks = [.literal(source)]; previewLinks = []; literalFallback = true
            return
        }
        do {
            var parser = MessageMarkdownParser()
            blocks = try parser.parse(source)
            previewLinks = parser.previewLinks
            literalFallback = false
        } catch {
            // Resource limits or an unsupported node never discard any source or authorize a fetch.
            blocks = [.literal(source)]; previewLinks = []; literalFallback = true
        }
    }

    static func safeLink(_ destination: String) -> URL? {
        guard !destination.isEmpty, destination.utf8.count <= 4096,
              LocalSiteLink.describe(Substring(destination)) != nil else { return nil }
        // Provider recognition may canonicalize lookup URLs. A tap keeps the exact validated destination.
        return URL(string: destination)
    }

    func permitsPreview(_ token: String) -> Bool {
        guard let url = Self.safeLink(token) else { return false }
        return previewLinks.contains(url.absoluteString)
    }
}

/// Direct cmark-gfm avoids an intermediate AST and enables all of the required GFM extensions.
/// Pointers are confined to one synchronous parse and freed before any view receives the value model.
@MainActor private struct MessageMarkdownParser {
    private typealias Node = UnsafeMutablePointer<cmark_node>
    private enum Failure: Error { case parser, limit, unsupported }
    private static let registered: Void = { cmark_gfm_core_extensions_ensure_registered() }()
    private var nodes = 0
    private(set) var previewLinks = Set<String>()

    mutating func parse(_ source: String) throws -> [MessageMarkdown.Block] {
        _ = Self.registered
        // Smart punctuation and non-GFM table spans deliberately remain disabled.
        guard let parser = cmark_parser_new(CMARK_OPT_VALIDATE_UTF8) else {
            throw Failure.parser
        }
        defer { cmark_parser_free(parser) }
        for name in ["table", "strikethrough", "tasklist", "autolink"] {
            guard let ext = cmark_find_syntax_extension(name),
                  cmark_parser_attach_syntax_extension(parser, ext) != 0 else { throw Failure.parser }
        }
        source.withCString { cmark_parser_feed(parser, $0, source.utf8.count) }
        guard let root = cmark_parser_finish(parser) else { throw Failure.parser }
        defer { cmark_node_free(root) }
        try visit(root, depth: 0)
        return try blocks(root, depth: 1)
    }

    private mutating func visit(_ node: Node, depth: Int) throws {
        guard depth <= MessageMarkdown.maximumDepth, nodes < MessageMarkdown.maximumNodes else { throw Failure.limit }
        nodes += 1
    }

    private mutating func blocks(_ parent: Node, depth: Int) throws -> [MessageMarkdown.Block] {
        var result: [MessageMarkdown.Block] = []
        var cursor = cmark_node_first_child(parent)
        while let node = cursor {
            result.append(try block(node, depth: depth))
            cursor = cmark_node_next(node)
        }
        return result
    }

    private mutating func block(_ node: Node, depth: Int) throws -> MessageMarkdown.Block {
        try visit(node, depth: depth)
        switch typeName(node) {
        case "paragraph": return .paragraph(try inlines(node, depth: depth + 1))
        case "heading": return .heading(Int(cmark_node_get_heading_level(node)), try inlines(node, depth: depth + 1))
        case "code_block": return .code(literal(node))
        case "html_block": return .literal(literal(node))
        case "thematic_break": return .divider
        case "block_quote": return .quote(try blocks(node, depth: depth + 1))
        case "list":
            var items: [MessageMarkdown.Item] = []
            var cursor = cmark_node_first_child(node)
            while let item = cursor {
                try visit(item, depth: depth + 1)
                let type = typeName(item)
                guard type == "item" || type == "tasklist" else { throw Failure.unsupported }
                let checked: Bool? = type == "tasklist" ? cmark_gfm_extensions_get_tasklist_item_checked(item) : nil
                items.append(.init(checked: checked, blocks: try blocks(item, depth: depth + 2)))
                cursor = cmark_node_next(item)
            }
            let start: Int? = cmark_node_get_list_type(node) == CMARK_ORDERED_LIST ? Int(cmark_node_get_list_start(node)) : nil
            return .list(start: start, tight: cmark_node_get_list_tight(node) != 0, items: items)
        case "table":
            let count = Int(cmark_gfm_extensions_get_table_columns(node))
            guard count > 0, count <= MessageMarkdown.maximumNodes,
                  let alignment = cmark_gfm_extensions_get_table_alignments(node) else { throw Failure.unsupported }
            let columns: [MessageMarkdown.Column] = (0..<count).map {
                switch alignment[$0] { case 99: .center; case 114: .trailing; default: .leading }
            }
            var header: [AttributedString] = [], rows: [[AttributedString]] = []
            var rowCursor = cmark_node_first_child(node)
            while let row = rowCursor {
                try visit(row, depth: depth + 1)
                var cells: [AttributedString] = []
                var cellCursor = cmark_node_first_child(row)
                while let cell = cellCursor {
                    try visit(cell, depth: depth + 2)
                    cells.append(try inlines(cell, depth: depth + 3))
                    cellCursor = cmark_node_next(cell)
                }
                guard cells.count == count else { throw Failure.unsupported }
                if cmark_gfm_extensions_get_table_row_is_header(row) != 0 { header = cells }
                else { rows.append(cells) }
                rowCursor = cmark_node_next(row)
            }
            return .table(columns: columns, header: header, rows: rows)
        default: throw Failure.unsupported
        }
    }

    private mutating func inlines(_ parent: Node, depth: Int, traits: InlinePresentationIntent = [],
                                  authorizePreviews: Bool = true) throws -> AttributedString {
        var result = AttributedString()
        var cursor = cmark_node_first_child(parent)
        while let node = cursor {
            result.append(try inline(node, depth: depth, traits: traits, authorizePreviews: authorizePreviews))
            cursor = cmark_node_next(node)
        }
        return result
    }

    private mutating func inline(_ node: Node, depth: Int, traits: InlinePresentationIntent,
                                 authorizePreviews: Bool) throws -> AttributedString {
        try visit(node, depth: depth)
        switch typeName(node) {
        case "text": return span(literal(node), traits: traits)
        case "softbreak", "linebreak": return span("\n", traits: traits)
        case "code": return span(literal(node), traits: traits.union(.code))
        case "html_inline": return span(literal(node), traits: traits)
        case "emph": return try inlines(node, depth: depth + 1, traits: traits.union(.emphasized), authorizePreviews: authorizePreviews)
        case "strong": return try inlines(node, depth: depth + 1, traits: traits.union(.stronglyEmphasized), authorizePreviews: authorizePreviews)
        case "strikethrough": return try inlines(node, depth: depth + 1, traits: traits.union(.strikethrough), authorizePreviews: authorizePreviews)
        case "link":
            var label = try inlines(node, depth: depth + 1, traits: traits, authorizePreviews: authorizePreviews)
            if let raw = cmark_node_get_url(node), let url = MessageMarkdown.safeLink(String(cString: raw)) {
                label.link = url
                if authorizePreviews, !label.characters.isEmpty, !containsImage(node) { previewLinks.insert(url.absoluteString) }
            } else { label.link = nil }
            return label
        case "image":
            let alt = try inlines(node, depth: depth + 1, traits: [], authorizePreviews: false)
            let description = String(alt.characters)
            var label = span(description.isEmpty ? "Image" : "Image: " + description, traits: traits)
            if let raw = cmark_node_get_url(node) { label.link = MessageMarkdown.safeLink(String(cString: raw)) }
            return label
        default: throw Failure.unsupported
        }
    }

    private func containsImage(_ node: Node) -> Bool {
        if cmark_node_get_type(node) == CMARK_NODE_IMAGE { return true }
        var cursor = cmark_node_first_child(node)
        while let child = cursor {
            if containsImage(child) { return true }
            cursor = cmark_node_next(child)
        }
        return false
    }

    private func span(_ text: String, traits: InlinePresentationIntent) -> AttributedString {
        var value = AttributedString(text)
        if !traits.isEmpty { value.inlinePresentationIntent = traits }
        return value
    }

    private func literal(_ node: Node) -> String {
        cmark_node_get_literal(node).map { String(cString: $0) } ?? ""
    }

    private func typeName(_ node: Node) -> String {
        cmark_node_get_type_string(node).map { String(cString: $0) } ?? ""
    }
}

struct MessageMarkdownView: View {
    let content: MessageMarkdown

    var body: some View {
        MessageMarkdownBlocks(blocks: content.blocks)
            .multilineTextAlignment(.leading)
    }
}

private struct MessageMarkdownBlocks: View {
    let blocks: [MessageMarkdown.Block]
    var spacing: CGFloat = 8
    var depth = 0

    var body: some View {
        VStack(alignment: .leading, spacing: spacing) {
            ForEach(blocks.indices, id: \.self) { index in
                MessageMarkdownBlock(block: blocks[index], depth: depth)
            }
        }
    }
}

private struct MessageMarkdownBlock: View {
    let block: MessageMarkdown.Block
    let depth: Int
    @Environment(\.font) private var font

    // Type erasure is confined to the recursive block boundary.
    var body: some View { content }

    private var content: AnyView {
        switch block {
        case .paragraph(let text):
            AnyView(Text(text).fixedSize(horizontal: false, vertical: true))
        case .heading(let level, let text):
            AnyView(Text(text).font(headingFont(level)).fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader))
        case .code(let text):
            AnyView(ScrollView(.horizontal) {
                Text(verbatim: text).font((font ?? .body).monospaced())
                    .fixedSize(horizontal: true, vertical: true).padding(8)
            }.fixedSize(horizontal: false, vertical: true)
                .background(Color.primary.opacity(0.06), in: .rect(cornerRadius: 8)))
        case .literal(let text):
            AnyView(Text(verbatim: text).fixedSize(horizontal: false, vertical: true))
        case .quote(let blocks):
            if depth < 4 {
                AnyView(MessageMarkdownBlocks(blocks: blocks, depth: depth + 1)
                    .padding(.leading, 10).overlay(alignment: .leading) {
                        Rectangle().fill(Color.secondary.opacity(0.5)).frame(width: 3)
                    })
            } else {
                AnyView(MessageMarkdownBlocks(blocks: blocks, depth: depth + 1))
            }
        case .list(let start, let tight, let items):
            AnyView(MessageMarkdownList(start: start, tight: tight, items: items, depth: depth))
        case .table(let columns, let header, let rows):
            AnyView(MessageMarkdownTable(columns: columns, header: header, rows: rows))
        case .divider:
            AnyView(Divider().padding(.vertical, 3))
        }
    }

    private func headingFont(_ level: Int) -> Font {
        switch level {
        case 1: .title2.bold()
        case 2: .title3.bold()
        case 3: .headline
        case 4: (font ?? .body).bold()
        default: .subheadline.bold()
        }
    }
}

private struct MessageMarkdownList: View {
    let start: Int?
    let tight: Bool
    let items: [MessageMarkdown.Item]
    let depth: Int

    private var widestMarker: String { start.map { "\($0 + max(0, items.count - 1))." } ?? "•" }

    var body: some View {
        VStack(alignment: .leading, spacing: tight ? 3 : 8) {
            ForEach(items.indices, id: \.self) { index in
                if depth < 4 {
                    HStack(alignment: .firstTextBaseline, spacing: 8) {
                        marker(index)
                        MessageMarkdownBlocks(blocks: items[index].blocks, spacing: tight ? 3 : 8, depth: depth + 1)
                    }
                } else {
                    // Preserve every deeper item without letting markers consume a narrow phone's width.
                    VStack(alignment: .leading, spacing: 2) {
                        marker(index)
                        MessageMarkdownBlocks(blocks: items[index].blocks, spacing: tight ? 3 : 8, depth: depth + 1)
                    }
                }
            }
        }
    }

    private func marker(_ index: Int) -> some View {
        HStack(spacing: 4) {
            if start != nil || items[index].checked == nil {
                ZStack(alignment: .trailing) {
                    Text(verbatim: widestMarker).monospacedDigit().hidden().accessibilityHidden(true)
                    Text(verbatim: start.map { "\($0 + index)." } ?? "•").monospacedDigit()
                }
            }
            if let checked = items[index].checked {
                Image(systemName: checked ? "checkmark.square" : "square")
                    .accessibilityLabel(checked ? "Completed task" : "Incomplete task")
            }
        }.fixedSize()
    }
}

private struct MessageMarkdownTable: View {
    let columns: [MessageMarkdown.Column]
    let header: [AttributedString]
    let rows: [[AttributedString]]

    var body: some View {
        ScrollView(.horizontal) {
            Grid(alignment: .topLeading, horizontalSpacing: 0, verticalSpacing: 0) {
                row(header, isHeader: true)
                ForEach(rows.indices, id: \.self) { row(rows[$0], isHeader: false) }
            }
            .overlay { Rectangle().stroke(Color.secondary.opacity(0.3), lineWidth: 0.5) }
        }.fixedSize(horizontal: false, vertical: true)
    }

    private func row(_ cells: [AttributedString], isHeader: Bool) -> some View {
        GridRow(alignment: .top) {
            ForEach(cells.indices, id: \.self) { index in
                let column = index < columns.count ? columns[index] : .leading
                Text(cells[index]).fontWeight(isHeader ? .semibold : nil)
                    .multilineTextAlignment(textAlignment(column))
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(minWidth: 60, maxWidth: 220, alignment: alignment(column))
                    .padding(7)
                    .background(isHeader ? Color.primary.opacity(0.07) : Color.clear)
                    .overlay { Rectangle().stroke(Color.secondary.opacity(0.2), lineWidth: 0.5) }
            }
        }
    }

    private func alignment(_ column: MessageMarkdown.Column) -> Alignment {
        switch column { case .leading: .topLeading; case .center: .top; case .trailing: .topTrailing }
    }

    private func textAlignment(_ column: MessageMarkdown.Column) -> TextAlignment {
        switch column { case .leading: .leading; case .center: .center; case .trailing: .trailing }
    }
}

import SwiftUI

/// Measured control widths decide whether typing can share their row. The minimum is usable
/// writing space, so callers add the text view's own horizontal insets before measuring.
nonisolated struct ComposerLayoutMetrics {
    let width: CGFloat
    let leading: CGSize
    let trailing: CGSize
    let minimumEditorWidth: CGFloat
    var isFocused = true
    var spacing: CGFloat = 10

    static func minimumWritingWidth(bodyPointSize: CGFloat) -> CGFloat {
        max(200, 12 * bodyPointSize)
    }

    private var availableEditorWidth: CGFloat {
        width - leading.width - trailing.width - 2 * spacing
    }

    /// Idle narrow composers share one row, provided the editor remains a reachable tap target.
    /// Focus restores the full writing width; oversized controls keep the existing stacked fallback.
    var collapsed: Bool {
        !isFocused && availableEditorWidth < minimumEditorWidth && availableEditorWidth >= 44
    }

    var inline: Bool {
        availableEditorWidth >= minimumEditorWidth || collapsed
    }

    var editorWidth: CGFloat {
        inline ? availableEditorWidth : width
    }

    /// Leading controls, the same editor, trailing controls. No view moves between parents.
    func frames(editorHeight: CGFloat) -> (rects: [CGRect], height: CGFloat) {
        if inline {
            let height = max(editorHeight, max(leading.height, trailing.height))
            return ([
                CGRect(x: 0, y: height - leading.height, width: leading.width, height: leading.height),
                CGRect(x: leading.width + spacing, y: height - editorHeight, width: editorWidth, height: editorHeight),
                CGRect(x: width - trailing.width, y: height - trailing.height, width: trailing.width, height: trailing.height),
            ], height)
        }
        let controlsY = editorHeight + spacing
        let leadingY: CGFloat, trailingY: CGFloat
        let height: CGFloat
        if leading.width + spacing + trailing.width <= width {
            let controlsHeight = max(leading.height, trailing.height)
            leadingY = controlsY + controlsHeight - leading.height
            trailingY = controlsY + controlsHeight - trailing.height
            height = controlsY + controlsHeight
        } else {
            // Large accessibility controls can need another row even after the editor moves above.
            leadingY = controlsY
            trailingY = controlsY + leading.height + spacing
            height = trailingY + trailing.height
        }
        return ([
            CGRect(x: 0, y: leadingY, width: leading.width, height: leading.height),
            CGRect(x: 0, y: 0, width: width, height: editorHeight),
            CGRect(x: width - trailing.width, y: trailingY, width: trailing.width, height: trailing.height),
        ], height)
    }
}

/// Reposition one editor instead of conditionally recreating it in HStack/VStack branches.
/// Its UITextView, focus, selection and marked text survive width and Dynamic Type changes.
struct ComposerLayout: Layout {
    let minimumEditorWidth: CGFloat
    let isFocused: Bool
    var spacing: CGFloat = 10

    private func measure(width proposedWidth: CGFloat?, subviews: Subviews) -> (CGSize, [CGRect]) {
        precondition(subviews.count == 3, "ComposerLayout expects leading controls, editor and trailing controls")
        let naturalLeading = subviews[0].sizeThatFits(.unspecified)
        let naturalTrailing = subviews[2].sizeThatFits(.unspecified)
        let idealWidth = naturalLeading.width + minimumEditorWidth + naturalTrailing.width + 2 * spacing
        let width = max(0, proposedWidth.flatMap { $0.isFinite ? $0 : nil } ?? idealWidth)
        // Preserve each control group's natural width; constrain only when the whole group cannot fit.
        let leading = subviews[0].sizeThatFits(.init(width: min(width, naturalLeading.width), height: nil))
        let trailing = subviews[2].sizeThatFits(.init(width: min(width, naturalTrailing.width), height: nil))
        let metrics = ComposerLayoutMetrics(width: width, leading: leading, trailing: trailing,
                                            minimumEditorWidth: minimumEditorWidth, isFocused: isFocused, spacing: spacing)
        // A zero-height proposal asks the same native editor for its one-line minimum.
        let editor = subviews[1].sizeThatFits(.init(width: metrics.editorWidth, height: metrics.collapsed ? 0 : nil))
        let result = metrics.frames(editorHeight: editor.height)
        return (CGSize(width: width, height: result.height), result.rects)
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        measure(width: proposal.width, subviews: subviews).0
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let (_, rects) = measure(width: bounds.width, subviews: subviews)
        for index in subviews.indices {
            let rect = rects[index]
            subviews[index].place(at: CGPoint(x: bounds.minX + rect.minX, y: bounds.minY + rect.minY),
                                  anchor: .topLeading, proposal: .init(width: rect.width, height: rect.height))
        }
    }
}

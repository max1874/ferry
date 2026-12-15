import SwiftUI

/// Measured control widths decide whether typing can share their row. The minimum is usable
/// writing space, so callers add the text view's own horizontal insets before measuring.
nonisolated struct ComposerLayoutMetrics {
    let width: CGFloat
    let leading: CGSize
    let trailing: CGSize
    let minimumEditorWidth: CGFloat
    var isFocused = true
    var draft = ""
    var hasAttachments = false
    /// The microphone alone. The complete trailing group still decides the wide/narrow boundary.
    var compactTrailing: CGSize? = nil
    var permitsCollapse = true
    var spacing: CGFloat = 10

    static func minimumWritingWidth(bodyPointSize: CGFloat) -> CGFloat {
        max(200, 12 * bodyPointSize)
    }

    private func availableEditorWidth(trailing: CGSize) -> CGFloat {
        width - leading.width - trailing.width - 2 * spacing
    }

    var needsWritingRow: Bool {
        availableEditorWidth(trailing: trailing) < minimumEditorWidth
    }

    /// Removing Send gives its width and gap to the same editor. Measure the complete controls
    /// above before choosing this presentation, so the recovered space cannot flip it back to wide.
    var collapsed: Bool {
        let controls = hasAttachments ? trailing : compactTrailing ?? trailing
        return permitsCollapse && !isFocused && draft.allSatisfy(\.isWhitespace)
            && needsWritingRow && availableEditorWidth(trailing: controls) >= 44
    }

    var hidesSend: Bool { collapsed && !hasAttachments && compactTrailing != nil }

    private var visibleTrailing: CGSize { hidesSend ? compactTrailing ?? trailing : trailing }

    var inline: Bool {
        !needsWritingRow || collapsed
    }

    var editorWidth: CGFloat {
        inline ? availableEditorWidth(trailing: visibleTrailing) : width
    }

    /// Leading controls, the same editor, visible trailing controls. No editor changes parents.
    func frames(editorHeight: CGFloat) -> (rects: [CGRect], height: CGFloat) {
        let trailing = visibleTrailing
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

/// The timeline owns control focus too, so an outside tap dismisses the entire composer.
enum ComposerTrailingFocus: Hashable { case microphone, send }

/// One geometry owner controls the placeholder, Send semantics and placement. Hidden Send keeps its
/// natural measurement, but the layout gives its occupied width to the compact editor.
struct AdaptiveComposer<Leading: View, Editor: View, Microphone: View, Send: View>: View {
    let minimumEditorWidth: CGFloat
    let isFocused: Bool
    let draft: String
    let hasAttachments: Bool
    let trailingFocus: FocusState<ComposerTrailingFocus?>.Binding
    @ViewBuilder let leading: () -> Leading
    @ViewBuilder let editor: (Bool) -> Editor
    @ViewBuilder let microphone: () -> Microphone
    @ViewBuilder let send: () -> Send
    @State private var measured = ComposerControlSizes()

    var body: some View {
        // Tab passes through the microphone before Send. Keep both actions available while
        // keyboard focus remains in this group, even after the text view ends editing.
        let editing = isFocused || trailingFocus.wrappedValue != nil
        let metrics = ComposerLayoutMetrics(width: measured.width, leading: measured.leading,
                                            trailing: measured.trailing, minimumEditorWidth: minimumEditorWidth,
                                            isFocused: editing, draft: draft, hasAttachments: hasAttachments,
                                            compactTrailing: measured.microphone)
        let collapsed = measured.isComplete && metrics.collapsed
        let hidesSend = collapsed && !hasAttachments
        ComposerLayout(minimumEditorWidth: minimumEditorWidth, isFocused: editing,
                       draft: draft, hasAttachments: hasAttachments, permitsCollapse: collapsed) {
            leading()
                .onGeometryChange(for: CGSize.self) { $0.size } action: { measured.leading = $0 }
            editor(collapsed)
            microphone()
                .focused(trailingFocus, equals: .microphone)
                .onGeometryChange(for: CGSize.self) { $0.size } action: { measured.microphone = $0 }
            send()
                .focused(trailingFocus, equals: .send)
                .disabled(hidesSend)
                .onGeometryChange(for: CGSize.self) { $0.size } action: { measured.send = $0 }
                .modifier(HiddenKeepingSize(isHidden: hidesSend))
        }
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { measured.width = $0 }
    }
}

private struct ComposerControlSizes {
    var width: CGFloat = 0
    var leading: CGSize = .zero
    var microphone: CGSize = .zero
    var send: CGSize = .zero

    var trailing: CGSize {
        CGSize(width: microphone.width + 10 + send.width, height: max(microphone.height, send.height))
    }
    var isComplete: Bool { width > 0 && leading.width > 0 && microphone.width > 0 && send.width > 0 }
}

/// Reposition one editor instead of conditionally recreating it in HStack/VStack branches.
/// Its UITextView, focus, selection and marked text survive width and Dynamic Type changes.
struct ComposerLayout: Layout {
    let minimumEditorWidth: CGFloat
    let isFocused: Bool
    var draft = ""
    var hasAttachments = false
    var permitsCollapse = true
    var spacing: CGFloat = 10

    private func measure(width proposedWidth: CGFloat?, subviews: Subviews) -> (CGSize, [CGRect]) {
        precondition(subviews.count == 4, "ComposerLayout expects leading controls, editor, microphone and Send")
        let naturalLeading = subviews[0].sizeThatFits(.unspecified)
        let naturalMicrophone = subviews[2].sizeThatFits(.unspecified)
        let naturalSend = subviews[3].sizeThatFits(.unspecified)
        let idealWidth = naturalLeading.width + minimumEditorWidth + naturalMicrophone.width + naturalSend.width + 3 * spacing
        let width = max(0, proposedWidth.flatMap { $0.isFinite ? $0 : nil } ?? idealWidth)
        // Preserve each control's natural width, including hidden Send. Its visibility never changes
        // the measurements that decide whether the complete composer has enough inline writing space.
        let leading = subviews[0].sizeThatFits(.init(width: min(width, naturalLeading.width), height: nil))
        let microphone = subviews[2].sizeThatFits(.init(width: min(width, naturalMicrophone.width), height: nil))
        let send = subviews[3].sizeThatFits(.init(width: min(width, naturalSend.width), height: nil))
        let trailing = CGSize(width: microphone.width + spacing + send.width, height: max(microphone.height, send.height))
        let metrics = ComposerLayoutMetrics(width: width, leading: leading, trailing: trailing,
                                            minimumEditorWidth: minimumEditorWidth, isFocused: isFocused,
                                            draft: draft, hasAttachments: hasAttachments, compactTrailing: microphone,
                                            permitsCollapse: permitsCollapse, spacing: spacing)
        // A zero-height proposal asks the same native editor for its one-line minimum.
        let editor = subviews[1].sizeThatFits(.init(width: metrics.editorWidth, height: metrics.collapsed ? 0 : nil))
        let result = metrics.frames(editorHeight: editor.height)
        let controls = result.rects[2]
        let microphoneFrame = CGRect(x: controls.minX, y: controls.maxY - microphone.height,
                                     width: microphone.width, height: microphone.height)
        // Hidden Send keeps a measurable frame, with drawing, interaction and accessibility disabled.
        // The editor occupies its reclaimed space; this frame never reserves another slot.
        let sendFrame = CGRect(x: width - send.width, y: max(0, controls.maxY - send.height),
                               width: send.width, height: send.height)
        return (CGSize(width: width, height: result.height), [result.rects[0], result.rects[1], microphoneFrame, sendFrame])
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

/// `.hidden()` keeps the measured size while removing drawing, hit testing and the accessibility
/// element. A transparent Send with `.accessibilityHidden` stayed in the iOS 27.0 accessibility tree.
private struct HiddenKeepingSize: ViewModifier {
    let isHidden: Bool
    func body(content: Content) -> some View {
        if isHidden { content.hidden() } else { content }
    }
}

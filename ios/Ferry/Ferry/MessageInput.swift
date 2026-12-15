import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// An image taken off the pasteboard, in the encoding Ferry will upload.
nonisolated struct PastedImage: Equatable, Sendable {
    let data: Data
    let mediaType: String
    let filenameExtension: String

    /// Formats every Ferry client previews keep their bytes; HEIC and HEIF too, as from Photos, since the
    /// Server renders them for browsers. Anything else (TIFF, an app's private type) is decoded and re-encoded.
    static let kept: [UTType] = [.png, .jpeg, .gif, .webP, .heic, .heif]
    static func keeps(_ type: UTType) -> Bool { kept.contains { type.conforms(to: $0) } }

    /// Reads the first pasteboard item. Called only from the user's own Paste
    /// command, which is why iOS shows no paste prompt and why Ferry still
    /// never reads the pasteboard on its own.
    @MainActor static func read(from pasteboard: UIPasteboard) -> PastedImage? {
        guard pasteboard.hasImages else { return nil }
        let types = pasteboard.types.compactMap { UTType($0) }
        if let type = types.first(where: { keeps($0) && $0.preferredMIMEType != nil && $0.preferredFilenameExtension != nil }),
           let data = pasteboard.data(forPasteboardType: type.identifier),
           let mediaType = type.preferredMIMEType, let ext = type.preferredFilenameExtension {
            return PastedImage(data: data, mediaType: mediaType, filenameExtension: ext)
        }
        guard let image = pasteboard.image else { return nil }
        let hasAlpha = switch image.cgImage?.alphaInfo {
        case .none?, .noneSkipFirst?, .noneSkipLast?: false
        default: true
        }
        if hasAlpha, let data = image.pngData() {
            return PastedImage(data: data, mediaType: "image/png", filenameExtension: "png")
        }
        guard let data = image.jpegData(compressionQuality: 0.9) else { return nil }
        return PastedImage(data: data, mediaType: "image/jpeg", filenameExtension: "jpg")
    }
}

/// The composer's message field. SwiftUI's `TextField` offers Paste only when
/// the pasteboard holds text, so a copied screenshot could never reach Ferry.
/// This text view also accepts an image and hands it to `onPasteImage`; text
/// pastes as before.
struct MessageInput: UIViewRepresentable {
    static let horizontalInset: CGFloat = 4
    var hint = "Send to other devices"
    @Binding var text: String
    @Binding var isFocused: Bool
    var isEnabled: Bool
    var isCollapsed = false
    var maximumLines = 5
    var onPasteImage: (PastedImage) -> Void
    var onLongPaste: ((LongTextPaste) -> Void)?
    var onPasteImageProvider: ((NSItemProvider) -> Void)? = nil

    func makeUIView(context: Context) -> PastingTextView {
        let view = PastingTextView()
        view.delegate = context.coordinator
        view.font = .preferredFont(forTextStyle: .body)
        view.adjustsFontForContentSizeCategory = true
        view.backgroundColor = .clear
        view.textContainerInset = UIEdgeInsets(top: 10, left: Self.horizontalInset, bottom: 10, right: Self.horizontalInset)
        view.textContainer.lineFragmentPadding = 0
        view.isScrollEnabled = false
        view.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        view.accessibilityIdentifier = "message-input"
        view.accessibilityLabel = "Message"
        view.updateComposerPresentation(hint: hint, collapsed: isCollapsed)
        return view
    }

    func updateUIView(_ view: PastingTextView, context: Context) {
        context.coordinator.parent = self
        view.onPasteImage = onPasteImage
        view.onPasteImageProvider = onPasteImageProvider
        view.onLongPaste = onLongPaste
        if view.text != text { view.text = text }
        // Touched only on a change: restyling every update would rewrite the
        // attributes of text still being composed by a CJK input method.
        if view.isEditable != isEnabled {
            view.isEditable = isEnabled
            view.textColor = isEnabled ? .label : .secondaryLabel
            if isEnabled { view.accessibilityTraits.remove(.notEnabled) } else { view.accessibilityTraits.insert(.notEnabled) }
        }
        view.updateComposerPresentation(hint: hint, collapsed: isCollapsed)
        // Focus is applied after the current update so a field that has just
        // become editable can take the keyboard.
        if isFocused != view.isFirstResponder {
            DispatchQueue.main.async {
                if isFocused { view.becomeFirstResponder() } else { view.resignFirstResponder() }
            }
        }
    }

    func sizeThatFits(_ proposal: ProposedViewSize, uiView view: PastingTextView, context: Context) -> CGSize? {
        guard let width = proposal.width, width.isFinite, width > 0 else { return nil }
        let fitting = view.sizeThatFits(CGSize(width: width, height: .greatestFiniteMagnitude)).height
        let lineHeight = view.font?.lineHeight ?? UIFont.preferredFont(forTextStyle: .body).lineHeight
        let insets = view.textContainerInset.top + view.textContainerInset.bottom
        var limit = (lineHeight * CGFloat(maximumLines) + insets).rounded(.up)
        if let height = proposal.height, height.isFinite {
            // The compact idle layout proposes the minimum; keep text and selection in this view.
            limit = max(view.singleLineViewportHeight, min(limit, height))
        }
        view.isScrollEnabled = fitting > limit
        return CGSize(width: width, height: min(fitting, limit))
    }

    func makeCoordinator() -> Coordinator { Coordinator(parent: self) }

    final class Coordinator: NSObject, UITextViewDelegate {
        var parent: MessageInput
        init(parent: MessageInput) { self.parent = parent }

        func textViewDidChange(_ textView: UITextView) {
            parent.text = textView.text
        }

        func textViewDidBeginEditing(_ textView: UITextView) {
            if !parent.isFocused { parent.isFocused = true }
        }

        func textViewDidEndEditing(_ textView: UITextView) {
            if parent.isFocused { parent.isFocused = false }
        }
    }
}

struct LongTextPaste {
    let text: String
    let keepAsText: () -> Void
}

final class PastingTextView: UITextView {
    var onLongPaste: ((LongTextPaste) -> Void)?
    var onPasteImage: ((PastedImage) -> Void)?
    var onPasteImageProvider: ((NSItemProvider) -> Void)?
    let placeholder = UILabel()
    private let compactTextMask = CALayer()
    private(set) var isCollapsed = false

    /// Presentation changes never replace text, selection or an in-progress input-method composition.
    func updateComposerPresentation(hint: String, collapsed: Bool) {
        isCollapsed = collapsed
        placeholder.text = collapsed ? "Message" : hint
        placeholder.isHidden = !text.isEmpty
        setNeedsLayout()
    }

    var singleLineViewportHeight: CGFloat {
        let lineHeight = font?.lineHeight ?? UIFont.preferredFont(forTextStyle: .body).lineHeight
        return (lineHeight + textContainerInset.top + textContainerInset.bottom).rounded(.up)
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        // A one-line idle viewport still lays out the full draft. Clip its ink within the
        // existing vertical insets so another line cannot peek through the padding.
        // The focused and wide editor retain their native, unmasked text layout.
        guard isCollapsed, !isFirstResponder, bounds.width > 0,
              bounds.height > 0, bounds.height <= singleLineViewportHeight,
              contentSize.height > bounds.height else {
            if layer.mask === compactTextMask { layer.mask = nil }
            return
        }
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        compactTextMask.frame = bounds.inset(by: UIEdgeInsets(top: textContainerInset.top, left: 0,
                                                            bottom: textContainerInset.bottom, right: 0))
        if layer.mask !== compactTextMask { layer.mask = compactTextMask }
        CATransaction.commit()
    }

    override init(frame: CGRect, textContainer: NSTextContainer?) {
        super.init(frame: frame, textContainer: textContainer)
        compactTextMask.backgroundColor = UIColor.black.cgColor
        placeholder.font = .preferredFont(forTextStyle: .body)
        placeholder.adjustsFontForContentSizeCategory = true
        placeholder.textColor = FerryTheme.secondaryUIColor
        placeholder.isAccessibilityElement = false
        placeholder.translatesAutoresizingMaskIntoConstraints = false
        addSubview(placeholder)
        NSLayoutConstraint.activate([
            placeholder.leadingAnchor.constraint(equalTo: frameLayoutGuide.leadingAnchor, constant: MessageInput.horizontalInset),
            placeholder.topAnchor.constraint(equalTo: frameLayoutGuide.topAnchor, constant: 10),
            // Truncates inside the field instead of running under the buttons beside it.
            placeholder.trailingAnchor.constraint(lessThanOrEqualTo: frameLayoutGuide.trailingAnchor, constant: -MessageInput.horizontalInset),
        ])
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override func canPerformAction(_ action: Selector, withSender sender: Any?) -> Bool {
        if action == #selector(paste(_:)), isEditable, UIPasteboard.general.hasImages { return true }
        return super.canPerformAction(action, withSender: sender)
    }

    override func paste(_ sender: Any?) {
        guard isEditable else { return }
        if let onPasteImageProvider, let provider = ImagePasteIntake.provider(from: .general) {
            onPasteImageProvider(provider)
        } else if let image = PastedImage.read(from: .general) {
            onPasteImage?(image)
        } else if let onLongPaste, let pasted = UIPasteboard.general.string, pasted.utf8.count > 65536 {
            let original = text, range = selectedRange
            onLongPaste(LongTextPaste(text: pasted) { [weak self] in
                guard let self, isEditable, text == original else { return }
                selectedRange = range
                insertText(pasted)
            })
        } else {
            super.paste(sender)
        }
    }
}

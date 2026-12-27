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
    var hint = "Message"
    @Binding var text: String
    @Binding var isFocused: Bool
    var isEnabled: Bool
    /// Queued files stand above the text, so the hint starts where the text will.
    var hasFiles = false
    var onPasteImage: (PastedImage) -> Void
    var onLongPaste: ((LongTextPaste) -> Void)?
    var onPasteImageProvider: ((NSItemProvider) -> Void)? = nil

    func makeUIView(context: Context) -> PastingTextView {
        let view = PastingTextView()
        view.delegate = context.coordinator
        view.font = .preferredFont(forTextStyle: .body)
        view.adjustsFontForContentSizeCategory = true
        view.backgroundColor = .clear
        view.textContainerInset = PastingTextView.insets
        view.textContainer.lineFragmentPadding = 0
        view.isScrollEnabled = false
        view.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        view.accessibilityIdentifier = "message-input"
        view.accessibilityLabel = "Message"
        view.placeholder.text = hint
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
        view.placeholder.text = hint
        view.placeholder.isHidden = !view.text.isEmpty
        view.placeHint(atCaret: hasFiles || view.isFirstResponder)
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
        let lineHeight = view.font?.lineHeight ?? UIFont.preferredFont(forTextStyle: .body).lineHeight
        let insets = PastingTextView.insets
        // An empty text view keeps measuring its previous font after a text-size change.
        let fitting = view.text.isEmpty ? (lineHeight + insets.top + insets.bottom).rounded(.up)
            : view.sizeThatFits(CGSize(width: width, height: .greatestFiniteMagnitude)).height
        // Five lines, then the text scrolls.
        let limit = (lineHeight * 5 + insets.top + insets.bottom).rounded(.up)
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
            (textView as? PastingTextView)?.placeHint(atCaret: true)
            if !parent.isFocused { parent.isFocused = true }
        }

        func textViewDidEndEditing(_ textView: UITextView) {
            (textView as? PastingTextView)?.placeHint(atCaret: parent.hasFiles)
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
    /// One line of body text stands in the middle of the composer's 48 pt field.
    static let insets = UIEdgeInsets(top: 13.5, left: 4, bottom: 13.5, right: 4)
    /// The hint rests in the middle of an empty field, and stands where the text starts while editing or under queued files.
    private lazy var hintAtRest = placeholder.centerXAnchor.constraint(equalTo: frameLayoutGuide.centerXAnchor)
    private lazy var hintAtCaret = placeholder.leadingAnchor.constraint(equalTo: frameLayoutGuide.leadingAnchor, constant: Self.insets.left)

    override init(frame: CGRect, textContainer: NSTextContainer?) {
        super.init(frame: frame, textContainer: textContainer)
        placeholder.font = UIFontMetrics(forTextStyle: .body).scaledFont(for: .systemFont(ofSize: 17, weight: .medium))
        placeholder.adjustsFontForContentSizeCategory = true
        placeholder.textColor = FerryTheme.secondaryUIColor
        placeholder.isAccessibilityElement = false
        placeholder.translatesAutoresizingMaskIntoConstraints = false
        addSubview(placeholder)
        NSLayoutConstraint.activate([
            hintAtRest,
            placeholder.leadingAnchor.constraint(greaterThanOrEqualTo: frameLayoutGuide.leadingAnchor, constant: Self.insets.left),
            placeholder.topAnchor.constraint(equalTo: frameLayoutGuide.topAnchor, constant: Self.insets.top),
            // Truncates inside the field instead of running under the button beside it.
            placeholder.trailingAnchor.constraint(lessThanOrEqualTo: frameLayoutGuide.trailingAnchor),
        ])
        // UIKit rescales the font only after SwiftUI has measured the field, so rescale it first and measure again.
        registerForTraitChanges([UITraitPreferredContentSizeCategory.self]) { (view: PastingTextView, _) in
            view.font = .preferredFont(forTextStyle: .body, compatibleWith: view.traitCollection)
            view.invalidateIntrinsicContentSize()
        }
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    func placeHint(atCaret: Bool) {
        guard hintAtCaret.isActive != atCaret else { return }
        hintAtRest.isActive = false; hintAtCaret.isActive = false
        (atCaret ? hintAtCaret : hintAtRest).isActive = true
    }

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

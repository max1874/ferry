import SwiftUI
import UIKit

/// The message menu's `Select text`. A long press on a message opens its menu, so the bubble's text cannot be
/// selected in place; this action opens the same text in a sheet where any part of it can be selected.
nonisolated enum SelectText {
    /// The text the action offers: only for a message that carries text (never a file), and never while messages
    /// are being selected for a bulk delete. nil: the menu leaves the action out.
    static func offered(_ message: MessagePayload, selecting: Bool) -> String? {
        guard !selecting, let text = message.text, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        return text
    }

    /// What the open sheet shows: the message's text as the chat holds it now, so an edit from any device shows
    /// at once. nil once the message left the chat (deleted, expired, history cleared): the sheet closes.
    static func current(_ id: String, in messages: [MessagePayload]) -> String? {
        messages.first { $0.id == id }.flatMap { offered($0, selecting: false) }
    }
}

/// Opens the chat's Select text sheet for a message ID. Absent in Search, Favorites and the filter, whose rows
/// have no message menu.
nonisolated struct SelectTextAction {
    let open: @MainActor (String) -> Void
}

private nonisolated struct SelectTextActionKey: EnvironmentKey {
    nonisolated static var defaultValue: SelectTextAction? { nil }
}

extension EnvironmentValues {
    nonisolated var selectText: SelectTextAction? {
        get { self[SelectTextActionKey.self] }
        set { self[SelectTextActionKey.self] = newValue }
    }
}

/// One message's whole text, selectable in part. The chat owns which message it shows and closes it with the
/// message, the session, the timeline and the local lock.
struct SelectTextView: View {
    let text: String
    var prefs = LocalPreferences()
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            SelectableText(text: text, style: prefs.textSize.textStyle)
                .ferryScreen()
                .navigationTitle("Select text")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Done") { dismiss() }.accessibilityIdentifier("select-text-done")
                    }
                }
        }
    }
}

private extension LocalPreferences.TextSize {
    /// The same sizes as `font`, for the UIKit text view.
    var textStyle: UIFont.TextStyle {
        switch self { case .small: .subheadline; case .standard: .body; case .large: .title3 }
    }
}

/// On iOS, SwiftUI's `Text.textSelection(.enabled)` offers only the whole text. A read-only text view selects
/// any range and scrolls a long message by itself. Links are plain text here: nothing is detected or opened.
private struct SelectableText: UIViewRepresentable {
    let text: String
    let style: UIFont.TextStyle

    func makeUIView(context: Context) -> UITextView {
        let view = UITextView()
        view.isEditable = false
        view.isSelectable = true
        view.dataDetectorTypes = []
        view.font = .preferredFont(forTextStyle: style)
        view.adjustsFontForContentSizeCategory = true
        view.textColor = .label
        view.backgroundColor = .clear
        view.textContainerInset = UIEdgeInsets(top: 16, left: 16, bottom: 16, right: 16)
        view.textContainer.lineFragmentPadding = 0
        view.alwaysBounceVertical = true
        view.accessibilityIdentifier = "select-text-body"
        return view
    }

    func updateUIView(_ view: UITextView, context: Context) {
        // Only on a change: assigning the same text again would drop the reader's selection.
        if view.text != text { view.text = text }
    }
}

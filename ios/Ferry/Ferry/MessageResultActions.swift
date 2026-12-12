import SwiftUI

/// The result list presents editors locally. Reply alone deliberately returns to the original composer.
nonisolated struct MessageResultActions {
    let context: MessageActionContext
    let edit: @MainActor (MessagePayload) -> Void
    let forward: @MainActor (MessagePayload) -> Void
    let reply: @MainActor ([MessagePayload]) -> Void
}

private nonisolated struct MessageResultActionsKey: EnvironmentKey {
    nonisolated static var defaultValue: MessageResultActions? { nil }
}

extension EnvironmentValues {
    nonisolated var messageResultActions: MessageResultActions? {
        get { self[MessageResultActionsKey.self] }
        set { self[MessageResultActionsKey.self] = newValue }
    }
}

/// Search, Favorites and filters share the existing sheets and controls without changing chat navigation.
struct MessageResultPresentation: ViewModifier {
    let model: AppModel
    let context: MessageActionContext
    var selectionControls = true
    let reply: @MainActor ([MessagePayload]) -> Void
    @State private var editing: ResultMessageReview?
    @State private var forwarding: ResultMessageReview?
    @State private var selectingText: String?
    @State private var deletion: MessageRecallReview?

    private var selection: AppModel.RecallSelection? {
        model.recallSelection.flatMap { $0.context?.id == context.id ? $0 : nil }
    }
    private var currentText: String? {
        selectingText.flatMap { SelectText.current($0, in: context.rows(in: model)) }
    }

    func body(content: Content) -> some View {
        content
            .environment(\.messageResultActions, MessageResultActions(context: context, edit: { message in
                if context.contains(message, in: model) { editing = ResultMessageReview(message: message, context: context) }
            }, forward: { message in
                if context.contains(message, in: model) { forwarding = ResultMessageReview(message: message, context: context) }
            }, reply: reply))
            .environment(\.selectText, SelectTextAction { id in
                if context.rows(in: model).contains(where: { $0.id == id }) { selectingText = id }
            })
            .sheet(item: $forwarding) { review in
                MessageForwardView(model: model, message: review.message, context: review.context)
            }
            .sheet(item: $editing) { review in
                MessageEditView(model: model, original: review.message, isSourceCurrent: {
                    review.context.rows(in: model).contains { $0.id == review.message.id }
                }).playbackBar(model.playback)
            }
            .sheet(isPresented: Binding(get: { currentText != nil }, set: { if !$0 { selectingText = nil } })) {
                if let currentText { SelectTextView(text: currentText).playbackBar(model.playback) }
            }
            .toolbar { resultToolbar }
            .confirmationDialog(MessageRecallFeedback.question(deletion?.ids.count ?? 0),
                                isPresented: Binding(get: { deletion != nil }, set: { if !$0 { deletion = nil } }),
                                titleVisibility: .visible, presenting: deletion) { review in
                Button("Delete", role: .destructive) { Task { await model.recallSelected(confirming: review) } }
                Button("Cancel", role: .cancel) { }
            } message: { _ in
                Text("Copies, downloads and backups outside Ferry will remain.")
            }
            .safeAreaInset(edge: .bottom) {
                VStack(spacing: 6) {
                    if let selection, selection.attempted > 0 { MessageRecallFeedback(selection: selection) }
                    if let issue = model.sendError {
                        Text(issue).font(.footnote).foregroundStyle(FerryTheme.errorText)
                            .padding(12).frame(maxWidth: .infinity, alignment: .leading)
                            .background(FerryTheme.panel, in: .rect(cornerRadius: 12))
                    }
                }.padding(.horizontal, 12)
            }
            .onChange(of: context.rows(in: model)) { model.reconcileRecallSelection() }
            .onChange(of: context.id) { old, _ in
                model.leaveRecallSelection(context: old)
                selectingText = nil; deletion = nil
            }
            .onChange(of: model.recallSelection?.id) { deletion = nil }
            .onDisappear { model.leaveRecallSelection(context: context.id) }
    }

    @ToolbarContentBuilder private var resultToolbar: some ToolbarContent {
        if let selection {
            if selectionControls {
                ToolbarItem(placement: .cancellationAction) {
                    Button(selection.phase == .stopping ? "Stopping…" : selection.isBusy ? "Stop" : "Cancel") {
                        model.cancelRecallSelection()
                    }
                    .disabled(selection.phase == .stopping).accessibilityIdentifier("cancel-selection")
                }
                if !selection.isBusy {
                    ToolbarItem(placement: .topBarTrailing) { SelectionActionsMenu(model: model) }
                    ToolbarItem(placement: .topBarTrailing) {
                        // A result selection outlives a fully confirmed batch; with nothing left it is a new Delete.
                        Button(selection.attempted == 0 || selection.ids.isEmpty ? "Delete \(selection.ids.count)" : "Retry \(selection.ids.count)", role: .destructive) {
                            deletion = model.recallReview()
                        }
                        .disabled(selection.ids.isEmpty).accessibilityIdentifier("recall-selected")
                    }
                } else {
                    ToolbarItem(placement: .topBarTrailing) { ProgressView() }
                }
            }
        } else if model.recallSelection == nil {
            ToolbarItem(placement: .topBarTrailing) {
                Button("Select messages", systemImage: "checklist") {
                    model.startRecallSelection(in: context)
                }
                .labelStyle(.iconOnly)
                .disabled(context.rows(in: model).isEmpty || !model.retracting.isEmpty || model.isSending)
                .accessibilityIdentifier("select-messages")
            }
        }
    }
}

/// Keep review ownership on the result surface when a peer removes its source row.
private struct ResultMessageReview: Identifiable {
    let id = UUID()
    let message: MessagePayload
    let context: MessageActionContext
}

/// A disappearing result is distinct from a confirmed Delete. Reuse this receipt on every surface.
struct MessageRecallFeedback: View {
    let selection: AppModel.RecallSelection

    static func question(_ count: Int) -> String {
        "Delete \(count) selected \(count == 1 ? "message" : "messages") from all devices?"
    }

    private var summary: String {
        var text = selection.isBusy
            ? "Deleting… \(selection.confirmed) of \(selection.attempted) deleted."
            : "Deleted \(selection.confirmed) of \(selection.attempted)."
        let failed = selection.failures.count
        let unattempted = selection.ids.count - failed
        let removed = max(0, selection.attempted - selection.confirmed - selection.ids.count)
        if failed > 0 { text += " \(failed) failed." }
        if removed > 0 { text += " \(removed) no longer in this view." }
        if selection.phase == .stopping { text += " Stopping after the current request." }
        else if !selection.isBusy, unattempted > 0 { text += " \(unattempted) not attempted." }
        return text
    }

    var body: some View {
        Label(summary, systemImage: selection.failures.isEmpty ? "checklist" : "exclamationmark.triangle")
            .font(.footnote)
            .foregroundStyle(selection.failures.isEmpty ? FerryTheme.secondaryText : FerryTheme.errorText)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 12).padding(.vertical, 6)
            .background(FerryTheme.panel, in: .rect(cornerRadius: 12))
            .overlay {
                RoundedRectangle(cornerRadius: 12).strokeBorder(FerryTheme.divider, lineWidth: 1)
                    .allowsHitTesting(false)
            }
            .accessibilityIdentifier("selection-delete-feedback")
    }
}

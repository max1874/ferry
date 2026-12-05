import SwiftUI

struct MessageEditView: View {
    let model: AppModel
    let session: UUID
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    var prefs = LocalPreferences()
    @State private var original: MessagePayload
    @State private var text: String
    @State private var removedPreviews: [String] = []
    @State private var editorHeight = 220.0
    @State private var issue: String?
    @State private var conflict = false
    @State private var latest: MessagePayload?
    @State private var operation: Task<Void, Never>?

    init(model: AppModel, original: MessagePayload) {
        self.model = model
        session = model.sessionID
        _original = State(initialValue: original)
        _text = State(initialValue: original.text ?? "")
    }

    private var exists: Bool { !model.isRecalled(original.id) }
    private var pendingDismissals: [String] { removedPreviews.filter { !original.dismissedPreviews.contains($0) } }
    private var allDismissals: [String] { DismissedPreviews.adding(removedPreviews, to: original.dismissedPreviews) }
    private var canSave: Bool {
        exists && model.supportsTextEdits && operation == nil && !conflict &&
            (text != original.text || !pendingDismissals.isEmpty) && text.utf8.count <= 65_536 &&
            !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextEditor(text: $text).frame(height: editorHeight).disabled(operation != nil)
                        .accessibilityIdentifier("edit-message-text")
                    HStack {
                        Image(systemName: "arrow.up.and.down").accessibilityHidden(true)
                        Slider(value: $editorHeight, in: 220...660, step: 22)
                            .accessibilityLabel("Editor height")
                            .accessibilityValue("\(Int(editorHeight)) points")
                            .accessibilityIdentifier("edit-message-height")
                    }
                    Text("\(text.utf8.count) / 65,536 UTF-8 bytes").font(.caption).foregroundStyle(.secondary)
                } footer: { Text("Changes are shared with all devices. The original sender stays visible.") }
                if model.supportsPreviewDismissal && model.linkPreviews {
                    editablePreviews
                }
                if !pendingDismissals.isEmpty {
                    Text("Removed previews stay hidden after Save. Cancel keeps the message unchanged.")
                        .font(.caption).foregroundStyle(.secondary)
                }
                if !exists { Text("This message was deleted.").foregroundStyle(.red) }
                if !model.supportsTextEdits { Text("This server does not support text editing yet.").foregroundStyle(.secondary) }
                if let issue { Text(issue).foregroundStyle(.red) }
                if conflict && latest == nil {
                    Button("Review latest text") { review() }.disabled(operation != nil || !exists)
                }
                if let latest {
                    Section("Latest text on server") {
                        Text(latest.text ?? "").textSelection(.enabled)
                        Button("Keep my draft and review before saving") { rebase(latest, replaceText: false) }
                        Button("Use latest text") { rebase(latest, replaceText: true) }
                    }
                }
            }
            .navigationTitle("Edit text")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() }.disabled(operation != nil) }
                ToolbarItem(placement: .confirmationAction) { Button("Save") { save() }.disabled(!canSave) }
            }
        }
        .interactiveDismissDisabled()
        .onDisappear {
            operation?.cancel(); operation = nil
        }
        .onChange(of: model.sessionID) { dismiss() }
        .onChange(of: model.localLock.locked) { _, locked in if locked { dismiss() } }
        .onChange(of: scenePhase) { _, phase in if phase == .background { dismiss() } }
    }

    @ViewBuilder private var editablePreviews: some View {
        let linked = model.previewMemory.linked(text, previews: true, videos: prefs.autoYouTubeThumbnails, dismissed: allDismissals)
        let posted = model.previewMemory.linked(original.text ?? "", previews: true, videos: prefs.autoYouTubeThumbnails, dismissed: allDismissals)
        let resources = PreviewResourcePolicy(linked, posted: posted)
        if !linked.cards.isEmpty {
            Section("Previews") {
                LinkedChatText(linked: linked, mine: false, message: original, memory: model.previewMemory,
                               active: model.isActive && !model.localLock.locked && exists,
                               loadPreview: { token in
                    // A newly typed link has no server-side source yet. Show its address until Save.
                    guard resources.allows(token) else {
                        throw TransferIssue("Save this link before loading its preview.")
                    }
                    return try await model.linkPreview(for: original, url: token, session: session)
                }, resourcePolicy: resources, showSource: false, removePreview: { token in
                    guard operation == nil else { return }
                    let next = DismissedPreviews.adding([token], to: allDismissals)
                    guard DismissedPreviews.valid(next) else {
                        issue = "This message has reached the limit of removed previews."
                        return
                    }
                    removedPreviews = DismissedPreviews.adding([token], to: removedPreviews)
                })
                .disabled(operation != nil)
            }
        }
    }

    private func save() {
        guard canSave, session == model.sessionID else { return }
        let base = original, draft = text, removals = pendingDismissals
        issue = nil
        operation = Task {
            defer { operation = nil }
            do {
                guard session == model.sessionID else { throw CancellationError() }
                try await model.editText(base, text: draft, dismissedPreviews: removals)
                guard !Task.isCancelled else { return }
                dismiss()
            } catch let error as FerryAPIError where error.status == 409 && error.code == "edit_conflict" {
                guard !Task.isCancelled else { return }
                conflict = true; latest = nil; issue = "Another device edited this message. Your draft is kept. Review the latest text before saving again."
            } catch { if !Task.isCancelled { issue = error.localizedDescription } }
        }
    }

    private func review() {
        guard operation == nil, session == model.sessionID else { return }
        operation = Task {
            defer { operation = nil }
            do {
                guard session == model.sessionID else { throw CancellationError() }
                let value = try await model.latestText(for: original)
                guard !Task.isCancelled else { return }
                latest = value
            } catch { if !Task.isCancelled { issue = error.localizedDescription } }
        }
    }

    private func rebase(_ value: MessagePayload, replaceText: Bool) {
        original = value
        if replaceText { text = value.text ?? "" }
        latest = nil; conflict = false; issue = nil
    }
}

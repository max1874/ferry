import SwiftUI

struct MessageEditView: View {
    let model: AppModel
    let session: UUID
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @State private var original: MessagePayload
    @State private var text: String
    @State private var issue: String?
    @State private var conflict = false
    @State private var latest: MessagePayload?
    @State private var operation: Task<Void, Never>?
    @State private var showingHistory = false
    @State private var revisions: [TextRevision] = []
    @State private var historyCurrent: Int64 = 0
    @State private var historyLoaded = false
    @State private var historyBefore: Int64?
    @State private var historyIssue: String?
    @State private var historyTask: Task<Void, Never>?
    @State private var historyTicket = UUID()

    init(model: AppModel, original: MessagePayload) {
        self.model = model
        session = model.sessionID
        _original = State(initialValue: original)
        _text = State(initialValue: original.text ?? "")
    }

    private var exists: Bool { !model.isRecalled(original.id) }
    private var canSave: Bool {
        exists && model.supportsTextEdits && operation == nil && !conflict &&
            text != original.text && text.utf8.count <= 65_536 &&
            !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextEditor(text: $text).frame(minHeight: 220).disabled(operation != nil)
                    Text("\(text.utf8.count) / 65,536 UTF-8 bytes").font(.caption).foregroundStyle(.secondary)
                } footer: { Text("Changes are shared with all devices. The original sender stays visible.") }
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
                if model.supportsTextHistory { historySection }
                else { Text("Update the Ferry server to view edit history.").font(.caption).foregroundStyle(.secondary) }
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
            historyTicket = UUID(); historyTask?.cancel(); historyTask = nil
        }
        .onChange(of: model.sessionID) { dismiss() }
        .onChange(of: model.localLock.locked) { _, locked in if locked { dismiss() } }
        .onChange(of: scenePhase) { _, phase in if phase == .background { dismiss() } }
    }

    private var historySection: some View {
        Section {
            Button(showingHistory ? "Hide edit history" : "Show edit history", systemImage: "clock.arrow.circlepath") {
                showingHistory.toggle()
                if showingHistory && !historyLoaded { loadHistory(reset: true) }
                if !showingHistory { historyTicket = UUID(); historyTask?.cancel(); historyTask = nil }
            }.accessibilityIdentifier("show-edit-history")
            if showingHistory {
                if let historyIssue {
                    Text(historyIssue).foregroundStyle(.red)
                    Button("Retry history") { loadHistory(reset: !historyLoaded) }.disabled(historyTask != nil)
                }
                ForEach(revisions) { revision in
                    VStack(alignment: .leading, spacing: 8) {
                        HStack {
                            Text(revision.editSequence == historyCurrent ? "Current version" : revision.editSequence == 0 ? "Original text" : "Previous version")
                                .font(.headline)
                            Spacer()
                            if let date = revision.editedAt.flatMap({ try? Date($0.replacing(/\.\d+/, with: ""), strategy: .iso8601) }) {
                                Text(date.formatted(date: .abbreviated, time: .shortened)).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                        Text(verbatim: revision.editedByDisplayName ?? revision.editedBy).font(.caption).foregroundStyle(.secondary)
                        Text(verbatim: revision.text).textSelection(.enabled)
                        Button("Use this text") { text = revision.text }
                            .disabled(operation != nil || !exists || text == revision.text)
                            .accessibilityIdentifier("restore-edit-history")
                    }.padding(.vertical, 4)
                }
                if historyTask != nil { ProgressView("Loading edit history…") }
                if historyLoaded && historyBefore != nil && historyIssue == nil {
                    Button("Load earlier versions") { loadHistory(reset: false) }.disabled(historyTask != nil)
                }
                Text("Use this text fills the editor. Save shares it as a new edit. Earlier versions from before the server added history may be unavailable.")
                    .font(.caption).foregroundStyle(.secondary)
            }
        }
    }

    private func loadHistory(reset: Bool) {
        guard historyTask == nil, model.supportsTextHistory, exists, session == model.sessionID,
              reset || historyBefore != nil else { return }
        historyIssue = nil
        let before = reset ? nil : historyBefore
        let ticket = UUID()
        historyTicket = ticket
        historyTask = Task {
            defer { if historyTicket == ticket { historyTask = nil } }
            do {
                let page = try await model.textHistory(for: original, before: before)
                guard !Task.isCancelled, historyTicket == ticket, session == model.sessionID else { return }
                if reset { revisions = page.revisions }
                else {
                    let shown = Set(revisions.map(\.editSequence))
                    revisions.append(contentsOf: page.revisions.filter { !shown.contains($0.editSequence) })
                }
                historyCurrent = page.currentEditSequence
                historyBefore = page.hasMore ? page.nextBefore : nil
                historyLoaded = true
            } catch {
                if !Task.isCancelled, historyTicket == ticket, session == model.sessionID { historyIssue = error.localizedDescription }
            }
        }
    }

    private func save() {
        guard canSave, session == model.sessionID else { return }
        let base = original, draft = text
        issue = nil
        operation = Task {
            defer { operation = nil }
            do {
                guard session == model.sessionID else { throw CancellationError() }
                try await model.editText(base, text: draft)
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

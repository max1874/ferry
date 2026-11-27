import Observation
import SwiftUI

enum HistoryTool: String, Identifiable {
    case search, favorites, export
    var id: Self { self }
}

private struct HistorySummary: View {
    let message: MessagePayload
    var term = ""
    private var snippet: String {
        if let file = message.file { return file.name }
        let text = message.text ?? ""
        let match = term.isEmpty ? nil : text.range(of: term, options: .caseInsensitive)
        let start = match.flatMap { text.index($0.lowerBound, offsetBy: -36, limitedBy: text.startIndex) } ?? text.startIndex
        let tail = text[start...].prefix(max(180, term.count + 72))
        return (start == text.startIndex ? "" : "…") + String(tail).replacingOccurrences(of: "\n", with: " ") + (tail.endIndex == text.endIndex ? "" : "…")
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 3) {
            MessageMetadata(message: message, includeDate: true)
            Text(verbatim: snippet).lineLimit(3)
        }.accessibilityElement(children: .combine)
    }
}

struct HistoryBrowser: View {
    let model: AppModel
    let favoritesOnly: Bool
    let jump: (MessagePayload) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var term = ""
    @State private var kind = HistoryFilter.all
    @State private var hits: [MessagePayload] = []
    @State private var before: Int64 = 0
    @State private var searched = false
    @State private var issue = ""
    @State private var ticket = UUID()
    @State private var job: Task<Void, Never>?
    private var valid: Bool {
        let q = term.trimmingCharacters(in: .whitespacesAndNewlines)
        return q.utf8.count <= 256 && (!q.isEmpty || kind != .all)
    }
    private var rows: [MessagePayload] {
        favoritesOnly ? model.messages.reversed().filter { model.favorites[$0.id]?.favorite == true } : hits.filter { model.isCurrentHit($0) }
    }
    var body: some View {
        NavigationStack {
            List {
                if favoritesOnly {
                    Text("Shared across this Ferry server. Removing a star keeps the original message.").font(.callout)
                    if model.supportsFavorites == false { Text("Update your Ferry server to use shared favorites.") }
                    else if !model.historyCaughtUp { Text("Syncing favorites and message history…") }
                    else if rows.isEmpty { Text("No favorites yet. Star a message to find it here.") }
                } else {
                    Section("Search all message history") {
                        TextField("Message text, link or filename", text: $term).textInputAutocapitalization(.never)
                            .autocorrectionDisabled().submitLabel(.search).onSubmit { if valid { search(more: false) } }
                        Picker("Filter", selection: $kind) { ForEach(HistoryFilter.allCases, id: \.self) { Text($0.label).tag($0) } }
                        Button("Search", systemImage: "magnifyingglass") { search(more: false) }.disabled(!valid || job != nil)
                        if term.trimmingCharacters(in: .whitespacesAndNewlines).utf8.count > 256 { Text("Use at most 256 UTF-8 bytes.").foregroundStyle(.red) }
                    }
                    if rows.count != hits.count { Text("Some results changed. Search again for current matches.") }
                    if searched && hits.isEmpty { Text("No matching messages.") }
                }
                if model.phase == .offline { Text(model.statusMessage ?? "Server offline").foregroundStyle(.orange) }
                if !issue.isEmpty { Text(issue).foregroundStyle(.red) }
                if job != nil { ProgressView("Loading…") }
                ForEach(rows) { row in
                    HStack {
                        Button { locate(row) } label: {
                            VStack(alignment: .leading) { HistorySummary(message: row, term: term); Text("Go to message").font(.caption) }
                        }.buttonStyle(.borderless).disabled(job != nil)
                        Spacer()
                        if favoritesOnly {
                            Button("Remove favorite", systemImage: "star.fill") {
                                run {
                                    await model.favorite(row, value: false)
                                    if model.favorites[row.id]?.favorite == true { throw TransferIssue(model.sendError ?? "Could not remove favorite.") }
                                }
                            }.labelStyle(.iconOnly).buttonStyle(.borderless).disabled(job != nil)
                        }
                    }
                }
                if !favoritesOnly && before > 0 { Button("More results") { search(more: true) }.disabled(job != nil) }
            }
            .navigationTitle(favoritesOnly ? "Favorites" : "Search")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Close") { dismiss() } } }
            .onChange(of: term) { reset() }.onChange(of: kind) { reset() }
            .onDisappear { reset() }
        }
    }
    private func reset() {
        ticket = UUID(); job?.cancel(); job = nil; hits = []; before = 0; searched = false; issue = ""
    }
    private func run(_ operation: @escaping @MainActor () async throws -> Void) {
        guard job == nil else { return }
        let current = UUID(); ticket = current; issue = ""
        job = Task {
            defer { if ticket == current { job = nil } }
            do { try await operation() }
            catch { if ticket == current { issue = error is CancellationError ? "Interrupted. Try again." : error.localizedDescription } }
        }
    }
    private func search(more: Bool) {
        guard valid, job == nil else { return }
        let cursor = more ? before : 0, q = term, filter = kind
        if !more { hits = []; before = 0; searched = false }
        run {
            let page = try await model.search(q, kind: filter, before: cursor)
            try Task.checkCancellation()
            var known = Set(hits.map(\.id))
            hits.append(contentsOf: page.messages.filter { known.insert($0.id).inserted })
            before = page.next_before; searched = true
        }
    }
    private func locate(_ row: MessagePayload) {
        run { let original = try await model.locate(row); try Task.checkCancellation(); jump(original); dismiss() }
    }
}

// The selection UI stays on the original rows. Only acknowledged IDs leave
// the worklist; a failed or stopped recall can be retried after confirmation.
@MainActor @Observable final class MessageSelection {
    var active = false
    var stopping = false
    private(set) var selected = Set<String>()
    private(set) var failures: [String: String] = [:]
    private var job: Task<Void, Never>?
    var busy: Bool { job != nil }

    func liveIDs(_ model: AppModel) -> [String] {
        model.messages.compactMap { selected.contains($0.id) ? $0.id : nil }
    }
    func toggle(_ id: String) {
        guard active, !busy else { return }
        if !selected.insert(id).inserted { selected.remove(id) }
        failures[id] = nil
    }
    func close() {
        job?.cancel(); active = false; selected = []; failures = [:]
    }
    func deleteConfirmed(_ ids: [String], model: AppModel) {
        guard active, !busy, !ids.isEmpty else { return }
        let session = model.sessionID
        stopping = false
        job = Task {
            defer { job = nil }
            for id in ids {
                guard !Task.isCancelled, !stopping, model.isActive, model.sessionID == session else { break }
                do { try await model.recallOne(id); selected.remove(id); failures[id] = nil }
                catch { if !Task.isCancelled { failures[id] = error.localizedDescription } }
            }
            if liveIDs(model).isEmpty && !Task.isCancelled { close() }
        }
    }
}

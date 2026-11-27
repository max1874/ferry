import SwiftUI

enum HistoryTool: String, Identifiable {
    case search, favorites, recall, export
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
            Text(message.senderName).font(.caption.weight(.semibold))
            Text(verbatim: snippet).lineLimit(3)
            Text(message.createdAt).font(.caption).foregroundStyle(.secondary)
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

struct RecallSelectionView: View {
    let model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var selected = Set<String>()
    @State private var failures: [String: String] = [:]
    @State private var confirming = false
    @State private var stopping = false
    @State private var job: Task<Void, Never>?
    private var liveSelection: [String] { model.messages.compactMap { selected.contains($0.id) ? $0.id : nil } }
    var body: some View {
        NavigationStack {
            List {
                Text("Select individual messages and files. Recall removes the originals from all connected devices, not copies already saved.")
                ForEach(model.messages.reversed()) { row in
                    Button {
                        if !selected.insert(row.id).inserted { selected.remove(row.id) }; failures[row.id] = nil
                    } label: {
                        HStack {
                            Image(systemName: selected.contains(row.id) ? "checkmark.circle.fill" : "circle").accessibilityHidden(true)
                            VStack(alignment: .leading) {
                                HistorySummary(message: row)
                                if let error = failures[row.id] { Text(error).font(.caption).foregroundStyle(.red) }
                            }
                        }
                    }.accessibilityAddTraits(selected.contains(row.id) ? .isSelected : []).disabled(job != nil)
                }
            }
            .navigationTitle("Select to recall")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() }.disabled(job != nil) }
                ToolbarItem(placement: .confirmationAction) {
                    if job != nil { Button(stopping ? "Stopping…" : "Stop") { stopping = true }.disabled(stopping) }
                    else { Button("Recall \(liveSelection.count)", role: .destructive) { confirming = true }.disabled(liveSelection.isEmpty) }
                }
            }
            .confirmationDialog("Recall \(liveSelection.count) selected item(s) from all devices?", isPresented: $confirming, titleVisibility: .visible) {
                Button("Recall selected", role: .destructive) { start() }; Button("Cancel", role: .cancel) {}
            } message: { Text("Copies and downloads already saved remain. Failed items stay selected for retry.") }
            .interactiveDismissDisabled(job != nil)
            .onChange(of: model.isActive) { _, active in if !active { stopping = true } }
            .onDisappear { job?.cancel() }
        }
    }
    private func start() {
        guard job == nil else { return }
        let ids = liveSelection; stopping = false; failures = [:]
        job = Task {
            defer { job = nil }
            for id in ids {
                guard !Task.isCancelled, !stopping, model.isActive else { break }
                do { try await model.recallOne(id); selected.remove(id) }
                catch { failures[id] = error.localizedDescription }
            }
            if liveSelection.isEmpty && !Task.isCancelled { dismiss() }
        }
    }
}

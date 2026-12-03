import SwiftUI

nonisolated enum HistoryFilter: String, CaseIterable, Sendable {
    case all
    var label: String { "All" }
}

nonisolated struct HistoryResults: Decodable, Sendable {
    let messages: [MessagePayload]
    let next_before: Int64
    let has_more: Bool
    let favorite_changes: [FavoriteChange]
    static let limit = 50

    func validate(before: Int64) throws {
        var upper: Int64? = before > 0 ? before : nil
        var ids = Set<String>()
        for row in messages {
            guard ProfileIdentity.validID(row.id), ids.insert(row.id).inserted, row.sequence > 0,
                  upper.map({ row.sequence < $0 }) ?? true else { throw FerryClient.ClientError.invalidResponse }
            upper = row.sequence
        }
        guard messages.count <= Self.limit, has_more ? (!messages.isEmpty && next_before == upper) : next_before == 0,
              favorite_changes.allSatisfy({ ids.contains($0.id) && $0.sequence > 0 }) else { throw FerryClient.ClientError.invalidResponse }
    }
}

/// Search is a separate surface. It never changes the composition or chat cursors.
struct HistoryBrowser: View {
    let model: AppModel
    let jump: (MessagePayload) -> Void
    @Environment(\.dismiss) private var dismiss
    var prefs = LocalPreferences()
    @State private var term = ""
    @State private var kind = HistoryFilter.all
    @State private var hits: [MessagePayload] = []
    @State private var before: Int64 = 0
    @State private var searched = false
    @State private var issue = ""
    @State private var revision = UUID()
    @State private var job: Task<Void, Never>?
    @State private var galleryID: String?
    @State private var collapsed: Set<String> = []
    private var rows: [MessagePayload] { hits.filter { model.isCurrentHit($0) } }
    private var blocks: [TimelineBlock] { TimelineBlock.collect(rows, grouped: prefs.groupFiles) }
    private var valid: Bool { !term.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && term.utf8.count <= 256 }

    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: prefs.timelineSpacing) {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("Search all message history").font(.headline)
                        TextField("Message text, link or filename", text: $term)
                            .textInputAutocapitalization(.never).autocorrectionDisabled().textFieldStyle(.roundedBorder)
                            .submitLabel(.search).onSubmit { if valid { load(more: false) } }
                        Button("Search", systemImage: "magnifyingglass") { load(more: false) }.disabled(!valid || job != nil)
                        if term.utf8.count > 256 { Text("Use at most 256 UTF-8 bytes.").foregroundStyle(.red) }
                    }
                    if !issue.isEmpty { Text(issue).foregroundStyle(.red) }
                    if job != nil { ProgressView("Loading…") }
                    if searched && hits.isEmpty { Text("No matching messages.") }
                    if rows.count != hits.count { Text("Some results changed. Search again for current matches.") }
                    ForEach(blocks) { block in
                        TimelineBlockView(block: block, model: model, collapsed: $collapsed, surface: .search, shown: { rows }) { message, grouped in
                            VStack(alignment: .leading, spacing: 6) {
                                MessageRow(model: model, message: message, inBatch: grouped, image: model.images[message.id],
                                    senderPhoto: model.senderPhoto(for: message), loadSenderPhoto: { await model.loadSenderPhoto(for: message) },
                                    loadImage: { await model.loadImage(for: message) }, loadFile: { await model.fileDownload(for: message) },
                                    recalling: model.retracting.contains(message.id), recall: { await model.retract(message) }, edit: nil,
                                    selection: nil, toggleSelection: {})
                                Button("Go to message") { locate(message) }.font(.caption).disabled(job != nil)
                            }
                        }
                    }
                    if before > 0 { Button("More results") { load(more: true) }.disabled(job != nil) }
                }
                .environment(\.openGallery, GalleryAction { galleryID = $0 })
                .frame(maxWidth: 760).padding(.horizontal, 18).padding(.vertical, 20).frame(maxWidth: .infinity)
            }
            .safeAreaInset(edge: .bottom) { GroupFeedback(model: model, surface: .search).padding(.horizontal, 12) }
            .modifier(GroupActionPresentation(model: model, surface: .search))
            .fullScreenCover(isPresented: Binding(get: { galleryID != nil }, set: { if !$0 { galleryID = nil } })) {
                ImageGallery(model: model, entries: GalleryIndex.eligible(blocks.filter { !collapsed.contains($0.id) }.flatMap(\.members), images: model.images), current: $galleryID)
            }
            .navigationTitle("Search").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Back to timeline") { dismiss() } } }
            .onChange(of: term) { reset() }
            .onChange(of: kind) { reset() }
            .onChange(of: model.sessionID) { dismiss() }
            .onDisappear { reset(); model.groups.leave(.search); model.releaseHistoryRows() }
        }
    }

    private func reset() {
        job?.cancel(); job = nil; revision = UUID(); hits = []; before = 0; searched = false; issue = ""; galleryID = nil; collapsed = []
    }
    private func load(more: Bool) {
        guard valid else { return }
        if more { guard before > 0, job == nil else { return } } else { reset() }
        let cursor = more ? before : 0, session = model.sessionID, current = revision, query = term, filter = kind
        issue = ""
        job = Task {
            defer { if current == revision { job = nil } }
            do {
                let page = try await model.search(query, kind: filter, before: cursor)
                guard !Task.isCancelled, session == model.sessionID, current == revision else { return }
                var known = Set(hits.map(\.id))
                hits.append(contentsOf: page.messages.filter { known.insert($0.id).inserted })
                before = page.next_before; searched = true
            } catch { if current == revision && !Task.isCancelled { issue = error.localizedDescription } }
        }
    }
    private func locate(_ message: MessagePayload) {
        guard job == nil, rows.contains(message) else { return }
        let current = revision
        job = Task {
            defer { if current == revision { job = nil } }
            do {
                let original = try await model.locate(message)
                guard !Task.isCancelled, current == revision else { return }
                jump(original); dismiss()
            } catch { if current == revision && !Task.isCancelled { issue = error.localizedDescription } }
        }
    }
}

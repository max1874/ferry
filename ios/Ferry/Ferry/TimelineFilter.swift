import SwiftUI

/// Server filtering is a separate, flat browsing surface; the chat, draft and queue stay in place.
struct FilteredTimeline: View {
    let model: AppModel
    let jump: (MessagePayload) -> Void
    @Environment(\.dismiss) private var dismiss
    var prefs = LocalPreferences()
    @State private var kind = HistoryFilter.media
    @State private var hits: [MessagePayload] = []
    @State private var before: Int64 = 0
    @State private var loaded = false
    @State private var issue: String?
    @State private var revision = UUID()
    @State private var job: Task<Void, Never>?
    @State private var locating: Task<Void, Never>?
    @State private var galleryID: String?
    private var rows: [MessagePayload] { hits.compactMap { model.currentHistoryRow($0) } }

    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: prefs.timelineSpacing) {
                    Picker("Type", selection: $kind) {
                        ForEach(HistoryFilter.allCases.filter { $0 != .all }, id: \.self) { Text($0.label).tag($0) }
                    }.pickerStyle(.menu)
                    Text("All matching messages, newest first.").font(.footnote).foregroundStyle(.secondary)
                    if let issue { Text(issue).foregroundStyle(.red); Button("Retry") { load(more: false) }.disabled(job != nil) }
                    if job != nil { ProgressView("Loading…") }
                    if locating != nil { ProgressView("Finding the original message…") }
                    if loaded && hits.isEmpty { Text("No matching messages.") }
                    if rows.count != hits.count { Text("Some results changed."); Button("Refresh") { load(more: false) } }
                    ForEach(rows) { message in
                        VStack(alignment: .leading, spacing: 6) {
                            MessageRow(model: model, message: message, history: true, playerActive: galleryID == nil, image: model.images[message.id],
                                senderPhoto: model.senderPhoto(for: message), loadSenderPhoto: { await model.loadSenderPhoto(for: message) },
                                loadImage: { await model.loadImage(for: message) }, loadFile: { await model.fileDownload(for: message) },
                                recalling: false, recall: {}, edit: nil, selection: nil, toggleSelection: {})
                            Button("Go to message") { locate(message) }.font(.caption).disabled(locating != nil)
                        }
                    }
                    if before > 0 { Button("Show more") { load(more: true) }.disabled(job != nil) }
                }
                .environment(\.openGallery, GalleryAction { galleryID = $0 })
                .frame(maxWidth: 760).padding(.horizontal, 18).padding(.vertical, 20).frame(maxWidth: .infinity)
            }
            .prefetchHistory(toward: .more, available: loaded && before > 0 && job == nil && locating == nil && galleryID == nil && model.isActive, identity: revision) { load(more: true) }
            .fullScreenCover(isPresented: Binding(get: { galleryID != nil }, set: { if !$0 { galleryID = nil } })) {
                ImageGallery(model: model, entries: GalleryIndex.eligible(rows, images: model.images), current: $galleryID).playbackBar(model.playback)
            }
            .sheet(isPresented: Binding(get: { model.tags.panel != nil }, set: { if !$0 { model.tags.closePanel() } })) { TagsView(model: model) }
            .navigationTitle("Filter by type").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Back to timeline") { dismiss() } } }
            .onChange(of: kind, initial: true) { load(more: false) }
            .onChange(of: model.sessionID) { dismiss() }
            .onDisappear { job?.cancel(); locating?.cancel(); galleryID = nil; model.releaseHistoryRows() }
        }
    }

    private func load(more: Bool) {
        if more { guard before > 0, job == nil else { return } }
        else { job?.cancel(); locating?.cancel(); locating = nil; revision = UUID(); hits = []; before = 0; loaded = false; model.releaseHistoryRows() }
        let current = revision, session = model.sessionID, filter = kind, cursor = more ? before : 0
        issue = nil
        job = Task {
            defer { if current == revision { job = nil } }
            do {
                let page = try await model.search("", kind: filter, before: cursor)
                guard !Task.isCancelled, current == revision, session == model.sessionID else { return }
                var known = Set(hits.map(\.id))
                hits.append(contentsOf: page.messages.filter { known.insert($0.id).inserted })
                before = page.next_before; loaded = true
            } catch { if !Task.isCancelled, current == revision { issue = error.localizedDescription } }
        }
    }
    private func locate(_ message: MessagePayload) {
        guard locating == nil, rows.contains(message) else { return }
        let current = revision
        locating = Task {
            defer { if current == revision { locating = nil } }
            do {
                let original = try await model.locate(message)
                guard !Task.isCancelled, current == revision else { return }
                jump(original); dismiss()
            } catch { if !Task.isCancelled, current == revision { issue = error.localizedDescription } }
        }
    }
}

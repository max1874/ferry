import SwiftUI

/// Read-only server filter of the whole open timeline, newest first and flat: no composer,
/// grouping, selection or Clear history. It never sends or clears the draft or the queue.
struct FilteredTimeline: View {
    let model: AppModel
    let kind: HistoryFilter
    /// One tag available in the open timeline, from the filter's `Tags` section. `kind` is then All messages.
    var tag: String? = nil
    let close: () -> Void
    let jump: (MessagePayload) -> Void
    var prefs = LocalPreferences()
    @State private var hits: [MessagePayload] = []
    @State private var before: Int64 = 0
    @State private var searched = false
    @State private var issue: String?
    @State private var revision = UUID()
    @State private var job: Task<Void, Never>?
    @State private var locating: Task<Void, Never>?
    @State private var covered = false
    @State private var galleryID: String?
    @State private var selection = MessageSelection() // Never activated here.

    private var rows: [MessagePayload] { hits.filter { model.isCurrentHit($0) } }
    private var title: String { tag.map { model.tags.catalog?.tag($0)?.name ?? "Deleted tag" } ?? kind.filterLabel }
    private var changed: Bool { rows.count != hits.count }

    private var status: String {
        let base = issue ?? { () -> String in
            if locating != nil { return "Finding the original message…" }
            if job != nil && hits.isEmpty { return "Loading messages…" }
            if searched && hits.isEmpty { return before != 0 ? "No matching messages on these pages." : "No matching messages." }
            return searched ? "\(rows.count) shown, newest first." : ""
        }()
        return base + (changed ? " The timeline changed. Refresh to check for matches." : "")
    }

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: prefs.timelineSpacing) {
                HStack {
                    Text(verbatim: title).font(.headline)
                    Spacer()
                    Button("All messages", action: close).buttonStyle(.borderless)
                }
                Text(status).font(.footnote).foregroundStyle(issue == nil ? Color.secondary : Color.red)
                if changed || (issue != nil && before == 0) {
                    Button("Refresh") { load(more: false) }.buttonStyle(.borderless).disabled(job != nil || locating != nil)
                }
                ForEach(rows) { row in
                    MessageRow(model: model, message: row, visible: !covered && galleryID == nil, selection: selection, inBatch: false,
                               history: HistoryRowActions(busy: job != nil || locating != nil, locate: { locate(row) }, removeFavorite: nil))
                }
                if before > 0 {
                    Button("Show more") { load(more: true) }.buttonStyle(.bordered).disabled(job != nil)
                }
            }
            .environment(\.openGallery, GalleryAction { galleryID = $0 })
            .frame(maxWidth: 760).padding(.horizontal, 18).padding(.vertical, 20).frame(maxWidth: .infinity)
        }
        .prefetchHistory(toward: .more, available: searched && before > 0 && job == nil && !covered && galleryID == nil && model.isActive,
                         identity: revision) { load(more: true) }
        .onPreferenceChange(MessageCoverKey.self) { covered = $0 }
        .fullScreenCover(isPresented: Binding(get: { galleryID != nil }, set: { if !$0 { galleryID = nil } })) {
            ImageGallery(model: model, entries: GalleryIndex.eligible(rows, images: model.images), current: $galleryID)
        }
        .onChange(of: [kind.rawValue, tag ?? ""], initial: true) { load(more: false) }
        .onChange(of: model.sessionID) { close() }
        .onDisappear {
            job?.cancel(); job = nil; locating?.cancel(); locating = nil
            galleryID = nil
            model.releaseHistoryRows()
        }
    }

    private func load(more: Bool) {
        if more {
            guard before > 0, job == nil else { return }
        } else {
            job?.cancel(); job = nil
            revision = UUID(); hits = []; before = 0; searched = false
            model.releaseHistoryRows()
        }
        issue = nil
        let cursor = more ? before : 0, session = model.sessionID, current = revision, filter = kind, label = tag
        job = Task {
            defer { if revision == current { job = nil } }
            do {
                let page = try await model.search("", kind: filter, tag: label, before: cursor)
                guard !Task.isCancelled, revision == current, session == model.sessionID else { return }
                var known = Set(hits.map(\.id))
                hits.append(contentsOf: page.messages.filter { known.insert($0.id).inserted })
                before = page.next_before
                searched = true
            } catch {
                guard !Task.isCancelled, revision == current, session == model.sessionID else { return }
                issue = AppModel.readable(error)
            }
        }
    }

    // Reuses the chat's jump: confirm the exact original by sequence, then reveal it in place.
    private func locate(_ row: MessagePayload) {
        guard locating == nil, rows.contains(row) else { return }
        issue = nil
        let session = model.sessionID
        locating = Task {
            defer { locating = nil }
            do {
                let original = try await model.locate(row)
                guard !Task.isCancelled, session == model.sessionID else { return }
                jump(original)
            } catch {
                guard !Task.isCancelled, session == model.sessionID else { return }
                issue = AppModel.readable(error)
            }
        }
    }
}

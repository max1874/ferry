import SwiftUI

/// The chat's two filters, as on Web: types (any) AND tags (any). Each list keeps its menu's order; empty is All.
nonisolated struct TimelineFilterQuery: Equatable, Sendable {
    /// The type filter's entries, in the Web's order and labels.
    static let types: [HistoryFilter] = [.media, .document, .link, .music, .voice, .gif]
    var kinds: [HistoryFilter] = []
    var tags: [String] = []

    var isEmpty: Bool { kinds.isEmpty && tags.isEmpty }

    /// Checking an entry adds it to that filter's alternatives; the list keeps the menu's order.
    static func toggled<Value: Equatable>(_ chosen: [Value], _ value: Value, order: [Value]) -> [Value] {
        let next = chosen.contains(value) ? chosen.filter { $0 != value } : chosen + [value]
        return order.filter { next.contains($0) }
    }

    /// The type button's compact label: `All`, one name, or `Media +2`.
    var typeText: String {
        guard let first = kinds.first else { return "All" }
        return kinds.count == 1 ? first.label : "\(first.label) +\(kinds.count - 1)"
    }
    var typeName: String { "Filter by type: " + (kinds.isEmpty ? "all" : kinds.map(\.label).joined(separator: ", ")) }

    /// The tag button's compact label: `Tags`, one name, or `2 tags`. `names` follows `tags`.
    static func tagText(_ names: [String]) -> String {
        names.isEmpty ? "Tags" : names.count == 1 ? names[0] : "\(names.count) tags"
    }
    static func tagName(_ names: [String]) -> String { "Filter by tag: " + (names.isEmpty ? "all tags" : names.joined(separator: ", ")) }

    /// The results heading, e.g. `Media or Links · Tags: Work or Home`.
    func title(_ names: [String]) -> String {
        let types = kinds.isEmpty ? "All" : kinds.map(\.label).joined(separator: " or ")
        guard !names.isEmpty else { return types }
        return types + " · " + (names.count > 1 ? "Tags: " : "Tag: ") + names.joined(separator: " or ")
    }
}

/// Read-only server filter of the whole open timeline, newest first and flat: no composer,
/// grouping, selection or Clear history. It never sends or clears the draft or the queue.
struct FilteredTimeline: View {
    let model: AppModel
    /// Never empty: an empty query shows the chat instead.
    let query: TimelineFilterQuery
    let close: () -> Void
    /// The original to reveal in the chat; `true` highlights its whole file group (a group reply's quote).
    let jump: (MessagePayload, Bool) -> Void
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
    private var title: String { query.title(query.tags.map { model.tags.catalog?.tag($0)?.name ?? "Deleted tag" }) }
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
                // The top bar's Reset filters returns to the chat.
                Text(verbatim: title).font(.headline)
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
            .environment(\.openQuote, QuoteAction { locateQuote($0) })
            .frame(maxWidth: 760).padding(.horizontal, 18).padding(.vertical, 20).frame(maxWidth: .infinity)
        }
        .prefetchHistory(toward: .more, available: searched && before > 0 && job == nil && !covered && galleryID == nil && model.isActive,
                         identity: revision) { load(more: true) }
        .onPreferenceChange(MessageCoverKey.self) { covered = $0 }
        .fullScreenCover(isPresented: Binding(get: { galleryID != nil }, set: { if !$0 { galleryID = nil } })) {
            ImageGallery(model: model, entries: GalleryIndex.eligible(rows, images: model.images), current: $galleryID)
        }
        .onChange(of: query, initial: true) { load(more: false) }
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
        let cursor = more ? before : 0, session = model.sessionID, current = revision, filter = query
        job = Task {
            defer { if revision == current { job = nil } }
            do {
                let page = try await model.search("", kinds: filter.kinds, tags: filter.tags, before: cursor)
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

    /// A reply's quote opens its original in the chat, like Go to message.
    private func locateQuote(_ ref: ReplyRef) {
        guard ref.live, locating == nil else { return }
        issue = nil
        let session = model.sessionID
        locating = Task {
            defer { locating = nil }
            do {
                let original = try await model.locate(id: ref.id, sequence: ref.sequence)
                guard !Task.isCancelled, session == model.sessionID else { return }
                jump(original, ref.group)
            } catch {
                guard !Task.isCancelled, session == model.sessionID else { return }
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
                jump(original, false)
            } catch {
                guard !Task.isCancelled, session == model.sessionID else { return }
                issue = AppModel.readable(error)
            }
        }
    }
}

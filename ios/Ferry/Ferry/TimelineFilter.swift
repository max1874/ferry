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

/// Server filtering is a separate, flat browsing surface; the chat, draft and queue stay in place.
struct FilteredTimeline: View {
    let model: AppModel
    let query: TimelineFilterQuery
    let close: () -> Void
    let jump: (MessagePayload, Bool) -> Void
    var prefs = LocalPreferences()
    @State private var hits: [MessagePayload] = []
    @State private var before: Int64 = 0
    @State private var loaded = false
    @State private var changedSinceRead = false
    @State private var issue: String?
    @State private var revision = UUID()
    @State private var job: Task<Void, Never>?
    @State private var locating: Task<Void, Never>?
    @State private var galleryID: String?
    private var rows: [MessagePayload] {
        hits.compactMap { model.currentHistoryRow($0) }.filter { row in
            query.tags.isEmpty || query.tags.contains { model.tags.ids(of: row).contains($0) }
        }
    }
    private var title: String { query.title(query.tags.map { model.tags.catalog?.tag($0)?.name ?? "Deleted tag" }) }
    private var actionContext: MessageActionContext {
        let current = revision, session = model.sessionID
        return MessageActionContext(id: current, session: session, current: { revision == current }, shown: { rows })
    }

    var body: some View {
        ScrollView {
                LazyVStack(alignment: .leading, spacing: prefs.timelineSpacing) {
                    Text(verbatim: title).font(.headline)
                    Text("All matching messages, newest first.").font(.footnote).foregroundStyle(.secondary)
                    if let issue { Text(issue).foregroundStyle(FerryTheme.errorText); Button("Retry") { load(more: false) }.disabled(job != nil) }
                    if job != nil { ProgressView("Loading…") }
                    if locating != nil { ProgressView("Finding the original message…") }
                    if loaded && hits.isEmpty { Text("No matching messages.") }
                    if changedSinceRead || rows.count != hits.count { Text("Some results changed."); Button("Refresh") { load(more: false) } }
                    ForEach(rows) { message in
                        VStack(alignment: .leading, spacing: 6) {
                            MessageRow(model: model, message: message, history: true, playerActive: galleryID == nil, image: model.images[message.id],
                                senderPhoto: model.senderPhoto(for: message), loadSenderPhoto: { await model.loadSenderPhoto(for: message) },
                                loadImage: { await model.loadImage(for: message) }, loadFile: { await model.fileDownload(for: message) },
                                recalling: model.retracting.contains(message.id), edit: nil, selection: model.recallSelection, toggleSelection: { model.toggleRecallSelection(message.id) })
                            Button("Go to message") { locate(message) }.font(.caption).disabled(locating != nil || model.recallSelection != nil)
                        }
                    }
                    if before > 0 { Button("Show more") { load(more: true) }.disabled(job != nil) }
                }
                .environment(\.openQuote, QuoteAction { locateQuote($0) })
                .environment(\.openGallery, GalleryAction { galleryID = $0 })
                .frame(maxWidth: 760).padding(.horizontal, 18).padding(.vertical, 20).frame(maxWidth: .infinity)
                .clearOfFold(.leading)
            }
            .prefetchHistory(toward: .more, available: loaded && before > 0 && job == nil && locating == nil && galleryID == nil && model.isActive, identity: revision) { load(more: true) }
            .fullScreenCover(isPresented: Binding(get: { galleryID != nil }, set: { if !$0 { galleryID = nil } })) {
                ImageGallery(model: model, entries: GalleryIndex.eligible(rows, images: model.images), current: $galleryID).playbackBar(model.playback)
            }
            .modifier(MessageResultPresentation(model: model, context: actionContext, selectionControls: false, reply: reply))
            .onChange(of: query, initial: true) { load(more: false) }
            .onChange(of: model.tags.states) { old, new in
                if loaded && !query.tags.isEmpty && new.contains(where: { id, state in
                    old[id] != state && query.tags.contains(where: state.ids.contains)
                }) { changedSinceRead = true }
            }
            .onChange(of: model.sessionID) { close() }
            .onDisappear {
                model.leaveRecallSelection(context: revision)
                revision = UUID(); hits = []
                job?.cancel(); locating?.cancel(); galleryID = nil; model.releaseHistoryRows()
            }
    }

    private func load(more: Bool) {
        if more { guard before > 0, job == nil else { return } }
        else { model.leaveRecallSelection(context: revision); job?.cancel(); locating?.cancel(); locating = nil; revision = UUID(); hits = []; before = 0; loaded = false; changedSinceRead = false; model.releaseHistoryRows() }
        let current = revision, session = model.sessionID, filter = query, cursor = more ? before : 0
        issue = nil
        job = Task {
            defer { if current == revision { job = nil } }
            do {
                let page = try await model.search("", kinds: filter.kinds, tags: filter.tags, before: cursor)
                guard !Task.isCancelled, current == revision, session == model.sessionID else { return }
                var known = Set(hits.map(\.id))
                hits.append(contentsOf: page.messages.filter { known.insert($0.id).inserted })
                before = page.next_before; loaded = true
            } catch { if !Task.isCancelled, current == revision { issue = error.localizedDescription } }
        }
    }
    private func locateQuote(_ ref: ReplyRef) {
        guard ref.live, locating == nil, model.recallSelection == nil else { return }
        let current = revision
        locating = Task {
            defer { if current == revision { locating = nil } }
            do {
                let original = try await model.locate(id: ref.id, sequence: ref.sequence)
                guard !Task.isCancelled, current == revision else { return }
                jump(original, ref.group)
            } catch { if current == revision && !Task.isCancelled { issue = error.localizedDescription } }
        }
    }
    private func reply(_ members: [MessagePayload]) {
        guard members.count == 1, let message = members.first,
              model.canReply(to: message, in: actionContext) else { return }
        locate(message, replying: true)
    }

    private func locate(_ message: MessagePayload, replying: Bool = false) {
        let context = actionContext
        guard locating == nil, model.recallSelection == nil, context.contains(message, in: model) else { return }
        let current = revision
        locating = Task {
            defer { if current == revision { locating = nil } }
            do {
                let original = try await model.locate(message)
                guard !Task.isCancelled, current == revision else { return }
                guard model.recallSelection == nil, context.contains(message, in: model) else { return }
                if replying {
                    guard model.canReply(to: original) else { throw TransferIssue("Reply is no longer available. Your draft was kept.") }
                    model.startReply(to: original)
                }
                jump(original, false)
            } catch { if !Task.isCancelled, current == revision { issue = error.localizedDescription } }
        }
    }
}

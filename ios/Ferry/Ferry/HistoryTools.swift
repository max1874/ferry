import Observation
import SwiftUI

enum HistoryTool: String, Identifiable {
    case search, favorites, export
    var id: Self { self }
}

struct HistoryRowActions {
    let busy: Bool
    let locate: () -> Void
    /// Called only after the user confirmed this exact removal.
    let removeFavorite: ((FavoriteRemoval) -> Void)?
}

/// One "Remove favorite" decision, bound to the message and the star the user saw (its change
/// sequence) in one session. A newer star or unstar from any device, a recall, the row leaving its
/// view or a session or timeline change voids it: confirming then does nothing.
nonisolated struct FavoriteRemoval: Equatable, Sendable {
    let messageID: String
    let star: Int64
    let session: UUID

    /// Only a starred message can be asked about.
    init?(messageID: String, star: FavoriteChange?, session: UUID) {
        guard let star, star.id == messageID, star.favorite else { return nil }
        self.messageID = messageID; self.star = star.sequence; self.session = session
    }

    func applies(star current: FavoriteChange?, listed: Bool, session now: UUID) -> Bool {
        guard listed, now == session, let current else { return false }
        return current.id == messageID && current.favorite && current.sequence == star
    }
}

extension AppModel {
    func favoriteRemoval(for message: MessagePayload) -> FavoriteRemoval? {
        FavoriteRemoval(messageID: message.id, star: favorites[message.id], session: sessionID)
    }

    /// `listed`: the originating view still shows the message.
    func removalApplies(_ removal: FavoriteRemoval, listed: Bool) -> Bool {
        removal.applies(star: favorites[removal.messageID], listed: listed && !isRecalled(removal.messageID), session: sessionID)
    }

    /// The chat's confirmed removal. Nothing is sent once the decision no longer applies.
    func confirmRemoval(_ removal: FavoriteRemoval, of message: MessagePayload) async {
        guard message.id == removal.messageID,
              removalApplies(removal, listed: messages.contains { $0.id == message.id }) else { return }
        await favorite(message, value: false)
    }
}

// A presentation from one row can cover links in other rows on the same surface.
struct MessageCoverKey: PreferenceKey {
    nonisolated static let defaultValue = false
    nonisolated static func reduce(value: inout Bool, nextValue: () -> Bool) { value = value || nextValue() }
}

// Page IDs plus live admissions in the covered creation range. A partial
// refresh of the head cannot make an already visible older favorite disappear.
@MainActor struct FavoriteWindow {
    private var ids = Set<String>()
    private var headMark: Int64?
    private(set) var before: Int64 = 0

    func rows(in model: AppModel) -> [MessagePayload] {
        guard let headMark else { return [] }
        return model.favoriteRows(ids: ids, before: before, since: headMark)
    }

    mutating func apply(_ page: HistorySnapshot, requestedBefore: Int64, model: AppModel) {
        let previousMark = headMark, head = requestedBefore == 0
        let refresh = head && previousMark != nil
        if refresh && page.results.has_more {
            // Some rows were admitted by a newer live star, not by a page ID.
            // Pin them before moving either the head mark or the seek cursor.
            for row in rows(in: model) {
                if row.sequence < page.results.next_before || (model.favorites[row.id]?.sequence ?? 0) > page.next_favorite_cursor {
                    ids.insert(row.id)
                } else {
                    // Inside its range the refreshed head is authoritative; its
                    // actual IDs are added below. Do not retain an omitted star.
                    ids.remove(row.id)
                }
            }
        } else if refresh { ids.removeAll() } // A complete head replaces membership.
        ids.formUnion(page.results.messages.map(\.id))
        if head { headMark = page.next_favorite_cursor }
        if !refresh || !page.results.has_more || model.hasUnloadedStar(since: previousMark ?? 0) {
            before = page.results.next_before
        }
    }
}

struct HistoryBrowser: View {
    let model: AppModel
    let favoritesOnly: Bool
    let selection: MessageSelection
    /// The original to reveal in the chat; `true` highlights its whole file group (a group reply's quote).
    let jump: (MessagePayload, Bool) -> Void
    @Environment(\.dismiss) private var dismiss
    var prefs = LocalPreferences()
    @State private var collapsed = Set<String>()
    @State private var covered = false
    @State private var readingBlock: String?
    @State private var term = ""
    @State private var kind = HistoryFilter.all
    @State private var tagChoice: String?
    @State private var hits: [MessagePayload] = []
    @State private var favoriteWindow = FavoriteWindow()
    @State private var searchBefore: Int64 = 0
    private var before: Int64 { favoritesOnly ? favoriteWindow.before : searchBefore }
    @State private var searched = false
    @State private var issue = ""
    @State private var ticket = UUID()
    @State private var listRevision = UUID()
    @State private var moreJob: Task<Void, Never>?
    @State private var moreIssue = ""
    @State private var job: Task<Void, Never>?
    @State private var galleryID: String?
    private var surface: GroupSurface { favoritesOnly ? .favorites : .search }
    private var blocks: [TimelineBlock] { TimelineBlock.collect(rows, grouped: prefs.groupFiles) }
    private var valid: Bool {
        let q = term.trimmingCharacters(in: .whitespacesAndNewlines)
        return q.utf8.count <= 256 && (!q.isEmpty || kind != .all || tagChoice != nil)
    }
    private var rows: [MessagePayload] {
        if favoritesOnly { return favoriteWindow.rows(in: model) }
        return hits.filter { model.isCurrentHit($0) }
    }
    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: prefs.timelineSpacing) {
                    controls
                    ForEach(blocks) { block in
                        // Group actions see only the matched or starred members this view lists.
                        TimelineBlockView(block: block, collapsed: $collapsed, selection: selection,
                                          group: GroupMenuContext(model: model, surface: surface, shown: { rows },
                                                                  manageTags: { model.tags.open(model: model); dismiss() })) { member, grouped in
                            MessageRow(model: model, message: member, visible: !covered && galleryID == nil, selection: selection, inBatch: grouped,
                                       history: HistoryRowActions(busy: job != nil, locate: { locate(member) },
                                                                  removeFavorite: favoritesOnly ? { unstar(member, $0) } : nil))
                        }
                    }
                    if before > 0 {
                        if !moreIssue.isEmpty { Text(moreIssue).foregroundStyle(.red) }
                        Button(favoritesOnly ? "More favorites" : "More results") { loadPage(more: true) }
                            .disabled(job != nil || moreJob != nil)
                    }
                }
                .scrollTargetLayout()
                .id(model.sessionID)
                .environment(\.openGallery, GalleryAction { galleryID = $0 })
                .environment(\.openQuote, QuoteAction { ref in
                    guard ref.live else { return }
                    run {
                        let original = try await model.locate(id: ref.id, sequence: ref.sequence)
                        try Task.checkCancellation()
                        jump(original, ref.group); dismiss()
                    }
                })
                .frame(maxWidth: 760).padding(.horizontal, 18).padding(.vertical, 20).frame(maxWidth: .infinity)
            }
            .scrollPosition(id: $readingBlock)
            .prefetchHistory(toward: .more, available: searched && before > 0 && moreJob == nil && job == nil && !covered && model.isActive,
                             identity: listRevision) { loadPage(more: true) }
            .onPreferenceChange(MessageCoverKey.self) { covered = $0 }
            .safeAreaInset(edge: .bottom) { GroupFeedback(model: model, surface: surface).padding(.horizontal, 12) }
            .modifier(GroupActionPresentation(model: model, surface: surface))
            .fullScreenCover(isPresented: Binding(get: { galleryID != nil }, set: { if !$0 { galleryID = nil } })) {
                // Only the images this view lists, minus collapsed groups and failed previews.
                ImageGallery(model: model, entries: GalleryIndex.eligible(blocks.filter { !collapsed.contains($0.id) }.flatMap(\.members),
                                                                          images: model.images), current: $galleryID)
            }
            .navigationTitle(favoritesOnly ? "Favorites" : "Search")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Back to timeline") { dismiss() } } }
            .onChange(of: model.unknownStarRevision, initial: true) {
                // A delta carries an ID, not the creation sequence or payload.
                // Refresh one head page quietly, never replay chat or clear rows
                // under the reader while waiting for an unknown star's payload.
                if favoritesOnly { loadPage(more: false) }
            }
            .onChange(of: term) { reset() }.onChange(of: kind) { reset() }.onChange(of: tagChoice) { reset() }
            .onDisappear { reset(); model.groups.leave(surface) }
        }
    }

    @ViewBuilder private var controls: some View {
        if favoritesOnly {
            Text("Shared across this Ferry server. Removing a star keeps the original message.").font(.callout)
            if !searched && job == nil { Button("Load favorites") { loadPage(more: false) } }
            else if searched && rows.isEmpty {
                Text(before > 0 ? "No remaining favorites on this page." : "No favorites yet. Star a message to find it here.")
            }
        } else {
            VStack(alignment: .leading, spacing: 8) {
                Text("Search all message history").font(.headline)
                TextField("Message text, link or filename", text: $term).textInputAutocapitalization(.never)
                    .textFieldStyle(.roundedBorder).autocorrectionDisabled().submitLabel(.search).onSubmit { if valid { loadPage(more: false) } }
                HStack {
                    Picker("Filter", selection: $kind) { ForEach(HistoryFilter.search, id: \.self) { Text($0.filterLabel).tag($0) } }
                    Button("Search", systemImage: "magnifyingglass") { loadPage(more: false) }.disabled(!valid || job != nil)
                }
                tagPicker
                if term.trimmingCharacters(in: .whitespacesAndNewlines).utf8.count > 256 { Text("Use at most 256 UTF-8 bytes.").foregroundStyle(.red) }
            }
            if rows.count != hits.count { Text("Some results changed. Search again for current matches.") }
            if searched && hits.isEmpty { Text("No matching messages.") }
        }
        if model.phase == .offline { Text(model.statusMessage ?? "Server offline").foregroundStyle(.orange) }
        if !issue.isEmpty { Text(issue).foregroundStyle(.red) }
        if job != nil { ProgressView("Loading…") }
    }

    /// Any tag, or one tag available in the open timeline. Combines with the text and the type.
    @ViewBuilder private var tagPicker: some View {
        let available = model.tags.available(in: model.timeline.id)
        if !available.isEmpty || tagChoice != nil {
            LabeledContent("Tag") {
                Picker("Tag", selection: $tagChoice) {
                    Text("Any tag").tag(String?.none)
                    ForEach(available) { tag in Text(verbatim: tag.name).tag(Optional(tag.id)) }
                    if let chosen = tagChoice, !available.contains(where: { $0.id == chosen }) {
                        Text("Deleted tag").tag(Optional(chosen))
                    }
                }.labelsHidden()
            }
        }
    }

    private func unstar(_ row: MessagePayload, _ removal: FavoriteRemoval) {
        // Only the row still listed here, with the very star the user confirmed removing.
        guard row.id == removal.messageID, model.removalApplies(removal, listed: rows.contains { $0.id == row.id }) else { return }
        run {
            await model.favorite(row, value: false)
            if model.favorites[row.id]?.favorite == true { throw TransferIssue(model.sendError ?? "Could not remove favorite.") }
        }
    }
    private func reset() {
        if searched || job != nil || moreJob != nil { model.releaseHistoryRows() }
        listRevision = UUID(); moreJob?.cancel(); moreJob = nil; moreIssue = ""
        favoriteWindow = FavoriteWindow()
        ticket = UUID(); job?.cancel(); job = nil; hits = []; searchBefore = 0; searched = false; issue = ""; collapsed = []
        galleryID = nil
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
    private func loadPage(more: Bool) {
        guard favoritesOnly || valid else { return }
        let refresh = favoritesOnly && searched && !more
        if more { guard before > 0, moreJob == nil, job == nil else { return } }
        else if refresh { listRevision = UUID(); moreJob?.cancel(); moreJob = nil }
        else { reset() }
        let cursor = more ? before : 0, q = term, filter = kind, label = tagChoice, session = model.sessionID, revision = listRevision
        let fetch: @MainActor () async throws -> Void = {
            try Task.checkCancellation()
            guard session == model.sessionID else { throw CancellationError() }
            if favoritesOnly {
                let page = try await model.loadFavorites(before: cursor)
                guard !Task.isCancelled, revision == listRevision, session == model.sessionID else { throw CancellationError() }
                favoriteWindow.apply(page, requestedBefore: cursor, model: model)
            } else {
                let page = try await model.search(q, kind: filter, tag: label, before: cursor)
                guard !Task.isCancelled, revision == listRevision, session == model.sessionID else { throw CancellationError() }
                var known = Set(hits.map(\.id))
                hits.append(contentsOf: page.messages.filter { known.insert($0.id).inserted })
                searchBefore = page.next_before
            }
            searched = true
        }
        if !more && !refresh { run(fetch); return }
        // No header spinner, layout shift or disabling of the rows being read.
        moreIssue = ""
        moreJob = Task {
            defer { if listRevision == revision { moreJob = nil } }
            do { try await fetch() }
            catch {
                if listRevision == revision && session == model.sessionID && !Task.isCancelled {
                    if refresh { issue = error.localizedDescription } else { moreIssue = error.localizedDescription }
                }
            }
        }
    }
    private func locate(_ row: MessagePayload) {
        guard rows.contains(row) else { return }
        run {
            let original = try await model.locate(row)
            try Task.checkCancellation()
            if favoritesOnly && model.favorites[row.id]?.favorite != true { throw TransferIssue("That favorite was removed.") }
            jump(original, false); dismiss()
        }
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

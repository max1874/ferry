import SwiftUI

nonisolated enum HistoryFilter: String, CaseIterable, Sendable {
    case all, media, document, link, music, voice, gif
    var label: String {
        switch self {
        case .all: "All"
        case .media: "Media"
        case .document: "Files"
        case .link: "Links"
        case .music: "Music"
        case .voice: "Voice"
        case .gif: "GIFs"
        }
    }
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
              Set(favorite_changes.map(\.id)).count == favorite_changes.count,
              favorite_changes.allSatisfy({ ids.contains($0.id) && $0.sequence > 0 }) else { throw FerryClient.ClientError.invalidResponse }
    }
}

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


/// Search is a separate surface. It never changes the composition or chat cursors.
struct HistoryBrowser: View {
    let model: AppModel
    var favoritesOnly = false
    let jump: (MessagePayload, Bool) -> Void
    @Environment(\.dismiss) private var dismiss
    var prefs = LocalPreferences()
    @State private var term = ""
    @State private var kind = HistoryFilter.all
    @State private var tag: String?
    @State private var hits: [MessagePayload] = []
    @State private var searchBefore: Int64 = 0
    @State private var favoriteWindow = FavoriteWindow()
    private var before: Int64 { favoritesOnly ? favoriteWindow.before : searchBefore }
    @State private var searched = false
    @State private var issue = ""
    @State private var revision = UUID()
    @State private var job: Task<Void, Never>?
    @State private var galleryID: String?
    @State private var collapsed: Set<String> = []
    private var rows: [MessagePayload] { favoritesOnly ? favoriteWindow.rows(in: model) : hits.compactMap { model.currentHistoryRow($0) }.filter { row in tag.map { model.tags.ids(of: row).contains($0) } ?? true } }
    private var surface: GroupSurface { favoritesOnly ? .favorites : .search }
    private var blocks: [TimelineBlock] { TimelineBlock.collect(rows, grouped: prefs.groupFiles) }
    private var valid: Bool { (!term.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || kind != .all || tag != nil) && term.utf8.count <= 256 }
    private var actionContext: MessageActionContext {
        let current = revision, session = model.sessionID
        return MessageActionContext(id: current, session: session, current: { revision == current }, shown: { rows })
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: prefs.timelineSpacing) {
                    if favoritesOnly {
                        Text("Shared across this Ferry server. Removing a star keeps the original message.").font(.callout)
                        if !searched && job == nil { Button("Load favorites") { load(more: false) } }
                        if searched && rows.isEmpty { Text("No favorites yet. Star a message to find it here.") }
                    } else { VStack(alignment: .leading, spacing: 8) {
                        Text("Search all message history").font(.headline)
                        TextField("Message text, link or filename", text: $term)
                            .textInputAutocapitalization(.never).autocorrectionDisabled().textFieldStyle(.roundedBorder)
                            .submitLabel(.search).onSubmit { if valid { load(more: false) } }
                        Picker("Type", selection: $kind) { ForEach(HistoryFilter.allCases, id: \.self) { Text($0.label).tag($0) } }.pickerStyle(.menu)
                        if prefs.tags && model.tags.catalog != nil {
                            Picker("Tag", selection: $tag) {
                                Text("Any tag").tag(String?.none)
                                ForEach(model.tags.available(in: model.timeline.id)) { item in
                                    Label { Text(verbatim: item.name) } icon: { TagDot(color: item.color) }.tag(Optional(item.id))
                                }
                            }.pickerStyle(.menu)
                        }
                        Button("Search", systemImage: "magnifyingglass") { load(more: false) }.disabled(!valid || job != nil)
                        if term.utf8.count > 256 { Text("Use at most 256 UTF-8 bytes.").foregroundStyle(FerryTheme.errorText) }
                    }
                    }
                    if !issue.isEmpty { Text(issue).foregroundStyle(FerryTheme.errorText) }
                    if job != nil { ProgressView("Loading…") }
                    if !favoritesOnly && searched && hits.isEmpty { Text("No matching messages.") }
                    if !favoritesOnly && rows.count != hits.count { Text("Some results changed. Search again for current matches.") }
                    ForEach(blocks) { block in
                        TimelineBlockView(block: block, model: model, collapsed: $collapsed, surface: surface, shown: { actionContext.rows(in: model) }) { message, grouped in
                            VStack(alignment: .leading, spacing: 6) {
                                MessageRow(model: model, message: message, inBatch: grouped, history: true, playerActive: galleryID == nil, image: model.images[message.id],
                                    senderPhoto: model.senderPhoto(for: message), loadSenderPhoto: { await model.loadSenderPhoto(for: message) },
                                    loadImage: { await model.loadImage(for: message) }, loadFile: { await model.fileDownload(for: message) },
                                    recalling: model.retracting.contains(message.id), edit: nil,
                                    selection: model.recallSelection, toggleSelection: { model.toggleRecallSelection(message.id) })
                                HStack {
                                    Button("Go to message") { locate(message) }.font(.caption).disabled(job != nil || model.recallSelection != nil)
                                    if favoritesOnly { FavoriteControl(model: model, message: message, context: actionContext).labelStyle(.iconOnly).disabled(model.recallSelection != nil) }
                                }
                            }
                        }
                    }
                    if before > 0 { Button(favoritesOnly ? "More favorites" : "More results") { load(more: true) }.disabled(job != nil) }
                }
                .environment(\.openQuote, QuoteAction { locateQuote($0) })
                .environment(\.openGallery, GalleryAction { galleryID = $0 })
                .frame(maxWidth: 760).padding(.horizontal, 18).padding(.vertical, 20).frame(maxWidth: .infinity)
            }
            .prefetchHistory(toward: .more, available: searched && before > 0 && job == nil && galleryID == nil && model.isActive, identity: revision) { load(more: true) }
            .safeAreaInset(edge: .bottom) { GroupFeedback(model: model, surface: surface).padding(.horizontal, 12) }
            .modifier(GroupActionPresentation(model: model, surface: surface))
            .fullScreenCover(isPresented: Binding(get: { galleryID != nil }, set: { if !$0 { galleryID = nil } })) {
                ImageGallery(model: model, entries: GalleryIndex.eligible(blocks.filter { !collapsed.contains($0.id) }.flatMap(\.members), images: model.images), current: $galleryID).playbackBar(model.playback)
            }
            .sheet(isPresented: Binding(get: { model.tags.panel != nil }, set: { if !$0 { model.tags.closePanel() } })) { TagsView(model: model) }
            .ferryScreen()
            .modifier(MessageResultPresentation(model: model, context: actionContext, reply: reply))
            .navigationTitle(favoritesOnly ? "Favorites" : "Search").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if model.recallSelection == nil {
                    ToolbarItem(placement: .cancellationAction) { Button("Back to timeline") { dismiss() } }
                }
            }
            .onChange(of: model.unknownStarRevision, initial: true) { if favoritesOnly { load(more: false) } }
            .onChange(of: term) { reset() }
            .onChange(of: kind) { reset() }
            .onChange(of: tag) { reset() }
            .onChange(of: prefs.tags) { _, enabled in if !enabled { tag = nil } }
            .onChange(of: model.tags.available(in: model.timeline.id).map(\.id)) { _, available in if let tag, !available.contains(tag) { self.tag = nil } }
            .onChange(of: model.sessionID) { dismiss() }
            .onDisappear { reset(); model.groups.leave(surface); model.releaseHistoryRows() }
        }
    }

    private func reset() {
        model.leaveRecallSelection(context: revision)
        model.groups.leave(surface)
        job?.cancel(); job = nil; revision = UUID(); hits = []; searchBefore = 0; favoriteWindow = FavoriteWindow(); searched = false; issue = ""; galleryID = nil; collapsed = []
    }
    private func load(more: Bool) {
        guard favoritesOnly || valid else { return }
        if more { guard before > 0, job == nil else { return } }
        else if !(favoritesOnly && searched) { reset() }
        guard job == nil else { return }
        let cursor = more ? before : 0, session = model.sessionID, current = revision, query = term, filter = kind, selectedTag = tag
        issue = ""
        job = Task {
            defer { if current == revision { job = nil } }
            do {
                if favoritesOnly {
                    let page = try await model.loadFavorites(before: cursor)
                    guard !Task.isCancelled, session == model.sessionID, current == revision else { return }
                    favoriteWindow.apply(page, requestedBefore: cursor, model: model)
                } else {
                    let page = try await model.search(query, kind: filter, tag: selectedTag, before: cursor)
                    guard !Task.isCancelled, session == model.sessionID, current == revision else { return }
                    var known = Set(hits.map(\.id))
                    hits.append(contentsOf: page.messages.filter { known.insert($0.id).inserted })
                    searchBefore = page.next_before
                }
                searched = true
            } catch { if current == revision && !Task.isCancelled { issue = error.localizedDescription } }
        }
    }
    private func locateQuote(_ ref: ReplyRef) {
        guard ref.live, job == nil, model.recallSelection == nil else { return }
        let current = revision
        job = Task {
            defer { if current == revision { job = nil } }
            do {
                let original = try await model.locate(id: ref.id, sequence: ref.sequence)
                guard !Task.isCancelled, current == revision else { return }
                jump(original, ref.group); dismiss()
            } catch { if current == revision && !Task.isCancelled { issue = error.localizedDescription } }
        }
    }
    private func reply(_ members: [MessagePayload]) {
        let context = actionContext
        guard members.allSatisfy({ context.contains($0, in: model) }) else { return }
        if members.count == 1, let message = members.first, model.canReply(to: message, in: context) {
            locate(message, replyCount: 0, replyMembers: members)
        } else if let target = model.groupReplyTarget(members, in: context) {
            locate(target.first, replyCount: target.count, replyMembers: members)
        }
    }

    private func locate(_ message: MessagePayload, replyCount: Int? = nil, replyMembers: [MessagePayload] = []) {
        let context = actionContext
        guard job == nil, model.recallSelection == nil, context.contains(message, in: model) else { return }
        let current = revision
        job = Task {
            defer { if current == revision { job = nil } }
            do {
                let original = try await model.locate(message)
                guard !Task.isCancelled, current == revision else { return }
                guard model.recallSelection == nil, context.contains(message, in: model) else { return }
                if let replyCount {
                    guard replyMembers.allSatisfy({ context.contains($0, in: model) }), model.canReply(to: original) else {
                        throw TransferIssue("Reply is no longer available. Your draft was kept.")
                    }
                    model.startReply(to: original, group: replyCount)
                }
                jump(original, (replyCount ?? 0) > 0); dismiss()
            } catch { if current == revision && !Task.isCancelled { issue = error.localizedDescription } }
        }
    }
}

import SwiftUI
import PhotosUI
import UIKit
import UniformTypeIdentifiers

struct TimelineBlock: Identifiable {
    let id: String
    var members: [MessagePayload]

    static func collect(_ messages: [MessagePayload], grouped: Bool) -> [Self] {
        var result: [Self] = [], batchIndex: [String: Int] = [:]
        for message in messages {
            // The canonical key already scopes the send to its authenticated
            // device. Never infer a batch from adjacent sequences, name or time.
            if grouped, message.file != nil, let key = message.batchID, key.wholeMatch(of: /[0-9a-f]{32}/) != nil {
                if let i = batchIndex[key] { result[i].members.append(message) }
                else { batchIndex[key] = result.count; result.append(Self(id: "batch:" + key, members: [message])) }
            } else { result.append(Self(id: message.id, members: [message])) }
        }
        return result
    }
}

// The caller supplies an already-filtered block. Layout never looks up other batch members.
struct TimelineBlockView<Member: View>: View {
    let block: TimelineBlock
    @Binding var collapsed: Set<String>
    let selection: MessageSelection
    /// The group's own menu (header and background), distinct from each member's menu.
    var group: GroupMenuContext? = nil
    /// The jump from a group reply's quote marks the whole group, like a row's reading highlight.
    var highlighted = false
    @ViewBuilder var row: (MessagePayload, Bool) -> Member

    var body: some View {
        let first = block.members[0]
        if block.id == first.id { row(first, false) }
        else {
            let grouped = block.members.count > 1, open = !collapsed.contains(block.id)
            VStack(spacing: 8) {
                if grouped {
                    Button {
                        if !collapsed.insert(block.id).inserted { collapsed.remove(block.id) }
                    } label: {
                        HStack {
                            Label("\(block.members.count) files", systemImage: open ? "chevron.down" : "chevron.right")
                            Spacer()
                            // The union of the listed members' tags.
                            if let group { TagPills(tags: group.model.tags.union(block.members, in: group.model.timeline.id)) }
                            MessageMetadata(message: first, members: block.members)
                        }
                    }.buttonStyle(.plain).accessibilityValue(open ? "Expanded" : "Collapsed")
                        .disabled(selection.active && block.members.contains { selection.selected.contains($0.id) })
                        .modifier(GroupMenuModifier(members: block.members, context: selection.active ? nil : group))
                    if let tags = group?.model.tags {
                        if block.members.contains(where: { tags.pending.contains($0.id) }) { Text("Updating tags…").font(.caption) }
                        if let failure = tags.failures[block.id] { Text(failure).font(.caption).foregroundStyle(.red) }
                    }
                }
                if !grouped || open {
                    BatchLayout {
                        ForEach(block.members) { member in row(member, grouped).id(member.id) }
                    }
                }
            }
            .padding(grouped ? 10 : 0)
            .background {
                // Stateless chrome only: toggling the menu never changes member row identity.
                // The group is one message bubble, the same shape and colour as a single row's.
                if grouped {
                    MessageBubble.shape(mine: first.isCurrentDevice).fill(MessageBubble.fill(mine: first.isCurrentDevice))
                        .modifier(GroupMenuModifier(members: block.members, context: selection.active ? nil : group))
                }
            }
            .padding(first.isCurrentDevice ? .leading : .trailing, grouped ? MessageBubble.inset : 0)
            .background(highlighted ? Color.accentColor.opacity(0.1) : .clear, in: .rect(cornerRadius: 12))
        }
    }
}

// Compare the viewport *before* the tail changed. The new rows can make a
// reader who was at the bottom look far from it, and users can be far from
// either paging edge without ever requesting more history.
nonisolated struct ChatTailSample: Equatable, Sendable {
    let sequence: Int64?
    let atBottom: Bool

    init(sequence: Int64?, bottomGap: CGFloat) {
        self.sequence = sequence
        atBottom = bottomGap <= 2
    }

    func shouldFollow(_ next: Self, userScrolling: Bool) -> Bool {
        !userScrolling && atBottom && (next.sequence ?? 0) > (sequence ?? 0)
    }
}

struct TimelineView: View {
    @Bindable var model: AppModel
    var prefs = LocalPreferences()
    @State private var rowCovered = false
    @State private var importingFile = false
    @State private var composerFocused = false
    @State private var pendingPaste: LongTextPaste?
    @State private var decidingPaste = false
    @State private var tool: HistoryTool?
    @State private var path: [SettingsRoute] = []
    @State private var collapsed = Set<String>()
    @State private var memberJump: String?
    @State private var keepMemberVisible: String?
    @State private var topBlock: String?
    @State private var visibleBatchMembers = Set<String>()
    @State private var userScrolling = false
    @State private var earlierJob: Task<Void, Never>?
    @State private var earlierIssue: String?
    @State private var selection = MessageSelection()
    @State private var confirmingDelete = false
    @State private var pendingJump: (message: MessagePayload, group: Bool)?
    @State private var readingID: String?
    /// The reveal came from a group reply's quote: highlight `readingID`'s whole file group, as on Web.
    @State private var readingGroup = false
    @State private var prep = QueuePreparation()
    @State private var hovering = false
    @State private var pickingMedia = false
    @State private var media: [PhotosPickerItem] = []
    @State private var pendingFiles: [URL] = []
    @State private var pickerSession: UUID?
    /// The type and tag filters' applied query; empty shows the chat.
    @State private var query = TimelineFilterQuery()
    @State private var showingMenu = false
    @State private var menuChoice: MenuChoice?
    @State private var galleryID: String?
    @State private var awayFromNewest = false
    @State private var expirySheet: ExpirySheet?

    /// The applied filter, nil while the chat shows.
    private var filter: TimelineFilterQuery? { query.isEmpty ? nil : query }

    private var blocks: [TimelineBlock] { TimelineBlock.collect(model.messages, grouped: prefs.groupFiles) }

    /// The chat's images in reading order, minus collapsed groups and failed previews.
    private var galleryEntries: [MessagePayload] {
        GalleryIndex.eligible(blocks.filter { !collapsed.contains($0.id) }.flatMap(\.members), images: model.images)
    }

    private var timelineUncovered: Bool {
        path.isEmpty && tool == nil && !rowCovered && !importingFile && !pickingMedia && !confirmingDelete && !decidingPaste
            && filter == nil && galleryID == nil && !showingMenu && model.clear == nil
            && model.pendingTimeline == nil && model.groups.document == nil && model.groups.showing(.timeline)?.phase != .confirming
            && model.timelineEditor == nil && model.devices == nil && model.tags.panel == nil
            && expirySheet == nil && model.autoCleanup == nil
    }
    // Where a tap may start a player: not under what replaces or takes over the chat. The navigation menu,
    // top-bar menus, the storage popover and confirmation dialogs are transient. Once started, a sent
    // attachment keeps playing in the play bar across all of them; only a composer preview ends here.
    private var playbackUncovered: Bool {
        path.isEmpty && tool == nil && !importingFile && !pickingMedia && filter == nil && galleryID == nil
            && model.clear == nil && model.groups.document == nil && model.devices == nil && model.timelineEditor == nil
            && model.autoCleanup == nil
            && model.tags.panel == nil
    }
    // A camera is allowed over its own composer, but not over another tool.
    private var composerUncovered: Bool { timelineUncovered && !selection.active }
    private var captureBusy: Bool { model.voice.busy || model.camera.busy }
    // In the managed timeline only a media v1 connector takes files, and only between turns.
    // A reply carries text only: cancel it to add files.
    private var addingDisabled: Bool {
        model.isSending || captureBusy || prep.busy || model.queueRoom <= 0 || !model.agentFilesAllowed || model.replyDraft != nil
    }

    private var cameraPresentation: Binding<CameraRequest?> {
        Binding(get: { model.camera.picker }, set: { [request = model.camera.picker] value in
            if value == nil, let request { model.camera.dismiss(request) }
        })
    }

    // Buttons change the model's state themselves; these bindings never cancel what they did not see.
    private var leavingTimeline: Binding<Bool> { Binding(get: { model.pendingTimeline != nil }, set: { _ in }) }
    private var reviewingClear: Binding<Bool> {
        Binding(get: { model.clear != nil }, set: { if !$0 { model.closeClearHistory() } })
    }
    private var showingGallery: Binding<Bool> { Binding(get: { galleryID != nil }, set: { if !$0 { galleryID = nil } }) }
    private var editingTimeline: Binding<Bool> {
        Binding(get: { model.timelineEditor != nil }, set: { if !$0 { model.closeTimelineEditor() } })
    }
    private var showingDevices: Binding<Bool> { Binding(get: { model.devices != nil }, set: { if !$0 { model.closeDevices() } }) }
    private var reviewingAutoCleanup: Binding<Bool> {
        Binding(get: { model.autoCleanup != nil }, set: { if !$0 { model.closeAutoCleanup() } })
    }
    // `Manage tags…` from Search or Favorites opens once that sheet has gone.
    private var showingTags: Binding<Bool> {
        Binding(get: { model.tags.panel != nil && tool == nil }, set: { if !$0 { model.tags.closePanel() } })
    }

    var body: some View {
        NavigationStack(path: $path) {
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(spacing: prefs.timelineSpacing) {
                        if (model.timelineBefore ?? 0) > 0 {
                            Button("Load earlier messages") { earlier(proxy) }
                                .disabled(earlierJob != nil)
                            if let earlierIssue { Text(earlierIssue).foregroundStyle(.red) }
                        }
                        if model.timelineBefore == nil && model.phase != .offline { ProgressView("Loading latest messages…") }
                        if model.timelineBefore == 0 && model.messages.isEmpty {
                            ContentUnavailableView("Ready to ferry", systemImage: "shippingbox",
                                                   description: Text("Send text or a file to your other devices."))
                        }
                        let starts = SenderRuns.starts(blocks)
                        ForEach(blocks) { block in
                            senderRow(block, start: starts.contains(block.id), proxy: proxy).id(block.id)
                        }
                        // The connector's live activity under the running turns, in server order.
                        if model.timeline.protected && !model.agent.progress.isEmpty {
                            ForEach(model.agent.progress, id: \.source) { turn in
                                AgentWorkingBubble(turn: turn).padding(.leading, SenderMark.gutter)
                            }
                            Color.clear.frame(height: 1).id(Self.progressEnd)
                        }
                    }
                    .scrollTargetLayout()
                    .id(model.sessionID)
                    .environment(\.openGallery, GalleryAction { galleryID = $0 })
                    .environment(\.openQuote, QuoteAction { openQuote($0, proxy: proxy) })
                    .frame(maxWidth: 760)
                    .padding(.horizontal, 18).padding(.vertical, 20)
                    .frame(maxWidth: .infinity)
                }
                // Native identity-based retention; no .top alignment that would
                // snap a partially visible row to the edge after a prepend.
                .scrollPosition(id: $topBlock)
                .defaultScrollAnchor(.bottom, for: .initialOffset)
                .prefetchHistory(toward: .earlier, available: earlierJob == nil && (model.timelineBefore ?? 0) > 0
                                 && timelineUncovered && !model.camera.busy && model.isActive,
                                 identity: model.sessionID) { earlier(proxy) }
                .onPreferenceChange(MessageCoverKey.self) { rowCovered = $0 }
                .scrollDismissesKeyboard(.interactively)
                .simultaneousGesture(TapGesture().onEnded { composerFocused = false })
                .onDrop(of: QueuePreparation.dropTypes, isTargeted: $hovering) { providers in
                    guard composerUncovered, !captureBusy else { return false }
                    return prep.drop(providers, model: model)
                }
                .overlay(alignment: .top) {
                    if hovering && model.agentFilesAllowed { Label("Drop files to queue — Send publishes", systemImage: "plus.circle").padding().background(.regularMaterial, in: .capsule).allowsHitTesting(false) }
                }
                .onScrollPhaseChange { _, phase in
                    userScrolling = phase == .tracking || phase == .interacting || phase == .decelerating
                }
                .onScrollGeometryChange(for: ChatTailSample.self) { [tail = model.latestSequence] geometry in
                    ChatTailSample(sequence: tail, bottomGap: geometry.contentSize.height - geometry.visibleRect.maxY)
                } action: { old, new in
                    guard old.shouldFollow(new, userScrolling: userScrolling), readingID == nil, tool == nil, filter == nil,
                          path.isEmpty, !selection.active, let last = blocks.last else { return }
                    proxy.scrollTo(last.id, anchor: .bottom)
                }
                // The arrow appears once the newest rows are well out of view, not after a few points.
                .onScrollGeometryChange(for: Bool.self) { geometry in
                    geometry.contentSize.height - geometry.visibleRect.maxY > max(120, geometry.visibleRect.height / 3)
                } action: { _, away in awayFromNewest = away }
                // The filter replaces what is shown, not the chat: keep its rows and reading position.
                .opacity(filter == nil ? 1 : 0)
                .allowsHitTesting(filter == nil)
                .accessibilityHidden(filter != nil)
                .overlay {
                    if let filter {
                        FilteredTimeline(model: model, query: filter, close: closeFilter) { target, group in
                            closeFilter(); reveal(target, group: group, proxy: proxy)
                        }
                    }
                }
                .safeAreaInset(edge: .top) {
                    if readingID != nil && filter == nil {
                        Button("Back to latest", systemImage: "arrow.down") {
                            earlierJob?.cancel(); readingID = nil; memberJump = nil
                            if let last = blocks.last { withAnimation { proxy.scrollTo(last.id, anchor: .bottom) } }
                        }.buttonStyle(.glass)
                    }
                }
                // Keep a reader at the end pinned there as a Working bubble grows; never move anyone else.
                .onChange(of: model.agent.progress) { _, turns in
                    guard !turns.isEmpty, !awayFromNewest, !userScrolling, readingID == nil, filter == nil, tool == nil, path.isEmpty else { return }
                    proxy.scrollTo(Self.progressEnd, anchor: .bottom)
                }
                .onChange(of: model.playback.reveal) { _, request in
                    guard let request else { return }
                    model.playback.finishReveal(request)
                    revealPlaying(request.message, proxy: proxy)
                }
                .sheet(item: $tool, onDismiss: {
                    model.releaseHistoryRows()
                    guard let target = pendingJump else { return }
                    pendingJump = nil
                    reveal(target.message, group: target.group, proxy: proxy)
                }) { tool in
                    // A sheet covers the app's play bar; show it again above the sheet's own top bar.
                    Group {
                        switch tool {
                        case .search, .favorites:
                            HistoryBrowser(model: model, favoritesOnly: tool == .favorites, selection: selection) { target, group in
                                pendingJump = (target, group)
                            }.id(model.sessionID)
                        case .export: ArchiveExportView(model: model)
                        }
                    }.playbackBar(model.playback)
                }
                .sheet(isPresented: $showingMenu, onDismiss: applyMenuChoice) {
                    NavigationMenu(model: model) { choice in menuChoice = choice; showingMenu = false }
                }
                .fullScreenCover(isPresented: showingGallery) {
                    ImageGallery(model: model, entries: galleryEntries, current: $galleryID)
                }
                .safeAreaInset(edge: .bottom) {
                    if filter == nil {
                        bottomBar.disabled(selection.active)
                            .overlay(alignment: .topTrailing) { jumpArrow(proxy) }
                    }
                }
            }
            .settingsDestination(model: model)
            .onChange(of: path) { if !path.isEmpty { composerFocused = false; earlierJob?.cancel() } }
            .onChange(of: tool) { if tool != nil { earlierJob?.cancel() } }
            .navigationTitle(selection.active ? "FerryDrop" : "")
            .navigationBarTitleDisplayMode(.inline)
            .modifier(GroupActionPresentation(model: model, surface: .timeline))
            .toolbar {
                if selection.active {
                    ToolbarItem(placement: .topBarLeading) {
                        Button("Cancel") { selection.close() }.disabled(selection.busy)
                    }
                    ToolbarItem(placement: .topBarTrailing) {
                        if selection.busy {
                            Button(selection.stopping ? "Stopping…" : "Stop") { selection.stopping = true }.disabled(selection.stopping)
                        } else {
                            let count = selection.liveIDs(model).count
                            Button("Delete \(count)", role: .destructive) { confirmingDelete = true }.disabled(count == 0)
                                .confirmationDialog("Delete \(count) selected item(s) from all devices?", isPresented: $confirmingDelete, titleVisibility: .visible) {
                                    Button("Delete selected", role: .destructive) { selection.deleteConfirmed(selection.liveIDs(model), model: model) }
                                    Button("Cancel", role: .cancel) {}
                                } message: { Text("Copies and downloads already saved remain. Failed items stay selected for retry.") }
                        }
                    }
                } else { conversationTools }
            }
        }
        .fileImporter(isPresented: $importingFile, allowedContentTypes: [.data], allowsMultipleSelection: true) { result in
            switch result {
            case .success(let urls): pendingFiles = urls; consumePicks()
            case .failure(let error): if (error as NSError).code != NSUserCancelledError { model.fileImportFailed(error) }
            }
        }
        .photosPicker(isPresented: $pickingMedia, selection: $media,
                      maxSelectionCount: max(1, model.queueRoom), selectionBehavior: .ordered,
                      matching: .any(of: [.images, .videos]), preferredItemEncoding: .current)
        .fullScreenCover(item: cameraPresentation) { request in
            SystemCameraPicker(request: request, model: model).ignoresSafeArea().interactiveDismissDisabled()
        }
        .sheet(isPresented: reviewingClear) { ClearHistoryView(model: model) }
        // A created timeline opens only after its editor has gone, through the usual switch flow.
        .sheet(isPresented: editingTimeline, onDismiss: {
            if let added = model.takeAddedTimeline() { model.requestTimeline(added, preparing: prep.busy) }
        }) { TimelineEditorView(model: model, preparing: { prep.busy }) }
        .sheet(isPresented: showingDevices) { DevicesView(model: model).playbackBar(model.playback) }
        .sheet(isPresented: reviewingAutoCleanup) { AutoCleanupView(model: model) }
        .sheet(item: $expirySheet) { sheet in
            switch sheet {
            case .custom:
                CustomDurationSheet(title: "Custom expiry", initial: model.expiryChoice) { model.chooseExpiry($0) }
            case .changeDefault:
                ExpiryDefaultSheet(initial: model.expiryDefault) { model.setExpiryDefault($0) }
            }
        }
        .sheet(isPresented: showingTags) { TagsView(model: model) }
        .alert("Leave this timeline?", isPresented: leavingTimeline, presenting: model.pendingTimeline) { _ in
            Button("Discard and leave", role: .destructive) { model.confirmTimelineSwitch(preparing: prep.busy) }
            Button("Cancel", role: .cancel) { model.cancelTimelineSwitch() }
        } message: { next in
            Text(verbatim: "Leave “\(model.timeline.name)” for “\(next.name)” and discard unsent text, edits and queued attachments? Nothing will be sent to another timeline.")
        }
        .onChange(of: media) { consumePicks() }
        .onChange(of: shownPhotoKeys) { _, keys in model.senderPhotos.retain(keys) }
        .onChange(of: model.tags.available(in: model.timeline.id).map(\.id)) { _, ids in pruneTagFilter(ids) }
        .onChange(of: model.isActive) { _, active in if active { consumePicks() } else { prep.stop(); selection.stopping = true } }
        .onChange(of: composerUncovered) { if !composerUncovered { model.camera.cancel(); leaveVoiceComposer() } }
        .onChange(of: model.sessionID) {
            // A new timeline or session: nothing view-owned from the previous one carries over.
            earlierJob?.cancel(); earlierIssue = nil; selection.close(); query = TimelineFilterQuery(); galleryID = nil
            collapsed = []; readingID = nil; memberJump = nil; keepMemberVisible = nil; pendingJump = nil
            visibleBatchMembers = []; pickerSession = nil; prep.stop()
            expirySheet = nil
        }
        .onDisappear { model.camera.composerDisappeared(); leaveVoiceComposer(); earlierJob?.cancel(); prep.stop(); selection.close() }
        .alert("Queue pasted text as a .txt file?", isPresented: $decidingPaste, presenting: pendingPaste) { paste in
            Button("Queue .txt") { model.queueTextFile(paste.text); pendingPaste = nil }
            Button("Keep as text", role: .cancel) { paste.keepAsText(); pendingPaste = nil }
        } message: { _ in Text("Only Send publishes it. Search can find the filename but not the text inside the file.") }
    }

    @ToolbarContentBuilder private var conversationTools: some ToolbarContent {
        // Leading: the menu, then the type and tag filters side by side, as on Web.
        ToolbarItemGroup(placement: .topBarLeading) {
            Button("Open menu", systemImage: "line.3.horizontal", action: openMenu)
                .labelStyle(.iconOnly).accessibilityIdentifier("open-menu")
            typeFilterMenu
            tagFilterMenu
            if !query.isEmpty {
                Button("Reset filters", systemImage: "xmark.circle") { closeFilter() }
                    .labelStyle(.iconOnly).disabled(model.timelineBefore == nil)
                    .accessibilityIdentifier("reset-filters")
            }
        }
        ToolbarItemGroup(placement: .topBarTrailing) {
            // Favorites, Search and ⋮ (Select messages, Auto-cleanup, Clear history) don't apply to a type
            // or tag filter's results; they return with All, as on Web.
            if filter == nil {
                Button("Favorites", systemImage: "star") { tool = .favorites }
                    .disabled(model.timelineBefore == nil)
                    .accessibilityIdentifier("open-favorites")
                Button("Search history", systemImage: "magnifyingglass") { tool = .search }
                    .disabled(model.timelineBefore == nil)
                Menu {
                    Button("Select messages", systemImage: "checklist") { composerFocused = false; selection.active = true }
                        .disabled(model.messages.isEmpty || model.isSending || prep.busy || !model.retracting.isEmpty)
                    Button(AutoCleanupReview.menuTitle(model.retentionSeconds), systemImage: "timer") {
                        composerFocused = false; model.openAutoCleanup()
                    }
                    .disabled(model.phase != .connected || !model.canConfigureAutoCleanup)
                    .accessibilityIdentifier("auto-cleanup")
                    Button("Clear history", systemImage: "trash", role: .destructive) { composerFocused = false; model.openClearHistory() }
                        .disabled(model.phase != .connected || model.timelineBefore == nil || model.timelineBusy || prep.busy)
                } label: { Label("More options", systemImage: "ellipsis") }
            }
        }
    }

    private func openMenu() { composerFocused = false; model.loadTimelines(); showingMenu = true }

    /// Changes what is shown, not which timeline is open. Several types are alternatives.
    private var typeFilterMenu: some View {
        Menu {
            Toggle("All", isOn: Binding(get: { query.kinds.isEmpty }, set: { _ in changeFilter(kinds: [], tags: query.tags) }))
            ForEach(TimelineFilterQuery.types, id: \.self) { kind in
                Toggle(isOn: Binding(get: { query.kinds.contains(kind) }, set: { _ in
                    changeFilter(kinds: TimelineFilterQuery.toggled(query.kinds, kind, order: TimelineFilterQuery.types), tags: query.tags)
                })) { Text(kind.label) }
            }
        } label: {
            Text(verbatim: query.typeText).lineLimit(1)
        }
        .menuActionDismissBehavior(.disabled)
        .disabled(model.timelineBefore == nil)
        .accessibilityLabel(Text(verbatim: query.typeName))
        .accessibilityIdentifier("timeline-filter")
    }

    /// The tags available in the open timeline; hidden when there are none. Several tags are alternatives.
    @ViewBuilder private var tagFilterMenu: some View {
        let available = model.tags.available(in: model.timeline.id)
        if !available.isEmpty {
            let names = query.tags.map { id in available.first { $0.id == id }?.name ?? "Tag" }
            Menu {
                Toggle("All tags", isOn: Binding(get: { query.tags.isEmpty }, set: { _ in changeFilter(kinds: query.kinds, tags: []) }))
                ForEach(available) { tag in
                    Toggle(isOn: Binding(get: { query.tags.contains(tag.id) }, set: { _ in
                        changeFilter(kinds: query.kinds, tags: TimelineFilterQuery.toggled(query.tags, tag.id, order: available.map(\.id)))
                    })) {
                        Label { Text(verbatim: tag.name) } icon: { tag.color.menuImage() }
                    }
                }
            } label: {
                Text(verbatim: TimelineFilterQuery.tagText(names)).lineLimit(1)
            }
            .menuActionDismissBehavior(.disabled)
            .disabled(model.timelineBefore == nil)
            .accessibilityLabel(Text(verbatim: TimelineFilterQuery.tagName(names)))
            .accessibilityIdentifier("timeline-tag-filter")
        }
    }

    /// Both filters propose a query; types and tags narrow the same results. Empty returns to the chat.
    private func changeFilter(kinds: [HistoryFilter], tags: [String]) {
        guard model.timelineBefore != nil, !selection.active else { return }
        let next = TimelineFilterQuery(kinds: kinds, tags: tags)
        guard next != query else { return }
        if next.isEmpty { closeFilter(); return }
        composerFocused = false
        query = next
    }

    /// A chosen tag that was deleted or left this timeline drops out; the rest stays applied.
    private func pruneTagFilter(_ available: [String]) {
        let kept = query.tags.filter { available.contains($0) }
        guard kept.count != query.tags.count else { return }
        if kept.isEmpty && query.kinds.isEmpty { closeFilter() } else { query.tags = kept }
    }

    private func closeFilter() {
        guard filter != nil else { return }
        query = TimelineFilterQuery()
        model.releaseHistoryRows()
    }

    /// Shared by Search, Favorites and the filter: reveal the confirmed original in the chat.
    /// `group`: a group reply's quote highlights the original's whole file group when the chat shows one.
    private func reveal(_ target: MessagePayload, group: Bool = false, proxy: ScrollViewProxy) {
        if let batch = target.batchID { collapsed.remove("batch:" + batch) }
        guard let block = blocks.first(where: { $0.members.contains { $0.id == target.id } }) else {
            model.fileImportFailed(TransferIssue("That message was recalled.")); return
        }
        readingID = target.id
        readingGroup = group
        // An off-screen LazyVStack block must exist before its nested
        // member ID is scrollable. Finish in the member's onChange.
        memberJump = block.id == target.id ? nil : target.id
        proxy.scrollTo(block.id, anchor: .center)
    }

    /// A reply's quote: reveal its original in the chat, located first when the chat hasn't loaded it.
    private func openQuote(_ ref: ReplyRef, proxy: ScrollViewProxy) {
        guard ref.live, !selection.active, model.isActive, !model.localLock.locked else { return }
        if let loaded = model.messages.first(where: { $0.id == ref.id }) { reveal(loaded, group: ref.group, proxy: proxy); return }
        let session = model.sessionID
        Task {
            do {
                let original = try await model.locate(id: ref.id, sequence: ref.sequence)
                guard session == model.sessionID, model.isActive else { return }
                reveal(original, group: ref.group, proxy: proxy)
            } catch is CancellationError {
            } catch {
                if session == model.sessionID { model.fileImportFailed(error) }
            }
        }
    }

    /// The play bar's Go to message: leave Settings, a filter, Devices or a Search, Favorites or Export sheet and reveal
    /// the playing message in the chat, as Search's Go to message does. One the chat hasn't loaded is located first.
    private func revealPlaying(_ message: MessagePayload, proxy: ScrollViewProxy) {
        guard !selection.active, model.isActive, !model.localLock.locked else { return }
        let session = model.sessionID
        path = []; galleryID = nil; showingMenu = false
        if model.devices != nil { model.closeDevices() }
        closeFilter()
        Task {
            do {
                let original = model.messages.contains(where: { $0.id == message.id }) ? message : try await model.locate(message)
                guard session == model.sessionID, model.isActive else { return }
                if tool != nil { pendingJump = (original, false); tool = nil } // The sheet's dismissal reveals it.
                else { reveal(original, proxy: proxy) }
            } catch is CancellationError {
            } catch {
                if session == model.sessionID { model.fileImportFailed(error) }
            }
        }
    }

    private func applyMenuChoice() {
        guard let choice = menuChoice else { return }
        menuChoice = nil
        switch choice {
        case .timeline(let target): model.requestTimeline(target, preparing: prep.busy)
        case .manage(let mode): model.openTimelineEditor(mode, preparing: prep.busy)
        case .tags: model.tags.open(model: model)
        case .devices: model.openDevices()
        case .export: closeFilter(); tool = .export
        case .settings: path.append(.settings)
        case .changeServer:
            // A cancellable form over this session; it confirms unsent work only before connecting.
            model.beginServerChange()
        }
    }

    /// Returns to the newest message without sending the draft or reading more history.
    @ViewBuilder private func jumpArrow(_ proxy: ScrollViewProxy) -> some View {
        if awayFromNewest && !selection.active, let last = blocks.last {
            Button("Jump to latest message", systemImage: "arrow.down") {
                readingID = nil; memberJump = nil
                withAnimation { proxy.scrollTo(last.id, anchor: .bottom) }
            }
            .labelStyle(.iconOnly).buttonStyle(.glass).buttonBorderShape(.circle)
            .padding(.trailing, 16)
            .alignmentGuide(.top) { $0[.bottom] + 8 }
            .accessibilityIdentifier("jump-to-latest")
        }
    }

    private func earlier(_ proxy: ScrollViewProxy) {
        guard earlierJob == nil, (model.timelineBefore ?? 0) > 0, tool == nil, filter == nil, path.isEmpty, model.isActive else { return }
        earlierIssue = nil
        let session = model.sessionID
        earlierJob = Task {
            defer { earlierJob = nil }
            do {
                guard session == model.sessionID else { return }
                var anchor: TimelineBlock?, memberAnchor: String?
                let applied = try await model.loadEarlier {
                    // Capture immediately before the merge, not when the network
                    // request starts: the reader may have moved in the meantime.
                    let displayed = blocks
                    anchor = displayed.first { $0.id == topBlock } ?? displayed.first
                    if let anchor {
                        memberAnchor = anchor.members.first { visibleBatchMembers.contains($0.id) }?.id ?? anchor.members.first?.id
                    }
                }
                guard applied, !Task.isCancelled, model.sessionID == session, let anchor,
                      let block = blocks.first(where: { $0.id == anchor.id }) else { return }
                if let memberAnchor, anchor.members.first?.id != block.members.first?.id, !collapsed.contains(block.id) {
                    // The page split a batch. Its block ID is stable, but the
                    // old first member now lies below the newly prepended tiles.
                    keepMemberVisible = memberAnchor
                    if topBlock != block.id { proxy.scrollTo(block.id) }
                } // For an ordinary prepend leave the native scroll offset alone.
            } catch {
                if !Task.isCancelled && model.sessionID == session { earlierIssue = error.localizedDescription }
            }
        }
    }

    private func consumePicks() {
        guard model.isActive, !model.localLock.locked, pickerSession == model.sessionID else { return }
        if !pendingFiles.isEmpty { model.selectFiles(pendingFiles); pendingFiles = [] }
        if !media.isEmpty { prep.photos(media, model: model); media = [] }
    }

    /// The photo versions the chat's run starts show; any other is released.
    private var shownPhotoKeys: Set<String> {
        let list = blocks, starts = SenderRuns.starts(list)
        return Set(list.compactMap { block -> String? in
            guard starts.contains(block.id), let first = block.members.first, let device = first.senderID,
                  let revision = model.senderPhotos.revision(for: first) else { return nil }
            return SenderRuns.photoKey(device: device, revision: revision)
        })
    }

    /// A chat block in its sender row: the run's first block shows the photo and name outside the bubble, and
    /// every block leaves the photo's column free on the sender's side.
    private func senderRow(_ block: TimelineBlock, start: Bool, proxy: ScrollViewProxy) -> some View {
        let first = block.members[0]
        return VStack(alignment: .leading, spacing: 4) {
            if start { SenderMark(model: model, message: first, active: timelineUncovered && model.isActive) }
            blockView(block, proxy: proxy)
                .padding(first.isCurrentDevice ? .trailing : .leading, SenderMark.gutter)
            // A completed turn keeps the work that led to its reply, collapsed under it.
            if first.agent, let summary = model.agent.activity[first.id] {
                AgentActivityDisclosure(summary: summary)
                    .padding(.leading, SenderMark.gutter).padding(.trailing, MessageBubble.inset)
            }
        }
    }

    private static let progressEnd = "agent-progress-end"

    private func blockView(_ block: TimelineBlock, proxy: ScrollViewProxy) -> some View {
        // A group reply's quote highlights the group it opened; a single row or ungrouped file highlights itself.
        let wholeGroup = readingGroup && block.members.count > 1 && block.members.contains { $0.id == readingID }
        return TimelineBlockView(block: block, collapsed: $collapsed, selection: selection,
                          group: GroupMenuContext(model: model, surface: .timeline, shown: { model.messages }),
                          highlighted: wholeGroup) { member, grouped in
            MessageRow(model: model, message: member, visible: timelineUncovered && !captureBusy, playable: playbackUncovered && !captureBusy,
                       selection: selection, inBatch: grouped, highlighted: !wholeGroup && readingID == member.id)
                .onScrollVisibilityChange(threshold: 0.01) { visible in
                    guard grouped else { return }
                    if visible { visibleBatchMembers.insert(member.id) } else { visibleBatchMembers.remove(member.id) }
                }
                .onChange(of: keepMemberVisible, initial: true) { _, id in
                    guard id == member.id else { return }
                    keepMemberVisible = nil
                    // Minimum displacement for a regrouped tile, not the
                    // deliberate centered jump used by “Go to message”.
                    proxy.scrollTo(member.id)
                }
                .onChange(of: memberJump, initial: true) { _, id in
                    guard id == member.id else { return }
                    memberJump = nil; proxy.scrollTo(member.id, anchor: .center)
                }
        }
    }

    private func handlePaste(_ paste: LongTextPaste) {
        if prefs.askBeforeQueue { pendingPaste = paste; decidingPaste = true }
        else { model.queueTextFile(paste.text) }
    }

    private func leaveVoiceComposer() {
        if model.voice.busy { model.voice.cancel("Recording cancelled when you left the composer.") }
    }

    /// Photos and Files, each into the same queue. Only Send publishes them.
    private var attachMenu: some View {
        Menu {
            Button("Photos", systemImage: "photo.on.rectangle") {
                composerFocused = false; pickerSession = model.sessionID; pickingMedia = true
            }
            Button("Files", systemImage: "doc") { pickerSession = model.sessionID; importingFile = true }
        } label: { Label("Attach file", systemImage: "plus").labelStyle(.iconOnly) }
        .buttonStyle(.glass).controlSize(.large)
        .disabled(addingDisabled)
        .accessibilityLabel("Attach file").accessibilityHint("Add photos, videos or files. Only Send shares them.")
        .accessibilityIdentifier("attach-file")
    }

    private var cameraButton: some View {
        Menu {
            Button("Take Photo", systemImage: "camera") { openCamera(.photo) }
            Button("Record Video", systemImage: "video") { openCamera(.video) }
        } label: { Label("Camera", systemImage: "camera").labelStyle(.iconOnly) }
        .buttonStyle(.glass).controlSize(.large)
        .disabled(addingDisabled || !composerUncovered || !model.isActive || model.timelineBefore == nil)
        .accessibilityLabel("Camera").accessibilityHint("Take a photo or video. Only Send shares it.")
        .accessibilityIdentifier("composer-camera")
    }

    private func openCamera(_ kind: CameraKind) {
        composerFocused = false
        model.camera.begin(kind, in: model) { composerUncovered && !prep.busy }
    }

    private var microphoneButton: some View {
        let recording = model.voice.phase == .recording
        return Button(recording ? "Stop and queue voice message" : "Record voice message", systemImage: recording ? "stop.fill" : "mic") {
            if recording { model.voice.stop() }
            else { composerFocused = false; model.voice.begin(in: model) { composerUncovered } }
        }
        .labelStyle(.iconOnly).buttonStyle(.glass).controlSize(.large)
        .tint(recording ? .red : .accentColor)
        .disabled(!recording && (addingDisabled || !composerUncovered || !model.isActive || model.timelineBefore == nil))
        .accessibilityHint("Only Send publishes the queued recording.")
        .accessibilityIdentifier("voice-message")
    }

    private var voiceStatus: some View {
        HStack {
            switch model.voice.phase {
            case .requesting, .authorized: ProgressView("Waiting for microphone…")
            case .recording: Label("Recording · 10 min limit", systemImage: "record.circle").foregroundStyle(.red)
            case .finishing: ProgressView("Finishing recording…")
            case .idle: EmptyView()
            }
            Spacer()
            Button("Discard", role: .destructive) { model.voice.cancel() }
        }.font(.footnote)
    }

    private func queuedFile(_ file: SelectedFile) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack {
                Label(file.name, systemImage: file.voicePreviewURL != nil ? "waveform" : file.mediaType.hasPrefix("image/") ? "photo" : "doc").lineLimit(1)
                Text(ByteCountFormatter.string(fromByteCount: file.size, countStyle: .file)).foregroundStyle(.secondary)
                Button("Remove \(file.name)", systemImage: "xmark.circle.fill") { model.removeFile(file.id) }.labelStyle(.iconOnly)
                    .disabled(model.isSending)
            }
            if let url = file.voicePreviewURL {
                AttachmentPlayer(playback: model.playback, messageID: file.id.uuidString, name: file.name, kind: .audio,
                                 active: playbackUncovered && !selection.active && model.isActive && !model.localLock.locked && !captureBusy && !model.isSending,
                                 ticket: { url }, localPreview: true)
                    .frame(maxWidth: 240, alignment: .leading)
            }
        }
        .font(.footnote).padding(.horizontal, 14).padding(.vertical, 9)
        .glassEffect(.regular, in: .rect(cornerRadius: 18)).accessibilityIdentifier("selected-file")
    }

    /// Status lines and group feedback are shared; the managed timeline adds its Agent bar to the composer.
    private var bottomBar: some View {
        VStack(spacing: 8) {
            GroupFeedback(model: model, surface: .timeline)
            if let notice = model.timelineError ?? model.timelineNotice {
                HStack(alignment: .firstTextBaseline) {
                    Label(notice, systemImage: model.timelineError != nil ? "exclamationmark.triangle" : "checkmark.circle")
                        .foregroundStyle(model.timelineError != nil ? Color.red : Color.secondary)
                    Spacer()
                    Button("Dismiss") { model.dismissTimelineNotice() }.buttonStyle(.borderless)
                }.font(.footnote)
            }
            composer
        }
        .frame(maxWidth: 760).padding(.horizontal, 12).padding(.bottom, 6).frame(maxWidth: .infinity)
    }

    @ViewBuilder private var statusLines: some View {
        if let warning = model.credentialWarning {
            Label(warning, systemImage: "exclamationmark.triangle").font(.footnote).foregroundStyle(.red)
        }
        if let message = model.statusMessage {
            Label(message, systemImage: model.phase == .offline ? "wifi.exclamationmark" : "exclamationmark.triangle")
                .font(.footnote).foregroundStyle(model.phase == .offline ? .orange : .red)
        }
        if let error = model.sendError { Label(error, systemImage: "arrow.up.circle").font(.footnote).foregroundStyle(.red) }
        if model.phase == .offline {
            if model.needsHistoryUpgrade { Button("Retry history") { model.retryAfterUpgrade() }.buttonStyle(.glass) }
            Button("Change Server", systemImage: "network") { model.beginServerChange() }.buttonStyle(.glass).accessibilityIdentifier("change-server")
        }
    }

    private var composer: some View {
        VStack(spacing: 8) {
            statusLines
            if let issue = model.voice.issue {
                Label(issue, systemImage: "mic.slash").font(.footnote).foregroundStyle(.red)
            }
            if model.voice.busy { voiceStatus }
            if model.camera.busy, model.camera.picker == nil {
                HStack {
                    ProgressView(model.camera.phase == .preparing ? "Preparing capture…" : "Waiting for permission…")
                    Button("Cancel") { model.camera.cancel() }
                }.font(.footnote)
            }
            if prep.busy {
                HStack { ProgressView("Preparing files…"); Button("Stop preparing") { prep.stop() } }.font(.caption)
            }
            if !model.files.isEmpty {
                HStack {
                    Text(model.timeline.protected ? "\(model.files.count) queued" : "\(model.files.count) queued · Send publishes").font(.caption)
                    Spacer()
                    if model.isSending {
                        // A file turn is one submission; it cannot stop between its originals.
                        if !model.timeline.protected {
                            Button(model.stoppingQueue ? "Stopping…" : "Stop after current file") { model.stopQueueAfterCurrent() }.disabled(model.stoppingQueue)
                        }
                    } else {
                        Button("Clear queue") { for file in model.files { model.removeFile(file.id) } }.disabled(prep.busy)
                    }
                }.font(.caption)
                ScrollView(.horizontal) {
                    HStack {
                        ForEach(model.files) { file in
                            queuedFile(file)
                        }
                    }
                }
                if !model.draft.isEmpty && !model.timeline.protected { Text("Send publishes the queued files first. Your text draft stays here.").font(.caption) }
            }
            if model.timeline.protected { AgentBar(model: model) }
            if let reply = model.replyDraft { ReplyComposerPreview(model: model, draft: reply) }
            GlassEffectContainer(spacing: 10) {
                HStack(alignment: .bottom, spacing: 6) {
                    attachMenu
                    // Ordinary sends only: never the managed timeline's turns, never while selecting.
                    if !model.timeline.protected && !selection.active {
                        ComposerExpiryMenu(model: model, disabled: model.isSending || captureBusy || !model.isActive,
                                           sheet: $expirySheet)
                    }
                    MessageInput(text: $model.draft, isFocused: $composerFocused, isEnabled: !selection.active && !captureBusy,
                                 onPasteImage: { model.pasteImage($0) }, onLongPaste: prefs.offerTextFile && model.agentFilesAllowed ? handlePaste : nil,
                                 hint: model.replyDraft != nil ? "Write your reply" : model.agentHint)
                    cameraButton
                    microphoneButton
                    Button(model.selectedFile?.assignedToSend == true ? "Retry remaining files" : model.agentLiteralSend ? "Send as text" : "Send", systemImage: model.selectedFile?.assignedToSend == true && !model.isSending ? "arrow.clockwise" : "arrow.up") { Task { await model.send() } }
                        .labelStyle(.iconOnly).buttonStyle(.glassProminent).controlSize(.large)
                        .disabled(!model.canSend || prep.busy).accessibilityIdentifier("send-message")
                }
                .padding(10).glassEffect(.regular.interactive(), in: .rect(cornerRadius: 28))
                // No underline under the field; the whole composer shows focus instead.
                .overlay {
                    RoundedRectangle(cornerRadius: 28).strokeBorder(Color.accentColor, lineWidth: 2)
                        .opacity(composerFocused ? 1 : 0).allowsHitTesting(false)
                }
                .animation(.easeOut(duration: 0.15), value: composerFocused)
            }
        }
    }
}

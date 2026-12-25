import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

/// The chat's jump-to-latest arrow.
enum JumpToLatest {
    /// The newest rows are well out of view, not merely a few points away.
    nonisolated static func isAway(bottomGap: CGFloat, viewportHeight: CGFloat) -> Bool {
        bottomGap > max(120, viewportHeight / 3)
    }

    nonisolated struct Position: Equatable {
        let atBottom: Bool
        let away: Bool
        init(bottomGap: CGFloat, viewportHeight: CGFloat) {
            atBottom = bottomGap <= 2
            away = JumpToLatest.isAway(bottomGap: bottomGap, viewportHeight: viewportHeight)
        }
    }

    /// Sender identity never overrides a reader who has left the bottom.
    nonisolated static func follows(previousCount: Int, count: Int, atBottom: Bool) -> Bool {
        count > previousCount && (previousCount == 0 || atBottom)
    }
}

/// Centers a row while the row itself spans the scroll view. `scrollPosition(id:)` keeps the top row's place in both
/// directions: a row that starts further in when the chat widens would leave the list scrolled sideways.
private struct ChatColumn: ViewModifier {
    let maxWidth: CGFloat
    let margin: CGFloat

    func body(content: Content) -> some View {
        content.frame(maxWidth: maxWidth).padding(.horizontal, margin).frame(maxWidth: .infinity)
    }
}

/// The chat's space without its offset: scrolling to the newest message moves the offset, so counting that as a
/// change would ask for the next scroll, and in a chat shorter than the screen never stop.
nonisolated struct ChatSpace: Equatable {
    let content: CGSize
    let container: CGSize
    let insets: EdgeInsets

    init(_ geometry: ScrollGeometry) {
        content = geometry.contentSize
        container = geometry.containerSize
        insets = geometry.contentInsets
    }
}

struct TimelineView: View {
    private enum Destination: Hashable { case devices, settings }
    private struct LastRow: Equatable { let id: String; let edit: Int64 }
    @Bindable var model: AppModel
    var prefs = LocalPreferences()
    var notifyPrefs = NotifyPreferences()
    @State private var importingFile = false
    @State private var pickingPhotos = false
    @State private var pickedPhotos: [PhotosPickerItem] = []
    @State private var composerFocused = false
    @State private var awayFromNewest = false
    @State private var readerScrolling = false
    @State private var scrollAnimating = false
    /// From a change of the chat's space until the reader's next touch: a reader at the newest message stays there,
    /// however late the composer and the rows find their sizes.
    @State private var holdsNewest = true
    @State private var heldSpaceChanges = 0
    @State private var followingNewest = true
    @State private var previousCount = 0
    @State private var newestShown: String?
    @State private var confirmingRecall: MessageRecallReview?
    @State private var dropTargeted = false
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.barsAtSide) private var barsAtSide
    /// Selection keeps symbols once a bar stood at the side: an item that turned from words into a symbol
    /// during a fold could stay behind in a horizontal bar.
    @State private var selectsWithSymbols = false
    @State private var fold = EdgeInsets()
    @State private var editingMessage: MessagePayload?
    @State private var pendingPaste: LongTextPaste?
    @State private var pasteSession: UUID?
    @State private var pasteDraft: String?
    @State private var decidingPaste = false
    @State private var path: [Destination] = []
    @State private var showingMenu = false
    @State private var showingExport = false
    @State private var showingFavorites = false
    @State private var selectingText: String?
    @State private var collapsedGroups: Set<String> = []
    @State private var galleryID: String?
    @State private var showingSearch = false
    @State private var query = TimelineFilterQuery()
    @State private var pendingJump: MessagePayload?
    @State private var pendingGroupJump = false
    @State private var readingGroup = false
    @State private var readingID: String?
    @State private var topBlock: String?
    @State private var earlierJob: Task<Void, Never>?
    @State private var earlierIssue: String?
    @State private var revealJob: Task<Void, Never>?
    @State private var revealRevision = UUID()
    @State private var menuChoice: MenuChoice?
    @State private var expirySheet: ExpirySheet?

    private var captureBusy: Bool { model.voice.busy || model.camera.busy }
    /// The field's one action: the microphone, or Send once there is something to send. Every intake
    /// eventually joins files; asynchronous copies and finalized captures exist first.
    private var composerOffersSend: Bool {
        switch model.voice.phase {
        case .requesting, .authorized, .recording: false
        case .finishing: true
        case .idle:
            !model.draft.allSatisfy(\.isWhitespace) || !model.files.isEmpty || model.preparingFiles
                || model.agent.media != nil || model.camera.phase == .preparing
        }
    }
    private var offersExpiry: Bool { prefs.expiringMessages && !model.plainFeed && !model.timeline.protected }
    private var composerUncovered: Bool {
        path.isEmpty && !showingSearch && !showingFavorites && query.isEmpty && !showingMenu && !showingExport
            && galleryID == nil && editingMessage == nil && selectingText == nil && model.recallSelection == nil
            && !model.changingServer && !importingFile && !pickingPhotos && model.tags.panel == nil
    }
    private var cameraPresentation: Binding<CameraRequest?> {
        Binding(get: { model.camera.picker }, set: { [request = model.camera.picker] value in
            if value == nil, let request { model.camera.dismiss(request) }
        })
    }

    private func dismissComposer() { composerFocused = false }

    private func handlePaste(_ paste: LongTextPaste) {
        if prefs.askBeforeQueue {
            pendingPaste = paste; pasteSession = model.sessionID; pasteDraft = model.draft; decidingPaste = true
        } else { model.queueTextFile(paste.text) }
    }

    private var pasteDecisionIsCurrent: Bool {
        pasteSession == model.sessionID && pasteDraft == model.draft && prefs.offerTextFile && prefs.askBeforeQueue
    }

    private func clearPendingPaste() {
        pendingPaste = nil; pasteSession = nil; pasteDraft = nil; decidingPaste = false
    }

    private var longPasteHandler: ((LongTextPaste) -> Void)? {
        guard prefs.offerTextFile else { return nil }
        return { paste in handlePaste(paste) }
    }

    @ToolbarContentBuilder
    private var navigationToolbar: some ToolbarContent {
        if model.recallSelection == nil && !model.plainFeed {
            if !barsAtSide {
                ToolbarItem(placement: .topBarLeading) {
                    HStack(spacing: 10) { typeFilterMenu; tagFilterMenu }
                }
            }
            ToolbarItem(placement: .topBarTrailing) {
                if query.isEmpty {
                    Button("Search", systemImage: "magnifyingglass") { dismissComposer(); model.groups.leave(.timeline); showingSearch = true }
                } else {
                    Button("Reset filters", systemImage: "xmark") { closeFilter() }
                }
            }
        }
        if query.isEmpty && prefs.favorites && model.supportsFavorites && model.recallSelection == nil && !model.plainFeed {
            ToolbarItem(placement: .topBarTrailing) {
                Button("Favorites", systemImage: "star") { dismissComposer(); model.groups.leave(.timeline); showingFavorites = true }
            }
        }
        ToolbarItem(placement: .topBarLeading) { leadingNavigationAction }
        if barsAtSide && model.recallSelection == nil && !model.plainFeed {
            ToolbarItem(placement: .topBarLeading) { typeFilterMenu }
            if prefs.tags && !model.tags.available(in: model.timeline.id).isEmpty {
                ToolbarItem(placement: .topBarLeading) { tagFilterMenu }
            }
        }
        if model.recallSelection?.isBusy == false {
            ToolbarItem(placement: .topBarTrailing) { SelectionActionsMenu(model: model) }
        }
        if barsAtSide && model.recallSelection == nil {
            if query.isEmpty { SystemMoreMenu { timelineMoreActions } }
        } else {
            ToolbarItem(placement: .topBarTrailing) { trailingNavigationAction }
        }
    }

    @ViewBuilder private var leadingNavigationAction: some View {
        if let selection = model.recallSelection {
            let title: String = selection.phase == .stopping ? "Stopping…" : selection.isBusy ? "Stop" : "Cancel"
            Button { model.cancelRecallSelection() } label: { selectionLabel(title, symbol: selection.isBusy ? "stop.fill" : "xmark") }
                .disabled(selection.phase == .stopping).accessibilityIdentifier("cancel-selection")
        } else {
            Button("Open menu", systemImage: "line.3.horizontal") {
                dismissComposer(); clearPendingPaste(); showingMenu = true
            }.accessibilityIdentifier("open-menu")
        }
    }

    @ViewBuilder private func selectionLabel(_ title: String, symbol: String) -> some View {
        if selectsWithSymbols { Label(title, systemImage: symbol) } else { Text(title) }
    }

    @ViewBuilder private var trailingNavigationAction: some View {
        if let selection = model.recallSelection {
            if selection.isBusy {
                if !selectsWithSymbols { ProgressView() } // The stop symbol already says so.
            } else {
                let count = selection.ids.count
                let title = selection.attempted == 0 ? "Delete \(count)" : "Retry \(count)"
                Button(role: .destructive) { confirmingRecall = model.recallReview() } label: { selectionLabel(title, symbol: "trash") }
                    .badge(selectsWithSymbols ? count : 0)
                    .disabled(count == 0).accessibilityIdentifier("recall-selected")
            }
        } else if query.isEmpty {
            timelineMoreMenu
        }
    }

    private var timelineMoreMenu: some View {
        Menu { timelineMoreActions } label: { Label("More options", systemImage: "ellipsis") }
        .accessibilityIdentifier("more-options")
    }

    @ViewBuilder private var timelineMoreActions: some View {
        Button("Select messages", systemImage: "checklist") {
            dismissComposer()
            model.startRecallSelection()
        }
        .disabled(model.messages.isEmpty || !model.retracting.isEmpty || model.isSending)
        .accessibilityIdentifier("select-messages")
        if notifyPrefs.newMessages {
            Button(notifyPrefs.timelineMuted(model.timeline) ? "Unmute timeline" : "Mute timeline",
                   systemImage: notifyPrefs.timelineMuted(model.timeline) ? "bell" : "bell.slash") {
                model.toggleTimelineMute()
            }.accessibilityIdentifier("mute-timeline")
        }
        if prefs.autoCleanup && !model.plainFeed {
            Button(AutoCleanupReview.menuTitle(model.retentionSeconds), systemImage: "timer") { model.openAutoCleanup() }
                .disabled(model.phase != .connected || !model.canConfigureAutoCleanup)
        }
        if !model.plainFeed {
            Button("Clear history", systemImage: "trash", role: .destructive) { dismissComposer(); model.openClearHistory() }
                .disabled(model.timelineBusy || model.hasUnsentWork || model.timelineBefore == nil)
        }
    }

    var body: some View {
        NavigationStack(path: $path) {
            // Two statements: as one expression the chain is too long for Xcode 26 to type-check.
            let screen = ScrollViewReader { proxy in
                Group {
                    if query.isEmpty {
                        chat(proxy)
                    } else {
                        FilteredTimeline(model: model, query: query, close: closeFilter) { original, group in
                            closeFilter()
                            reveal(original, proxy: proxy, group: group)
                        }
                    }
                }
                .environment(\.openQuote, QuoteAction { openQuote($0, proxy: proxy) })
                .onChange(of: model.playback.reveal) { _, request in
                    guard let request else { return }
                    model.playback.finishReveal(request)
                    revealPlaying(request.message, proxy: proxy)
                }
                .safeAreaInset(edge: .bottom) { if query.isEmpty { composer } }
                .sheet(isPresented: $showingSearch, onDismiss: {
                    guard let target = pendingJump else { return }
                    pendingJump = nil
                    reveal(target, proxy: proxy, group: pendingGroupJump)
                    pendingGroupJump = false
                }) { HistoryBrowser(model: model) { pendingJump = $0; pendingGroupJump = $1 }.playbackBar(model.playback) }
                .sheet(isPresented: $showingFavorites, onDismiss: {
                    guard let target = pendingJump else { return }
                    pendingJump = nil
                    reveal(target, proxy: proxy, group: pendingGroupJump)
                    pendingGroupJump = false
                }) { HistoryBrowser(model: model, favoritesOnly: true) { pendingJump = $0; pendingGroupJump = $1 }.playbackBar(model.playback) }
            }
            .modifier(GroupActionPresentation(model: model, surface: .timeline))
            .ferryScreen()
            .navigationTitle("")
            .toolbar { navigationToolbar }
            .onChange(of: barsAtSide, initial: true) { _, side in if side { selectsWithSymbols = true } }
            .navigationDestination(for: Destination.self) { destination in
                switch destination {
                case .devices: DevicesView(model: model)
                case .settings: SettingsView(model: model)
                }
            }
            .modifier(ExpirySheets(model: model, sheet: $expirySheet))
            .sheet(item: Binding(get: { model.timelineEditor }, set: { if $0 == nil { model.closeTimelineEditor() } }), onDismiss: {
                if let added = model.takeAddedTimeline() { model.requestTimeline(added, preparing: model.preparingFiles) }
            }) { _ in TimelineEditorView(model: model, preparing: { model.preparingFiles }).playbackBar(model.playback) }
            .sheet(item: Binding(get: { model.clear }, set: { if $0 == nil { model.closeClearHistory() } })) { _ in
                ClearHistoryView(model: model).playbackBar(model.playback)
            }
            .alert("Leave this timeline?", isPresented: Binding(get: { model.pendingTimeline != nil }, set: { if !$0 { model.cancelTimelineSwitch() } })) {
                Button("Discard and leave", role: .destructive) { model.confirmTimelineSwitch(preparing: model.preparingFiles) }
                Button("Cancel", role: .cancel) { model.cancelTimelineSwitch() }
            } message: {
                Text("Discard the pending reply, edits and queued attachments? Your text stays saved in this timeline. Nothing is sent to another timeline.")
            }
            .sheet(isPresented: Binding(get: { model.devices != nil }, set: { if !$0 { model.closeDevices() } })) {
                DevicesView(model: model).playbackBar(model.playback)
            }
            .sheet(isPresented: Binding(get: { model.tags.panel != nil && !showingSearch && !showingFavorites }, set: { if !$0 { model.tags.closePanel() } })) { TagsView(model: model) }
            .sheet(isPresented: $showingExport) { ArchiveExportView(model: model).playbackBar(model.playback) }
            .sheet(isPresented: $showingMenu, onDismiss: applyMenuChoice) {
                NavigationMenu(model: model) { choice in menuChoice = choice; showingMenu = false }.playbackBar(model.playback)
            }
            .environment(\.openGallery, GalleryAction { galleryID = $0 })
            .fullScreenCover(isPresented: Binding(get: { galleryID != nil }, set: { if !$0 { galleryID = nil } })) {
                ImageGallery(model: model, entries: GalleryIndex.eligible(TimelineBlock.collect(model.messages, grouped: prefs.groupFiles).filter { !collapsedGroups.contains($0.id) }.flatMap(\.members), images: model.images), current: $galleryID).playbackBar(model.playback)
            }
            .environment(\.selectText, SelectTextAction { dismissComposer(); selectingText = $0 })
            .sheet(isPresented: Binding(get: { selectingText.flatMap { SelectText.current($0, in: model.messages) } != nil }, set: { if !$0 { selectingText = nil } })) {
                if let id = selectingText, let text = SelectText.current(id, in: model.messages) { SelectTextView(text: text).playbackBar(model.playback) }
            }
            .onChange(of: model.tags.available(in: model.timeline.id).map(\.id)) { _, ids in pruneTagFilter(prefs.tags ? ids : []) }
            .onChange(of: prefs.tags) { _, on in if !on { pruneTagFilter([]) }; model.timelineFeaturesChanged() }
            screen
            .onChange(of: prefs.favorites) { _, enabled in if !enabled { showingFavorites = false } }
            .sheet(item: $editingMessage) { MessageEditView(model: model, original: $0).playbackBar(model.playback) }
            .alert("Queue pasted text as a .txt file?", isPresented: $decidingPaste, presenting: pendingPaste) { paste in
                Button("Queue .txt") {
                    if pasteDecisionIsCurrent { model.queueTextFile(paste.text) }
                    clearPendingPaste()
                }
                Button("Keep as text", role: .cancel) {
                    if pasteDecisionIsCurrent { paste.keepAsText() }
                    clearPendingPaste()
                }
            } message: { _ in Text("Only Send publishes it. The existing draft stays unchanged when you queue a file.") }
            .onChange(of: model.sessionID) { closeFilter(); clearPendingPaste(); selectingText = nil; showingFavorites = false; galleryID = nil; revealJob?.cancel() }
            .onChange(of: model.draft) { if pendingPaste != nil { clearPendingPaste() } }
            .onChange(of: prefs.offerTextFile) { clearPendingPaste() }
            .onChange(of: prefs.askBeforeQueue) { clearPendingPaste() }
            .onChange(of: scenePhase) { _, phase in
                if phase != .active { dismissComposer() }
                if phase == .background { clearPendingPaste(); menuChoice = nil; showingMenu = false }
            }
            .onChange(of: composerUncovered) { _, visible in
                if !visible { dismissComposer(); if model.voice.busy { model.voice.cancel("Recording cancelled when you left the composer.") }; model.camera.cancel() }
            }
            .onDisappear { dismissComposer(); earlierJob?.cancel(); clearPendingPaste(); model.groups.leave(.timeline)
                if model.voice.busy { model.voice.cancel("Recording cancelled when you left the composer.") }
                model.camera.composerDisappeared()
            }
            .confirmationDialog(MessageRecallFeedback.question(confirmingRecall?.ids.count ?? 0),
                                isPresented: Binding(get: { confirmingRecall != nil }, set: { if !$0 { confirmingRecall = nil } }),
                                titleVisibility: .visible, presenting: confirmingRecall) { review in
                Button("Delete", role: .destructive) { Task { await model.recallSelected(confirming: review) } }
                Button("Cancel", role: .cancel) { }
            } message: { _ in
                Text("Copies, downloads and backups outside Ferry will remain.")
            }
            .onChange(of: model.recallSelection?.id) { confirmingRecall = nil }
        }
        .fullScreenCover(item: cameraPresentation) { request in
            SystemCameraPicker(request: request, model: model).ignoresSafeArea().interactiveDismissDisabled()
        }
        .fileImporter(isPresented: $importingFile, allowedContentTypes: [.data], allowsMultipleSelection: true) { result in
            switch result {
            case .success(let urls):
                model.selectFiles(urls)
            case .failure(let error):
                model.fileImportFailed(error)
            }
        }
        // The picker runs outside the app and hands over only what the user chose, in the order chosen.
        // It stops at the room left in the queue. With no room left the menu is disabled, so the count is never below one.
        // Ferry sends the original (HEIC, HEVC), not a transcoded copy; the Server renders a HEIC preview for the Web app.
        .photosPicker(isPresented: $pickingPhotos, selection: $pickedPhotos,
                      maxSelectionCount: max(1, model.queueRoom), selectionBehavior: .ordered,
                      matching: .any(of: [.images, .videos]), preferredItemEncoding: .current)
        .onChange(of: pickedPhotos) { _, items in
            guard !items.isEmpty else { return }
            pickedPhotos = []
            model.addPhotos(items)
        }
    }

    /// Realize the containing lazy block first, then the row's onChange centers the exact member.
    private func reveal(_ message: MessagePayload, proxy: ScrollViewProxy, group: Bool = false) {
        readingGroup = group
        earlierJob?.cancel(); dismissComposer(); followingNewest = false
        if let batch = message.batchID { collapsedGroups.remove("batch:" + batch) }
        readingID = message.id
        if let block = TimelineBlock.collect(model.messages, grouped: prefs.groupFiles).first(where: { $0.members.contains { $0.id == message.id } }) {
            scroll(proxy, to: block.id, anchor: .center)
        }
    }

    private func openQuote(_ ref: ReplyRef, proxy: ScrollViewProxy) {
        guard ref.live, model.recallSelection == nil else { return }
        revealJob?.cancel(); revealRevision = UUID()
        let revision = revealRevision, session = model.sessionID
        revealJob = Task {
            defer { if revision == revealRevision { revealJob = nil } }
            do {
                let original = try await model.locate(id: ref.id, sequence: ref.sequence)
                guard !Task.isCancelled, revision == revealRevision, session == model.sessionID else { return }
                closeFilter(); reveal(original, proxy: proxy, group: ref.group)
            } catch {
                if !Task.isCancelled, revision == revealRevision, session == model.sessionID { model.fileImportFailed(error) }
            }
        }
    }

    /// The persistent bar returns from navigation or browsing to the exact sent attachment.
    private func revealPlaying(_ message: MessagePayload, proxy: ScrollViewProxy) {
        guard model.recallSelection == nil, model.isActive, !model.localLock.locked else { return }
        revealJob?.cancel(); revealRevision = UUID()
        let revision = revealRevision, session = model.sessionID
        menuChoice = nil; path = []; showingMenu = false; galleryID = nil; selectingText = nil; editingMessage = nil
        showingExport = false; model.groups.finishSave(saved: false)
        revealJob = Task {
            defer { if revision == revealRevision { revealJob = nil } }
            do {
                let original = try await model.locate(message)
                guard !Task.isCancelled, revision == revealRevision, session == model.sessionID, model.isActive else { return }
                if showingSearch || showingFavorites {
                    pendingJump = original; pendingGroupJump = false
                    showingSearch = false; showingFavorites = false
                } else { closeFilter(); reveal(original, proxy: proxy) }
            } catch {
                if !Task.isCancelled, revision == revealRevision, session == model.sessionID { model.fileImportFailed(error) }
            }
        }
    }

    private func loadEarlier() {
        guard earlierJob == nil else { return }
        followingNewest = false; earlierIssue = nil
        earlierJob = Task {
            defer { earlierJob = nil }
            do { try await model.loadEarlier() }
            catch { if !Task.isCancelled { earlierIssue = error.localizedDescription } }
        }
    }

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
            if barsAtSide {
                Label(query.typeName, systemImage: "line.3.horizontal.decrease" + (query.kinds.isEmpty ? "" : ".circle.fill"))
            } else { Text(verbatim: query.typeText).lineLimit(1) }
        }
        .menuActionDismissBehavior(.disabled)
        .disabled(model.timelineBefore == nil)
        .accessibilityLabel(Text(verbatim: query.typeName))
        .accessibilityIdentifier("timeline-filter")
    }

    /// The tags available in the open timeline; hidden when there are none or Settings turns tags off.
    /// Several tags are alternatives.
    @ViewBuilder private var tagFilterMenu: some View {
        let available = prefs.tags ? model.tags.available(in: model.timeline.id) : []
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
                if barsAtSide { Label(TimelineFilterQuery.tagName(names), systemImage: names.isEmpty ? "tag" : "tag.fill") }
                else { Text(verbatim: TimelineFilterQuery.tagText(names)).lineLimit(1) }
            }
            .menuActionDismissBehavior(.disabled)
            .disabled(model.timelineBefore == nil)
            .accessibilityLabel(Text(verbatim: TimelineFilterQuery.tagName(names)))
            .accessibilityIdentifier("timeline-tag-filter")
        }
    }

    /// Both filters propose a query; types and tags narrow the same results. Empty returns to the chat.
    private func changeFilter(kinds: [HistoryFilter], tags: [String]) {
        guard model.timelineBefore != nil, model.recallSelection == nil else { return }
        let next = TimelineFilterQuery(kinds: kinds, tags: tags)
        guard next != query else { return }
        if next.isEmpty { closeFilter(); return }
        dismissComposer()
        model.groups.leave(.timeline)
        query = next
    }

    /// A chosen tag that was deleted or left this timeline drops out; the rest stays applied.
    private func pruneTagFilter(_ available: [String]) {
        let kept = query.tags.filter { available.contains($0) }
        guard kept.count != query.tags.count else { return }
        if kept.isEmpty && query.kinds.isEmpty { closeFilter() } else { query.tags = kept }
    }

    private func closeFilter() {
        guard !query.isEmpty else { return }
        query = TimelineFilterQuery()
        model.releaseHistoryRows()
    }

    private func applyMenuChoice() {
        guard let choice = menuChoice else { return }
        menuChoice = nil
        guard scenePhase == .active, !model.localLock.locked else { return }
        switch choice {
        case .tags: model.tags.open(model: model)
        case .devices: model.openDevices()
        case .settings: path.append(.settings)
        case .export: showingExport = true
        case .changeServer: model.beginServerChange()
        case .timeline(let next): model.requestTimeline(next, preparing: model.preparingFiles)
        case .manage(let mode): model.openTimelineEditor(mode, preparing: model.preparingFiles)
        }
    }

    /// Returns to the newest message without sending the draft.
    /// The chat, and below its row: functions rather than part of `body`, which Xcode 26 cannot type-check in time as one expression.
    private static let progressEnd = "agent-progress-end"

    private func chat(_ proxy: ScrollViewProxy) -> some View {
        // Across a fold, received messages keep to the leading half and everything else to the trailing one.
        let margin: CGFloat = 18
        let afterFold = max(0, fold.leading - margin), beforeFold = max(0, fold.trailing - margin)
        let column = ChatColumn(maxWidth: fold.leading > 0 ? .infinity : 760, margin: margin)
        return ScrollView {
            LazyVStack(spacing: prefs.timelineSpacing) {
                Group {
                if (model.timelineBefore ?? 0) > 0 {
                    Button("Load earlier messages") { loadEarlier() }.disabled(earlierJob != nil)
                    if let earlierIssue { Text(earlierIssue).foregroundStyle(FerryTheme.errorText) }
                }
                if model.timelineBefore == nil && model.phase != .offline { ProgressView("Loading latest messages…") }
                if model.messages.isEmpty && model.timelineBefore == 0 && model.agent.progress.isEmpty {
                    ContentUnavailableView("Ready to ferry", systemImage: "shippingbox",
                                           description: Text("Send text or a file to your other devices."))
                }
                GroupFeedback(model: model, surface: .timeline)
                }.padding(.leading, afterFold).modifier(column)
                let blocks = TimelineBlock.collect(model.messages, grouped: prefs.groupFiles)
                let starts = SenderRuns.starts(blocks)
                ForEach(blocks) { block in
                    let first = block.members[0]
                    VStack(alignment: .leading, spacing: 4) {
                    if starts.contains(block.id) { SenderMark(model: model, message: first, active: composerUncovered && model.isActive) }
                    TimelineBlockView(block: block, model: model, collapsed: $collapsedGroups, surface: .timeline, shown: { model.messages }) { message, grouped in
                        messageRow(message, grouped: grouped, proxy: proxy)
                    }
                    .background(readingGroup && block.members.contains { $0.id == readingID } ? FerryTheme.selected : Color.clear, in: .rect(cornerRadius: 12))
                    .padding(first.isCurrentDevice ? .trailing : .leading, SenderMark.gutter)
                    if first.agent, let summary = model.agent.activity[first.id] {
                        AgentActivityDisclosure(summary: summary).padding(.leading, SenderMark.gutter).padding(.trailing, MessageBubble.inset)
                    }
                    }
                    .padding(first.isCurrentDevice ? .leading : .trailing, first.isCurrentDevice ? afterFold : beforeFold)
                    .modifier(column)
                }
                if model.timeline.protected && !model.agent.progress.isEmpty {
                    ForEach(model.agent.progress, id: \.source) { turn in
                        AgentWorkingBubble(turn: turn).padding(.leading, SenderMark.gutter).padding(.trailing, beforeFold).modifier(column)
                    }
                    Color.clear.frame(height: 1).id(Self.progressEnd)
                }
            }
            .scrollTargetLayout()
            .padding(.vertical, 20)
        }
        .onGeometryChange(for: EdgeInsets.self) { $0.foldInsets } action: { fold = $0 }
        // The message field is multi-line, so Return adds a line instead of
        // closing the keyboard; dragging or tapping the timeline closes it.
        .scrollPosition(id: $topBlock)
        .defaultScrollAnchor(.bottom, for: .initialOffset)
        .prefetchHistory(toward: .earlier, available: (model.timelineBefore ?? 0) > 0 && earlierJob == nil && path.isEmpty && !showingSearch && !showingFavorites && query.isEmpty && model.isActive, identity: model.sessionID) { loadEarlier() }
        .scrollDismissesKeyboard(.interactively)
        .contentShape(Rectangle())
        .accessibilityIdentifier("chat-timeline")
        .simultaneousGesture(TapGesture().onEnded { holdsNewest = false; dismissComposer() })
        // Dropped files join the queue; only Send publishes them.
        .onDrop(of: DropIntake.types, isTargeted: $dropTargeted) { providers in composerUncovered && !captureBusy ? model.drop(providers) : false }
        .overlay(alignment: .top) {
            if dropTargeted && model.recallSelection == nil && model.canAddFiles {
                Label("Drop files to queue them", systemImage: "plus.circle")
                    .padding().background(.regularMaterial, in: .capsule).padding(.top, 12).padding(.leading, fold.leading)
                    .allowsHitTesting(false)
            }
        }
        .onScrollGeometryChange(for: ScrollGeometry.self) { $0 } action: { old, new in
            if !readerScrolling, ChatSpace(old) != ChatSpace(new) {
                if old.containerSize != new.containerSize || old.contentInsets != new.contentInsets { holdsNewest = true }
                if holdsNewest { heldSpaceChanges += 1 }
            }
            if readerScrolling || model.recallSelection != nil && !holdsNewest { place(new) }
        }
        .onChange(of: fold) { holdsNewest = true; keepNewest(proxy) }
        // After the update that changed the space: a scroll inside it would use sizes that are not final.
        .task(id: heldSpaceChanges) { keepNewest(proxy) }
        .onScrollPhaseChange { _, phase, context in
            let moving = phase == .tracking || phase == .interacting || phase == .decelerating
            scrollAnimating = phase == .animating
            if moving { holdsNewest = false }
            if readerScrolling && !moving {
                place(context.geometry)
            }
            readerScrolling = moving
            if phase == .idle { keepNewest(proxy) }
        }
        // Content growth also changes the bottom gap. Only the reader can pause following.
        .task(id: model.recallSelection == nil ? model.messages.last?.sequence : nil) {
            let oldCount = previousCount, newCount = model.messages.count
            previousCount = newCount
            newestShown = model.messages.last?.id
            guard model.recallSelection == nil,
                  JumpToLatest.follows(previousCount: oldCount, count: newCount,
                                       atBottom: followingNewest && !readerScrolling),
                  let id = model.messages.last?.id else { return }
            awayFromNewest = false; followingNewest = true
            // Animate a single arrival; opening the chat or catching up lands on the newest message at once.
            let single = newCount - oldCount == 1
            if !single { holdsNewest = true }
            withAnimation(single ? Animation.default : nil) { scroll(proxy, to: id, anchor: .bottom) }
        }
        .onChange(of: model.agent.progress) { _, turns in
            guard !turns.isEmpty, followingNewest, !readerScrolling, readingID == nil, query.isEmpty,
                  composerUncovered, model.recallSelection == nil else { return }
            scroll(proxy, to: Self.progressEnd, anchor: .bottom)
        }
        // An edit can grow the newest row without adding one; a reader following the bottom keeps its end in view.
        .onChange(of: model.messages.last.map { LastRow(id: $0.id, edit: $0.editSequence) }) { old, new in
            guard let old, let new, old.id == new.id, new.edit > old.edit, model.recallSelection == nil,
                  followingNewest, !readerScrolling else { return }
            scroll(proxy, to: new.id, anchor: .bottom)
        }
        // Inside the safe area that the composer inset leaves, so the arrow sits just above it.
        .overlay(alignment: .bottomTrailing) { jumpArrow(proxy) }
        .safeAreaInset(edge: .top) {
            if readingID != nil {
                Button("Back to latest", systemImage: "arrow.down") {
                    readingID = nil; followingNewest = true
                    if let last = model.messages.last { scroll(proxy, to: last.id, anchor: .bottom) }
                }.buttonStyle(.glass).padding(.leading, fold.leading)
            }
        }
    }

    /// Gives up the reader's own place first: the scroll view returns to `topBlock` whenever the rows' height
    /// changes, and would fight a scroll to anywhere else.
    private func scroll(_ proxy: ScrollViewProxy, to id: String, anchor: UnitPoint) {
        topBlock = nil
        proxy.scrollTo(id, anchor: anchor)
    }

    private func place(_ geometry: ScrollGeometry) {
        let position = JumpToLatest.Position(bottomGap: geometry.contentSize.height - geometry.visibleRect.maxY,
                                             viewportHeight: geometry.visibleRect.height)
        awayFromNewest = position.away
        followingNewest = position.atBottom
    }

    /// Selection holds the place near the newest message too. A message that just arrived scrolls into view by its own rule.
    private func keepNewest(_ proxy: ScrollViewProxy) {
        guard holdsNewest, model.recallSelection == nil ? followingNewest : !awayFromNewest,
              !readerScrolling, !scrollAnimating, readingID == nil,
              let last = model.messages.last, last.id == newestShown else { return }
        scroll(proxy, to: model.agent.progress.isEmpty ? last.id : Self.progressEnd, anchor: .bottom)
    }

    private func messageRow(_ message: MessagePayload, grouped: Bool, proxy: ScrollViewProxy) -> some View {
        MessageRow(model: model, message: message, inBatch: grouped, playerActive: composerUncovered && !captureBusy, image: model.images[message.id],
                   senderPhoto: model.senderPhoto(for: message), loadSenderPhoto: { await model.loadSenderPhoto(for: message) },
                   loadImage: { await model.loadImage(for: message) },
                   loadFile: { await model.fileDownload(for: message) },
                   recalling: model.retracting.contains(message.id),
                   edit: model.supportsTextEdits ? { editingMessage = message } : nil,
                   selection: model.recallSelection,
                   toggleSelection: { model.toggleRecallSelection(message.id) })
            .id(message.id)
            .background(readingID == message.id ? FerryTheme.selected : .clear, in: .rect(cornerRadius: 12))
            .onChange(of: readingID, initial: true) { _, target in
                if target == message.id { scroll(proxy, to: message.id, anchor: .center) }
            }
    }

    @ViewBuilder private func jumpArrow(_ proxy: ScrollViewProxy) -> some View {
        if awayFromNewest, let last = model.messages.last {
            Button("Jump to latest message", systemImage: "arrow.down") {
                followingNewest = true; readingID = nil
                awayFromNewest = false
                withAnimation { scroll(proxy, to: model.agent.progress.isEmpty ? last.id : Self.progressEnd, anchor: .bottom) }
            }
            .labelStyle(.iconOnly).buttonStyle(.glass).buttonBorderShape(.circle)
            .padding(.trailing, 16).padding(.bottom, 8)
            .accessibilityIdentifier("jump-to-latest")
        }
    }

    private var composer: some View {
        VStack(spacing: 8) {
            if let warning = model.credentialWarning {
                Label(warning, systemImage: "exclamationmark.triangle")
                    .foregroundStyle(FerryTheme.errorText).composerNotice()
            }
            if let message = model.statusMessage {
                Label(message, systemImage: model.phase == .offline ? "wifi.exclamationmark" : "exclamationmark.triangle")
                    .foregroundStyle(model.phase == .offline ? FerryTheme.warningText : FerryTheme.errorText).composerNotice()
            }
            if let error = model.sendError {
                Label(error, systemImage: "arrow.up.circle")
                    .foregroundStyle(FerryTheme.errorText).composerNotice()
            }
            if let notice = model.imageSendNotice {
                Label(notice, systemImage: "photo.on.rectangle.angled")
                    .foregroundStyle(FerryTheme.secondaryText).composerNotice().accessibilityIdentifier("image-send-notice")
            }
            if let selection = model.recallSelection, selection.attempted > 0 {
                MessageRecallFeedback(selection: selection)
            }
            if model.phase == .offline {
                Button("Change Server", systemImage: "network") { model.beginServerChange() }
                    .buttonStyle(.glass).accessibilityIdentifier("change-server")
            }
            if let issue = model.voice.issue { Label(issue, systemImage: "mic.slash").foregroundStyle(FerryTheme.errorText).composerNotice() }
            if model.voice.busy { voiceStatus.composerNotice() }
            if model.camera.busy && model.camera.picker == nil {
                HStack {
                    ProgressView(model.camera.phase == .preparing ? "Preparing capture…" : "Waiting for permission…")
                    Button("Cancel") { model.camera.cancel() }
                }.composerNotice()
            }
            if model.preparingFiles {
                HStack {
                    Label("Preparing files…", systemImage: "hourglass").foregroundStyle(FerryTheme.secondaryText)
                    Button("Stop preparing") { model.stopPreparing() }.accessibilityIdentifier("stop-preparing")
                }
                .font(.footnote)
            }
            if let issue = model.draftStorageIssue {
                VStack(alignment: .leading, spacing: 4) {
                    Text(issue).foregroundStyle(FerryTheme.errorText)
                    Button("Retry") { model.retryComposerDraft() }
                }.font(.footnote).composerNotice()
            }
            if model.timeline.protected { AgentBar(model: model) }
            if let reply = model.replyDraft { ReplyComposerPreview(model: model, draft: reply) }
            if !model.files.isEmpty { sendQueue }
            HStack(alignment: .bottom, spacing: 0) {
                attachMenu
                MessageInput(hint: model.replyDraft == nil ? model.agentHint : "Write your reply", text: $model.draft, isFocused: $composerFocused,
                             isEnabled: model.files.isEmpty && !captureBusy && model.recallSelection == nil,
                             onPasteImage: { model.pasteImage($0) }, onLongPaste: longPasteHandler,
                             onPasteImageProvider: { model.pasteImageProvider($0) })
                // Both actions take the same room, so swapping them never rewraps the text.
                if composerOffersSend { sendButton } else { microphoneButton }
            }
            // Not `.interactive()`: the attachment menu opens over this surface, and interactive glass
            // swallowed the first tap on the menu item above it (+ then Photos needed several taps).
            .glassEffect(.regular, in: .rect(cornerRadius: 24))
        }
        .frame(maxWidth: 760)
        .padding(.horizontal, 16).padding(.bottom, 6)
        .frame(maxWidth: .infinity)
        .clearOfFold(.leading)
    }

    /// Photos, files and captures, each into the same queue that only Send publishes, and the next send's expiry.
    private var attachMenu: some View {
        Menu {
            Group {
                Button("Photos", systemImage: "photo.on.rectangle") {
                    dismissComposer()
                    pickingPhotos = true
                }
                Button("Files", systemImage: "doc") { importingFile = true }
                Section {
                    Button("Take Photo", systemImage: "camera") { openCamera(.photo) }
                    Button("Record Video", systemImage: "video") { openCamera(.video) }
                }
                .disabled(!composerUncovered || !model.isActive || model.timelineBefore == nil)
            }
            .disabled(!model.canAddFiles)
            if offersExpiry { Section { ComposerExpiryMenu(model: model, sheet: $expirySheet) } }
        } label: {
            HStack(spacing: 0) {
                Image(systemName: "plus").font(.system(size: 20, weight: .medium)).frame(width: 48, height: 48)
                if offersExpiry, let seconds = model.expiryChoice {
                    Text(verbatim: MessageExpiry.compact(seconds)).font(.system(size: 14, weight: .medium)).monospacedDigit()
                        .foregroundStyle(FerryTheme.secondaryText).padding(.leading, -8).padding(.trailing, 6)
                }
            }
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        // A reply takes no files, but it can still expire.
        .disabled(!model.canAddFiles && (!offersExpiry || model.isSending))
        .accessibilityLabel("Attach file")
        .accessibilityValue(Text(verbatim: offersExpiry ? model.expiryChoice.map { "Message expiry: " + MessageExpiry.label($0) } ?? "" : ""))
        .accessibilityHint("Add photos, videos or files, take a photo or video, or set when the message expires. Only Send shares them.")
        .accessibilityIdentifier("attach-file")
    }

    private var sendButton: some View {
        Button(model.agentLiteralSend ? "Send text" : "Send", systemImage: "arrow.up") { Task { await model.send() } }
            .labelStyle(.iconOnly).buttonStyle(ComposerActionStyle(filled: true))
            .disabled(!model.canSend).accessibilityIdentifier("send-message")
    }

    private func openCamera(_ kind: CameraKind) {
        dismissComposer()
        model.camera.begin(kind, in: model) { composerUncovered && !model.preparingFiles }
    }

    private var microphoneButton: some View {
        let recording = model.voice.phase == .recording
        return Button(recording ? "Stop and queue voice message" : "Record voice message", systemImage: recording ? "stop.fill" : "mic") {
            if recording { model.voice.stop() }
            else { dismissComposer(); model.voice.begin(in: model) { composerUncovered } }
        }
        .labelStyle(.iconOnly).buttonStyle(ComposerActionStyle())
        .foregroundStyle(recording ? .red : .primary)
        .disabled(!recording && (!model.canAddFiles || !composerUncovered || !model.isActive || model.timelineBefore == nil))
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

    /// The files waiting for Send, in upload order, each with its own remove button.
    private var sendQueue: some View {
        VStack(alignment: .leading, spacing: 6) {
            if let upload = model.upload {
                UploadBar(upload: upload) { model.cancelUpload() }
            } else {
                HStack {
                    Text(model.isSending ? "Sending…" : model.files.count == 1 ? "1 file ready to send" : "\(model.files.count) files ready to send")
                        .font(.caption.weight(.semibold))
                    Spacer()
                    if !model.isSending {
                        Button("Clear queue") { model.clearFiles() }.disabled(model.preparingFiles)
                    }
                }.font(.caption)
            }
            ScrollView(.horizontal) {
                HStack(spacing: 6) {
                    ForEach(model.files) { file in
                        queuedFile(file)
                    }
                }
            }
            if !model.draft.isEmpty { Text(model.timeline.protected && !model.timeline.isDefault ? "Your text will be sent as the file caption." : "Send publishes the queued files first. Your text draft stays here.").font(.caption) }
        }
        .padding(.horizontal, 10).padding(.vertical, 8)
        .background(FerryTheme.inset, in: .rect(cornerRadius: 16))
        .overlay { RoundedRectangle(cornerRadius: 16).strokeBorder(FerryTheme.divider, lineWidth: 1).allowsHitTesting(false) }
        .accessibilityElement(children: .contain).accessibilityIdentifier("send-queue")
    }

    /// One queued file: a chip on the plain background with a hairline edge, its type icon, size and a visible remove
    /// button.
    private func queuedFile(_ file: SelectedFile) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack {
                Label(file.name, systemImage: file.voicePreviewURL != nil ? "waveform" : file.mediaType.hasPrefix("image/") ? "photo" : "doc").lineLimit(1)
                Text(ByteCountFormatter.string(fromByteCount: file.size, countStyle: .file)).foregroundStyle(FerryTheme.secondaryText)
                Button("Remove \(file.name)", systemImage: "xmark.circle.fill") { model.removeFile(file.id) }.labelStyle(.iconOnly)
                    .font(.body).foregroundStyle(FerryTheme.secondaryText).buttonStyle(.borderless)
                    .disabled(model.isSending)
            }
            if let url = file.voicePreviewURL {
                AttachmentPlayer(playback: model.playback, messageID: file.id.uuidString, name: file.name, kind: .audio,
                                 active: composerUncovered && model.recallSelection == nil && model.isActive && !model.localLock.locked && !captureBusy && !model.isSending,
                                 ticket: { url }, localPreview: true)
                    .frame(maxWidth: 240, alignment: .leading)
            }
        }
        .font(.footnote).padding(.horizontal, 12).padding(.vertical, 8)
        .background(FerryTheme.panel, in: .rect(cornerRadius: 12))
        .overlay { RoundedRectangle(cornerRadius: 12).strokeBorder(FerryTheme.divider, lineWidth: 1).allowsHitTesting(false) }
        .accessibilityIdentifier("selected-file")
    }
}

private extension View {
    /// The timeline scrolls under the composer, so its notices carry their own backing to stay legible.
    func composerNotice() -> some View {
        font(.footnote).padding(.horizontal, 12).padding(.vertical, 6)
            .background(.regularMaterial, in: .rect(cornerRadius: 12))
    }
}

private struct UploadBar: View {
    let upload: UploadProgress
    let cancel: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(verbatim: upload.label).lineLimit(1).truncationMode(.middle)
                Spacer(minLength: 6)
                Text(verbatim: "\(upload.percent)%").monospacedDigit()
                Button("Cancel", action: cancel).buttonStyle(.borderless).accessibilityLabel("Cancel upload")
            }.font(.caption)
            ProgressView(value: upload.fraction).accessibilityLabel("Upload progress")
        }
        .accessibilityElement(children: .contain).accessibilityIdentifier("upload-bar")
    }
}

/// The expiry and auto-cleanup sheets, kept out of the timeline's modifier chain, which the compiler
/// can no longer type-check in reasonable time with them inline.
private struct ExpirySheets: ViewModifier {
    let model: AppModel
    var prefs = LocalPreferences()
    @Binding var sheet: ExpirySheet?

    func body(content: Content) -> some View {
        content
            .sheet(item: $sheet) { sheet in
                switch sheet {
                case .custom: CustomDurationSheet(title: "Custom expiry", initial: model.expiryChoice) { model.chooseExpiry($0) }
                case .changeDefault: ExpiryDefaultSheet(initial: model.expiryDefault) { model.setExpiryDefault($0) }
                }
            }
            .sheet(item: Binding(get: { model.autoCleanup }, set: { if $0 == nil { model.closeAutoCleanup() } })) { _ in AutoCleanupView(model: model) }
            .onChange(of: prefs.expiringMessages) { if !prefs.expiringMessages { sheet = nil }; model.timelineFeaturesChanged() }
            .onChange(of: prefs.autoCleanup) { model.timelineFeaturesChanged() }
    }
}

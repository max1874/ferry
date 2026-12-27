import SwiftUI
import UIKit
import UniformTypeIdentifiers

struct MessageRow: View {
    let model: AppModel
    let message: MessagePayload
    var inBatch = false
    var history = false
    var playerActive = true
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.timeZone) private var timeZone
    @Environment(\.locale) private var locale
    var prefs = LocalPreferences()
    let image: UIImage??
    let senderPhoto: UIImage?
    let loadSenderPhoto: () async -> Void
    let loadImage: () async -> Void
    let loadFile: () async -> TransferFile?
    let recalling: Bool
    let edit: (() -> Void)?
    /// `nil` outside selection mode.
    let selection: AppModel.RecallSelection?
    let toggleSelection: () -> Void
    @State private var confirmingRecall = false
    @State private var copied = false
    @State private var favoriteRemoval: FavoriteRemoval?
    @Environment(\.selectText) private var selectText
    @Environment(\.messageResultActions) private var resultActions
    @State private var menuTarget: MessageRowTarget?
    @Environment(\.openGallery) private var gallery
    @State private var saving = FileSave()
    @State private var previewRequested = false
    @State private var showingForward = false
    @State private var rowPresented = false
    @State private var retainedImageID: String?
    /// The selection checkbox's side, which the metadata line keeps as its height in both modes.
    @ScaledMetric(relativeTo: .callout) private var checkSide: CGFloat = 20

    private var isImage: Bool { message.file?.canPreview == true }
    private var context: MessageActionContext? { resultActions?.context }
    private var canAct: Bool {
        model.isActive && !model.localLock.locked &&
            (context?.contains(message, in: model) ?? model.messages.contains { MessageForwardCopy.matchesSource($0, original: message) })
    }

    private func freezeTarget() {
        menuTarget = MessageRowTarget(message: message, session: model.sessionID, context: context)
    }

    private var mine: Bool { message.isCurrentDevice }

    private var selected: Bool? { selection.map { $0.ids.contains(message.id) } }

    private var recallFailure: String? {
        guard let reason = selection?.failures[message.id] else { return nil }
        return "Delete failed: \(reason)"
    }

    private var selectionLabel: String {
        let description = message.text.map { String($0.prefix(80)) } ?? message.file?.name ?? ""
        return "Select message from \(message.senderName): \(description)"
    }

    /// "iPhone · 14:08". The server writes RFC 3339 with up to nanosecond
    /// fractions, which the ISO 8601 parser rejects, and minutes are enough.
    private var meta: String {
        let date = DeviceJSON.instant(message.createdAt)
        let alias = mine && !prefs.alias.isEmpty ? prefs.alias : message.senderDisplayName
        return [alias == message.senderName ? nil : alias, message.senderName, date.map { TimeDisplay.text($0, in: timeZone, locale: locale, date: .omitted) }, message.kind == .text && message.editSequence > 0 ? (message.editedBy.map { by in "Edited by \(message.editedByDisplayName.map { "\($0) · \(by)" } ?? by)" } ?? "Edited") : nil].compactMap(\.self).joined(separator: " · ")
    }

    var body: some View {
        let showPreview = isImage && (prefs.autoImages || previewRequested)
        let decoded: UIImage? = showPreview ? (image ?? nil) : nil
        VStack(alignment: mine ? .trailing : .leading, spacing: 6) {
            // The checkbox takes room only while selecting, after the time; the line keeps
            // its height, so bubbles do not move when selection starts.
            if !inBatch { HStack(spacing: 6) {
                MessageMetadata(message: message)
                if prefs.tags { TagPills(tags: model.tags.shown(message, in: model.timeline.id)) }
                if let selected {
                    Image(systemName: selected ? "checkmark.square.fill" : "square")
                        .font(.callout).foregroundStyle(Color.accentColor)
                        .frame(width: 20, height: checkSide).accessibilityHidden(true)
                }
            }
            .frame(minHeight: checkSide) }
            Group {
                if let text = message.text {
                    VStack(alignment: .leading, spacing: 6) {
                        if let ref = message.replyTo { ReplyQuoteBlock(ref: ref) }
                        linkedText(text).font(prefs.textSize.font)
                            .accessibilityIdentifier("message-text")
                    }
                } else if isImage, let file = message.file {
                    // No entry yet means the fetch is still running; an entry
                    // holding nil means it failed, and the file card stays.
                    if !showPreview {
                        FileCard(file: file, load: loadFile, preview: { previewRequested = true })
                    } else if let decoded {
                        Group {
                            if inBatch {
                                Color.clear.aspectRatio(1, contentMode: .fit)
                                    .overlay { Image(uiImage: decoded).resizable().scaledToFill() }.clipped()
                                    .clipShape(.rect(cornerRadius: 18))
                            } else {
                                let size = MessageBubble.imageSize(pixelWidth: decoded.size.width * decoded.scale,
                                                                   pixelHeight: decoded.size.height * decoded.scale)
                                Image(uiImage: decoded).resizable().scaledToFill()
                                    .frame(width: size.width, height: size.height)
                                    .contentShape(MessageBubble.shape(mine: mine))
                            }
                        }
                        .onTapGesture { gallery?.open(message.id) }
                        .accessibilityIdentifier("message-image")
                        .accessibilityLabel(file.name)
                    } else if image != nil {
                        FileCard(file: file, load: loadFile, preview: gallery.map { action in { action.open(message.id) } })
                    } else {
                        RoundedRectangle(cornerRadius: 18).fill(.quaternary)
                            .frame(width: inBatch ? nil : 176, height: inBatch ? nil : 118)
                            .aspectRatio(inBatch ? 1 : nil, contentMode: .fit)
                            .overlay { ProgressView() }
                            .task(id: scenePhase == .active && model.phase == .connected) {
                                if scenePhase == .active && model.phase == .connected { await loadImage() }
                            }
                    }
                } else if let file = message.file {
                    if let kind = file.playbackKind, prefs.inlineMedia, !model.plainFeed {
                        media(file, kind: kind)
                    } else { FileCard(file: file, load: loadFile) }
                }
            }
            .frame(maxWidth: message.file != nil && !inBatch && !(showPreview && (decoded != nil || image == nil)) ? MessageBubble.cardWidth : nil)
            .modifier(MessageBody(mine: mine, grouped: inBatch, padded: decoded == nil))
            if !history, model.timeline.protected, let menu = model.replyMenu(for: message) { ReplyKeyboard(menu: menu) }
            if let recallFailure {
                Text(recallFailure).font(.caption).foregroundStyle(FerryTheme.errorText)
            }
            if prefs.tags && model.tags.pending.contains(message.id) { Text("Updating tags…").font(.caption) }
            if prefs.tags, let issue = model.tags.failures[message.id] { Text(issue).font(.caption).foregroundStyle(FerryTheme.errorText) }
            if copied { Text("Copied").font(.caption) }
            // In a group the group shows it: a line under one tile would move the others.
            if !inBatch {
                ImageCopyNote(note: model.imageCopy.note.flatMap { $0.key == message.id ? $0 : nil })
                PhotoSaveNote(phase: model.photoSave.phases[message.id])
            }
            if prefs.favorites && model.isFavorite(message.id) { Image(systemName: "star.fill").font(.caption).accessibilityLabel("Favorite") }
        }
        .overlay(alignment: .topTrailing) {
            if inBatch, let selected {
                Image(systemName: selected ? "checkmark.square.fill" : "square")
                    .foregroundStyle(Color.accentColor).padding(6).background(.regularMaterial, in: .capsule)
                    .accessibilityHidden(true).allowsHitTesting(false)
            }
        }
        .frame(maxWidth: .infinity, alignment: mine ? .trailing : .leading)
        .layoutValue(key: BatchImageTile.self, value: inBatch && showPreview)
        .contentShape(.rect)
        .contextMenu {
            if selection == nil { contextActions.disabled(!canAct) }
        }
        .accessibilityActions { if selection == nil { contextActions } }
        .confirmationDialog("Remove from favorites?", isPresented: Binding(get: { favoriteRemoval != nil }, set: { if !$0 { favoriteRemoval = nil } }), titleVisibility: .visible, presenting: favoriteRemoval) { decision in
            Button("Remove favorite", role: .destructive) {
                guard let target = menuTarget, target.isCurrent(in: model) else { return }
                Task { await model.setFavorite(target.message, value: false, confirmation: decision, in: target.context) }
            }
            Button("Cancel", role: .cancel) { }
        } message: { _ in Text("The star will be removed for all devices. The message will stay in the timeline.") }
        // While selecting, a tap anywhere on the row chooses it, even on an
        // image or a file card, and the row's own controls stay out of reach.
        .allowsHitTesting(selection == nil)
        .accessibilityHidden(selection != nil)
        .overlay {
            if let selected {
                Button(action: toggleSelection) { Color.clear.contentShape(.rect) }
                    .buttonStyle(.plain)
                    .disabled(selection?.isBusy == true)
                    .accessibilityLabel(selectionLabel)
                    .accessibilityValue(recallFailure ?? "")
                    .accessibilityAddTraits(selected ? .isSelected : [])
                    .accessibilityIdentifier("select-message")
            }
        }
        .confirmationDialog("Delete this message from all devices?", isPresented: $confirmingRecall, titleVisibility: .visible) {
            Button("Delete", role: .destructive) {
                guard let target = menuTarget, target.isCurrent(in: model) else { return }
                Task { await model.retract(target.message, in: target.context) }
            }
            Button("Cancel", role: .cancel) { }
        } message: {
            Text("Copies and downloads already saved will remain.")
        }
        .task(id: scenePhase == .active ? message.senderPhoto : nil) {
            if scenePhase == .active { await loadSenderPhoto() }
        }
        .modifier(FileSavePresentation(save: saving))
        .sheet(isPresented: $showingForward) {
            if let target = menuTarget {
                MessageForwardView(model: model, message: target.message, context: target.context)
            }
        }
        .onChange(of: context?.id) { clearMenuReview() }
        .onChange(of: model.sessionID) { clearMenuReview() }
        .onChange(of: prefs.autoImages) { previewRequested = false }
        // Ownership follows this message row, not the placeholder/image/file-card representation.
        .onAppear { rowPresented = true; retainRenderedImage() }
        .onDisappear { rowPresented = false; retainRenderedImage() }
        .onChange(of: isImage ? message.id : nil) { _, _ in retainRenderedImage() }
        .accessibilityElement(children: .contain)

    }

    private func clearMenuReview() {
        showingForward = false; confirmingRecall = false; favoriteRemoval = nil; menuTarget = nil
    }

    private func retainRenderedImage() {
        let id = rowPresented && isImage ? message.id : nil
        guard retainedImageID != id else { return }
        if let previous = retainedImageID { model.hideImage(previous) }
        retainedImageID = id
        if let id { model.showImage(id) }
    }

    @ViewBuilder private func media(_ file: FileInfo, kind: PlaybackKind) -> some View {
        let active = playerActive && model.isActive && !model.localLock.locked && selection == nil && !recalling
        let ticket: @MainActor () async throws -> URL = { [session = model.sessionID] in try await model.playbackURL(for: message, session: session) }
        if prefs.compactMedia {
            AttachmentPlayer(playback: model.playback, messageID: message.id, name: file.name, kind: kind,
                             active: active, ticket: ticket, message: message, bar: { control in
                AnyView(FileCard(file: file, load: loadFile, reserving: true).overlay(alignment: .trailing) { control.padding(.trailing, 12) })
            })
        } else {
            VStack(alignment: .leading, spacing: 6) {
                FileCard(file: file, load: loadFile)
                AttachmentPlayer(playback: model.playback, messageID: message.id, name: file.name, kind: kind,
                                 active: active, ticket: ticket, message: message)
            }
        }
    }

    private func linkedText(_ text: String) -> some View {
        let session = model.sessionID
        let linked = model.previewMemory.linked(text, previews: model.linkPreviews && !model.plainFeed, videos: prefs.autoYouTubeThumbnails, dismissed: message.dismissedPreviews)
        return LinkedChatText(linked: linked, mine: mine, message: message, memory: model.previewMemory,
                              active: model.isActive && !model.localLock.locked && selection == nil && !recalling,
                              loadPreview: { try await model.linkPreview(for: message, url: $0, session: session) })
            .id(message.editSequence)
    }

    @ViewBuilder private var forwardAction: some View {
        if model.canForward(message) {
            Button("Forward", systemImage: "arrowshape.turn.up.right") {
                guard canAct else { return }
                if let resultActions { resultActions.forward(message) }
                else { freezeTarget(); showingForward = true }
            }
                .accessibilityIdentifier("forward-message")
        }
    }

    /// Opening a menu changes nothing. Its explicit Select action starts with this original only.
    @ViewBuilder private var contextActions: some View {
        if let text = message.text {
            Button("Copy", systemImage: "square.on.square") { if canAct { copy(text) } }.accessibilityIdentifier("copy-message")
            if SelectText.offered(message, selecting: selection != nil) != nil, let selectText {
                Button("Select text", systemImage: "text.cursor") { if canAct { selectText.open(message.id) } }
            }
        }
        if !ImageCopy.images(in: [message]).isEmpty {
            Button("Copy image", systemImage: "square.on.square") {
                if canAct { model.imageCopy.start([message], key: message.id, model: model) }
            }.accessibilityIdentifier("copy-image")
        }
        if let file = message.file {
            if isImage {
                let phase = model.photoSave.phases[message.id]
                Button(phase == .saving ? "Cancel saving" : "Save to Photos", systemImage: "square.and.arrow.down") {
                    if canAct { model.photoSave.toggle(message, model: model) }
                }.accessibilityIdentifier("save-photo")
            }
            Button(saving.busy ? "Cancel download" : isImage ? "Save to Files" : "Save original file", systemImage: isImage ? "folder" : "square.and.arrow.down") {
                if saving.busy || canAct {
                    saving.toggle(load: {
                        guard canAct else { return nil }
                        return await loadFile()
                    })
                }
            }
                .accessibilityLabel("Save original file \(file.name)")
        }
        if model.canReply(to: message, in: context) {
            Button("Reply", systemImage: "arrowshape.turn.up.left") {
                guard canAct else { return }
                if let resultActions { resultActions.reply([message]) }
                else { model.startReply(to: message) }
            }
        }
        forwardAction
        if prefs.favorites && model.supportsFavorites {
            Button(model.isFavorite(message.id) ? "Remove favorite" : "Favorite", systemImage: model.isFavorite(message.id) ? "star.fill" : "star") {
                guard canAct else { return }
                freezeTarget()
                if model.isFavorite(message.id) { favoriteRemoval = model.favoriteRemoval(for: message) }
                else {
                    let target = menuTarget
                    Task {
                        guard let target, target.isCurrent(in: model) else { return }
                        await model.setFavorite(target.message, value: true, in: target.context)
                    }
                }
            }.disabled(model.starring.contains(message.id))
        }
        if prefs.tags, let tags = TagMenuContext(model: model, members: [message], key: message.id, source: context) { TagsSubmenu(context: tags) }
        if message.kind == .text, model.supportsTextEdits, edit != nil || resultActions != nil {
            Button("Edit", systemImage: "pencil") {
                guard canAct else { return }
                if let edit { edit() } else { resultActions?.edit(message) }
            }.accessibilityIdentifier("edit-message")
        }
        Button("Select messages", systemImage: "checklist") {
            guard canAct else { return }
            model.startRecallSelection(in: context, selecting: [message.id])
        }.accessibilityIdentifier("select-message-from-menu")
        Button("Delete", systemImage: "trash", role: .destructive) {
            guard canAct else { return }
            freezeTarget(); confirmingRecall = true
        }
            .disabled(recalling).accessibilityIdentifier("recall-message")
    }

    /// Like `ImageCopy`, this runs only from its Copy control. Nothing here runs without a
    /// tap, so there is no foreground check, no permission prompt and no state
    /// to keep in sync with the timeline.
    private func copy(_ text: String) {
        UIPasteboard.general.string = text
        withAnimation { copied = true }
        Task {
            try? await Task.sleep(for: .seconds(1.6))
            withAnimation { copied = false }
        }
    }
}

private struct MessageRowTarget {
    let message: MessagePayload
    let session: UUID
    let context: MessageActionContext?

    func isCurrent(in model: AppModel) -> Bool {
        session == model.sessionID &&
            (context?.contains(message, in: model) ?? model.messages.contains { MessageForwardCopy.matchesSource($0, original: message) })
    }
}

private struct FileCard: View {
    let file: FileInfo
    let load: () async -> TransferFile?
    var preview: (() -> Void)? = nil
    var reserving = false
    @State private var save = FileSave()

    var body: some View {
        Button {
            if let preview { preview() } else { save.toggle(load: load) }
        } label: { card }
            .buttonStyle(.plain).accessibilityHint(preview != nil ? "Preview image" : save.busy ? "Cancel download" : "Save original file")
            .modifier(FileSavePresentation(save: save))
    }

    private var card: some View {
        HStack(spacing: 12) {
            Image(systemName: preview == nil ? "doc.fill" : "photo").foregroundStyle(.tint)
            VStack(alignment: .leading, spacing: 2) {
                Text(file.name).font(.body.weight(.medium)).lineLimit(1)
                    .accessibilityIdentifier("message-file-name")
                Text(ByteCountFormatter.string(fromByteCount: file.size, countStyle: .file))
                    .font(.caption).foregroundStyle(.secondary)
            }
            Spacer(minLength: 12)
            if save.busy { ProgressView() }
            if reserving { Color.clear.frame(width: 40, height: 40).accessibilityHidden(true) }
        }
        .padding(14).glassEffect(.regular, in: .rect(cornerRadius: 18))
    }
}

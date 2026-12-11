import SwiftUI
import UIKit
import UniformTypeIdentifiers

struct MessageRow: View {
    let model: AppModel
    let message: MessagePayload
    var inBatch = false
    var history = false
    var tagActions = true
    var playerActive = true
    @Environment(\.scenePhase) private var scenePhase
    var prefs = LocalPreferences()
    let image: UIImage??
    let senderPhoto: UIImage?
    let loadSenderPhoto: () async -> Void
    let loadImage: () async -> Void
    let loadFile: () async -> TransferFile?
    let recalling: Bool
    let recall: () async -> Void
    let edit: (() -> Void)?
    /// `nil` outside selection mode.
    let selection: AppModel.RecallSelection?
    let toggleSelection: () -> Void
    @State private var confirmingRecall = false
    @State private var copied = false
    @State private var favoriteRemoval: FavoriteRemoval?
    @Environment(\.selectText) private var selectText
    @Environment(\.openGallery) private var gallery
    @State private var saving = FileSave()
    @State private var previewRequested = false
    @State private var showingForward = false
    @State private var rowPresented = false
    @State private var retainedImageID: String?
    /// The selection checkbox's side, which the metadata line keeps as its height in both modes.
    @ScaledMetric(relativeTo: .callout) private var checkSide: CGFloat = 20

    private var isImage: Bool { message.file?.canPreview == true }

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
        let date = try? Date(message.createdAt.replacing(/\.\d+/, with: ""), strategy: .iso8601)
        let alias = mine && !prefs.alias.isEmpty ? prefs.alias : message.senderDisplayName
        return [alias == message.senderName ? nil : alias, message.senderName, date?.formatted(date: .omitted, time: .shortened), message.kind == .text && message.editSequence > 0 ? (message.editedBy.map { by in "Edited by \(message.editedByDisplayName.map { "\($0) · \(by)" } ?? by)" } ?? "Edited") : nil].compactMap(\.self).joined(separator: " · ")
    }

    // Other devices' text reads as plain full-width text; this device's sends sit
    // in a bubble on the trailing side, as in a chat. Attachments keep their shape.
    var body: some View {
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
                    if !prefs.autoImages && !previewRequested {
                        FileCard(file: file, load: loadFile, preview: { previewRequested = true })
                    } else {
                    Group { switch image {
                    case .some(.some(let decoded)):
                        Group {
                            if inBatch {
                                Color.clear.aspectRatio(1, contentMode: .fit)
                                    .overlay { Image(uiImage: decoded).resizable().scaledToFill() }.clipped()
                            } else { Image(uiImage: decoded).resizable().scaledToFit().frame(maxWidth: 260, maxHeight: 320) }
                        }
                            .clipShape(.rect(cornerRadius: 18))
                            .onTapGesture { gallery?.open(message.id) }
                            .accessibilityIdentifier("message-image")
                            .accessibilityLabel(file.name)
                    case .some(.none):
                        FileCard(file: file, load: loadFile, preview: gallery.map { action in { action.open(message.id) } })
                    case .none:
                        RoundedRectangle(cornerRadius: 18).fill(.quaternary)
                            .frame(width: 176, height: 118)
                            .overlay { ProgressView() }
                            .task(id: scenePhase == .active && model.phase == .connected) {
                                if scenePhase == .active && model.phase == .connected { await loadImage() }
                            }
                    } }
                    }
                } else if let file = message.file {
                    if let kind = file.playbackKind, prefs.inlineMedia, !model.plainFeed {
                        media(file, kind: kind)
                    } else { FileCard(file: file, load: loadFile) }
                }
            }
            .modifier(MessageBody(mine: mine, grouped: inBatch))
            if !history, model.timeline.protected, let menu = model.replyMenu(for: message) { ReplyKeyboard(menu: menu) }
            if let recallFailure {
                Text(recallFailure).font(.caption).foregroundStyle(FerryTheme.errorText)
            }
            if prefs.tags && model.tags.pending.contains(message.id) { Text("Updating tags…").font(.caption) }
            if prefs.tags, let issue = model.tags.failures[message.id] { Text(issue).font(.caption).foregroundStyle(FerryTheme.errorText) }
            if copied { Text("Copied").font(.caption) }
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
        .layoutValue(key: BatchImageTile.self, value: inBatch && isImage && (prefs.autoImages || previewRequested))
        .contentShape(.rect)
        .contextMenu {
            if selection == nil {
                if !history { contextActions }
                else {
                    forwardAction
                    if prefs.tags && tagActions, let context = TagMenuContext(model: model, members: [message], key: message.id) {
                        TagsSubmenu(context: context)
                    }
                }
            }
        }
        .accessibilityActions { if selection == nil { if !history { contextActions } else { forwardAction } } }
        .confirmationDialog("Remove from favorites?", isPresented: Binding(get: { favoriteRemoval != nil }, set: { if !$0 { favoriteRemoval = nil } }), titleVisibility: .visible, presenting: favoriteRemoval) { decision in
            Button("Remove favorite", role: .destructive) { Task { await model.setFavorite(message, value: false, confirmation: decision) } }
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
            Button("Delete", role: .destructive) { Task { await recall() } }
            Button("Cancel", role: .cancel) { }
        } message: {
            Text("Copies and downloads already saved will remain.")
        }
        .task(id: scenePhase == .active ? message.senderPhoto : nil) {
            if scenePhase == .active { await loadSenderPhoto() }
        }
        .modifier(FileSavePresentation(save: saving))
        .sheet(isPresented: $showingForward) { MessageForwardView(model: model, message: message) }
        .onChange(of: prefs.autoImages) { previewRequested = false }
        // Ownership follows this message row, not the placeholder/image/file-card representation.
        .onAppear { rowPresented = true; retainRenderedImage() }
        .onDisappear { rowPresented = false; retainRenderedImage() }
        .onChange(of: isImage ? message.id : nil) { _, _ in retainRenderedImage() }
        .accessibilityElement(children: .contain)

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
            Button("Forward", systemImage: "arrowshape.turn.up.right") { showingForward = true }
                .accessibilityIdentifier("forward-message")
        }
    }

    /// Selection is a toolbar mode; a message menu acts only on this message.
    @ViewBuilder private var contextActions: some View {
        if model.canReply(to: message) { Button("Reply", systemImage: "arrowshape.turn.up.left") { model.startReply(to: message) } }
        if let text = message.text {
            Button("Copy", systemImage: "square.on.square") { copy(text) }.accessibilityIdentifier("copy-message")
            if SelectText.offered(message, selecting: selection != nil) != nil, let selectText {
                Button("Select text", systemImage: "text.cursor") { selectText.open(message.id) }
            }
        }
        if let file = message.file {
            Button(saving.busy ? "Cancel download" : "Save original file", systemImage: "square.and.arrow.down") { saving.toggle(load: loadFile) }
                .accessibilityLabel("Save original file \(file.name)")
        }
        forwardAction
        if prefs.favorites && model.supportsFavorites {
            Button(model.isFavorite(message.id) ? "Remove favorite" : "Favorite", systemImage: model.isFavorite(message.id) ? "star.fill" : "star") {
                if model.isFavorite(message.id) { favoriteRemoval = model.favoriteRemoval(for: message) }
                else { Task { await model.setFavorite(message, value: true) } }
            }.disabled(model.starring.contains(message.id))
        }
        if prefs.tags, let context = TagMenuContext(model: model, members: [message], key: message.id) { TagsSubmenu(context: context) }
        if message.kind == .text, let edit { Button("Edit", systemImage: "pencil", action: edit).accessibilityIdentifier("edit-message") }
        Button("Delete", systemImage: "trash", role: .destructive) { confirmingRecall = true }
            .disabled(recalling).accessibilityIdentifier("recall-message")
    }

    /// The only place Ferry writes the pasteboard. Nothing here runs without a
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

import SwiftUI
import PhotosUI
import UIKit
import UniformTypeIdentifiers

private struct TimelineBlock: Identifiable {
    let id: String
    var members: [MessagePayload]

    static func collect(_ messages: [MessagePayload], grouped: Bool) -> [Self] {
        var result: [Self] = [], batchIndex: [String: Int] = [:]
        for message in messages {
            // The canonical key already scopes the send to its authenticated
            // device. Never infer a batch from adjacent sequences, name or time.
            if grouped, message.file != nil, let key = message.batchID, !key.isEmpty {
                if let i = batchIndex[key] { result[i].members.append(message) }
                else { batchIndex[key] = result.count; result.append(Self(id: "batch:" + key, members: [message])) }
            } else { result.append(Self(id: message.id, members: [message])) }
        }
        return result
    }
}

private enum TimelineEntry: Identifiable {
    case group(String, Int, String), message(MessagePayload)
    var id: String { switch self { case .group(let id, _, _): id; case .message(let row): row.id } }
}

struct TimelineView: View {
    @Bindable var model: AppModel
    var prefs = LocalPreferences()
    @State private var importingFile = false
    @State private var composerFocused = false
    @State private var pendingPaste: LongTextPaste?
    @State private var decidingPaste = false
    @State private var tool: HistoryTool?
    @State private var expanded = Set<String>()
    @State private var pendingJump: MessagePayload?
    @State private var readingID: String?
    @State private var prep = QueuePreparation()
    @State private var hovering = false
    @State private var pickingMedia = false
    @State private var media: [PhotosPickerItem] = []
    @State private var pendingFiles: [URL] = []
    @State private var pickerSession: UUID?

    private var entries: [TimelineEntry] {
        TimelineBlock.collect(model.messages, grouped: prefs.groupFiles).flatMap { block -> [TimelineEntry] in
            guard block.members.count > 1 else { return block.members.map(TimelineEntry.message) }
            let header = TimelineEntry.group(block.id, block.members.count, block.members[0].senderName)
            return [header] + (expanded.contains(block.id) ? block.members.map(TimelineEntry.message) : [])
        }
    }

    var body: some View {
        NavigationStack {
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(spacing: prefs.compact ? 10 : 22) {
                        if model.messages.isEmpty {
                            ContentUnavailableView("Ready to ferry", systemImage: "shippingbox",
                                                   description: Text("Send text or a file to your other devices."))
                        }
                        ForEach(entries) { entry in
                            switch entry {
                            case .group(let id, let count, let sender):
                                Button {
                                    if !expanded.insert(id).inserted { expanded.remove(id) }
                                } label: {
                                    Label("\(count) files · \(sender)", systemImage: expanded.contains(id) ? "chevron.down" : "chevron.right")
                                }.accessibilityValue(expanded.contains(id) ? "Expanded" : "Collapsed").id(id)
                            case .message(let message):
                                row(message).id(message.id)
                                    .background(readingID == message.id ? Color.accentColor.opacity(0.1) : .clear, in: .rect(cornerRadius: 12))
                            }
                        }
                    }
                    .frame(maxWidth: 760)
                    .padding(.horizontal, 18).padding(.vertical, 20)
                    .frame(maxWidth: .infinity)
                }
                .scrollDismissesKeyboard(.interactively)
                .simultaneousGesture(TapGesture().onEnded { composerFocused = false })
                .onDrop(of: QueuePreparation.dropTypes, isTargeted: $hovering) { providers in
                    guard tool == nil else { return false }
                    return prep.drop(providers, model: model)
                }
                .overlay(alignment: .top) {
                    if hovering { Label("Drop files to queue — Send publishes", systemImage: "plus.circle").padding().background(.regularMaterial, in: .capsule).allowsHitTesting(false) }
                }
                .onChange(of: model.messages.last?.sequence) { old, new in
                    guard readingID == nil, tool == nil, (new ?? 0) > (old ?? 0), let last = entries.last else { return }
                    withAnimation { proxy.scrollTo(last.id, anchor: .bottom) }
                }
                .safeAreaInset(edge: .top) {
                    if readingID != nil {
                        Button("Back to latest", systemImage: "arrow.down") {
                            readingID = nil
                            if let last = entries.last { withAnimation { proxy.scrollTo(last.id, anchor: .bottom) } }
                        }.buttonStyle(.glass)
                    }
                }
                .sheet(item: $tool, onDismiss: {
                    guard let target = pendingJump else { return }
                    pendingJump = nil
                    if model.messages.contains(where: { $0.id == target.id }) {
                        readingID = target.id; withAnimation { proxy.scrollTo(target.id, anchor: .center) }
                    } else { model.fileImportFailed(TransferIssue("That message was recalled.")) }
                }) { tool in
                    switch tool {
                    case .search, .favorites:
                        HistoryBrowser(model: model, favoritesOnly: tool == .favorites) { target in
                            if let group = target.batchID { expanded.insert("batch:" + group) }; pendingJump = target
                        }
                    case .export: ArchiveExportView(model: model)
                    case .recall: RecallSelectionView(model: model)
                    }
                }
            }
            .navigationTitle("FerryDrop")
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Label {
                        Text(prefs.alias.isEmpty ? model.currentDevice?.name ?? "Device" : prefs.alias).lineLimit(1)
                    } icon: {
                        if !prefs.photo.isEmpty, let photo = UIImage(data: prefs.photo) {
                            Image(uiImage: photo).resizable().scaledToFill().frame(width: 26, height: 26).clipShape(Circle())
                        } else { Image(systemName: "iphone") }
                    }
                    .labelStyle(.titleAndIcon).font(.subheadline.weight(.semibold)).accessibilityIdentifier("current-device")
                }
                ToolbarItem(placement: .topBarLeading) {
                    Menu {
                        Button("Search history", systemImage: "magnifyingglass") { tool = .search }
                        Button("Favorites", systemImage: "star") { tool = .favorites }
                        Button("Export conversation", systemImage: "folder") { tool = .export }
                        Button("Select to recall", systemImage: "checklist") { tool = .recall }
                            .disabled(model.messages.isEmpty || model.isSending || prep.busy || !model.retracting.isEmpty)
                        Button("Add photos or videos", systemImage: "photo.on.rectangle") {
                            pickerSession = model.sessionID; pickingMedia = true
                        }.disabled(model.isSending || prep.busy || model.files.count >= TransferIO.queueLimit)
                    } label: { Label("Conversation tools", systemImage: "ellipsis.circle") }
                }
                ToolbarItem(placement: .topBarTrailing) { SettingsLink(model: model) }
            }
            .safeAreaInset(edge: .bottom) { composer }
        }
        .fileImporter(isPresented: $importingFile, allowedContentTypes: [.data], allowsMultipleSelection: true) { result in
            switch result {
            case .success(let urls): pendingFiles = urls; consumePicks()
            case .failure(let error): if (error as NSError).code != NSUserCancelledError { model.fileImportFailed(error) }
            }
        }
        .photosPicker(isPresented: $pickingMedia, selection: $media,
                      maxSelectionCount: max(1, TransferIO.queueLimit - model.files.count), selectionBehavior: .ordered,
                      matching: .any(of: [.images, .videos]), preferredItemEncoding: .current)
        .onChange(of: media) { consumePicks() }
        .onChange(of: model.isActive) { _, active in if active { consumePicks() } else { prep.stop() } }
        .onDisappear { prep.stop() }
        .alert("Queue pasted text as a .txt file?", isPresented: $decidingPaste, presenting: pendingPaste) { paste in
            Button("Queue .txt") { model.queueTextFile(paste.text); pendingPaste = nil }
            Button("Keep as text", role: .cancel) { paste.keepAsText(); pendingPaste = nil }
        } message: { _ in Text("Only Send publishes it. Search can find the filename but not the text inside the file.") }
    }

    private func consumePicks() {
        guard model.isActive, !model.localLock.locked, pickerSession == model.sessionID else { return }
        if !pendingFiles.isEmpty { model.selectFiles(pendingFiles); pendingFiles = [] }
        if !media.isEmpty { prep.photos(media, model: model); media = [] }
    }

    private func row(_ message: MessagePayload) -> some View {
        MessageRow(message: message, active: model.isActive, image: model.images[message.id], loadImage: { await model.loadImage(for: message) },
                   loadFile: { await model.fileForSaving(message) }, recalling: model.retracting.contains(message.id),
                   recall: { await model.retract(message) }, favorite: model.favorites[message.id]?.favorite == true,
                   setFavorite: { await model.favorite(message, value: $0) }, edit: { try await model.edit($0, text: $1) })
    }

    private func handlePaste(_ paste: LongTextPaste) {
        if prefs.askBeforeQueue { pendingPaste = paste; decidingPaste = true }
        else { model.queueTextFile(paste.text) }
    }

    private var composer: some View {
        VStack(spacing: 8) {
            if let warning = model.credentialWarning {
                Label(warning, systemImage: "exclamationmark.triangle").font(.footnote).foregroundStyle(.red)
            }
            if let message = model.statusMessage {
                Label(message, systemImage: model.phase == .offline ? "wifi.exclamationmark" : "exclamationmark.triangle")
                    .font(.footnote).foregroundStyle(model.phase == .offline ? .orange : .red)
            }
            if let error = model.sendError { Label(error, systemImage: "arrow.up.circle").font(.footnote).foregroundStyle(.red) }
            if model.phase == .offline {
                Button("Change Server", systemImage: "network") { model.disconnect() }.buttonStyle(.glass).accessibilityIdentifier("change-server")
            }
            if prep.busy {
                HStack { ProgressView("Preparing files…"); Button("Stop preparing") { prep.stop() } }.font(.caption)
            }
            if !model.files.isEmpty {
                HStack {
                    Text("\(model.files.count) queued · Send publishes").font(.caption)
                    Spacer()
                    if model.isSending {
                        Button(model.stoppingQueue ? "Stopping…" : "Stop after current file") { model.stopQueueAfterCurrent() }.disabled(model.stoppingQueue)
                    } else {
                        Button("Clear queue") { for file in model.files { model.removeFile(file.id) } }.disabled(prep.busy)
                    }
                }.font(.caption)
                ScrollView(.horizontal) {
                    HStack {
                        ForEach(model.files) { file in
                            HStack {
                                Label(file.name, systemImage: file.mediaType.hasPrefix("image/") ? "photo" : "doc").lineLimit(1)
                                Text(ByteCountFormatter.string(fromByteCount: file.size, countStyle: .file)).foregroundStyle(.secondary)
                                Button("Remove \(file.name)", systemImage: "xmark.circle.fill") { model.removeFile(file.id) }.labelStyle(.iconOnly)
                                    .disabled(model.isSending)
                            }
                            .font(.footnote).padding(.horizontal, 14).padding(.vertical, 9)
                            .glassEffect(.regular, in: .capsule).accessibilityIdentifier("selected-file")
                        }
                    }
                }
                if !model.draft.isEmpty { Text("Send publishes the queued files first. Your text draft stays here.").font(.caption) }
            }
            GlassEffectContainer(spacing: 10) {
                HStack(alignment: .bottom, spacing: 10) {
                    Button("Attach file", systemImage: "plus") { pickerSession = model.sessionID; importingFile = true }
                        .labelStyle(.iconOnly).buttonStyle(.glass).controlSize(.large)
                        .disabled(model.isSending || prep.busy || model.files.count >= TransferIO.queueLimit)
                        .accessibilityIdentifier("attach-file")
                    MessageInput(text: $model.draft, isFocused: $composerFocused, isEnabled: true,
                                 onPasteImage: { model.pasteImage($0) }, onLongPaste: prefs.offerTextFile ? handlePaste : nil)
                    Button(model.selectedFile?.assignedToSend == true ? "Retry remaining files" : "Send", systemImage: model.selectedFile?.assignedToSend == true && !model.isSending ? "arrow.clockwise" : "arrow.up") { Task { await model.send() } }
                        .labelStyle(.iconOnly).buttonStyle(.glassProminent).controlSize(.large)
                        .disabled(!model.canSend || prep.busy).accessibilityIdentifier("send-message")
                }
                .padding(10).glassEffect(.regular.interactive(), in: .rect(cornerRadius: 28))
            }
        }
        .frame(maxWidth: 760).padding(.horizontal, 12).padding(.bottom, 6).frame(maxWidth: .infinity)
    }
}

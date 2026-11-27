import SwiftUI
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

struct TimelineView: View {
    @Bindable var model: AppModel
    var prefs = LocalPreferences()
    @State private var importingFile = false
    @State private var composerFocused = false
    @State private var pendingPaste: LongTextPaste?
    @State private var decidingPaste = false

    var body: some View {
        NavigationStack {
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(spacing: prefs.compact ? 10 : 22) {
                        if model.messages.isEmpty {
                            ContentUnavailableView("Ready to ferry", systemImage: "shippingbox",
                                                   description: Text("Send text or a file to your other devices."))
                        }
                        ForEach(TimelineBlock.collect(model.messages, grouped: prefs.groupFiles)) { block in
                            if block.members.count > 1 {
                                DisclosureGroup("\(block.members.count) files · \(block.members[0].senderName)") {
                                    ForEach(block.members) { row($0) }
                                }.id(block.id)
                            } else if let message = block.members.first { row(message).id(block.id) }
                        }
                    }
                    .frame(maxWidth: 760)
                    .padding(.horizontal, 18).padding(.vertical, 20)
                    .frame(maxWidth: .infinity)
                }
                .scrollDismissesKeyboard(.interactively)
                .simultaneousGesture(TapGesture().onEnded { composerFocused = false })
                .onChange(of: model.messages.count) { oldCount, newCount in
                    guard newCount > oldCount, let message = model.messages.last else { return }
                    let key = prefs.groupFiles && message.file != nil ? message.batchID : nil
                    withAnimation { proxy.scrollTo(key.map { "batch:" + $0 } ?? message.id, anchor: .bottom) }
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
                ToolbarItem(placement: .topBarTrailing) { SettingsLink(model: model) }
            }
            .safeAreaInset(edge: .bottom) { composer }
        }
        .fileImporter(isPresented: $importingFile, allowedContentTypes: [.data], allowsMultipleSelection: true) { result in
            switch result {
            case .success(let urls): model.selectFiles(urls)
            case .failure(let error): model.fileImportFailed(error)
            }
        }
        .alert("Queue pasted text as a .txt file?", isPresented: $decidingPaste, presenting: pendingPaste) { paste in
            Button("Queue .txt") { model.queueTextFile(paste.text); pendingPaste = nil }
            Button("Keep as text", role: .cancel) { paste.keepAsText(); pendingPaste = nil }
        } message: { _ in Text("Only Send publishes it. Search can find the filename but not the text inside the file.") }
    }

    private func row(_ message: MessagePayload) -> some View {
        MessageRow(message: message, active: model.isActive, image: model.images[message.id], loadImage: { await model.loadImage(for: message) },
                   loadFile: { await model.fileData(for: message) }, recalling: model.retracting.contains(message.id),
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
            if !model.files.isEmpty {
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
                    Button("Attach file", systemImage: "plus") { importingFile = true }
                        .labelStyle(.iconOnly).buttonStyle(.glass).controlSize(.large).disabled(model.isSending)
                        .accessibilityIdentifier("attach-file")
                    MessageInput(text: $model.draft, isFocused: $composerFocused, isEnabled: true,
                                 onPasteImage: { model.pasteImage($0) }, onLongPaste: prefs.offerTextFile ? handlePaste : nil)
                    Button("Send", systemImage: "arrow.up") { Task { await model.send() } }
                        .labelStyle(.iconOnly).buttonStyle(.glassProminent).controlSize(.large)
                        .disabled(!model.canSend).accessibilityIdentifier("send-message")
                }
                .padding(10).glassEffect(.regular.interactive(), in: .rect(cornerRadius: 28))
            }
        }
        .frame(maxWidth: 760).padding(.horizontal, 12).padding(.bottom, 6).frame(maxWidth: .infinity)
    }
}

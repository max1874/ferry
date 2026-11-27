import SwiftUI
import UIKit
import UniformTypeIdentifiers

struct MessageRow: View {
    let message: MessagePayload
    let active: Bool
    let image: UIImage??
    let loadImage: () async -> Void
    let loadFile: () async -> TransferFile?
    let recalling: Bool
    let recall: () async -> Void
    let favorite: Bool
    let setFavorite: (Bool) async -> Void
    let edit: (MessagePayload, String) async throws -> Void
    var prefs = LocalPreferences()
    @State private var editing: MessagePayload?
    @State private var starring = false
    @State private var revealImage = false
    @State private var confirmingRecall = false
    @State private var copied = false
    @State private var viewing = false

    private var isImage: Bool { message.file?.canPreview == true }

    private var mine: Bool { message.isCurrentDevice }

    /// "iPhone · 14:08". The server writes RFC 3339 with up to nanosecond
    /// fractions, which the ISO 8601 parser rejects, and minutes are enough.
    private var meta: String {
        let date = try? Date(message.createdAt.replacing(/\.\d+/, with: ""), strategy: .iso8601)
        return [message.senderName, date?.formatted(date: .omitted, time: .shortened), message.editedBy.map { "Edited by " + $0 }]
            .compactMap(\.self).joined(separator: " · ")
    }

    // Other devices' text reads as plain full-width text; this device's sends sit
    // in a bubble on the trailing side, as in a chat. Attachments keep their shape.
    var body: some View {
        VStack(alignment: mine ? .trailing : .leading, spacing: 6) {
            Text(meta).font(.caption).foregroundStyle(.secondary).lineLimit(1)
            Group {
                if let text = message.text {
                    if mine {
                        Text(text).textSelection(.enabled)
                            .padding(.horizontal, 14).padding(.vertical, 9)
                            .background(Color(.systemGray6), in: .rect(cornerRadius: 20))
                            .accessibilityIdentifier("message-text")
                    } else {
                        Text(text).textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
                            .accessibilityIdentifier("message-text")
                    }
                    if prefs.linkCards, let link = LocalSiteLink.first(in: text) {
                        SiteCard(link: link).id(link.url)
                    }
                } else if isImage, !prefs.autoImages, !revealImage, let file = message.file {
                    FileCard(file: file, load: loadFile)
                    Button("Preview image", systemImage: "photo") { revealImage = true }
                } else if isImage, let file = message.file {
                    // No entry yet means the fetch is still running; an entry
                    // holding nil means it failed, and the file card stays.
                    switch image {
                    case .some(.some(let decoded)):
                        Image(uiImage: decoded).resizable().scaledToFit()
                            .frame(maxWidth: 260, maxHeight: 320)
                            .clipShape(.rect(cornerRadius: 18))
                            .onTapGesture { viewing = true }
                            .accessibilityIdentifier("message-image")
                            .accessibilityLabel(file.name)
                    case .some(.none):
                        Text("Preview unavailable").font(.caption).foregroundStyle(.secondary)
                        FileCard(file: file, load: loadFile)
                    case .none:
                        RoundedRectangle(cornerRadius: 18).fill(.quaternary)
                            .frame(width: 176, height: 118)
                            .overlay { ProgressView() }
                            .task(id: active) { if active { await loadImage() } }
                    }
                } else if let file = message.file {
                    FileCard(file: file, load: loadFile)
                }
            }
            .font(prefs.textSize.font)
            .padding(mine ? .leading : .trailing, mine ? 56 : 0)
            actions
        }
        .frame(maxWidth: .infinity, alignment: mine ? .trailing : .leading)
        .confirmationDialog("Recall this message from all devices?", isPresented: $confirmingRecall, titleVisibility: .visible) {
            Button("Recall", role: .destructive) { Task { await recall() } }
            Button("Cancel", role: .cancel) { }
        } message: {
            Text("Copies and downloads already saved will remain.")
        }
        .accessibilityElement(children: .contain)
        .onChange(of: prefs.autoImages) { revealImage = false }
        .sheet(item: $editing) { original in EditMessageView(original: original, save: edit) }
        .fullScreenCover(isPresented: $viewing) {
            if case .some(.some(let decoded)) = image {
                ImageViewer(image: decoded, name: message.file?.name ?? "image", load: loadFile)
            }
        }
    }

    private enum Action: String, CaseIterable { case copy, favorite, edit, recall }

    private func direct(_ action: Action) -> Bool {
        switch action { case .copy: prefs.copy; case .favorite: prefs.favorite; case .edit: prefs.edit; case .recall: prefs.recall }
    }

    private var actions: some View {
        let available = Action.allCases.filter { message.text != nil || ($0 != .copy && $0 != .edit) }
        return HStack(spacing: 0) {
            ForEach(available.filter(direct), id: \.self) { button($0, inline: true) }
            if available.contains(where: { !direct($0) }) {
                Menu {
                    ForEach(available.filter { !direct($0) }, id: \.self) { button($0, inline: false) }
                } label: { Label("More", systemImage: "ellipsis").labelStyle(.iconOnly).frame(width: 44, height: 44) }
            }
        }
        .buttonStyle(.plain).font(.callout).foregroundStyle(.secondary)
    }

    private func button(_ action: Action, inline: Bool) -> some View {
        let (name, icon): (String, String) = switch action {
        case .copy: (copied ? "Copied" : "Copy", copied ? "checkmark" : "square.on.square")
        case .favorite: (favorite ? "Remove favorite" : "Favorite", favorite ? "star.fill" : "star")
        case .edit: ("Edit", "pencil")
        case .recall: (recalling ? "Recalling…" : "Recall", "trash")
        }
        return Button(role: action == .recall ? .destructive : nil) {
            switch action {
            case .copy: if let text = message.text { copy(text) }
            case .favorite:
                let next = !favorite
                starring = true
                Task { await setFavorite(next); starring = false }
            case .edit: editing = message
            case .recall: confirmingRecall = true
            }
        } label: {
            if inline { Label(name, systemImage: icon).labelStyle(.iconOnly).frame(width: 44, height: 44).contentShape(.rect) }
            else { Label(name, systemImage: icon) }
        }
        .disabled((action == .favorite && starring) || (action == .recall && recalling))
        .accessibilityIdentifier(action.rawValue + "-message")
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

private struct EditMessageView: View {
    let original: MessagePayload
    let save: (MessagePayload, String) async throws -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var text: String
    @State private var errorText = ""
    @State private var busy = false

    init(original: MessagePayload, save: @escaping (MessagePayload, String) async throws -> Void) {
        self.original = original
        self.save = save
        _text = State(initialValue: original.text ?? "")
    }

    var body: some View {
        NavigationStack {
            Form {
                TextEditor(text: $text).frame(minHeight: 120).disabled(busy)
                if !errorText.isEmpty { Text(errorText).foregroundStyle(.red) }
                if text.utf8.count > 65536 { Text("Text exceeds 65,536 UTF-8 bytes.").foregroundStyle(.red) }
            }
            .navigationTitle("Edit message")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() }.disabled(busy) }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        busy = true
                        Task {
                            defer { busy = false }
                            do { try await save(original, text); dismiss() }
                            catch { errorText = error.localizedDescription }
                        }
                    }.disabled(busy || text == original.text || text.utf8.count > 65536 || text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
        }.interactiveDismissDisabled(busy)
    }
}

private struct FileCard: View {
    let file: FileInfo
    let load: () async -> TransferFile?

    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: "doc.fill").foregroundStyle(.cyan)
            VStack(alignment: .leading, spacing: 2) {
                Text(file.name).font(.body.weight(.medium)).lineLimit(1)
                    .accessibilityIdentifier("message-file-name")
                Text(ByteCountFormatter.string(fromByteCount: file.size, countStyle: .file))
                    .font(.caption).foregroundStyle(.secondary)
            }
            Spacer(minLength: 12)
            SaveControl(name: file.name, load: load)
        }
        .padding(14).glassEffect(.regular, in: .rect(cornerRadius: 18))
    }
}

private struct ImageViewer: View {
    let image: UIImage
    let name: String
    let load: () async -> TransferFile?
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            Image(uiImage: image).resizable().scaledToFit()
        }
        .onTapGesture { dismiss() }
        .overlay(alignment: .topTrailing) {
            HStack(spacing: 12) {
                // Saves the bytes the sender uploaded, not a re-encode of the
                // decoded UIImage, so the file keeps its original format.
                SaveControl(name: name, load: load)
                Button("Close", systemImage: "xmark") { dismiss() }
                    .labelStyle(.iconOnly).buttonStyle(.glass)
            }
            .padding(20)
        }
        .preferredColorScheme(.dark)
    }
}

private struct SaveControl: View {
    let name: String
    let load: () async -> TransferFile?
    @State private var document: TransferFile?
    @State private var fetch: Task<Void, Never>?
    var body: some View {
        Button(fetch == nil ? "Save" : "Cancel download", systemImage: "square.and.arrow.down") {
            if let fetch { fetch.cancel(); return }
            fetch = Task {
                defer { fetch = nil }
                if let file = await load(), !Task.isCancelled { document = file }
            }
        }
        .labelStyle(.titleOnly).font(.caption).buttonStyle(.plain)
        .accessibilityLabel(fetch == nil ? "Save \(name)" : "Cancel download of \(name)")
        .accessibilityIdentifier("save-file")
        .onDisappear { fetch?.cancel() }
        .sheet(item: $document) { file in DocumentSavePicker(file: file) { document = nil } }
    }
}

private struct DocumentSavePicker: UIViewControllerRepresentable {
    let file: TransferFile
    let finish: () -> Void
    func makeCoordinator() -> Coordinator { Coordinator(finish) }
    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forExporting: [file.url], asCopy: true)
        picker.delegate = context.coordinator; return picker
    }
    func updateUIViewController(_ picker: UIDocumentPickerViewController, context: Context) {}
    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        private let finish: () -> Void
        init(_ finish: @escaping () -> Void) { self.finish = finish }
        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { finish() }
        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) { finish() }
    }
}

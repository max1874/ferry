import SwiftUI
import UIKit

struct TimelineBlock: Identifiable {
    let id: String
    var members: [MessagePayload]
    static func collect(_ messages: [MessagePayload], grouped: Bool) -> [Self] {
        var result: [Self] = [], batchIndex: [String: Int] = [:]
        for message in messages {
            if grouped, message.file != nil, let key = message.batchID, ProfileIdentity.validID(key) {
                if let index = batchIndex[key] { result[index].members.append(message) }
                else { batchIndex[key] = result.count; result.append(Self(id: "batch:" + key, members: [message])) }
            } else { result.append(Self(id: message.id, members: [message])) }
        }
        return result
    }
}

struct TimelineBlockView<Member: View>: View {
    let block: TimelineBlock
    let model: AppModel
    var prefs = LocalPreferences()
    @Binding var collapsed: Set<String>
    @Environment(\.messageResultActions) private var resultActions
    let surface: GroupSurface
    let shown: @MainActor () -> [MessagePayload]
    @ViewBuilder var row: (MessagePayload, Bool) -> Member
    private var menu: GroupMenuContext? {
        guard model.recallSelection == nil else { return nil }
        return GroupMenuContext(model: model, surface: surface, shown: shown,
                                source: resultActions?.context)
    }
    var body: some View {
        let grouped = block.members.count > 1
        let open = !collapsed.contains(block.id)
        let mine = block.members.first?.isCurrentDevice == true
        VStack(spacing: 8) {
            if grouped {
                HStack(spacing: 8) {
                    if let selection = model.recallSelection {
                        let ids = Set(block.members.map(\.id))
                        let count = ids.intersection(selection.ids).count
                        Button {
                            model.toggleRecallSelection(ids)
                        } label: {
                            Image(systemName: count == ids.count ? "checkmark.square.fill" : count == 0 ? "square" : "minus.square")
                                .foregroundStyle(.tint).frame(minWidth: 44, minHeight: 44)
                        }
                        .buttonStyle(.plain).disabled(selection.isBusy)
                        .accessibilityLabel("Select group of \(ids.count) files")
                        .accessibilityValue(count == ids.count ? "All selected" : count == 0 ? "None selected" : "Some selected")
                        .accessibilityIdentifier("select-message-group")
                    }
                    Button {
                        if !collapsed.insert(block.id).inserted { collapsed.remove(block.id) }
                    } label: {
                        HStack {
                            Label("\(block.members.count) files", systemImage: open ? "chevron.down" : "chevron.right")
                            Spacer()
                            if let first = block.members.first {
                                MessageMetadata(message: first, members: block.members)
                                if prefs.tags { TagPills(tags: model.tags.union(block.members, in: model.timeline.id)) }
                            }
                        }
                    }.buttonStyle(.plain).accessibilityValue(open ? "Expanded" : "Collapsed")
                        .disabled(model.recallSelection != nil)
                        .modifier(GroupMenuModifier(members: block.members, context: menu))
                }
            }
            if prefs.tags && grouped, block.members.contains(where: { model.tags.pending.contains($0.id) }) { Text("Updating tags…").font(.caption) }
            if prefs.tags && grouped, let failure = model.tags.failures[block.id] { Text(failure).font(.caption).foregroundStyle(.red) }
            if grouped {
                ImageCopyNote(note: model.imageCopy.note.flatMap { note in
                    note.key == block.id || block.members.contains { $0.id == note.key } ? note : nil
                })
                PhotoSaveNote(phase: block.members.lazy.compactMap { model.photoSave.phases[$0.id] }.first)
            }
            if !grouped || open {
                BatchLayout { ForEach(block.members) { message in row(message, grouped).id(message.id) } }
            }
        }
        .padding(grouped ? 10 : 0)
        .background {
            if grouped {
                MessageBubble.shape(mine: mine).fill(MessageBubble.fill(mine: mine))
                    .modifier(GroupMenuModifier(members: block.members, context: menu))
            }
        }
        // More than two photos use a wide window's width, in more columns.
        .frame(maxWidth: grouped && block.members.count(where: { $0.file?.canPreview == true }) < 3 ? 440 : nil)
        .frame(maxWidth: .infinity, alignment: mine ? .trailing : .leading)
    }
}

struct DocumentSavePicker: UIViewControllerRepresentable {
    let file: TransferFile
    /// Move rather than copy a temporary file that may be as large as the free space.
    var move = false
    let finished: (Bool) -> Void
    func makeCoordinator() -> Coordinator { Coordinator(finished) }
    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forExporting: [file.url], asCopy: !move)
        picker.delegate = context.coordinator
        return picker
    }
    func updateUIViewController(_ controller: UIDocumentPickerViewController, context: Context) {}
    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        let finished: (Bool) -> Void
        init(_ finished: @escaping (Bool) -> Void) { self.finished = finished }
        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) { finished(!urls.isEmpty) }
        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { finished(false) }
    }
}

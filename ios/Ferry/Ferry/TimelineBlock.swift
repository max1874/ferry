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
    @Binding var collapsed: Set<String>
    let surface: GroupSurface
    let shown: @MainActor () -> [MessagePayload]
    @ViewBuilder var row: (MessagePayload, Bool) -> Member
    var body: some View {
        let grouped = block.members.count > 1
        let open = !collapsed.contains(block.id)
        VStack(spacing: 8) {
            if grouped {
                Button {
                    if !collapsed.insert(block.id).inserted { collapsed.remove(block.id) }
                } label: {
                    HStack {
                        Label("\(block.members.count) files", systemImage: open ? "chevron.down" : "chevron.right")
                        Spacer()
                        if let first = block.members.first {
                            Text([first.senderDisplayName, first.senderName].compactMap { $0 }.joined(separator: " · "))
                                .font(.caption).foregroundStyle(.secondary).lineLimit(1)
                            let date = try? Date(first.createdAt.replacing(/\.\d+/, with: ""), strategy: .iso8601)
                            if let date { Text(date.formatted(date: .omitted, time: .shortened)).font(.caption).foregroundStyle(.secondary) }
                        }
                    }
                }.buttonStyle(.plain).accessibilityValue(open ? "Expanded" : "Collapsed")
                    .disabled(model.recallSelection != nil)
                    .modifier(GroupMenuModifier(members: block.members, context: model.recallSelection == nil ? GroupMenuContext(model: model, surface: surface, shown: shown) : nil))
            }
            if !grouped || open {
                BatchLayout { ForEach(block.members) { message in row(message, grouped).id(message.id) } }
            }
        }
        .padding(grouped ? 10 : 0)
        .background {
            if grouped {
                RoundedRectangle(cornerRadius: 20).fill(block.members.first?.isCurrentDevice == true ? Color.accentColor.opacity(0.14) : Color(.secondarySystemBackground))
                    .modifier(GroupMenuModifier(members: block.members, context: model.recallSelection == nil ? GroupMenuContext(model: model, surface: surface, shown: shown) : nil))
            }
        }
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

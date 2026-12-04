import Observation
import SwiftUI

@MainActor @Observable final class FileSave {
    var document: TransferFile?
    private var fetch: Task<Void, Never>?
    var busy: Bool { fetch != nil }

    func toggle(load: @escaping () async -> TransferFile?) {
        if let fetch { fetch.cancel(); return }
        fetch = Task {
            defer { fetch = nil }
            if let file = await load(), !Task.isCancelled { document = file }
        }
    }
    func cancel() { fetch?.cancel(); document = nil }
}

// Present from the owning row/viewer, not from an ephemeral menu button.
struct FileSavePresentation: ViewModifier {
    @Bindable var save: FileSave
    @Environment(\.scenePhase) private var scenePhase
    func body(content: Content) -> some View {
        content.onDisappear { save.cancel() }
            .onChange(of: scenePhase) { _, phase in if phase == .background { save.cancel() } }
            .sheet(item: $save.document) { file in DocumentSavePicker(file: file) { _ in save.document = nil } }
    }
}

struct SaveControl: View {
    let name: String
    let load: () async -> TransferFile?
    @State private var save = FileSave()
    var body: some View {
        Button(save.busy ? "Cancel download" : "Save", systemImage: "square.and.arrow.down") { save.toggle(load: load) }
            .labelStyle(.titleOnly).font(.caption).buttonStyle(.plain)
            .accessibilityLabel(save.busy ? "Cancel download of \(name)" : "Save \(name)")
            .accessibilityIdentifier("save-file").modifier(FileSavePresentation(save: save))
    }
}

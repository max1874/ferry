import SwiftUI

enum MenuChoice: Equatable { case devices, settings, changeServer, export }

/// The source navigation sheet with the destinations available in this feature series.
/// Record the choice before dismissing; the chat opens its destination after this sheet has gone.
struct NavigationMenu: View {
    let model: AppModel
    let choose: (MenuChoice) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section {
                    ServerStorageIndicator(model: model, openProfile: { choose(.settings) })
                }
                Section {
                    Button("Devices", systemImage: "iphone") { choose(.devices) }.disabled(model.currentDevice == nil)
                    Button("Settings", systemImage: "slider.horizontal.3") { choose(.settings) }
                        .accessibilityIdentifier("open-settings")
                    Button("Export chat", systemImage: "square.and.arrow.up") { choose(.export) }.disabled(model.plainFeed || model.currentDevice == nil)
                    Button("Change server", systemImage: "server.rack") { choose(.changeServer) }
                        .disabled(model.isSending || model.preparingFiles || model.recallSelection?.isBusy == true)
                }
            }
            .navigationTitle("FerryDrop")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Close") { dismiss() }.accessibilityIdentifier("close-menu") }
            }
        }
        .presentationDetents([.medium, .large])
    }
}

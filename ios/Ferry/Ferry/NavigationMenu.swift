import SwiftUI

enum MenuChoice: Equatable {
    case timeline(TimelineInfo), favorites, export, settings, changeServer
}

/// Timeline selector first, then the destinations that used to live in Conversation tools.
/// Choosing records the destination; the chat acts on it after this sheet has gone.
struct NavigationMenu: View {
    let model: AppModel
    let choose: (MenuChoice) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section("Timeline") {
                    let listed = model.timelines.isEmpty ? [model.timeline] : model.timelines
                    ForEach(listed) { timeline in
                        let selected = timeline.id == model.timeline.id
                        Button {
                            if !selected { choose(.timeline(timeline)) }
                        } label: {
                            HStack {
                                Text(verbatim: timeline.name).lineLimit(2)
                                Spacer(minLength: 8)
                                if timeline.protected {
                                    Text("Managed").font(.caption2.weight(.semibold))
                                        .padding(.horizontal, 6).padding(.vertical, 2).background(.quaternary, in: .capsule)
                                }
                                if selected { Image(systemName: "checkmark").foregroundStyle(.tint).accessibilityHidden(true) }
                            }.contentShape(.rect)
                        }
                        .foregroundStyle(.primary)
                        .accessibilityAddTraits(selected ? .isSelected : [])
                    }
                    if model.timelines.isEmpty && model.timelineError == nil {
                        Text("Only Default is available on this server.").font(.footnote).foregroundStyle(.secondary)
                    }
                    if let error = model.timelineError { Text(error).font(.footnote).foregroundStyle(.red) }
                }
                Section {
                    Button("Favorites", systemImage: "star") { choose(.favorites) }.disabled(model.timelineBefore == nil)
                    Button("Export chat", systemImage: "folder") { choose(.export) }
                    Button("Settings", systemImage: "gearshape") { choose(.settings) }
                    Button("Change server", systemImage: "network") { choose(.changeServer) }
                }
            }
            .navigationTitle("FerryDrop")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Close") { dismiss() } } }
        }
        .presentationDetents([.medium, .large])
    }
}

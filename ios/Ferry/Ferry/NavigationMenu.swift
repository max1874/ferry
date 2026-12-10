import SwiftUI

enum MenuChoice: Equatable { case tags, devices, settings, changeServer, export, timeline(TimelineInfo), manage(TimelineEdit) }

/// The source navigation sheet with the destinations available in this feature series.
/// Record the choice before dismissing; the chat opens its destination after this sheet has gone.
struct NavigationMenu: View {
    let model: AppModel
    let choose: (MenuChoice) -> Void
    var prefs = LocalPreferences()
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            FerryNavigationList {
                Section {
                    ServerStorageIndicator(model: model, openProfile: { choose(.settings) })
                }
                Section {
                    let listed = model.timelines.isEmpty ? [model.timeline] : model.timelines
                    ForEach(listed) { timeline in
                        let selected = timeline.id == model.timeline.id
                        Button {
                            if !selected { choose(.timeline(timeline)) }
                        } label: {
                            HStack {
                                Label {
                                    Text(verbatim: timeline.name).lineLimit(2)
                                } icon: {
                                    Image(systemName: timeline.protected ? "sparkles" : "bubble.left")
                                }
                                Spacer(minLength: 8)
                                if timeline.protected {
                                    Text("Managed").font(.caption2.weight(.semibold))
                                        .padding(.horizontal, 6).padding(.vertical, 2).background(.quaternary, in: .capsule)
                                }
                                if selected { Image(systemName: "checkmark").foregroundStyle(.tint).accessibilityHidden(true) }
                            }.contentShape(.rect)
                        }
                        .foregroundStyle(FerryTheme.primaryText)
                        .listRowBackground(selected ? FerryTheme.selected : FerryTheme.panel)
                        .accessibilityAddTraits(selected ? .isSelected : [])
                    }
                    if model.plainFeed {
                        Text("This Ferry server only supports sending, receiving and deleting. Update your Ferry server for the rest.").font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                            .accessibilityIdentifier("plain-feed-note")
                    } else if model.timelines.isEmpty && model.timelineError == nil {
                        Text("Only Default is available on this server.").font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                    }
                    if let error = model.timelineError { Text(error).font(.footnote).foregroundStyle(FerryTheme.errorText) }
                } header: {
                    HStack {
                        Text("Timeline").accessibilityAddTraits(.isHeader)
                        Spacer()
                        if !model.timelines.isEmpty { manageMenu }
                    }
                }
                Section {
                    if prefs.tags && model.tags.supported != false && !model.plainFeed {
                        Button("Tags", systemImage: "tag") { choose(.tags) }.disabled(model.currentDevice == nil)
                    }
                    if !model.plainFeed { Button("Export chat", systemImage: "square.and.arrow.down") { choose(.export) }.disabled(model.currentDevice == nil) }
                    Button("Devices", systemImage: "iphone") { choose(.devices) }.disabled(model.currentDevice == nil)
                    Button("Settings", systemImage: "slider.horizontal.3") { choose(.settings) }
                        .accessibilityIdentifier("open-settings")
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
        .onAppear { model.loadTimelines() }
    }
    /// Add, Rename and Remove. Rename and Remove act on the open timeline only.
    private var manageMenu: some View {
        let editable = model.canEditTimeline
        return Menu {
            Button("Add timeline", systemImage: "plus") { choose(.manage(.add)) }
            Button("Rename timeline", systemImage: "pencil") { choose(.manage(.rename)) }.disabled(!editable)
            Button("Remove timeline", systemImage: "trash", role: .destructive) { choose(.manage(.remove)) }.disabled(!editable)
            if !editable { Text("Default and protected timelines can’t be renamed or removed.") }
        } label: {
            Label("Manage timelines", systemImage: "square.and.pencil").labelStyle(.iconOnly)
        }
        .accessibilityIdentifier("manage-timelines")
    }

}

/// Add, Rename or Remove one timeline. The typed name and the removal phrase live only while it shows.
struct TimelineEditorView: View {
    let model: AppModel
    /// View-owned queue preparation, which a removal must wait for as well.
    let preparing: @MainActor () -> Bool
    @Environment(\.scenePhase) private var scenePhase
    @State private var name = ""
    @State private var phrase = ""

    private var editor: TimelineEditor? { model.timelineEditor }
    private var busy: Bool { editor?.busy == true }
    private var trimmed: String { TimelineJSON.trimmedName(name) }
    private var nameReady: Bool {
        guard let editor, !editor.busy, TimelineJSON.nameProblem(name) == nil else { return false }
        return editor.mode == .add || trimmed != model.timeline.name
    }

    private var title: String {
        switch editor?.mode {
        case .add: "Add timeline"
        case .rename: "Rename timeline"
        case .remove: "Permanently remove timeline"
        case nil: "Timeline"
        }
    }

    var body: some View {
        NavigationStack {
            FerryForm {
                if let editor {
                    if editor.mode == .remove { removal(editor) } else { naming(editor) }
                    if let message = editor.message { Section { Text(message).accessibilityAddTraits(.updatesFrequently) } }
                    if let error = editor.error { Section { Text(error).foregroundStyle(FerryTheme.errorText) } }
                }
            }
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { phrase = ""; model.closeTimelineEditor() }.disabled(busy)
                }
                ToolbarItem(placement: .confirmationAction) { confirmButton }
            }
        }
        .interactiveDismissDisabled(busy)
        .onChange(of: editor?.id, initial: true) {
            name = editor?.mode == .rename ? model.timeline.name : ""
            phrase = ""
        }
        .onChange(of: editor?.detail?.revision) { phrase = "" }
        .onChange(of: scenePhase) { _, phase in if phase != .active { phrase = "" } }
        .onDisappear { phrase = "" }
    }

    @ViewBuilder private func naming(_ editor: TimelineEditor) -> some View {
        let add = editor.mode == .add
        Section {
            Text(verbatim: add ? "All devices joined to this server can open this timeline."
                 : "Change “\(model.timeline.name)” for all joined devices. Its history stays here.")
            TextField(add ? "New timeline name" : "Timeline name", text: $name)
                .autocorrectionDisabled().submitLabel(.done).disabled(editor.busy)
                .onSubmit { if nameReady { model.saveTimelineName(name) } }
                .accessibilityIdentifier("timeline-name")
            Text("Up to 64 timelines; names use at most 64 UTF-8 bytes.").font(.footnote).foregroundStyle(FerryTheme.secondaryText)
            if !name.isEmpty, let problem = TimelineJSON.nameProblem(name) {
                Text(problem).font(.footnote).foregroundStyle(FerryTheme.errorText)
            }
        } header: { Text(add ? "New timeline name" : "Timeline name") }
    }

    @ViewBuilder private func removal(_ editor: TimelineEditor) -> some View {
        if editor.reviewing { ProgressView { Text(verbatim: "Checking “\(model.timeline.name)”…") } }
        if let detail = editor.detail {
            Section {
                Text(verbatim: "“\(detail.name)” — \(AppModel.messageCount(detail.messageCount)). This permanently removes the timeline itself and deletes its entire history from joined devices.")
                Text("Copies, downloads and backups outside Ferry remain.").font(.footnote).foregroundStyle(FerryTheme.secondaryText)
            }
            Section {
                TextField("Type \(TimelineJSON.removePhrase) exactly to confirm", text: $phrase)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().disabled(editor.busy)
                    .accessibilityIdentifier("remove-timeline-phrase")
            } header: { Text(verbatim: "Type \(TimelineJSON.removePhrase) exactly to confirm") }
        }
    }

    @ViewBuilder private var confirmButton: some View {
        if editor?.mode == .remove {
            Button("Remove timeline", role: .destructive) {
                let typed = phrase
                phrase = ""
                model.confirmRemoveTimeline(typed, preparing: preparing())
            }
            .disabled(editor?.detail == nil || busy || phrase != TimelineJSON.removePhrase)
        } else {
            Button(editor?.mode == .add ? "Add and open" : "Save name") { model.saveTimelineName(name) }
                .disabled(!nameReady)
        }
    }
}

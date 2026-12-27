import Observation
import SwiftUI

nonisolated enum GroupMode: Sendable { case save, favorite, unfavorite, delete }
nonisolated enum GroupPhase: Sendable { case confirming, running, done }
/// The view whose rows a group action was frozen from. Its feedback is shown only there.
nonisolated enum GroupSurface: Sendable { case timeline, search, favorites }
nonisolated struct GroupTarget: Equatable, Sendable { let id: String; let name: String; let sequence: Int64; var favoriteSequence: Int64? = nil }

/// One group action, frozen to the exact file IDs shown in the originating view.
nonisolated struct GroupAction: Identifiable, Sendable {
    let id = UUID()
    let mode: GroupMode
    let surface: GroupSurface
    let targets: [GroupTarget]
    var phase: GroupPhase
    var confirmed = 0
    var skipped = 0
    var failures: [String: String] = [:]
    var message: String?

    var busy: Bool { phase == .running }
    var scope: String { targets.count == 1 ? "1 file" : "\(targets.count) files" }

    /// Counts what the server confirmed; a partial run is never reported as complete.
    var summary: String {
        let verb = mode == .delete ? "Deleted" : "Updated"
        return "\(verb) \(confirmed) of \(scope)." + (skipped > 0 ? " \(skipped) no longer in this view." : "")
            + (failures.isEmpty ? "" : " \(failures.count) not confirmed.")
    }
}

/// Group menu work for the chat, Search and Favorites. The originating view supplies its live rows,
/// so a re-validation or retry never reaches hidden siblings sharing the batch ID.
@MainActor @Observable final class GroupActions {
    private(set) var action: GroupAction?
    /// A group ZIP waiting for the save picker. Releasing it deletes the private file.
    private(set) var document: TransferFile?
    private var job: Task<Void, Never>?
    private var shown: (@MainActor () -> [MessagePayload])?

    var busy: Bool { action?.busy == true }

    func showing(_ surface: GroupSurface) -> GroupAction? { action?.surface == surface ? action : nil }

    private func shows(_ id: String, model: AppModel) -> Bool {
        !model.isRecalled(id) && (shown?() ?? []).contains { $0.id == id }
    }

    /// Favorite runs at once; unfavorite and delete wait for a confirmed count.
    func start(_ mode: GroupMode, members: [MessagePayload], surface: GroupSurface,
               shown: @escaping @MainActor () -> [MessagePayload], model: AppModel) {
        guard mode != .save, !busy, model.isActive, !model.localLock.locked, model.currentDevice != nil,
              mode == .delete || model.supportsFavorites else { return }
        self.shown = shown
        let visible = Set(shown().map(\.id))
        let targets = members.filter { member in
            member.file != nil && visible.contains(member.id) && !model.isRecalled(member.id) && !model.retracting.contains(member.id)
                && (mode == .delete || (model.favorites[member.id]?.favorite == true) != (mode == .favorite))
        }.map { GroupTarget(id: $0.id, name: $0.file?.name ?? "file", sequence: $0.sequence, favoriteSequence: model.favorites[$0.id]?.sequence) }
        var next = GroupAction(mode: mode, surface: surface, targets: targets, phase: mode == .favorite ? .running : .confirming)
        if targets.isEmpty {
            next.phase = .done; next.message = "No remaining files need this change."
            action = next; return
        }
        action = next
        if mode == .favorite { run(next, model: model) }
    }

    func confirm(model: AppModel) {
        guard var current = action, current.phase == .confirming, model.isActive, !model.localLock.locked else { return }
        // The confirmed count must still describe exactly the same files.
        let same = current.targets.allSatisfy { target in
            shows(target.id, model: model) && !model.retracting.contains(target.id)
                && (current.mode == .delete || (model.favorites[target.id]?.favorite == true && model.favorites[target.id]?.sequence == target.favoriteSequence))
        }
        guard same else {
            current.phase = .done; current.message = "The group changed. Review the remaining files before trying again."
            action = current; return
        }
        current.phase = .running
        action = current
        run(current, model: model)
    }

    func dismiss() { if !busy { action = nil } }

    /// A confirmation never survives leaving the app; running work reports its own outcome.
    func leaveConfirmation() { if action?.phase == .confirming { action = nil } }

    /// Retry only failures still shown in the originating view. Destructive retries ask again.
    func retry(model: AppModel) {
        guard let current = action, current.phase == .done, !current.failures.isEmpty, current.mode != .save, let shown else { return }
        let rows = shown().filter { current.failures[$0.id] != nil }
        action = nil
        start(current.mode, members: rows, surface: current.surface, shown: shown, model: model)
    }

    /// Release on leave: the originating view is gone, so nothing can re-validate against it.
    func leave(_ surface: GroupSurface) { if action?.surface == surface { reset() } }

    func reset() {
        job?.cancel(); job = nil
        action = nil; document = nil; shown = nil
    }

    private func run(_ running: GroupAction, model: AppModel) {
        let session = model.sessionID
        job = Task {
            var confirmed = 0, skipped = 0, failures: [String: String] = [:]
            for (index, target) in running.targets.enumerated() {
                guard !Task.isCancelled, model.sessionID == session, model.isActive, !model.localLock.locked else {
                    // Stopped (backgrounded or left): the rest was never sent and stays retryable.
                    for rest in running.targets[index...] { failures[rest.id] = "Not attempted." }
                    break
                }
                guard shows(target.id, model: model) else { skipped += 1; continue }
                do {
                    if running.mode == .delete {
                        try await model.recallOne(target.id)
                    } else {
                        let value = running.mode == .favorite
                        if !value, model.favorites[target.id]?.sequence != target.favoriteSequence {
                            throw TransferIssue("The favorite changed. Review this file before removing its star.")
                        }
                        try await model.setFavorite(target.id, value: value)
                        if model.isRecalled(target.id) { skipped += 1; continue }
                        guard model.favorites[target.id]?.favorite == value else { throw TransferIssue("The favorite changed again.") }
                    }
                    confirmed += 1
                } catch {
                    guard model.sessionID == session else { return }
                    // A peer recall after a lost reply is definitive, not a failure to retry.
                    if model.isRecalled(target.id) { skipped += 1 } else { failures[target.id] = AppModel.readable(error) }
                }
            }
            guard model.sessionID == session, action?.id == running.id else { return }
            var done = running
            done.phase = .done; done.confirmed = confirmed; done.skipped = skipped; done.failures = failures
            done.message = done.summary
            action = done; job = nil
        }
    }

    /// Download only the listed originals of one displayed group, then hand them to the save picker.
    func save(members: [MessagePayload], surface: GroupSurface, shown: @escaping @MainActor () -> [MessagePayload], model: AppModel) {
        guard !busy, document == nil, model.isActive, !model.localLock.locked, let batch = members.first?.batchID,
              members.allSatisfy({ $0.batchID == batch && $0.file != nil }) else { return }
        self.shown = shown
        let visible = Set(shown().map(\.id))
        func finish(_ note: String) {
            action = GroupAction(mode: .save, surface: surface, targets: [], phase: .done, message: note)
        }
        guard !members.isEmpty, members.allSatisfy({ visible.contains($0.id) && !model.isRecalled($0.id) }) else {
            finish("The group changed. Open its actions again."); return
        }
        guard members.count <= 200 else {
            finish("A group ZIP supports up to \(200) files. Nothing was downloaded."); return
        }
        let targets = members.map { GroupTarget(id: $0.id, name: $0.file?.name ?? "file", sequence: $0.sequence) }
        let running = GroupAction(mode: .save, surface: surface, targets: targets, phase: .running, message: "Saving group ZIP…")
        action = running
        let session = model.sessionID
        job = Task {
            let note: String
            do {
                let zip = try await model.groupZip(batch: batch, members: members)
                guard !Task.isCancelled, model.sessionID == session, action?.id == running.id else { return }
                document = zip
                note = "Choose where to save \(running.scope) as one ZIP."
            } catch {
                guard model.sessionID == session, action?.id == running.id else { return }
                note = "Could not save group: \(AppModel.readable(error))"
            }
            var done = running
            done.phase = .done; done.message = note
            action = done; job = nil
        }
    }

    /// The picker's answer is the only completion signal; the private ZIP is released either way.
    func finishSave(saved: Bool) {
        guard document != nil else { return }
        document = nil
        if var current = action, current.mode == .save {
            current.message = saved ? "Saved \(current.scope) as one ZIP." : "Save cancelled. Nothing was saved."
            action = current
        }
    }
}

/// What a group header needs to offer its own menu: the model and the originating view's live rows.
struct GroupMenuContext {
    let model: AppModel
    let surface: GroupSurface
    let shown: @MainActor () -> [MessagePayload]
    var source: MessageActionContext? = nil

    var liveRows: [MessagePayload] {
        guard source?.isCurrent(in: model) ?? true else { return [] }
        return shown()
    }
}

/// Items of a group's own menu, distinct from a member file's menu.
struct GroupMenuItems: View {
    let members: [MessagePayload]
    let context: GroupMenuContext
    var prefs = LocalPreferences()

    var body: some View {
        let model = context.model, groups = model.groups
        let files = members.filter { $0.file != nil }
        let idle = !groups.busy
        let images = ImageCopy.images(in: files)
        if !images.isEmpty {
            Button("Copy \(ImageCopy.scope(images.count))", systemImage: "square.on.square") {
                let shown = Set(context.liveRows.map(\.id))
                guard images.allSatisfy({ shown.contains($0.id) }) else { return }
                model.imageCopy.start(images, key: "batch:" + (files.first?.batchID ?? ""), model: model)
            }.accessibilityIdentifier("copy-group-images")
        }
        Button("Save group", systemImage: "square.and.arrow.down") {
            groups.save(members: files, surface: context.surface, shown: { context.liveRows }, model: model)
        }.disabled(!idle || model.isDownloading || groups.document != nil)
        if context.surface == .timeline, model.groupReplyTarget(files, in: context.source) != nil {
            Button("Reply", systemImage: "arrowshape.turn.up.left") {
                model.startGroupReply(files, in: context.source)
            }
        }
        if model.supportsFavorites && prefs.favorites {
            let all = files.allSatisfy { model.favorites[$0.id]?.favorite == true }
            Button(all ? "Unfavorite group" : "Favorite group", systemImage: all ? "star.slash" : "star") {
                groups.start(all ? .unfavorite : .favorite, members: files, surface: context.surface, shown: { context.liveRows }, model: model)
            }.disabled(!idle)
        }
        if prefs.tags, let context = TagMenuContext(model: model, members: files, key: "batch:" + (files.first?.batchID ?? ""), source: context.source) { TagsSubmenu(context: context) }
        Button("Select messages", systemImage: "checklist") {
            let shown = Set(context.liveRows.map(\.id))
            guard files.allSatisfy({ shown.contains($0.id) }) else { return }
            model.startRecallSelection(in: context.source, selecting: Set(files.map(\.id)))
        }
        .disabled(!idle).accessibilityIdentifier("select-group-from-menu")
        Button("Delete group", systemImage: "trash", role: .destructive) {
            groups.start(.delete, members: files, surface: context.surface, shown: { context.liveRows }, model: model)
        }.disabled(!idle || files.contains { model.retracting.contains($0.id) })
    }
}

/// Applied only to stateless group chrome (header, background), never to member rows.
struct GroupMenuModifier: ViewModifier {
    let members: [MessagePayload]
    let context: GroupMenuContext?

    @ViewBuilder func body(content: Content) -> some View {
        if let context {
            // The default preview lifts the bare background: a blank card over the photos.
            content.contextMenu { GroupMenuItems(members: members, context: context) } preview: {
                Label("\(members.count) files", systemImage: "photo.on.rectangle").font(.headline).padding(20)
            }
        }
        else { content }
    }
}

/// Confirmation and the save picker for one surface's group actions.
struct GroupActionPresentation: ViewModifier {
    let model: AppModel
    let surface: GroupSurface

    private var confirming: GroupAction? {
        model.groups.showing(surface).flatMap { $0.phase == .confirming ? $0 : nil }
    }

    func body(content: Content) -> some View {
        let groups = model.groups
        // Buttons change the phase themselves; the binding never cancels a confirmation it did not see.
        let presented = Binding(get: { confirming != nil }, set: { _ in })
        let document = Binding(get: { groups.showing(surface) != nil ? groups.document : nil },
                               set: { if $0 == nil { Task { groups.finishSave(saved: false) } } }) // After the picker's own answer, as in ArchiveExport.
        return content
            .alert(confirming?.mode == .delete ? "Delete group files?" : "Remove group favorites?",
                   isPresented: presented, presenting: confirming) { action in
                Button(action.mode == .delete ? "Delete files" : "Remove favorites", role: .destructive) { groups.confirm(model: model) }
                Button("Cancel", role: .cancel) { groups.dismiss() }
            } message: { action in
                Text(action.mode == .delete
                     ? "This removes \(action.scope) in this group from all devices. Copies, downloads and backups outside Ferry will remain."
                     : "This removes \(action.scope) from favorites for all devices. The \(action.targets.count == 1 ? "file" : "files") will stay in the timeline.")
            }
            .sheet(item: document) { file in
                DocumentSavePicker(file: file) { saved in groups.finishSave(saved: saved) }.playbackBar(model.playback)
            }
    }
}

/// Progress and the per-file result of the last group action, kept until dismissed.
struct GroupFeedback: View {
    let model: AppModel
    let surface: GroupSurface

    var body: some View {
        if let action = model.groups.showing(surface), action.phase != .confirming {
            VStack(alignment: .leading, spacing: 6) {
                Text(action.busy ? running(action) : action.message ?? "")
                if !action.failures.isEmpty {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 2) {
                            ForEach(action.targets.filter { action.failures[$0.id] != nil }, id: \.id) { target in
                                Text(verbatim: "\(target.name): \(action.failures[target.id] ?? "")").foregroundStyle(FerryTheme.errorText)
                            }
                        }.frame(maxWidth: .infinity, alignment: .leading)
                    }.frame(maxHeight: 120)
                }
                if !action.busy {
                    HStack {
                        Spacer()
                        if !action.failures.isEmpty && action.mode != .save {
                            Button(action.mode == .delete ? "Retry failed deletions" : "Retry failed favorites") { model.groups.retry(model: model) }
                        }
                        Button("Dismiss") { model.groups.dismiss() }
                    }.buttonStyle(.borderless)
                }
            }
            .font(.footnote).padding(12).frame(maxWidth: .infinity, alignment: .leading)
            .glassEffect(.regular, in: .rect(cornerRadius: 16))
            .accessibilityElement(children: .contain)
        }
    }

    private func running(_ action: GroupAction) -> String {
        switch action.mode {
        case .delete: "Deleting \(action.scope)… Keep this view open."
        case .save: action.message ?? "Saving group ZIP…"
        case .favorite, .unfavorite: "Updating favorites for \(action.scope)… Keep this view open."
        }
    }
}

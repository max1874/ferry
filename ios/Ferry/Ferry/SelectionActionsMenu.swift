import SwiftUI
import UIKit

/// One compact, named menu fits an iPhone toolbar at large text sizes.
struct SelectionActionsMenu: View {
    let model: AppModel
    private var prefs = LocalPreferences()
    @State private var review: SelectionActionReview?
    @State private var copied = false

    init(model: AppModel) {
        self.model = model
    }

    private var selected: [MessagePayload] {
        model.selectedMessages
    }
    private var valid: Bool {
        !selected.isEmpty && selected.count == model.recallSelection?.ids.count
            && model.recallSelection?.isBusy == false && model.isActive && !model.localLock.locked
    }

    var body: some View {
        let messages = selected
        let allFavorites = !messages.isEmpty && messages.allSatisfy { model.isFavorite($0.id) }
        Menu {
            Button(copied ? "Copied" : "Copy", systemImage: "square.on.square") {
                guard valid, let text = MessageSelection.text(selected) else { return }
                UIPasteboard.general.string = text
                copied = true
            }
            .disabled(!MessageSelection.allText(messages))
            .accessibilityIdentifier("copy-selected")
            if !model.plainFeed, model.timelines.contains(where: { $0.id != model.timeline.id }) {
                Button("Forward", systemImage: "arrowshape.turn.up.right") { present(.forward) }
                    .disabled(!messages.allSatisfy({ model.canForward($0) }))
                    .accessibilityIdentifier("forward-selected")
            }
            if prefs.favorites && model.supportsFavorites {
                Button(allFavorites ? "Remove from favorites" : "Add to favorites",
                       systemImage: allFavorites ? "star.slash" : "star") {
                    present(allFavorites ? .unfavorite : .favorite)
                }.accessibilityIdentifier("favorite-selected")
            }
            if prefs.tags && model.tags.supported != false && !model.plainFeed {
                Button("Tags", systemImage: "tag") { present(.tags) }
                    .accessibilityIdentifier("tag-selected")
            }
        } label: {
            Label("Selected message actions", systemImage: copied ? "checkmark" : "ellipsis.circle")
                .labelStyle(.iconOnly)
        }
        .disabled(!valid)
        .accessibilityLabel(copied ? "Copied \(messages.count) messages. Selected message actions" : "Actions for \(messages.count) selected messages")
        .accessibilityIdentifier("selection-actions")
        .onChange(of: model.recallSelection?.ids) { copied = false }
        .sheet(item: $review) { action in
            switch action.kind {
            case .forward:
                MessageForwardView(model: model, messages: action.messages,
                                   isSourceCurrent: { model.selectionIsCurrent(action.selection) },
                                   permitsSource: { model.selectionContains($0, selection: action.selection) }) { id in
                    guard action.session == model.sessionID, model.selectionIsCurrent(action.selection),
                          model.recallSelection?.ids.contains(id) == true else { return }
                    model.toggleRecallSelection(id)
                }
            case .favorite, .unfavorite:
                SelectionFavoritesView(model: model, messages: action.messages, removing: action.kind == .unfavorite, selection: action.selection)
            case .tags:
                SelectionTagsView(model: model, messages: action.messages, selection: action.selection)
            }
        }
        .onChange(of: model.recallSelection?.id) { review = nil }
    }

    private func present(_ kind: SelectionActionReview.Kind) {
        model.reconcileRecallSelection()
        guard valid, let selection = model.recallSelection else { return }
        copied = false
        review = SelectionActionReview(kind: kind, messages: selected, session: model.sessionID, selection: selection.id)
    }
}

private struct SelectionActionReview: Identifiable {
    enum Kind { case forward, favorite, unfavorite, tags }
    let id = UUID()
    let kind: Kind
    let messages: [MessagePayload]
    let session: UUID
    let selection: UUID
}

/// A receipt summary remains separate from the live selection, so other actions keep their scope.
struct MessageSelectionFeedback: View {
    let batch: MessageSelectionBatch

    var body: some View {
        if batch.attempted {
            Section {
                Text(verbatim: batch.summary).accessibilityAddTraits(.updatesFrequently)
                if batch.stopping { Text("Stopping after the current request.") }
                ForEach(batch.messages) { message in
                    if let result = batch.results[message.id] {
                        switch result {
                        case .confirmed: EmptyView()
                        case .failed(let detail): failure(message, detail: detail, unknown: false)
                        case .unknown(let detail): failure(message, detail: detail, unknown: true)
                        case .unconfirmed(let detail):
                            failure(message, detail: detail, unknown: true, retryable: true)
                        }
                    }
                }
            }
        }
    }

    private func failure(_ message: MessagePayload, detail: String, unknown: Bool, retryable: Bool = false) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(verbatim: String((message.text ?? message.file?.name ?? "Message").prefix(100))).lineLimit(3)
            Text(retryable ? "Update not confirmed; it may already be applied. Retry checks its current state."
                 : unknown ? "Outcome unknown. Review before starting a new action." : "Not completed.")
                .font(.footnote).foregroundStyle(FerryTheme.errorText)
            Text(verbatim: detail).font(.footnote).foregroundStyle(FerryTheme.secondaryText)
        }
    }
}

private struct SelectionFavoritesView: View {
    let model: AppModel
    let removing: Bool
    let session: UUID
    let selection: UUID
    let removals: [String: FavoriteRemoval]
    @State private var batch: MessageSelectionBatch
    @State private var operation: Task<Void, Never>?
    @State private var confirming = false
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase

    init(model: AppModel, messages: [MessagePayload], removing: Bool, selection: UUID) {
        self.model = model; self.removing = removing; session = model.sessionID; self.selection = selection
        removals = Dictionary(uniqueKeysWithValues: messages.compactMap { message in
            model.favoriteRemoval(for: message).map { (message.id, $0) }
        })
        _batch = State(initialValue: MessageSelectionBatch(messages))
    }

    private var current: Bool { session == model.sessionID && model.selectionIsCurrent(selection) }
    private var title: String { removing ? "Remove from favorites" : "Add to favorites" }

    var body: some View {
        NavigationStack {
            FerryForm {
                Section {
                    Text("\(batch.messages.count) selected messages")
                    Text(removing ? "The stars are removed for all devices. The messages stay in the timeline."
                         : "Selected messages are added to shared Favorites. Existing stars stay as they are.")
                }
                MessageSelectionFeedback(batch: batch)
                if operation != nil { ProgressView("Updating favorites…") }
                if batch.unconfirmed > 0 {
                    Text("Retry keeps the same Add or Remove choice, skips confirmed updates and checks whether each remaining star already has that state.")
                        .font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                }
            }
            .navigationTitle(title).navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(batch.attempted ? "Done" : "Cancel") { dismiss() }.disabled(operation != nil)
                }
                ToolbarItem(placement: .confirmationAction) {
                    if operation != nil {
                        Button(batch.stopping ? "Stopping…" : "Stop") { batch.stop() }.disabled(batch.stopping)
                    } else {
                        Button(batch.attempted ? "Retry remaining" : "Apply") {
                            if removing { confirming = true } else { submit() }
                        }.disabled(!current || batch.remaining.isEmpty || !model.isActive || model.localLock.locked)
                    }
                }
            }
            .confirmationDialog("Remove \(batch.remaining.count) selected messages from favorites?",
                                isPresented: $confirming, titleVisibility: .visible) {
                Button("Remove favorites", role: .destructive) { submit() }
                Button("Cancel", role: .cancel) { }
            } message: {
                Text("The stars will be removed for all devices. The messages stay in the timeline.")
            }
        }
        .interactiveDismissDisabled(operation != nil)
        .onDisappear { operation?.cancel() }
        .onChange(of: model.sessionID) { dismiss() }
        .onChange(of: model.localLock.locked) { _, locked in if locked { dismiss() } }
        .onChange(of: scenePhase) { _, phase in if phase == .background { batch.stop(); confirming = false } }
    }

    private func submit() {
        guard operation == nil, current, model.isActive, !model.localLock.locked else { return }
        let value = !removing
        operation = Task {
            defer { operation = nil }
            await batch.run(isCurrent: { current }) { members in
                let message = members[0], id = members[0].id
                guard model.isActive, !model.localLock.locked, model.featureEnabled("ferry.display.favorites"),
                      model.supportsFavorites, !model.isRecalled(id), !model.retracting.contains(id),
                      !model.starring.contains(id), model.selectionContains(message, selection: selection) else {
                    return [id: .failed("The selection or feature changed. Close and review it again.")]
                }
                if model.isFavorite(id) == value { return [id: .confirmed] }
                if removing {
                    guard let decision = removals[id],
                          decision.applies(star: model.favorites[id], listed: model.selectionContains(message, selection: selection),
                                           session: model.sessionID) else {
                        return [id: .failed("This favorite changed. Close and review its new star before removing it.")]
                    }
                }
                do {
                    try await model.setFavorite(id, value: value, isCurrent: { model.selectionContains(message, selection: selection) })
                    return [id: .confirmed]
                } catch {
                    return [id: MessageSelectionBatch.favoriteFailure(error)]
                }
            }
        }
    }
}

private struct SelectionTagsView: View {
    let model: AppModel
    let messages: [MessagePayload]
    let session: UUID
    let selection: UUID
    @State private var batch: MessageSelectionBatch?
    @State private var chosenTag: TagInfo?
    @State private var adding = true
    @State private var operation: Task<Void, Never>?
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase

    init(model: AppModel, messages: [MessagePayload], selection: UUID) {
        self.model = model; self.messages = messages; session = model.sessionID; self.selection = selection
    }

    private var current: Bool { session == model.sessionID && model.selectionIsCurrent(selection) }
    private var available: [TagInfo] { model.tags.available(in: model.timeline.id) }
    private var selectable: [MessagePayload] { messages.filter { model.selectionContains($0, selection: selection) } }
    private var canChoose: Bool {
        current && !selectable.isEmpty && operation == nil && model.isActive && !model.localLock.locked
            && model.featureEnabled("ferry.display.tags") && (batch?.unknown ?? 0) == 0
    }

    var body: some View {
        NavigationStack {
            FerryForm {
                Section {
                    Text("\(messages.count) selected messages")
                    Text("Apply and Remove change only the chosen tag. All other tags stay as they are.")
                        .font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                }
                Section("Tags") {
                    if model.tags.loading { ProgressView("Loading tags…") }
                    if let issue = model.tags.error {
                        Text(issue).foregroundStyle(FerryTheme.errorText)
                        Button("Retry loading tags") { model.tags.loadCatalog(model: model) }.disabled(model.tags.loading)
                    }
                    if available.isEmpty && !model.tags.loading { Text("No tags for this timeline.") }
                    ForEach(available) { tag in tagRow(tag) }
                }
                if let batch {
                    MessageSelectionFeedback(batch: batch)
                    if operation != nil { ProgressView(adding ? "Applying tag…" : "Removing tag…") }
                    if batch.attempted && !batch.remaining.isEmpty && operation == nil {
                        Button("Retry remaining") { submit() }.disabled(!current || !model.isActive || model.localLock.locked)
                    }
                    if batch.unknown > 0 {
                        Text("Unknown updates are excluded from Retry. Close and review their tags before starting another change.")
                            .font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                    }
                }
            }
            .navigationTitle("Tags").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Done") { dismiss() }.disabled(operation != nil)
                }
                if operation != nil {
                    ToolbarItem(placement: .confirmationAction) {
                        Button(batch?.stopping == true ? "Stopping…" : "Stop") { batch?.stop() }
                            .disabled(batch?.stopping == true)
                    }
                }
            }
        }
        .interactiveDismissDisabled(operation != nil)
        .task { model.tags.loadCatalog(model: model) }
        .onDisappear { operation?.cancel() }
        .onChange(of: model.sessionID) { dismiss() }
        .onChange(of: model.localLock.locked) { _, locked in if locked { dismiss() } }
        .onChange(of: scenePhase) { _, phase in if phase == .background { batch?.stop() } }
    }

    private func tagRow(_ tag: TagInfo) -> some View {
        let mark = model.tags.mark(tag.id, members: selectable)
        return Menu {
            Button("Apply to all selected", systemImage: "plus") { choose(tag, add: true) }
                .disabled(mark == .all)
            Button("Remove from all selected", systemImage: "minus") { choose(tag, add: false) }
                .disabled(mark == .absent)
        } label: {
            HStack {
                TagDot(color: tag.color, size: 14)
                VStack(alignment: .leading, spacing: 3) {
                    Text(verbatim: tag.name)
                    Text(mark == .all ? "On all selected messages" : mark == .partial ? "On some selected messages" : "Not assigned")
                        .font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                }
                Spacer(minLength: 8)
                Image(systemName: mark == .all ? "checkmark.circle" : mark == .partial ? "minus.circle" : "circle")
                    .accessibilityHidden(true)
            }
            .frame(minHeight: 44).contentShape(.rect)
        }
        .disabled(!canChoose)
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("selected-tag-" + tag.id)
    }

    private func choose(_ tag: TagInfo, add: Bool) {
        guard canChoose else { return }
        chosenTag = tag; adding = add
        let affected = selectable.filter { model.tags.ids(of: $0).contains(tag.id) != add }
        batch = MessageSelectionBatch(affected)
        submit()
    }

    private func submit() {
        guard operation == nil, current, let batch, let tag = chosenTag,
              model.isActive, !model.localLock.locked else { return }
        let add = adding
        operation = Task {
            defer { operation = nil }
            await batch.run(chunkSize: TagJSON.maxMessages, isCurrent: { current }) { members in
                let ids = members.map(\.id)
                let refusal = MessageSelectionResult.failed("The selection or tag changed. Close and review it again.")
                guard model.isActive, !model.localLock.locked, model.featureEnabled("ferry.display.tags"),
                      available.contains(where: { $0.id == tag.id }), members.allSatisfy({
                          !model.isRecalled($0.id) && !model.retracting.contains($0.id) && !model.tags.pending.contains($0.id)
                              && model.selectionContains($0, selection: selection)
                      }) else { return Dictionary(uniqueKeysWithValues: ids.map { ($0, refusal) }) }
                do {
                    let changes = try await model.settingsRequest { client, endpoint, token in
                        guard current, members.allSatisfy({ model.selectionContains($0, selection: selection) }) else {
                            throw TransferIssue("The selection changed. Close and review it again.")
                        }
                        return try await client.setMessageTags(endpoint: endpoint, token: token, ids: ids,
                                                               add: add ? [tag.id] : [], remove: add ? [] : [tag.id])
                    }
                    guard current else { return [:] }
                    model.tags.apply(changes, model: model)
                    return Dictionary(uniqueKeysWithValues: changes.map { change in
                        let result: MessageSelectionResult = change.tags.contains(tag.id) == add
                            ? .confirmed : .unknown("The tag update was not confirmed.")
                        return (change.id, result)
                    })
                } catch {
                    let result = MessageSelectionBatch.writeFailure(error)
                    return Dictionary(uniqueKeysWithValues: ids.map { ($0, result) })
                }
            }
        }
    }
}

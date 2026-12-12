import SwiftUI

nonisolated enum MessageForwardOutcome: Sendable {
    case shared
    case agent(AIReceipt)
    case uncertain(String, agentRequest: String?)
}

/// Only server-owned source references are sent; an acknowledged copy must have its own identity.
nonisolated enum MessageForwardCopy {
    static func validSource(_ message: MessagePayload) -> Bool {
        guard TimelineJSON.hex(message.id), message.sequence > 0, message.editSequence >= 0 else { return false }
        switch message.kind {
        case .text:
            guard let text = message.text else { return false }
            return !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && text.utf8.count <= 65_536
        case .file:
            guard let file = message.file else { return false }
            return file.size >= 0 && !file.name.isEmpty && !file.mediaType.isEmpty
        }
    }

    static func body(sourceTimeline: String, original: MessagePayload) throws -> Data {
        guard ServerEndpoint.validTimelineID(sourceTimeline), validSource(original) else {
            throw FerryClient.ClientError.invalidResponse
        }
        return try JSONSerialization.data(withJSONObject: [
            "source_timeline_id": sourceTimeline,
            "source_message_id": original.id,
            "source_edit_sequence": original.kind == .text ? original.editSequence : 0
        ] as [String: Any])
    }

    static func matchesSource(_ live: MessagePayload, original: MessagePayload) -> Bool {
        guard live.id == original.id, live.sequence == original.sequence, live.kind == original.kind else { return false }
        switch original.kind {
        case .text: return live.text == original.text && live.editSequence == original.editSequence
        case .file: return live.file != nil && live.file == original.file
        }
    }

    static func matchesReceipt(_ receipt: MessagePayload, original: MessagePayload) -> Bool {
        guard receipt.id != original.id, TimelineJSON.hex(receipt.id), receipt.sequence > 0,
              receipt.kind == original.kind else { return false }
        switch original.kind {
        case .text: return receipt.text == original.text
        case .file:
            guard let file = original.file, let copied = receipt.file else { return false }
            return copied.name == file.name && copied.mediaType == file.mediaType && copied.size == file.size
                && copied.downloadURL == "/api/v1/files/" + receipt.id && copied.downloadURL != file.downloadURL
        }
    }
}

/// Copies go directly to one chosen timeline, in source order, without using either composer.
struct MessageForwardView: View {
    let model: AppModel
    let messages: [MessagePayload]
    let session: UUID
    let source: String
    let onForwarded: @MainActor (String) -> Void
    let isSourceCurrent: @MainActor () -> Bool
    let permitsSource: @MainActor (MessagePayload) -> Bool
    @State private var batch: MessageSelectionBatch
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @State private var destinationID = ""
    @State private var agentStatus: LocalAIStatus?
    @State private var checkingStatus = false
    @State private var statusTicket = UUID()
    @State private var reloadID = 0
    @State private var statusIssue: String?
    @State private var loadingDestinations = false
    @State private var issue: String?
    @State private var outcomes: [String: MessageForwardOutcome] = [:]
    @State private var submittedTarget: TimelineInfo?
    @State private var operation: Task<Void, Never>?

    init(model: AppModel, message: MessagePayload, context: MessageActionContext? = nil) {
        self.init(model: model, messages: [message],
                  isSourceCurrent: { context?.isCurrent(in: model) ?? true },
                  permitsSource: { context?.contains($0, in: model) ?? model.isCurrentHit($0) })
    }

    init(model: AppModel, messages: [MessagePayload],
         isSourceCurrent: @escaping @MainActor () -> Bool = { true },
         permitsSource: (@MainActor (MessagePayload) -> Bool)? = nil,
         onForwarded: @escaping @MainActor (String) -> Void = { _ in }) {
        self.model = model
        self.messages = MessageSelection.ordered(messages, ids: Set(messages.map(\.id)))
        session = model.sessionID; source = model.timeline.id
        self.onForwarded = onForwarded
        self.isSourceCurrent = isSourceCurrent
        self.permitsSource = permitsSource ?? { model.isCurrentHit($0) }
        _batch = State(initialValue: MessageSelectionBatch(messages))
    }

    private var destinations: [TimelineInfo] {
        model.timelines.filter { $0.id != source && (!$0.protected || messages.allSatisfy { $0.kind == .text }) }
    }
    private var destination: TimelineInfo? { destinations.first { $0.id == destinationID } }
    private var resultDestination: TimelineInfo? { submittedTarget ?? destination }
    private var current: Bool {
        session == model.sessionID && isSourceCurrent() && batch.remaining.allSatisfy(permitsSource)
    }
    private var canSubmit: Bool {
        guard current, operation == nil, batch.unknown == 0, !batch.remaining.isEmpty, !loadingDestinations,
              model.isActive, !model.localLock.locked, let destination else { return false }
        if !destination.protected { return true }
        return !checkingStatus && agentStatus?.enabled == true && agentStatus?.canOperate == true &&
            agentStatus?.online == true && agentStatus?.timelineID == destination.id
    }

    var body: some View {
        NavigationStack {
            FerryForm {
                destinationSection
                if !current { Text("A remaining message changed or was deleted. Close and review it again.").foregroundStyle(FerryTheme.errorText) }
                if let issue { Text(issue).foregroundStyle(FerryTheme.errorText) }
                MessageSelectionFeedback(batch: batch)
                outcomeSection
                if operation != nil { ProgressView("Working…") }
            }
            .navigationTitle(messages.count == 1 ? "Forward message" : "Forward messages")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(batch.attempted ? "Done" : "Cancel") { dismiss() }.disabled(operation != nil)
                }
                ToolbarItem(placement: .confirmationAction) {
                    if operation != nil && batch.busy {
                        Button(batch.stopping ? "Stopping…" : "Stop") { batch.stop() }.disabled(batch.stopping)
                    } else {
                        Button(batch.attempted ? "Forward remaining" : "Forward") { submit() }
                            .disabled(!canSubmit).accessibilityIdentifier("confirm-forward-message")
                    }
                }
            }
        }
        .interactiveDismissDisabled(operation != nil)
        .task(id: reloadID) { await refreshDestinations() }
        .task(id: destinationID) { await refreshAgentStatus() }
        .onDisappear { operation?.cancel(); operation = nil }
        .onChange(of: model.sessionID) { dismiss() }
        .onChange(of: model.localLock.locked) { _, locked in if locked { dismiss() } }
        // The foreground request reports cancellation as an unknown result if it was dispatched.
        // Keep that receipt on return; no pending message is resumed automatically.
        .onChange(of: scenePhase) { _, phase in if phase == .background { batch.stop() } }
    }

    private var destinationSection: some View {
        Section {
            Picker("Destination", selection: $destinationID) {
                Text("Choose a timeline").tag("")
                ForEach(destinations) { target in
                    Text(verbatim: target.name + (target.protected ? " · Agent" : "")).tag(target.id)
                }
            }.disabled(operation != nil || submittedTarget != nil)
            if loadingDestinations { ProgressView("Loading timelines…") }
            if destinations.isEmpty && !loadingDestinations {
                Text("No other timelines are active.").foregroundStyle(FerryTheme.secondaryText)
            }
            Button("Refresh timelines") { reloadID &+= 1 }
                .disabled(loadingDestinations || operation != nil)
            if let destination, destination.protected {
                Text(messages.count == 1
                     ? "Forward sends this text to the AI connector as a new prompt."
                     : "Forward sends each selected message to the AI connector as a separate new prompt, in order.")
                    .font(.footnote)
                if checkingStatus { ProgressView("Checking connector…") }
                else if let statusIssue { Text(statusIssue).foregroundStyle(FerryTheme.errorText) }
                else if let agentStatus {
                    Text(agentStatus.enabled && agentStatus.canOperate && agentStatus.online
                         ? "Connector online"
                         : !agentStatus.enabled ? "AI compatibility is off."
                         : !agentStatus.canOperate ? "This device cannot submit turns."
                         : "The connector is offline.")
                        .font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                }
            }
        }
    }

    @ViewBuilder private var outcomeSection: some View {
        ForEach(messages) { message in
            if let outcome = outcomes[message.id] {
                Section {
                    if messages.count > 1 {
                        Text(verbatim: String((message.text ?? message.file?.name ?? "Message").prefix(100))).lineLimit(3).font(.footnote)
                    }
                    switch outcome {
                    case .shared:
                        Label("Forwarded to \(resultDestination?.name ?? "the chosen timeline").", systemImage: "checkmark.circle")
                    case .agent(let receipt):
                        Label("Forwarded to the Agent.", systemImage: "checkmark.circle")
                        Text(verbatim: AgentReceiptView.stateLabel(receipt.state)).font(.footnote)
                        if receipt.state == "queued" || receipt.state == "claimed" {
                            Button("Check receipt") { checkReceipt(receipt.id, message: message) }.disabled(operation != nil)
                        }
                    case .uncertain(let detail, let request):
                        Text("Forward outcome unknown. The message may already have arrived. Remaining messages are paused. Check the receipt or close and review the destination before starting another forward.")
                            .foregroundStyle(FerryTheme.errorText)
                        Text(verbatim: detail).font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                        if let request {
                            Button("Check receipt") { checkReceipt(request, message: message) }.disabled(operation != nil)
                        }
                    }
                }
            }
        }
    }

    private func refreshDestinations() async {
        guard !loadingDestinations, operation == nil, session == model.sessionID else { return }
        loadingDestinations = true; issue = nil
        defer { loadingDestinations = false }
        do {
            try await model.refreshForwardingDestinations()
            guard !Task.isCancelled, session == model.sessionID else { return }
            if !destinationID.isEmpty && destination == nil { destinationID = "" }
            await refreshAgentStatus()
        } catch {
            if !Task.isCancelled, session == model.sessionID { issue = error.localizedDescription }
        }
    }

    private func refreshAgentStatus() async {
        let ticket = UUID()
        statusTicket = ticket
        agentStatus = nil; statusIssue = nil
        guard let target = destination, target.protected, operation == nil, session == model.sessionID else {
            checkingStatus = false; return
        }
        let id = target.id
        checkingStatus = true
        defer { if destinationID == id, statusTicket == ticket { checkingStatus = false } }
        do {
            let status = try await model.forwardingAgentStatus(to: id)
            guard !Task.isCancelled, session == model.sessionID, destinationID == id, statusTicket == ticket else { return }
            agentStatus = status
        } catch {
            if !Task.isCancelled, session == model.sessionID, destinationID == id, statusTicket == ticket { statusIssue = error.localizedDescription }
        }
    }

    private func submit() {
        guard canSubmit, let target = destination else { return }
        let binding = agentStatus?.revision
        submittedTarget = target
        issue = nil
        operation = Task {
            defer {
                operation = nil
                // Nothing reached the destination: the user may pick another one.
                if batch.confirmed == 0 && batch.unknown == 0 { submittedTarget = nil }
            }
            await batch.run(isCurrent: { session == model.sessionID && isSourceCurrent() }) { members in
                let message = members[0]
                guard model.isActive, !model.localLock.locked, permitsSource(message) else {
                    return [message.id: .failed("The source view or message changed. Close and review it again.")]
                }
                let requestID = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
                do {
                    let result = try await model.forwardMessage(message, to: target, requestID: requestID, expectedBinding: binding,
                                                                isCurrent: { isSourceCurrent() && permitsSource(message) })
                    guard session == model.sessionID else { return [:] }
                    outcomes[message.id] = result
                    switch result {
                    case .shared, .agent:
                        onForwarded(message.id)
                        return [message.id: .confirmed]
                    case .uncertain(let detail, _):
                        return [message.id: .unknown(detail)]
                    }
                } catch {
                    // forwardMessage distinguishes dispatched, ambiguous writes from definite refusals.
                    return [message.id: .failed(AppModel.readable(error))]
                }
            }
        }
    }

    private func checkReceipt(_ id: String, message: MessagePayload) {
        guard operation == nil, session == model.sessionID, let target = resultDestination, target.protected else { return }
        issue = nil
        operation = Task {
            defer { operation = nil }
            do {
                let receipt = try await model.forwardingReceipt(id, timeline: target.id)
                guard !Task.isCancelled, session == model.sessionID else { return }
                outcomes[message.id] = .agent(receipt)
                if batch.results[message.id] != .confirmed {
                    batch.confirm(message.id)
                    onForwarded(message.id)
                }
            } catch {
                if !Task.isCancelled, session == model.sessionID {
                    issue = "Receipt not confirmed: \(error.localizedDescription) Nothing was resent."
                }
            }
        }
    }
}

extension FerryClient {
    func forwardMessage(endpoint: ServerEndpoint, token: String, sourceTimeline: String, original: MessagePayload) async throws -> MessagePayload {
        guard endpoint.timeline != sourceTimeline else { throw ClientError.invalidResponse }
        var request = SmallJSON.request(endpoint.route(path: "/api/v1/messages/forward"), method: "POST", token: token,
                                        body: try MessageForwardCopy.body(sourceTimeline: sourceTimeline, original: original))
        if original.kind == .file { request.timeoutInterval = 75 } // Same foreground budget as an original upload.
        let data = try await SmallJSON.exchange(request, session: session, expecting: 201, limit: 1 << 20)
        let receipt = try JSONDecoder().decode(MessagePayload.self, from: data)
        guard MessageForwardCopy.matchesReceipt(receipt, original: original) else { throw ClientError.invalidResponse }
        return receipt
    }

    func forwardText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        let request = SmallJSON.request(endpoint.route(path: "/api/v1/messages/text"), method: "POST", token: token,
                                        body: try MessageExpiry.textBody(text, expiresIn: nil))
        let data = try await SmallJSON.exchange(request, session: session, expecting: 201, limit: 1 << 20)
        let message = try JSONDecoder().decode(MessagePayload.self, from: data)
        guard message.kind == .text, message.text == text, message.sequence > 0, TimelineJSON.hex(message.id) else {
            throw ClientError.invalidResponse
        }
        return message
    }
}

extension FerryServicing {
    func forwardMessage(endpoint: ServerEndpoint, token: String, sourceTimeline: String, original: MessagePayload) async throws -> MessagePayload {
        throw TransferIssue("Update the Ferry server to forward files between timelines.")
    }

    func forwardText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        try await sendText(endpoint: endpoint, token: token, text: text, expiresIn: nil)
    }
}

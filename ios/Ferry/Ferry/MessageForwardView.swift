import SwiftUI

nonisolated enum MessageForwardOutcome: Sendable {
    case shared
    case agent(AIReceipt)
    case uncertain(String, agentRequest: String?)
}

/// A copy goes directly to the chosen timeline. Neither timeline's composer is used or replaced.
struct MessageForwardView: View {
    let model: AppModel
    @State private var message: MessagePayload
    @State private var session: UUID
    @State private var source: String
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
    @State private var outcome: MessageForwardOutcome?
    @State private var submittedTarget: TimelineInfo?
    @State private var operation: Task<Void, Never>?

    init(model: AppModel, message: MessagePayload) {
        self.model = model
        _message = State(initialValue: message)
        _session = State(initialValue: model.sessionID)
        _source = State(initialValue: model.timeline.id)
    }

    private var destinations: [TimelineInfo] { model.timelines.filter { $0.id != source } }
    private var destination: TimelineInfo? { destinations.first { $0.id == destinationID } }
    private var resultDestination: TimelineInfo? { submittedTarget ?? destination }
    private var current: Bool { session == model.sessionID && model.currentHistoryRow(message) != nil }
    private var canSubmit: Bool {
        guard current, operation == nil, outcome == nil, !loadingDestinations, let destination else { return false }
        if !destination.protected { return true }
        return !checkingStatus && agentStatus?.enabled == true && agentStatus?.canOperate == true &&
            agentStatus?.online == true && agentStatus?.timelineID == destination.id
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("Text to forward") {
                    Text(verbatim: message.text ?? "").textSelection(.enabled)
                }
                Section {
                    Picker("Destination", selection: $destinationID) {
                        Text("Choose a timeline").tag("")
                        ForEach(destinations) { target in
                            Text(verbatim: target.name + (target.protected ? " · Agent" : "")).tag(target.id)
                        }
                    }.disabled(operation != nil || outcome != nil)
                    if loadingDestinations { ProgressView("Loading timelines…") }
                    if destinations.isEmpty && !loadingDestinations {
                        Text("No other timelines are active.").foregroundStyle(.secondary)
                    }
                    Button("Refresh timelines") { reloadID &+= 1 }
                        .disabled(loadingDestinations || operation != nil || outcome != nil)
                    if let destination, destination.protected {
                        Text("Forward sends this text to the AI connector as a new prompt.")
                            .font(.footnote)
                        if checkingStatus { ProgressView("Checking connector…") }
                        else if let statusIssue { Text(statusIssue).foregroundStyle(.red) }
                        else if let agentStatus {
                            Text(agentStatus.enabled && agentStatus.canOperate && agentStatus.online
                                 ? "Connector online"
                                 : !agentStatus.enabled ? "AI compatibility is off."
                                 : !agentStatus.canOperate ? "This device cannot submit turns."
                                 : "The connector is offline.")
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                    }
                } footer: {
                    Text("A new copy is sent. The original and your unsent work stay in their timelines.")
                }
                if !current { Text("This message changed or was deleted. Close and review it again.").foregroundStyle(.red) }
                if let issue { Text(issue).foregroundStyle(.red) }
                outcomeSection
                if operation != nil { ProgressView("Working…") }
            }
            .navigationTitle("Forward text")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(outcome == nil ? "Cancel" : "Done") { dismiss() }.disabled(operation != nil)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Forward") { submit() }.disabled(!canSubmit).accessibilityIdentifier("confirm-forward-message")
                }
            }
        }
        .interactiveDismissDisabled(operation != nil)
        .task(id: reloadID) { await refreshDestinations() }
        .task(id: destinationID) { await refreshAgentStatus() }
        .onDisappear { operation?.cancel(); operation = nil }
        .onChange(of: model.sessionID) { dismiss() }
        .onChange(of: model.localLock.locked) { _, locked in if locked { dismiss() } }
        .onChange(of: scenePhase) { _, phase in if phase == .background { dismiss() } }
    }

    @ViewBuilder private var outcomeSection: some View {
        if let outcome {
            Section {
                switch outcome {
                case .shared:
                    Label("Forwarded to \(resultDestination?.name ?? "the chosen timeline").", systemImage: "checkmark.circle")
                case .agent(let receipt):
                    Label("Forwarded to the Agent.", systemImage: "checkmark.circle")
                    Text(verbatim: AgentReceiptView.stateLabel(receipt.state)).font(.footnote)
                    if receipt.state == "queued" || receipt.state == "claimed" {
                        Button("Check receipt") { checkReceipt(receipt.id) }.disabled(operation != nil)
                    }
                case .uncertain(let detail, let request):
                    Text("Forward outcome unknown. The text may already have arrived. Check the destination before forwarding again.")
                        .foregroundStyle(.red)
                    Text(verbatim: detail).font(.footnote).foregroundStyle(.secondary)
                    if let request { Button("Check receipt") { checkReceipt(request) }.disabled(operation != nil) }
                }
            }
        }
    }

    private func refreshDestinations() async {
        guard !loadingDestinations, operation == nil, outcome == nil, session == model.sessionID else { return }
        loadingDestinations = true; issue = nil
        defer { loadingDestinations = false }
        do {
            try await model.refreshForwardingDestinations()
            guard !Task.isCancelled, session == model.sessionID else { return }
            if !destinationID.isEmpty && destination == nil { destinationID = "" }
            // Refreshing also rechecks a selected connector even if the ID is unchanged.
            await refreshAgentStatus()
        } catch {
            if !Task.isCancelled, session == model.sessionID { issue = error.localizedDescription }
        }
    }

    private func refreshAgentStatus() async {
        let ticket = UUID()
        statusTicket = ticket
        agentStatus = nil; statusIssue = nil
        guard let target = destination, target.protected, outcome == nil, session == model.sessionID else {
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
        let requestID = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        let binding = agentStatus?.revision
        submittedTarget = target
        issue = nil
        operation = Task {
            defer { operation = nil }
            do {
                let result = try await model.forwardText(message, to: target, requestID: requestID, expectedBinding: binding)
                guard !Task.isCancelled, session == model.sessionID else { return }
                outcome = result
            } catch {
                if !Task.isCancelled, session == model.sessionID { issue = error.localizedDescription }
            }
        }
    }

    private func checkReceipt(_ id: String) {
        guard operation == nil, session == model.sessionID, let target = resultDestination, target.protected else { return }
        issue = nil
        operation = Task {
            defer { operation = nil }
            do {
                let receipt = try await model.forwardingReceipt(id, timeline: target.id)
                guard !Task.isCancelled, session == model.sessionID else { return }
                outcome = .agent(receipt)
            } catch {
                if !Task.isCancelled, session == model.sessionID {
                    issue = "Receipt not confirmed: \(error.localizedDescription) Nothing was resent."
                }
            }
        }
    }
}

extension FerryClient {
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
    func forwardText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        try await sendText(endpoint: endpoint, token: token, text: text, expiresIn: nil)
    }
}

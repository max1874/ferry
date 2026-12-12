import SwiftUI

/// Status, feedback, the latest receipt and the command tray above the composer in the managed timeline.
struct AgentBar: View {
    let model: AppModel
    @State private var abandoning = false

    var body: some View {
        let agent = model.agent, pending = agent.pending, status = model.agentStatus
        let media = agent.media != nil
        let receipt = agent.receipts.first { $0.id == agent.selected }
        let problems = agent.receipts.filter(\.problem)
        let matches = AgentCommands.matches(status, draft: model.draft)
        VStack(alignment: .leading, spacing: 6) {
            if let line = model.agentStatusLine {
                Text(verbatim: line).foregroundStyle(.secondary).accessibilityAddTraits(.updatesFrequently)
            }
            if let feedback = agent.feedback {
                Text(verbatim: feedback).accessibilityAddTraits(.updatesFrequently).accessibilityIdentifier("agent-feedback")
            }
            ScrollView(.horizontal) {
                HStack(spacing: 12) {
                    if status?.canOperate == true, !AgentCommands.catalogue(status).isEmpty {
                        Menu {
                            ForEach(matches, id: \.command) { entry in
                                Button { model.chooseCommand(entry) } label: {
                                    Text(verbatim: entry.command)
                                    if !entry.description.isEmpty { Text(verbatim: entry.description) }
                                }
                            }
                        } label: { Label("Commands", systemImage: "slash.circle") }
                        .disabled(matches.isEmpty || !model.agentReady || pending != nil)
                        .accessibilityHint("Choose a command to fill the draft. Only Send submits it.")
                        .accessibilityIdentifier("agent-commands")
                    }
                    if let receipt {
                        Button { _ = model.checkReceipt() } label: {
                            Text(verbatim: receipt.checking ? "Checking…" : "Turn \(receipt.number): \(receipt.label)")
                        }
                        .disabled(receipt.checking || pending != nil)
                        .accessibilityHint("Read this receipt again. Nothing is resent.")
                        .accessibilityIdentifier("agent-receipt")
                    }
                    if let pending, pending.unknown {
                        Button("Check receipt") { _ = model.checkAgentOutcome() }.disabled(pending.busy)
                            .accessibilityIdentifier("agent-check-receipt")
                    }
                    if (pending?.unknown == true || media) && pending?.busy != true {
                        Button(media ? "Discard file draft" : "Start a new turn") { abandoning = true }
                            .buttonStyle(.bordered).accessibilityIdentifier("agent-abandon")
                    }
                    if status == nil || status?.online == false {
                        Button("Refresh status") { model.refreshAgent() }
                    }
                }
                .buttonStyle(.borderless)
            }
            .scrollIndicators(.hidden)
            if let first = problems.first, first.id != receipt?.id {
                Text(verbatim: "Turn \(first.number): \(first.label)" + (problems.count > 1 ? " (+\(problems.count - 1) more)" : ""))
                    .foregroundStyle(FerryTheme.errorText)
            }
        }
        .font(.footnote)
        .frame(maxWidth: .infinity, alignment: .leading)
        .alert(Text(verbatim: media ? "Discard file draft?" : "Start a new draft?"), isPresented: $abandoning) {
            Button(media ? "Discard file draft" : "Start new draft", role: .destructive) { model.abandonAgentTurn() }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text(verbatim: (pending?.unknown == true ? "The previous turn may already have run. " : "") + (media
                ? "Discard this file set and its caption? Files already shared on Ferry will remain. Nothing will be resent."
                : "Leave it unresolved and start a new draft? Nothing will be resent."))
        }
    }
}

/// The chat's one-shot reply buttons for a live connector menu.
struct ReplyMenu {
    let rows: [[ReplyChoice]]
    /// Only when the connector is ready, nothing is pending, no files are queued and the draft is empty.
    let enabled: Bool
    let choose: (ReplyChoice) -> Void
}

/// A connector reply's one-shot choices. Using one consumes the whole menu.
struct ReplyKeyboard: View {
    let menu: ReplyMenu

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            ForEach(menu.rows.indices, id: \.self) { index in
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 6) { buttons(menu.rows[index]) }
                    VStack(alignment: .leading, spacing: 4) { buttons(menu.rows[index]) }
                }
            }
        }
        .buttonStyle(.bordered)
        .disabled(!menu.enabled)
        .padding(.top, 6)
        .accessibilityElement(children: .contain)
        .accessibilityLabel("Reply options")
    }

    private func buttons(_ line: [ReplyChoice]) -> some View {
        ForEach(line, id: \.callbackData) { choice in
            Button { menu.choose(choice) } label: { Text(verbatim: choice.text) }
        }
    }
}

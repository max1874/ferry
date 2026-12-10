import SwiftUI

/// One block of a connector's live progress: reasoning, answer prose or a tool call.
nonisolated enum AgentBlock: Equatable, Sendable {
    nonisolated enum ToolStatus: String, Sendable { case running, done, error }
    case thinking(String)
    case text(String)
    case tool(name: String, input: String, output: String?, status: ToolStatus)

    var isTool: Bool { if case .tool = self { return true }; return false }
    var isThinking: Bool { if case .thinking = self { return true }; return false }
    var isText: Bool { if case .text = self { return true }; return false }
}

/// One turn of the managed timeline as the server reports it, in display order. Never a message or receipt.
nonisolated struct AgentProgressTurn: Equatable, Sendable {
    /// The turn's source message (the prompt or recorded choice), not a job ID.
    let source: String
    let working: Bool
    /// The published reply; only when completed.
    let messageID: String?
    let sequence: Int64
    let blocks: [AgentBlock]
}

/// `GET /api/v1/timelines/{id}/ai/progress`. Validated as strictly as the Web: anything else is an invalid response.
nonisolated struct AgentProgressView: Equatable, Sendable {
    let epoch: String
    let revision: Int64
    let turns: [AgentProgressTurn]

    static func decode(_ data: Data) throws -> Self {
        let bad = FerryClient.ClientError.invalidResponse
        guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let epoch = object["epoch"] as? String, TimelineJSON.hex(epoch),
              let revision = integer(object["revision"]), revision >= 0,
              let turns = object["turns"] as? [[String: Any]], turns.count <= 64 else { throw bad }
        return Self(epoch: epoch, revision: revision, turns: try turns.map { turn in
            guard let source = turn["source"] as? String, TimelineJSON.hex(source), let sequence = integer(turn["sequence"]),
                  let blocks = turn["blocks"] as? [[String: Any]], blocks.count <= 64, let state = turn["state"] as? String else { throw bad }
            let reply = turn["message_id"] as? String
            switch state {
            case "working": guard turn["message_id"] == nil else { throw bad }
            case "completed": guard let reply, TimelineJSON.hex(reply) else { throw bad }
            default: throw bad
            }
            return AgentProgressTurn(source: source, working: state == "working", messageID: state == "completed" ? reply : nil,
                                     sequence: sequence, blocks: try blocks.map(block))
        })
    }

    private static func block(_ value: [String: Any]) throws -> AgentBlock {
        let bad = FerryClient.ClientError.invalidResponse
        switch value["type"] as? String {
        case "thinking": guard let text = value["text"] as? String else { throw bad }; return .thinking(text)
        case "text": guard let text = value["text"] as? String else { throw bad }; return .text(text)
        case "tool":
            guard let name = value["name"] as? String, !name.isEmpty, let input = value["input"] as? String,
                  let status = (value["status"] as? String).flatMap(AgentBlock.ToolStatus.init(rawValue:)) else { throw bad }
            let output: String?
            if let raw = value["output"] { guard let text = raw as? String else { throw bad }; output = text } else { output = nil }
            return .tool(name: name, input: input, output: output, status: status)
        default: throw bad
        }
    }

    /// A JSON integer (not a Boolean or a fraction) within the safe integer range.
    private static func integer(_ value: Any?) -> Int64? {
        guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID() else { return nil }
        let double = number.doubleValue
        guard double.rounded() == double, abs(double) <= 9_007_199_254_740_991 else { return nil }
        return number.int64Value
    }
}

/// The work that led to a reply, kept under it once the turn completes.
nonisolated struct AgentActivitySummary: Equatable, Sendable {
    let blocks: [AgentBlock]
    let label: String
}

nonisolated enum AgentActivity {
    /// At most this many completed turns keep their activity, as on Web.
    static let keep = 32

    /// The reply already shows the final text; keep the work before it. Nil when nothing remains.
    static func summary(_ blocks: [AgentBlock]) -> AgentActivitySummary? {
        let kept = blocks.last?.isText == true ? Array(blocks.dropLast()) : blocks
        guard !kept.isEmpty else { return nil }
        let tools = kept.filter(\.isTool).count
        let detail = tools > 0 ? "\(tools) \(tools == 1 ? "tool" : "tools")" : kept.contains(where: \.isThinking) ? "Thinking" : "Notes"
        return AgentActivitySummary(blocks: kept, label: "Activity · \(detail)")
    }

    /// A tool's one-line summary: whitespace collapsed, at most 240 characters.
    static func line(_ input: String) -> String {
        String(input.split(whereSeparator: \.isWhitespace).joined(separator: " ").prefix(240))
    }

    static func statusLabel(_ status: AgentBlock.ToolStatus) -> String {
        switch status { case .running: "Running"; case .done: "Done"; case .error: "Failed" }
    }
}

/// The live "Agent · Working…" bubble of a turn still running: its blocks, the last one open while it is live.
struct AgentWorkingBubble: View {
    let turn: AgentProgressTurn

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
                Text("Agent").font(.caption)
                ProgressView().controlSize(.mini)
                Text("Working…").font(.caption)
            }.foregroundStyle(FerryTheme.secondaryText)
            if !turn.blocks.isEmpty {
                AgentBlocks(blocks: turn.blocks, liveLast: true)
                    .messageBubble(mine: false)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .contain)
        .accessibilityLabel("Agent working")
    }
}

/// Positional, like the Web: a block keeps its row (and the user's open/closed choice) across snapshots.
struct AgentBlocks: View {
    let blocks: [AgentBlock]
    /// Open the last thinking block while it is the live end of a working turn, unless the user chose.
    let liveLast: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            ForEach(Array(blocks.enumerated()), id: \.offset) { index, block in
                AgentBlockRow(block: block, live: liveLast && index == blocks.count - 1)
            }
        }
    }
}

private struct AgentBlockRow: View {
    let block: AgentBlock
    let live: Bool
    /// nil until the user toggles; then their choice wins.
    @State private var chosen: Bool?

    private var expanded: Binding<Bool> {
        Binding(get: { chosen ?? (block.isThinking && live) }, set: { chosen = $0 })
    }

    var body: some View {
        switch block {
        case .text(let text):
            MessageMarkdownView(content: MessageMarkdown(text)).font(.callout).textSelection(.enabled)
        case .thinking(let text):
            DisclosureGroup(isExpanded: expanded) {
                Text(verbatim: text).font(.caption).foregroundStyle(FerryTheme.secondaryText).textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading)
            } label: { Text("Thinking").font(.caption.weight(.semibold)) }
        case .tool(let name, let input, let output, let status):
            DisclosureGroup(isExpanded: expanded) {
                VStack(alignment: .leading, spacing: 4) {
                    Text("Input").font(.caption2.weight(.semibold)).foregroundStyle(FerryTheme.secondaryText)
                    bounded(input)
                    if let output {
                        Text("Output").font(.caption2.weight(.semibold)).foregroundStyle(FerryTheme.secondaryText)
                        bounded(output)
                    }
                }
            } label: {
                HStack(spacing: 6) {
                    switch status {
                    case .running: ProgressView().controlSize(.mini)
                    case .done: Image(systemName: "checkmark").foregroundStyle(.green)
                    case .error: Image(systemName: "xmark").foregroundStyle(FerryTheme.errorText)
                    }
                    Text(verbatim: name).font(.caption.weight(.semibold)).lineLimit(1)
                    let line = AgentActivity.line(input)
                    if !line.isEmpty { Text(verbatim: line).font(.caption.monospaced()).foregroundStyle(FerryTheme.secondaryText).lineLimit(1) }
                }
                .accessibilityElement(children: .combine)
                .accessibilityValue(AgentActivity.statusLabel(status))
            }
        }
    }

    /// Long input or output scrolls inside a bounded box instead of growing the chat.
    private func bounded(_ text: String) -> some View {
        ScrollView {
            Text(verbatim: text).font(.caption.monospaced()).textSelection(.enabled)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .frame(maxHeight: 160).fixedSize(horizontal: false, vertical: true)
        .padding(6).background(FerryTheme.inset, in: .rect(cornerRadius: 8))
    }
}

/// Under a completed reply: the work that led to it, collapsed.
struct AgentActivityDisclosure: View {
    let summary: AgentActivitySummary
    @State private var open = false

    var body: some View {
        DisclosureGroup(isExpanded: $open) {
            AgentBlocks(blocks: summary.blocks, liveLast: false)
        } label: { Text(verbatim: summary.label).font(.caption.weight(.semibold)) }
        .padding(.horizontal, 12).padding(.vertical, 6)
        .background(FerryTheme.panel, in: .rect(cornerRadius: 14))
    }
}

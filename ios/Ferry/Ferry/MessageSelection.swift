import Foundation
import Observation

/// Selection follows the timeline, never the order in which checkboxes were tapped.
nonisolated enum MessageSelection {
    static func ordered(_ messages: [MessagePayload], ids: Set<String>) -> [MessagePayload] {
        var seen = Set<String>()
        return messages.filter { ids.contains($0.id) && seen.insert($0.id).inserted }
            .sorted { $0.sequence == $1.sequence ? $0.id < $1.id : $0.sequence < $1.sequence }
    }

    static func allText(_ messages: [MessagePayload]) -> Bool {
        !messages.isEmpty && messages.allSatisfy { $0.kind == .text && $0.text != nil }
    }

    static func text(_ messages: [MessagePayload]) -> String? {
        guard allText(messages) else { return nil }
        return messages.compactMap(\.text).joined(separator: "\n\n")
    }

    static func editable(_ messages: [MessagePayload]) -> MessagePayload? {
        messages.count == 1 && messages[0].kind == .text ? messages[0] : nil
    }
}

nonisolated enum MessageSelectionResult: Equatable, Sendable {
    case confirmed
    case failed(String)
    case unknown(String)
    /// An idempotent SET may be retried explicitly with its original direction.
    case unconfirmed(String)

    var retryable: Bool {
        switch self {
        case .failed, .unconfirmed: return true
        case .confirmed, .unknown: return false
        }
    }
}

/// An explicit retry keeps the original order and omits confirmed or unsafe ambiguous writes.
/// An idempotent favorite SET can remain unconfirmed and retry only its frozen direction.
/// Stop settles the request already sent, including an atomic tag chunk, before leaving the rest.
@MainActor @Observable
final class MessageSelectionBatch {
    let messages: [MessagePayload]
    private(set) var results: [String: MessageSelectionResult] = [:]
    private(set) var busy = false
    private(set) var stopping = false
    private(set) var attempted = false

    init(_ messages: [MessagePayload]) {
        self.messages = MessageSelection.ordered(messages, ids: Set(messages.map(\.id)))
    }

    var remaining: [MessagePayload] { messages.filter { results[$0.id]?.retryable ?? true } }
    var confirmed: Int { results.values.filter { $0 == .confirmed }.count }
    var unknown: Int { results.values.filter { if case .unknown = $0 { return true }; return false }.count }
    var failed: Int { results.values.filter { if case .failed = $0 { return true }; return false }.count }
    var unconfirmed: Int { results.values.filter { if case .unconfirmed = $0 { return true }; return false }.count }

    var summary: String {
        "\(confirmed) of \(messages.count) confirmed."
            + (unknown > 0 ? " \(unknown) outcome unknown; not retried." : "")
            + (unconfirmed > 0 ? " \(unconfirmed) updates not confirmed; they may already be applied." : "")
            + (remaining.isEmpty ? "" : " \(remaining.count) remaining.")
    }

    func stop() { if busy { stopping = true } }

    /// Reading an Agent receipt can resolve an unknown outcome without sending again.
    func confirm(_ id: String) {
        guard messages.contains(where: { $0.id == id }) else { return }
        results[id] = .confirmed
    }

    static func writeFailure(_ error: Error) -> MessageSelectionResult {
        if let api = error as? FerryAPIError, !api.code.isEmpty, (400..<500).contains(api.status), api.status != 408 {
            return .failed(AppModel.readable(error))
        }
        if error as? FerryClient.ClientError == .unauthorized {
            return .failed(AppModel.readable(error))
        }
        return .unknown(AppModel.readable(error))
    }

    static func favoriteFailure(_ error: Error) -> MessageSelectionResult {
        let result = writeFailure(error)
        if case .unknown(let detail) = result { return .unconfirmed(detail) }
        return result
    }

    func run(chunkSize: Int = 1, isCurrent: @MainActor () -> Bool,
             perform: @MainActor ([MessagePayload]) async -> [String: MessageSelectionResult]) async {
        guard !busy, chunkSize > 0, isCurrent(), !Task.isCancelled else { return }
        let pending = remaining
        guard !pending.isEmpty else { return }
        busy = true; stopping = false; attempted = true
        defer { busy = false; stopping = false }
        var index = 0
        while index < pending.count {
            guard !stopping, !Task.isCancelled, isCurrent() else { break }
            let end = min(index + chunkSize, pending.count)
            let members = Array(pending[index..<end])
            let replies = await perform(members)
            guard isCurrent() else { return }
            var incomplete = false
            for message in members {
                let result = replies[message.id] ?? .unknown("The server did not confirm this message.")
                results[message.id] = result
                if result != .confirmed { incomplete = true }
            }
            if incomplete { break }
            index = end
        }
    }
}

import Foundation

/// Exact literal URL tokens are permanent message state, never inferred from fetched metadata.
nonisolated enum DismissedPreviews {
    static func valid(_ tokens: [String]) -> Bool {
        tokens.count <= 128 && Set(tokens).count == tokens.count &&
            tokens.allSatisfy { !$0.isEmpty && $0.utf8.count <= 4096 }
    }

    static func adding(_ tokens: [String], to original: [String]) -> [String] {
        var seen = Set(original)
        return original + tokens.filter { seen.insert($0).inserted }
    }
}

extension FerryClient {
    func editText(endpoint: ServerEndpoint, token: String, original: MessagePayload, text: String,
                  dismissedPreviews: [String]) async throws -> MessagePayload {
        guard TimelineJSON.hex(original.id), original.kind == .text, DismissedPreviews.valid(dismissedPreviews) else {
            throw ClientError.invalidResponse
        }
        if dismissedPreviews.isEmpty {
            return try await editText(endpoint: endpoint, token: token, original: original, text: text)
        }
        let body: [String: Any] = ["text": text, "expected_edit_sequence": original.editSequence,
                                  "dismissed_previews": dismissedPreviews]
        let request = SmallJSON.request(endpoint.route(path: "/api/v1/messages/\(original.id)/text"), method: "PUT",
                                        token: token, body: try JSONSerialization.data(withJSONObject: body))
        let data = try await SmallJSON.exchange(request, session: session, expecting: 200, limit: 4 << 20)
        return try JSONDecoder().decode(MessagePayload.self, from: data)
    }
}

extension FerryServicing {
    func editText(endpoint: ServerEndpoint, token: String, original: MessagePayload, text: String,
                  dismissedPreviews: [String]) async throws -> MessagePayload {
        guard dismissedPreviews.allSatisfy(original.dismissedPreviews.contains) else {
            throw TransferIssue("This server does not support removing previews yet.")
        }
        return try await editText(endpoint: endpoint, token: token, original: original, text: text)
    }
}

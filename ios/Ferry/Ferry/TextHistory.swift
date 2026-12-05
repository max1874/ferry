import Foundation

/// A saved text version. Restoring one only fills the editor; Save still compares the current version.
nonisolated struct TextRevision: Decodable, Equatable, Identifiable, Sendable {
    let editSequence: Int64
    let text: String
    let editedAt: String?
    let editedBy: String
    let editedByDisplayName: String?
    var id: Int64 { editSequence }

    enum CodingKeys: String, CodingKey {
        case text
        case editSequence = "edit_sequence", editedAt = "edited_at"
        case editedBy = "edited_by", editedByDisplayName = "edited_by_display_name"
    }
}

nonisolated struct TextHistoryPage: Decodable, Sendable {
    static let limit = 50
    let messageID: String
    let currentEditSequence: Int64
    let revisions: [TextRevision]
    let hasMore: Bool
    let nextBefore: Int64

    enum CodingKeys: String, CodingKey {
        case revisions
        case messageID = "message_id", currentEditSequence = "current_edit_sequence"
        case hasMore = "has_more", nextBefore = "next_before"
    }

    func validate(message: String, before: Int64?) throws {
        guard messageID == message, currentEditSequence >= 0, revisions.count <= Self.limit,
              !revisions.isEmpty, nextBefore >= 0 else { throw FerryClient.ClientError.invalidResponse }
        var previous = before
        for revision in revisions {
            guard revision.editSequence >= 0, revision.editSequence <= currentEditSequence,
                  previous.map({ revision.editSequence < $0 }) ?? true,
                  !revision.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  revision.text.utf8.count <= 65_536 else { throw FerryClient.ClientError.invalidResponse }
            previous = revision.editSequence
        }
        if hasMore {
            guard let last = revisions.last, last.editSequence > 0, nextBefore == last.editSequence else {
                throw FerryClient.ClientError.invalidResponse
            }
        }
    }
}

extension FerryClient {
    func textHistory(endpoint: ServerEndpoint, token: String, message: String, before: Int64?) async throws -> TextHistoryPage {
        guard TimelineJSON.hex(message), before.map({ $0 > 0 }) ?? true else { throw ClientError.invalidResponse }
        var query: [URLQueryItem] = [.init(name: "limit", value: String(TextHistoryPage.limit))]
        if let before { query.append(.init(name: "before", value: String(before))) }
        let request = SmallJSON.request(endpoint.route(path: "/api/v1/messages/\(message)/text-history", queryItems: query),
                                        method: "GET", token: token)
        // Fifty maximum-size revisions plus JSON escaping stay bounded.
        let data = try await SmallJSON.exchange(request, session: session, expecting: 200, limit: 24 << 20)
        let page = try JSONDecoder().decode(TextHistoryPage.self, from: data)
        try page.validate(message: message, before: before)
        return page
    }
}

extension FerryServicing {
    func textHistory(endpoint: ServerEndpoint, token: String, message: String, before: Int64?) async throws -> TextHistoryPage {
        throw TransferIssue("This server does not support edit history yet.")
    }
}

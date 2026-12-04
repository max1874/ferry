import Foundation

nonisolated struct HistorySnapshot: Decodable, Sendable {
    let results: HistoryResults
    let next_cursor: Int64
    let next_retraction_cursor: Int64
    let next_edit_cursor: Int64
    let next_favorite_cursor: Int64
    let next_tag_cursor: Int64?
    let tags_revision: String?
    private enum CodingKeys: String, CodingKey { case next_cursor, next_retraction_cursor, next_edit_cursor, next_favorite_cursor, next_tag_cursor, tags_revision }
    init(from decoder: Decoder) throws {
        results = try HistoryResults(from: decoder)
        let keys = try decoder.container(keyedBy: CodingKeys.self)
        next_cursor = try keys.decode(Int64.self, forKey: .next_cursor)
        next_retraction_cursor = try keys.decode(Int64.self, forKey: .next_retraction_cursor)
        next_edit_cursor = try keys.decode(Int64.self, forKey: .next_edit_cursor)
        next_favorite_cursor = try keys.decode(Int64.self, forKey: .next_favorite_cursor)
        if keys.contains(.next_tag_cursor) || keys.contains(.tags_revision) {
            let mark = try keys.decode(Int64.self, forKey: .next_tag_cursor)
            let revision = try keys.decode(String.self, forKey: .tags_revision)
            guard mark >= 0, TimelineJSON.hex(revision) else { throw FerryClient.ClientError.invalidResponse }
            next_tag_cursor = mark; tags_revision = revision
        } else { next_tag_cursor = nil; tags_revision = nil }
    }
    func validate(before: Int64, favoritesOnly: Bool) throws {
        try results.validate(before: before)
        guard next_cursor >= (results.messages.first?.sequence ?? 0), next_retraction_cursor >= 0,
              next_edit_cursor >= (results.messages.map(\.editSequence).max() ?? 0),
              next_favorite_cursor >= (results.favorite_changes.map(\.sequence).max() ?? 0) else { throw FerryClient.ClientError.invalidResponse }
        if favoritesOnly {
            guard Set(results.favorite_changes.map(\.id)) == Set(results.messages.map(\.id)), results.favorite_changes.allSatisfy(\.favorite) else { throw FerryClient.ClientError.invalidResponse }
        }
    }
}

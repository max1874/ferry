import Foundation

nonisolated enum HistoryFilter: String, CaseIterable, Sendable {
    case all, text, link, image, file
    // Content-type partitions used by the chat filter. The server classifies by stored MIME, then name.
    case media, gif, voice, music, document
    var label: String {
        switch self {
        case .all: "All"; case .text: "Text"; case .link: "Links"; case .image: "Images"; case .file: "Files"
        case .media: "Media"; case .gif: "GIFs"; case .voice: "Voice"; case .music: "Music"; case .document: "Files"
        }
    }
    /// The Search sheet's types: the chat filter's categories and labels, All first and default.
    /// Each also narrows a text query; the server needs `q` only for `all`.
    static let search: [Self] = [.all] + chatFilters.filter { $0 != .all }
    /// The chat filter, in menu order; All restores the chat.
    static let chatFilters: [Self] = [.media, .gif, .link, .voice, .music, .document, .all]
    var filterLabel: String { self == .all ? "All" : label }
}

nonisolated struct HistoryResults: Decodable, Sendable {
    let messages: [MessagePayload]
    let next_before: Int64
    let has_more: Bool
    let favorite_changes: [FavoriteChange]

    static let limit = 50

    func validate(before: Int64, favoritesOnly: Bool = false) throws {
        let bad = FerryClient.ClientError.invalidResponse
        var upper: Int64? = before == 0 ? nil : before, ids = Set<String>()
        for row in messages {
            guard ArchivePage.validID(row.id), ids.insert(row.id).inserted, row.sequence > 0, row.editSequence >= 0,
                  upper.map({ row.sequence < $0 }) ?? true else { throw bad }
            upper = row.sequence
        }
        // Never-starred rows need no change. A versioned false is an explicit
        // unstar, not an instruction to reset other IDs missing from this page.
        let changed = Set(favorite_changes.map(\.id))
        guard messages.count <= Self.limit,
              has_more ? (!messages.isEmpty && next_before == upper) : next_before == 0,
              changed.count == favorite_changes.count, changed.isSubset(of: ids), !favoritesOnly || changed == ids,
              favorite_changes.allSatisfy({ $0.sequence > 0 && (!favoritesOnly || $0.favorite) }) else { throw bad }
    }
}

nonisolated enum HistorySource: String, Sendable { case timeline, favorites }

// The four high-water marks and rows belong to one server snapshot. Missing
// keys are not defaults: an older server can ignore `history` and return 200.
nonisolated struct HistorySnapshot: Decodable, Sendable {
    let results: HistoryResults
    let next_cursor, next_retraction_cursor, next_edit_cursor, next_favorite_cursor: Int64
    /// The tag stream's high-water mark and the catalog revision of this snapshot. Both or neither:
    /// a server without tags sends neither, and its rows carry no tags.
    let next_tag_cursor: Int64?
    let tags_revision: String?

    private enum CodingKeys: String, CodingKey {
        case next_cursor, next_retraction_cursor, next_edit_cursor, next_favorite_cursor, next_tag_cursor, tags_revision
    }
    init(from decoder: Decoder) throws {
        results = try HistoryResults(from: decoder)
        let keys = try decoder.container(keyedBy: CodingKeys.self)
        next_cursor = try keys.decode(Int64.self, forKey: .next_cursor)
        next_retraction_cursor = try keys.decode(Int64.self, forKey: .next_retraction_cursor)
        next_edit_cursor = try keys.decode(Int64.self, forKey: .next_edit_cursor)
        next_favorite_cursor = try keys.decode(Int64.self, forKey: .next_favorite_cursor)
        next_tag_cursor = try keys.decodeIfPresent(Int64.self, forKey: .next_tag_cursor)
        tags_revision = try keys.decodeIfPresent(String.self, forKey: .tags_revision)
        guard (next_tag_cursor == nil) == (tags_revision == nil), (next_tag_cursor ?? 0) >= 0,
              tags_revision.map(TimelineJSON.hex) ?? true else {
            throw DecodingError.dataCorruptedError(forKey: .next_tag_cursor, in: keys, debugDescription: "Invalid tag marks")
        }
    }
}

nonisolated struct ArchivePage: Decodable, Sendable {
    let archive_id: String
    let revision: String
    let next_cursor: Int64
    let has_more: Bool
    let items: [Item]
    nonisolated struct Item: Decodable, Sendable {
        let id: String
        let sequence: Int64
        let entry: String
        let file: File?
    }
    nonisolated struct File: Decodable, Sendable {
        let name: String
        let path: String
        let download_url: String
        let size: Int64
    }
    static func validID(_ id: String) -> Bool {
        id.utf8.count == 32 && id.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    // Mirror the server's ASCII component: one substitution per Unicode scalar,
    // not per grapheme/UTF-16 code unit. Never pass the manifest path to open().
    static func basename(_ name: String) -> String {
        var leaf = name.unicodeScalars.map { s -> String in
            let c = s.value
            return (65...90).contains(c) || (97...122).contains(c) || (48...57).contains(c) || [45,46,95].contains(c) ? String(s) : "_"
        }.joined().trimmingCharacters(in: CharacterSet(charactersIn: "."))
        if leaf.count > 120 {
            let suffix = leaf.lastIndex(of: ".").map { String(leaf[$0...]) } ?? ""
            let ext = suffix.count <= 16 ? suffix : ""
            leaf = String(leaf.prefix(120 - ext.count))
            while leaf.last == "." { leaf.removeLast() }
            leaf += ext
        }
        return leaf.isEmpty ? "file" : leaf
    }

    func validate(after: Int64, revision pinned: String?) throws {
        let bad = TransferIssue("Invalid export manifest. No transcript published.")
        let allowed = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._~-")
        guard Self.validID(archive_id), !revision.isEmpty, revision.unicodeScalars.allSatisfy(allowed.contains),
              pinned == nil || pinned == revision, items.count <= 16, !has_more || !items.isEmpty else { throw bad }
        var cursor = after
        for item in items {
            guard Self.validID(item.id), item.sequence > cursor else { throw bad }
            cursor = item.sequence
            if let file = item.file {
                let leaf = item.id + "-" + Self.basename(file.name)
                guard !["", ".", ".."].contains(file.name), !file.name.contains("/"), !file.name.contains("\\"),
                      !file.name.unicodeScalars.contains(where: { $0.properties.generalCategory == .control }),
                      file.path == "files/" + leaf, file.download_url == "/api/v1/files/" + item.id,
                      (0...TransferIO.fileLimit).contains(file.size) else { throw bad }
            }
        }
        guard next_cursor == cursor else { throw bad }
    }
}

// No token, address, preferences, or device credentials enter an archive receipt.
// A client is created inside AppModel's foreground session gate, never from a view.
struct LibraryAPI {
    let endpoint: ServerEndpoint
    let token: String
    let session: URLSession

    private func page<T: Decodable>(_ path: String, _ query: [URLQueryItem], as: T.Type, byteLimit: Int64 = 8 << 20) async throws -> T {
        // URLComponents leaves '+' unescaped, whereas Go decodes it as a space.
        // Every page here (history, search, export manifest) is a content route of the endpoint's timeline.
        var parts = URLComponents(url: endpoint.content(path: path, queryItems: query), resolvingAgainstBaseURL: false)!
        parts.percentEncodedQuery = parts.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        guard let url = parts.url else { throw FerryClient.ClientError.invalidResponse }
        let file = try await ForegroundHTTP.fetch(ForegroundHTTP.request(url, token: token), session: session,
                                                   name: "page", limit: byteLimit)
        return try withExtendedLifetime(file) { try JSONDecoder().decode(T.self, from: Data(contentsOf: file.url)) }
    }

    // Fifty maximum-size text rows can exceed 8 MiB after JSON escaping.
    private func historyPage<T: Decodable>(_ path: String, _ query: [URLQueryItem], as: T.Type) async throws -> T {
        do { return try await page(path, query, as: T.self, byteLimit: 24 << 20) }
        catch DecodingError.keyNotFound(_, _) { throw FerryClient.ClientError.pagedHistoryUnavailable }
    }

    func history(_ source: HistorySource, before: Int64) async throws -> HistorySnapshot {
        guard before >= 0 else { throw FerryClient.ClientError.invalidResponse }
        var query = [URLQueryItem(name: "history", value: source.rawValue), URLQueryItem(name: "limit", value: String(HistoryResults.limit))]
        if before > 0 { query.append(.init(name: "before", value: String(before))) }
        let page = try await historyPage("/api/v1/messages", query, as: HistorySnapshot.self)
        try page.results.validate(before: before, favoritesOnly: source == .favorites)
        guard page.next_cursor >= (page.results.messages.first?.sequence ?? 0), page.next_retraction_cursor >= 0,
              page.next_edit_cursor >= (page.results.messages.map(\.editSequence).max() ?? 0),
              page.next_favorite_cursor >= (page.results.favorite_changes.map(\.sequence).max() ?? 0) else { throw FerryClient.ClientError.invalidResponse }
        return page
    }

    /// `tag` narrows to one tag's messages (AND with the text and type); with it the text is optional.
    func search(_ input: String, kind: HistoryFilter, tag: String? = nil, before: Int64) async throws -> HistoryResults {
        try await search(input, kinds: kind == .all ? [] : [kind], tags: tag.map { [$0] } ?? [], before: before)
    }

    /// Repeated `kind` and `tag` (explode form): any listed type AND any listed tag. No kind is `all`;
    /// one kind or tag sends exactly the single-value request.
    func search(_ input: String, kinds: [HistoryFilter], tags: [String], before: Int64) async throws -> HistoryResults {
        let term = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard term.utf8.count <= 256, !term.isEmpty || !kinds.isEmpty || !tags.isEmpty, before >= 0 else { throw TransferIssue("Enter up to 256 UTF-8 bytes or choose a filter.") }
        guard tags.allSatisfy(TimelineJSON.hex), !kinds.contains(.all), Set(kinds).count == kinds.count, Set(tags).count == tags.count
        else { throw FerryClient.ClientError.invalidResponse }
        // With a tag the text is optional even for all kinds; an empty text is then left out.
        var query: [URLQueryItem] = term.isEmpty && !tags.isEmpty ? [] : [.init(name: "q", value: term)]
        query += (kinds.isEmpty ? [.all] : kinds).map { URLQueryItem(name: "kind", value: $0.rawValue) }
        query += [.init(name: "before", value: String(before)), .init(name: "limit", value: String(HistoryResults.limit))]
        query += tags.map { URLQueryItem(name: "tag", value: $0) }
        let result = try await historyPage("/api/v1/search", query, as: HistoryResults.self)
        try result.validate(before: before)
        return result
    }

    func manifest(after: Int64, revision: String?) async throws -> ArchivePage {
        var query: [URLQueryItem] = [.init(name: "after", value: String(after)), .init(name: "limit", value: "16")]
        if let revision { query.append(.init(name: "revision", value: revision)) }
        let result = try await page("/api/v1/export", query, as: ArchivePage.self)
        try result.validate(after: after, revision: revision)
        return result
    }

    func download(id: String, path: String, name: String, size: Int64) async throws -> TransferFile {
        guard ArchivePage.validID(id), path == "/api/v1/files/" + id, (0...TransferIO.fileLimit).contains(size) else { throw FerryClient.ClientError.invalidResponse }
        // download_url keeps the unscoped shape; the authenticated read uses the timeline's files path.
        return try await ForegroundHTTP.fetch(ForegroundHTTP.request(endpoint.content(path: path), token: token), session: session,
                                               name: name, limit: TransferIO.fileLimit, expected: size)
    }
}

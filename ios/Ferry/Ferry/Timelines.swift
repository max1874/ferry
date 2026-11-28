import Foundation

/// A catalog row. Default is recognized by ID, the managed AI timeline only by its protected marker.
nonisolated struct TimelineInfo: Decodable, Equatable, Identifiable, Hashable, Sendable {
    let id: String
    let name: String
    var protected = false
    /// Server-wide auto-cleanup age in seconds; nil when off.
    var retentionSeconds: Int?

    static let defaultTimeline = TimelineInfo(id: ServerEndpoint.defaultTimeline, name: "Default")
    var isDefault: Bool { id == ServerEndpoint.defaultTimeline }

    init(id: String, name: String, protected: Bool = false, retentionSeconds: Int? = nil) {
        self.id = id; self.name = name; self.protected = protected; self.retentionSeconds = retentionSeconds
    }

    private enum CodingKeys: String, CodingKey { case id, name, protected, retentionSeconds = "retention_seconds" }
    init(from decoder: Decoder) throws {
        let keys = try decoder.container(keyedBy: CodingKeys.self)
        id = try keys.decode(String.self, forKey: .id)
        name = try keys.decode(String.self, forKey: .name)
        // Present only as `true`, and never on Default.
        let marker = try keys.decodeIfPresent(Bool.self, forKey: .protected)
        // Present only when set, and then in range.
        let retention = try keys.decodeIfPresent(Int.self, forKey: .retentionSeconds)
        guard ServerEndpoint.validTimelineID(id), !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              marker != false, !(id == ServerEndpoint.defaultTimeline && marker != nil), MessageExpiry.valid(retention) else {
            throw DecodingError.dataCorruptedError(forKey: .id, in: keys, debugDescription: "Invalid timeline")
        }
        protected = marker == true
        retentionSeconds = retention
    }
}

/// Fresh detail for a destructive confirmation. The revision binds the confirmation to what was reviewed.
nonisolated struct TimelineDetail: Equatable, Sendable {
    let info: TimelineInfo
    let revision: String
    let messageCount: Int64
    var id: String { info.id }
    var name: String { info.name }
}

nonisolated enum TimelineJSON {
    static let clearPhrase = "Delete all"
    static let maxGroupFiles = 200

    static func hex(_ value: String) -> Bool { value.wholeMatch(of: /[0-9a-f]{32}/) != nil }

    static func catalog(_ data: Data) throws -> [TimelineInfo] {
        struct Catalog: Decodable { let timelines: [TimelineInfo] }
        guard let list = try? JSONDecoder().decode(Catalog.self, from: data).timelines,
              list.first?.isDefault == true, Set(list.map(\.id)).count == list.count, list.count <= 64 else {
            throw FerryClient.ClientError.invalidResponse
        }
        return list
    }

    static func detail(_ data: Data, expected: String) throws -> TimelineDetail {
        struct Detail: Decodable { let revision: String; let message_count: Int64 }
        guard let info = try? JSONDecoder().decode(TimelineInfo.self, from: data),
              let extra = try? JSONDecoder().decode(Detail.self, from: data),
              info.id == expected, hex(extra.revision), extra.message_count >= 0 else {
            throw FerryClient.ClientError.invalidResponse
        }
        return TimelineDetail(info: info, revision: extra.revision, messageCount: extra.message_count)
    }

    static func clearBody(revision: String) throws -> Data {
        guard hex(revision) else { throw FerryClient.ClientError.invalidResponse }
        return try JSONSerialization.data(withJSONObject: ["confirmation": clearPhrase, "revision": revision])
    }

    static func cleared(_ data: Data, expected: String) throws -> Int64 {
        struct Cleared: Decodable { let id: String; let cleared: Int64 }
        guard let receipt = try? JSONDecoder().decode(Cleared.self, from: data), receipt.id == expected, receipt.cleared >= 0 else {
            throw TransferIssue("Invalid confirmation from server.")
        }
        return receipt.cleared
    }

    static func groupBody(ids: [String], batch: String) throws -> Data {
        guard hex(batch), !ids.isEmpty, ids.count <= maxGroupFiles, Set(ids).count == ids.count, ids.allSatisfy(hex) else {
            throw TransferIssue("A group ZIP supports up to \(maxGroupFiles) files. Nothing was downloaded.")
        }
        return try JSONSerialization.data(withJSONObject: ["batch_id": batch, "message_ids": ids])
    }

    /// Only the exact same-origin ticket path; never resolve an arbitrary URL from the response.
    static func zipPath(_ data: Data) throws -> String {
        struct Link: Decodable { let url: String; let expires_at: String }
        guard let link = try? JSONDecoder().decode(Link.self, from: data),
              link.url.wholeMatch(of: /\/api\/v1\/export\/downloads\/[A-Za-z0-9_-]{43}/) != nil else {
            throw TransferIssue("Invalid ZIP ticket.")
        }
        return link.url
    }

    /// A stored ZIP: local header, data descriptor and central entry per file, plus the end records.
    static func groupLimit(_ files: [FileInfo]) -> Int64 {
        files.reduce(Int64(4096)) { $0 + $1.size + 512 + 3 * Int64($1.name.utf8.count) + 99 }
    }
}

/// A status-bearing failure for the timeline, token and AI routes. 401 still maps to `.unauthorized`.
nonisolated struct FerryAPIError: LocalizedError, Equatable, Sendable {
    let status: Int
    let code: String
    let message: String
    var errorDescription: String? {
        code == "timeline_not_found" ? "This timeline no longer exists. Choose another timeline from the menu." : message
    }
}

/// Small JSON exchanges that must not touch the URL cache, cookies or redirects.
nonisolated enum SmallJSON {
    static let limit = 64 << 10

    // `limit` bounds the body; only replies that can list many tags pass a larger one.
    @concurrent static func exchange(_ request: URLRequest, session: URLSession, expecting status: Int,
                                     orAlso alternate: Int? = nil, limit: Int = SmallJSON.limit) async throws -> Data {
        try Task.checkCancellation()
        let config = session.configuration
        guard config.identifier == nil else { throw TransferIssue("Only foreground transfers are supported.") }
        config.urlCache = nil; config.urlCredentialStorage = nil; config.httpCookieStorage = nil
        let transport = URLSession(configuration: config)
        defer { transport.invalidateAndCancel() }
        let (bytes, response) = try await transport.bytes(for: request, delegate: NoTransferRedirect())
        defer { bytes.task.cancel() }
        guard let http = response as? HTTPURLResponse, http.url == request.url,
              http.expectedContentLength <= Int64(limit) else { throw FerryClient.ClientError.invalidResponse }
        var data = Data()
        for try await byte in bytes {
            guard data.count < limit else { throw FerryClient.ClientError.invalidResponse }
            data.append(byte)
        }
        guard http.statusCode == status || http.statusCode == alternate else {
            if http.statusCode == 401 { throw FerryClient.ClientError.unauthorized }
            if let envelope = try? JSONDecoder().decode(APIErrorEnvelope.self, from: data) {
                throw FerryAPIError(status: http.statusCode, code: envelope.error.code, message: envelope.error.message)
            }
            throw FerryAPIError(status: http.statusCode, code: "", message: "Ferry Server returned HTTP \(http.statusCode).")
        }
        return data
    }

    static func request(_ url: URL, method: String, token: String, body: Data? = nil) -> URLRequest {
        var request = ForegroundHTTP.request(url, token: token)
        request.httpMethod = method
        if let body {
            request.httpBody = body
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        return request
    }
}

extension FerryClient {
    func timelines(endpoint: ServerEndpoint, token: String) async throws -> [TimelineInfo] {
        let data = try await SmallJSON.exchange(SmallJSON.request(endpoint.url(path: "/api/v1/timelines"), method: "GET", token: token),
                                                session: session, expecting: 200)
        return try TimelineJSON.catalog(data)
    }

    func timelineDetail(endpoint: ServerEndpoint, token: String, id: String) async throws -> TimelineDetail {
        guard ServerEndpoint.validTimelineID(id) else { throw ClientError.invalidResponse }
        let data = try await SmallJSON.exchange(SmallJSON.request(endpoint.url(path: "/api/v1/timelines/\(id)"), method: "GET", token: token),
                                                session: session, expecting: 200)
        return try TimelineJSON.detail(data, expected: id)
    }

    func clearTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String) async throws -> Int64 {
        guard ServerEndpoint.validTimelineID(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/timelines/\(id)/clear"), method: "POST", token: token,
                                        body: try TimelineJSON.clearBody(revision: revision))
        return try TimelineJSON.cleared(try await SmallJSON.exchange(request, session: session, expecting: 200), expected: id)
    }

    /// Issues a group ticket in the endpoint's timeline, then reads the ZIP from the unprefixed
    /// ticket URL without a bearer or redirects, bounded by the originals' sizes. A failed read
    /// drops its private file with the returned owner.
    func groupZip(endpoint: ServerEndpoint, token: String, batch: String, ids: [String], limit: Int64) async throws -> TransferFile {
        let ticket = SmallJSON.request(endpoint.content(path: "/api/v1/export/group-zip-link"), method: "POST", token: token,
                                       body: try TimelineJSON.groupBody(ids: ids, batch: batch))
        let path = try TimelineJSON.zipPath(try await SmallJSON.exchange(ticket, session: session, expecting: 201))
        guard !path.hasSuffix("/" + token) else { throw ClientError.invalidResponse }
        var request = URLRequest(url: endpoint.url(path: path), cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 60)
        request.setValue("application/zip", forHTTPHeaderField: "Accept")
        request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        request.httpShouldHandleCookies = false
        let file = try await ForegroundHTTP.fetch(request, session: session, name: "Ferry-group-\(batch.prefix(8)).zip",
                                                  limit: min(limit, TransferIO.fileLimit * Int64(TimelineJSON.maxGroupFiles)))
        // A ZIP that was not sealed ends before its 22-byte end-of-central-directory record.
        let size = (try FileManager.default.attributesOfItem(atPath: file.url.path)[.size] as? NSNumber)?.int64Value ?? 0
        guard size >= 22 else { throw TransferIssue("The group ZIP ended early.") }
        return file
    }
}

// ---- Manage timelines ----------------------------------------------------------------------------

nonisolated enum TimelineEdit: Equatable, Sendable { case add, rename, remove }

/// One Add, Rename or Remove dialog. Rename and Remove name the open timeline; a Remove confirms only
/// its fetched detail. A sent write is `busy` until its reply, which is reported and never replayed.
nonisolated struct TimelineEditor: Identifiable, Equatable, Sendable {
    let id = UUID()
    let mode: TimelineEdit
    var target: TimelineInfo?
    var detail: TimelineDetail?
    var reviewing = false
    var busy = false
    var message: String?
    var error: String?
}

extension TimelineJSON {
    nonisolated static let removePhrase = "Delete timeline"
    nonisolated static let maxNameBytes = 64

    nonisolated static func trimmedName(_ name: String) -> String { name.trimmingCharacters(in: .whitespacesAndNewlines) }

    /// The server's rules: 1–64 UTF-8 bytes after trimming and no control characters.
    nonisolated static func nameProblem(_ name: String) -> String? {
        let trimmed = trimmedName(name)
        if trimmed.isEmpty { return "Enter a timeline name." }
        if trimmed.utf8.count > maxNameBytes { return "Use at most \(maxNameBytes) bytes for the name." }
        if trimmed.unicodeScalars.contains(where: { $0.properties.generalCategory == .control }) {
            return "Remove control characters from the name."
        }
        return nil
    }

    /// The trimmed name, plus the last observed name for a rename.
    nonisolated static func nameBody(_ name: String, expected: String?) throws -> Data {
        if let problem = nameProblem(name) { throw TransferIssue(problem) }
        var body = ["name": trimmedName(name)]
        if let expected {
            guard !expected.isEmpty else { throw TransferIssue("Reload the timeline before renaming it.") }
            body["expected_name"] = expected
        }
        return try JSONSerialization.data(withJSONObject: body)
    }

    nonisolated static func removeBody(revision: String) throws -> Data {
        guard hex(revision) else { throw FerryClient.ClientError.invalidResponse }
        return try JSONSerialization.data(withJSONObject: ["confirmation": removePhrase, "revision": revision])
    }

    /// A created or renamed ordinary timeline: never Default, never protected, with the name that was sent.
    nonisolated static func created(_ data: Data, name: String) throws -> TimelineInfo {
        guard let info = try? JSONDecoder().decode(TimelineInfo.self, from: data), !info.isDefault, !info.protected,
              info.name == trimmedName(name) else { throw TransferIssue("Invalid timeline response.") }
        return info
    }
}

// Server-wide catalog writes: never scoped to the open timeline.
extension FerryClient {
    func createTimeline(endpoint: ServerEndpoint, token: String, name: String) async throws -> TimelineInfo {
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/timelines"), method: "POST", token: token,
                                        body: try TimelineJSON.nameBody(name, expected: nil))
        return try TimelineJSON.created(try await SmallJSON.exchange(request, session: session, expecting: 201), name: name)
    }

    func renameTimeline(endpoint: ServerEndpoint, token: String, id: String, name: String, expectedName: String) async throws -> TimelineInfo {
        guard TimelineJSON.hex(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/timelines/\(id)"), method: "PATCH", token: token,
                                        body: try TimelineJSON.nameBody(name, expected: expectedName))
        let room = try TimelineJSON.created(try await SmallJSON.exchange(request, session: session, expecting: 200), name: name)
        guard room.id == id else { throw TransferIssue("Invalid timeline response.") }
        return room
    }

    func removeTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String) async throws -> Int64 {
        guard TimelineJSON.hex(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/timelines/\(id)"), method: "DELETE", token: token,
                                        body: try TimelineJSON.removeBody(revision: revision))
        return try TimelineJSON.cleared(try await SmallJSON.exchange(request, session: session, expecting: 200), expected: id)
    }
}

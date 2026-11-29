import Foundation
import UIKit

@MainActor
protocol FerryServicing: Sendable {
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device
    /// The session read with the features its headers advertise.
    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionInfo
    /// A joined device's shared photo with its revision (ETag). A device without one is FerryAPIError 404.
    func devicePhoto(endpoint: ServerEndpoint, token: String, device: String) async throws -> DevicePhoto
    /// Set (`jpeg`) or remove (nil) this device's own shared photo. Returns the new revision, or "" once removed.
    func setDevicePhoto(endpoint: ServerEndpoint, token: String, device: String, jpeg: Data?) async throws -> String
    /// Set (`name`) or remove (nil) this device's own shared display name.
    func setDeviceName(endpoint: ServerEndpoint, token: String, device: String, name: String?) async throws
    func history(endpoint: ServerEndpoint, token: String, source: HistorySource, before: Int64) async throws -> HistorySnapshot
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64?, afterFavorite: Int64?, limit: Int) async throws -> MessagesPage
    func editText(endpoint: ServerEndpoint, token: String, message: MessagePayload, text: String) async throws -> MessagePayload
    func favorite(endpoint: ServerEndpoint, token: String, id: String, value: Bool) async throws -> FavoriteChange
    func accessPolicy(endpoint: ServerEndpoint, token: String, password: String?) async throws -> AccessPolicy
    func serverStorage(endpoint: ServerEndpoint, token: String) async throws -> ServerStorage
    func retract(endpoint: ServerEndpoint, token: String, id: String) async throws
    /// `expiresIn` (seconds) is sent only when set; a file's expiry travels on `SelectedFile.expiresIn`.
    func sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Int?) async throws -> MessagePayload
    /// A reply names its original's ID in `reply_to`; only with the server's replies feature. `replyGroup` quotes
    /// that file's whole send (`reply_to_group`); only with the server's reply-groups feature.
    func sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Int?, replyTo: String, replyGroup: Bool) async throws -> MessagePayload
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload
    func search(endpoint: ServerEndpoint, token: String, term: String, kind: HistoryFilter, before: Int64) async throws -> HistoryResults
    func manifest(endpoint: ServerEndpoint, token: String, after: Int64, revision: String?) async throws -> ArchivePage
    func download(endpoint: ServerEndpoint, token: String, id: String, file: FileInfo) async throws -> TransferFile
    func imagePreview(endpoint: ServerEndpoint, token: String, id: String, file: FileInfo) async throws -> Data
    func playbackURL(endpoint: ServerEndpoint, token: String, id: String, file: FileInfo) async throws -> URL
    func linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String) async throws -> LinkPreviewPayload
    // Server-wide catalog, detail and clear routes; content follows the endpoint's timeline elsewhere.
    func timelines(endpoint: ServerEndpoint, token: String) async throws -> [TimelineInfo]
    func timelineDetail(endpoint: ServerEndpoint, token: String, id: String) async throws -> TimelineDetail
    func clearTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String) async throws -> Int64
    // Server-wide auto-cleanup of one timeline: a read (with an age preview when `seconds` is set) and a
    // write against the value the dialog showed. nil is Off.
    func retention(endpoint: ServerEndpoint, token: String, id: String, seconds: Int?) async throws -> RetentionPreview
    func setRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Int?, expected: Int?) async throws -> Int?
    func groupZip(endpoint: ServerEndpoint, token: String, batch: String, ids: [String], limit: Int64) async throws -> TransferFile
    func integrations(endpoint: ServerEndpoint, token: String) async throws -> [IntegrationToken]
    func createIntegration(endpoint: ServerEndpoint, token: String, name: String, scope: TokenScope, timeline: String?) async throws -> IssuedToken
    func regenerateIntegration(endpoint: ServerEndpoint, token: String, id: String) async throws -> IssuedToken
    func revokeIntegration(endpoint: ServerEndpoint, token: String, id: String) async throws
    func localAI(endpoint: ServerEndpoint, token: String, enabled: Bool?, revision: String?) async throws -> LocalAIStatus
    // The managed timeline's interaction routes: one POST per explicit turn, and receipt reads that never dispatch.
    func submitInteraction(endpoint: ServerEndpoint, token: String, timeline: String, body: Data, id: String) async throws -> AIReceipt
    func interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String) async throws -> AIReceipt
    /// Live connector progress (long-poll). Without a cursor it answers at once; with the previous epoch and
    /// revision it waits up to 25 s for a change.
    func agentProgress(endpoint: ServerEndpoint, token: String, timeline: String, epoch: String?, after: Int64?) async throws -> AgentProgressView
    // Server-wide timeline management and joined devices; the open timeline never scopes them.
    func createTimeline(endpoint: ServerEndpoint, token: String, name: String) async throws -> TimelineInfo
    func renameTimeline(endpoint: ServerEndpoint, token: String, id: String, name: String, expectedName: String) async throws -> TimelineInfo
    func removeTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String) async throws -> Int64
    func devices(endpoint: ServerEndpoint, token: String) async throws -> [ConnectedDevice]
    func revokeDevice(endpoint: ServerEndpoint, token: String, id: String) async throws
    // Tags. The catalog routes are server-wide; assignment, the tag stream and tag search follow the
    // endpoint's timeline. `after_tag` and `tag` are opt-in additions to the existing reads.
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64?, afterFavorite: Int64?,
                  afterTag: Int64?, limit: Int) async throws -> MessagesPage
    func search(endpoint: ServerEndpoint, token: String, term: String, kind: HistoryFilter, tag: String?, before: Int64) async throws -> HistoryResults
    /// The timeline filter: several types (any) AND several tags (any), as repeated `kind` and `tag`.
    func search(endpoint: ServerEndpoint, token: String, term: String, kinds: [HistoryFilter], tags: [String], before: Int64) async throws -> HistoryResults
    func tags(endpoint: ServerEndpoint, token: String) async throws -> TagCatalog
    func createTag(endpoint: ServerEndpoint, token: String, draft: TagDraft) async throws -> TagInfo
    func updateTag(endpoint: ServerEndpoint, token: String, id: String, update: TagUpdate, expectedRevision: String) async throws -> TagSaved
    func deleteTag(endpoint: ServerEndpoint, token: String, id: String, expectedRevision: String) async throws -> Int64
    func tagUsage(endpoint: ServerEndpoint, token: String, id: String) async throws -> TagUsage
    func setMessageTags(endpoint: ServerEndpoint, token: String, ids: [String], add: [String], remove: [String]) async throws -> [TagChange]
    func copyTags(endpoint: ServerEndpoint, token: String, expectedRevision: String, from: String, to: String, ids: [String]) async throws -> TagCopyResult
}

struct FerryClient: FerryServicing {
    nonisolated enum ClientError: LocalizedError, Equatable {
        case unauthorized
        case rejected(String)
        case invalidResponse
        case pagedHistoryUnavailable

        var errorDescription: String? {
            switch self {
            case .unauthorized: "This device is no longer connected."
            case .rejected(let message): message
            case .invalidResponse: "The Ferry Server returned an invalid response."
            case .pagedHistoryUnavailable: "Paged history is unavailable. Update your Ferry server and try again."
            }
        }
    }

    let session: URLSession
    init(session: URLSession = .shared) { self.session = session }

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        try await json(endpoint: endpoint, path: "/api/v1/access/join", method: "POST", token: nil,
                       body: try JSONSerialization.data(withJSONObject: ["password": password, "device_name": name]),
                       deviceKind: nativeDeviceKind)
    }

    func history(endpoint: ServerEndpoint, token: String, source: HistorySource, before: Int64) async throws -> HistorySnapshot {
        try await LibraryAPI(endpoint: endpoint, token: token, session: session).history(source, before: before)
    }

    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device {
        let payload: SessionPayload = try await json(endpoint: endpoint, path: "/api/v1/session", token: token)
        return payload.device
    }

    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionInfo {
        var request = URLRequest(url: endpoint.url(path: "/api/v1/session"))
        request.cachePolicy = .reloadIgnoringLocalCacheData
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let (data, response) = try await session.data(for: request)
        let payload: SessionPayload = try decode(data, response, authenticated: true)
        return SessionInfo(device: payload.device, features: ServerFeatures(headers: response as? HTTPURLResponse))
    }

    func devicePhoto(endpoint: ServerEndpoint, token: String, device: String) async throws -> DevicePhoto {
        guard TimelineJSON.hex(device) else { throw ClientError.invalidResponse }
        let request = ForegroundHTTP.request(endpoint.url(path: "/api/v1/devices/\(device)/photo"), token: token)
        let (data, response) = try await session.data(for: request, delegate: NoTransferRedirect())
        let http = try Self.photoStatus(data, response, expecting: 200)
        let type = (http.value(forHTTPHeaderField: "Content-Type") ?? "").split(separator: ";").first?
            .trimmingCharacters(in: .whitespaces).lowercased() ?? ""
        guard ["image/jpeg", "image/png", "image/webp"].contains(type), data.count <= DevicePhoto.limit else { throw ClientError.invalidResponse }
        return DevicePhoto(data: data, revision: (http.value(forHTTPHeaderField: "ETag") ?? "").replacingOccurrences(of: "\"", with: ""))
    }

    func setDevicePhoto(endpoint: ServerEndpoint, token: String, device: String, jpeg: Data?) async throws -> String {
        guard TimelineJSON.hex(device), (jpeg?.count ?? 0) <= DevicePhoto.limit else { throw ClientError.invalidResponse }
        var request = ForegroundHTTP.request(endpoint.url(path: "/api/v1/devices/\(device)/photo"), token: token)
        if let jpeg {
            request.httpMethod = "PUT"; request.httpBody = jpeg
            request.setValue("image/jpeg", forHTTPHeaderField: "Content-Type")
        } else { request.httpMethod = "DELETE" }
        let (data, response) = try await session.data(for: request, delegate: NoTransferRedirect())
        _ = try Self.photoStatus(data, response, expecting: jpeg == nil ? 204 : 200)
        guard jpeg != nil else { return "" }
        struct Stored: Decodable { let photo: String }
        guard let stored = try? JSONDecoder().decode(Stored.self, from: data), stored.photo.wholeMatch(of: /[0-9a-f]{16}/) != nil
        else { throw ClientError.invalidResponse }
        return stored.photo
    }

    /// A refusal keeps its status and code, so a missing photo (404) is told apart from a failure.
    private static func photoStatus(_ data: Data, _ response: URLResponse, expecting status: Int) throws -> HTTPURLResponse {
        guard let http = response as? HTTPURLResponse else { throw ClientError.invalidResponse }
        guard http.statusCode == status else {
            if http.statusCode == 401 { throw ClientError.unauthorized }
            let envelope = try? JSONDecoder().decode(APIErrorEnvelope.self, from: data)
            throw FerryAPIError(status: http.statusCode, code: envelope?.error.code ?? "",
                                message: envelope?.error.message ?? "Ferry Server returned HTTP \(http.statusCode).")
        }
        return http
    }

    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64 = 0,
                  afterEdit: Int64? = nil, afterFavorite: Int64? = nil, limit: Int = HistoryResults.limit) async throws -> MessagesPage {
        try await messages(endpoint: endpoint, token: token, after: after, afterRetraction: afterRetraction,
                           afterEdit: afterEdit, afterFavorite: afterFavorite, afterTag: nil, limit: limit)
    }

    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64?, afterFavorite: Int64?,
                  afterTag: Int64?, limit: Int) async throws -> MessagesPage {
        var query = [URLQueryItem(name: "after", value: String(after)), URLQueryItem(name: "limit", value: String(limit)),
                     URLQueryItem(name: "after_retraction", value: String(afterRetraction)), URLQueryItem(name: "live_only", value: "1")]
        if let afterEdit { query.append(URLQueryItem(name: "after_edit", value: String(afterEdit))) }
        if let afterFavorite { query.append(URLQueryItem(name: "after_favorite", value: String(afterFavorite))) }
        if let afterTag { query.append(URLQueryItem(name: "after_tag", value: String(afterTag))) }
        return try await json(endpoint: endpoint, path: "/api/v1/messages", token: token, query: query, content: true)
    }

    func editText(endpoint: ServerEndpoint, token: String, message: MessagePayload, text: String) async throws -> MessagePayload {
        try await json(endpoint: endpoint, path: "/api/v1/messages/\(message.id)/text", method: "PUT", token: token,
                       body: try JSONSerialization.data(withJSONObject: ["text": text, "expected_edit_sequence": message.editSequence]), content: true)
    }

    func favorite(endpoint: ServerEndpoint, token: String, id: String, value: Bool) async throws -> FavoriteChange {
        try await json(endpoint: endpoint, path: "/api/v1/messages/\(id)/favorite", method: "PUT", token: token,
                       body: try JSONSerialization.data(withJSONObject: ["favorite": value]), content: true)
    }

    func linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String) async throws -> LinkPreviewPayload {
        guard ArchivePage.validID(id), url.utf8.count <= 4096 else { throw ClientError.invalidResponse }
        var request = ForegroundHTTP.request(endpoint.content(path: "/api/v1/messages/\(id)/link-preview"), token: token)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONEncoder().encode(["url": url])
        // Bound the envelope (including base64) on the wire, even without Content-Length.
        let response = try await ForegroundHTTP.fetch(request, session: session, name: "preview", limit: 384 << 10)
        return try withExtendedLifetime(response) { try JSONDecoder().decode(LinkPreviewPayload.self, from: Data(contentsOf: response.url)) }
    }

    func serverStorage(endpoint: ServerEndpoint, token: String) async throws -> ServerStorage {
        try await json(endpoint: endpoint, path: "/api/v1/server/storage", token: token)
    }

    // nil reads the policy; an explicitly empty password removes the shared join barrier.
    func accessPolicy(endpoint: ServerEndpoint, token: String, password: String?) async throws -> AccessPolicy {
        try await json(endpoint: endpoint, path: "/api/v1/settings/access", method: password == nil ? "GET" : "PUT", token: token,
                       body: try password.map { try JSONSerialization.data(withJSONObject: ["password": $0]) })
    }

    func retract(endpoint: ServerEndpoint, token: String, id: String) async throws {
        struct Receipt: Decodable { let retracted_id: String }
        guard ArchivePage.validID(id) else { throw ClientError.invalidResponse }
        let receipt: Receipt = try await json(endpoint: endpoint, path: "/api/v1/messages/\(id)", method: "DELETE", token: token, content: true)
        guard receipt.retracted_id == id else { throw ClientError.invalidResponse }
    }

    func sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Int? = nil) async throws -> MessagePayload {
        try await json(endpoint: endpoint, path: "/api/v1/messages/text", method: "POST", token: token,
                       body: try MessageExpiry.textBody(text, expiresIn: expiresIn), content: true)
    }

    func sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Int?, replyTo: String, replyGroup: Bool) async throws -> MessagePayload {
        guard TimelineJSON.hex(replyTo) else { throw ClientError.invalidResponse }
        return try await json(endpoint: endpoint, path: "/api/v1/messages/text", method: "POST", token: token,
                              body: try MessageExpiry.textBody(text, expiresIn: expiresIn, replyTo: replyTo, replyGroup: replyGroup), content: true)
    }

    func multipartBody(_ file: SelectedFile, boundary: String) async throws -> TransferFile {
        let header = Data("--\(boundary)\r\nContent-Disposition: form-data; name=\"file\"; filename=\"\(safeFilename(file.name))\"\r\nContent-Type: \(safeMediaType(file.mediaType))\r\n\r\n".utf8)
        return try await TransferIO.multipart(file, header: header, trailer: Data("\r\n--\(boundary)--\r\n".utf8))
    }

    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload {
        let expiry = try file.expiresIn.map { try MessageExpiry.header($0) }
        let boundary = "Ferry-\(UUID().uuidString)"
        let body = try await multipartBody(file, boundary: boundary)
        defer { withExtendedLifetime(body) {} }
        try Task.checkCancellation()
        var request = ForegroundHTTP.request(endpoint.content(path: "/api/v1/messages/file"), token: token)
        request.httpMethod = "POST"
        request.setValue("multipart/form-data; boundary=\(boundary)", forHTTPHeaderField: "Content-Type")
        if let batch = file.batchID { request.setValue(batch, forHTTPHeaderField: "X-Ferry-Batch-ID") }
        if let expiry { request.setValue(expiry, forHTTPHeaderField: "X-Ferry-Expires-In") }
        let (data, response) = try await session.upload(for: request, fromFile: body.url, delegate: NoTransferRedirect())
        // A refusal keeps its status, so a caller can tell a definite rejection from an unknown outcome.
        if let http = response as? HTTPURLResponse, !(200..<300).contains(http.statusCode), http.statusCode != 401,
           let envelope = try? JSONDecoder().decode(APIErrorEnvelope.self, from: data) {
            throw FerryAPIError(status: http.statusCode, code: envelope.error.code, message: envelope.error.message)
        }
        let message: MessagePayload = try decode(data, response, authenticated: true)
        guard message.file?.size == file.size else { throw ClientError.invalidResponse }; return message
    }

    func search(endpoint: ServerEndpoint, token: String, term: String, kind: HistoryFilter, before: Int64) async throws -> HistoryResults {
        try await LibraryAPI(endpoint: endpoint, token: token, session: session).search(term, kind: kind, before: before)
    }

    func search(endpoint: ServerEndpoint, token: String, term: String, kind: HistoryFilter, tag: String?, before: Int64) async throws -> HistoryResults {
        try await LibraryAPI(endpoint: endpoint, token: token, session: session).search(term, kind: kind, tag: tag, before: before)
    }

    func search(endpoint: ServerEndpoint, token: String, term: String, kinds: [HistoryFilter], tags: [String], before: Int64) async throws -> HistoryResults {
        try await LibraryAPI(endpoint: endpoint, token: token, session: session).search(term, kinds: kinds, tags: tags, before: before)
    }

    func manifest(endpoint: ServerEndpoint, token: String, after: Int64, revision: String?) async throws -> ArchivePage {
        try await LibraryAPI(endpoint: endpoint, token: token, session: session).manifest(after: after, revision: revision)
    }

    func download(endpoint: ServerEndpoint, token: String, id: String, file: FileInfo) async throws -> TransferFile {
        try await LibraryAPI(endpoint: endpoint, token: token, session: session).download(id: id, path: file.downloadURL, name: file.name, size: file.size)
    }

    func imagePreview(endpoint: ServerEndpoint, token: String, id: String, file: FileInfo) async throws -> Data {
        guard file.canPreview else { throw ClientError.rejected("Save this file to view it.") }
        let source = try await download(endpoint: endpoint, token: token, id: id, file: file)
        return try withExtendedLifetime(source) { try Data(contentsOf: source.url, options: .mappedIfSafe) }
    }

    private func json<T: Decodable>(endpoint: ServerEndpoint, path: String, method: String = "GET", token: String?,
                                    query: [URLQueryItem] = [], body: Data? = nil,
                                    contentType: String = "application/json",
                                    deviceKind: String? = nil, batchID: String? = nil, content: Bool = false) async throws -> T {
        // Content routes follow the endpoint's timeline; server-wide routes never do.
        var request = URLRequest(url: content ? endpoint.content(path: path, queryItems: query) : endpoint.url(path: path, queryItems: query))
        request.httpMethod = method
        request.httpBody = body
        request.cachePolicy = .reloadIgnoringLocalCacheData
        if body != nil { request.setValue(contentType, forHTTPHeaderField: "Content-Type") }
        if let token { request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        if let batchID { request.setValue(batchID, forHTTPHeaderField: "X-Ferry-Batch-ID") }
        if let deviceKind { request.setValue(deviceKind, forHTTPHeaderField: "X-Ferry-Device-Kind") }
        let (data, response) = try await session.data(for: request)
        return try decode(data, response, authenticated: token != nil)
    }

    private func decode<T: Decodable>(_ data: Data, _ response: URLResponse, authenticated: Bool) throws -> T {
        guard let response = response as? HTTPURLResponse else { throw ClientError.invalidResponse }
        guard (200..<300).contains(response.statusCode) else {
            if response.statusCode == 401, authenticated { throw ClientError.unauthorized }
            if let envelope = try? JSONDecoder().decode(APIErrorEnvelope.self, from: data) { throw ClientError.rejected(envelope.error.message) }
            throw ClientError.invalidResponse
        }
        do { return try JSONDecoder().decode(T.self, from: data) }
        catch { throw ClientError.invalidResponse }
    }

    /// A media type goes into a multipart header line, so anything that could
    /// end that line or is not a plain `type/subtype` falls back to bytes.
    private func safeMediaType(_ value: String) -> String {
        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "!#$&^_.+-/"))
        guard value.split(separator: "/").count == 2, value.unicodeScalars.allSatisfy(allowed.contains) else {
            return "application/octet-stream"
        }
        return value
    }

    private func safeFilename(_ value: String) -> String {
        value.replacingOccurrences(of: "\\", with: "_").replacingOccurrences(of: "\"", with: "_")
            .replacingOccurrences(of: "\r", with: "_").replacingOccurrences(of: "\n", with: "_")
    }

    private var nativeDeviceKind: String {
        UIDevice.current.userInterfaceIdiom == .pad ? "ipad" : "iphone"
    }
}

// Joined identities (not presence) and their revocation. Server-wide routes only.
extension FerryClient {
    func devices(endpoint: ServerEndpoint, token: String) async throws -> [ConnectedDevice] {
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/devices"), method: "GET", token: token)
        return try DeviceJSON.list(try await SmallJSON.exchange(request, session: session, expecting: 200))
    }

    func setDeviceName(endpoint: ServerEndpoint, token: String, device: String, name: String?) async throws {
        guard TimelineJSON.hex(device) else { throw ClientError.invalidResponse }
        let url = endpoint.url(path: "/api/v1/devices/\(device)/name")
        if let name {
            let body = try JSONEncoder().encode(["name": name])
            _ = try await SmallJSON.exchange(SmallJSON.request(url, method: "PUT", token: token, body: body), session: session, expecting: 200)
        } else {
            _ = try await SmallJSON.exchange(SmallJSON.request(url, method: "DELETE", token: token), session: session, expecting: 204)
        }
    }

    /// Revokes another device and every integration token it owns. The server refuses the current or last device with 409.
    func revokeDevice(endpoint: ServerEndpoint, token: String, id: String) async throws {
        guard TimelineJSON.hex(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/devices/\(id)"), method: "DELETE", token: token)
        _ = try await SmallJSON.exchange(request, session: session, expecting: 204)
    }
}

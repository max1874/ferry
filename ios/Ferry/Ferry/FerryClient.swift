import Foundation
import UIKit

@MainActor
protocol FerryServicing {
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim
    func agentProgress(endpoint: ServerEndpoint, token: String, timeline: String, epoch: String?, after: Int64?) async throws -> AgentProgressView
    func submitInteraction(endpoint: ServerEndpoint, token: String, timeline: String, body: Data, id: String) async throws -> AIReceipt
    func interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String) async throws -> AIReceipt
    func localAI(endpoint: ServerEndpoint, token: String, enabled: Bool?, revision: String?) async throws -> LocalAIStatus
    func notificationArrivals(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device
    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionPayload
    func revokeDevice(endpoint: ServerEndpoint, token: String, id: String) async throws
    func devices(endpoint: ServerEndpoint, token: String) async throws -> [ConnectedDevice]
    func serverStorage(endpoint: ServerEndpoint, token: String) async throws -> ServerStorage
    func setDeviceName(endpoint: ServerEndpoint, token: String, device: String, name: String?) async throws
    func setDevicePhoto(endpoint: ServerEndpoint, token: String, device: String, jpeg: Data?) async throws
    func devicePhoto(endpoint: ServerEndpoint, token: String, device: String) async throws -> Data
    func timeZone(endpoint: ServerEndpoint, token: String) async throws -> String
    func setTimeZone(endpoint: ServerEndpoint, token: String, identifier: String, expected: String) async throws -> String
    func fileLimit(endpoint: ServerEndpoint, token: String) async throws -> Int64
    func imageLimit(endpoint: ServerEndpoint, token: String) async throws -> Int64
    func setImageLimit(endpoint: ServerEndpoint, token: String, bytes: Int64, expected: Int64) async throws -> Int64
    func setFileLimit(endpoint: ServerEndpoint, token: String, bytes: Int64, expected: Int64) async throws -> Int64
    func linkPreviews(endpoint: ServerEndpoint, token: String) async throws -> Bool
    func setLinkPreviews(endpoint: ServerEndpoint, token: String, enabled: Bool) async throws -> Bool
    func exportZip(endpoint: ServerEndpoint, token: String, name: String, progress: @escaping @Sendable (Int64) -> Void) async throws -> TransferFile
    func manifest(endpoint: ServerEndpoint, token: String, after: Int64, revision: String?) async throws -> ArchivePage
    func linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String) async throws -> LinkPreviewPayload
    func playbackURL(endpoint: ServerEndpoint, token: String, id: String, file: FileInfo) async throws -> URL
    func history(endpoint: ServerEndpoint, token: String, favorites: Bool, before: Int64) async throws -> HistorySnapshot
    func search(endpoint: ServerEndpoint, token: String, term: String, kind: HistoryFilter, before: Int64) async throws -> HistoryResults
    func search(endpoint: ServerEndpoint, token: String, term: String, kind: HistoryFilter, tag: String?, before: Int64) async throws -> HistoryResults
    func search(endpoint: ServerEndpoint, token: String, term: String, kinds: [HistoryFilter], tags: [String], before: Int64) async throws -> HistoryResults
    func groupZip(endpoint: ServerEndpoint, token: String, batch: String, ids: [String]) async throws -> TransferFile
    func download(endpoint: ServerEndpoint, token: String, file: FileInfo) async throws -> TransferFile
    func retention(endpoint: ServerEndpoint, token: String, id: String, seconds: Int?) async throws -> RetentionPreview
    func setRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Int?, expected: Int?) async throws -> Int?
    func sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Int?) async throws -> MessagePayload
    func forwardText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload
    func forwardMessage(endpoint: ServerEndpoint, token: String, sourceTimeline: String, original: MessagePayload) async throws -> MessagePayload
    func sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Int?, replyTo: String, replyGroup: Bool) async throws -> MessagePayload
    func timelines(endpoint: ServerEndpoint, token: String) async throws -> [TimelineInfo]
    func timelineDetail(endpoint: ServerEndpoint, token: String, id: String) async throws -> TimelineDetail
    func clearTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String) async throws -> Int64
    func createTimeline(endpoint: ServerEndpoint, token: String, name: String) async throws -> TimelineInfo
    func renameTimeline(endpoint: ServerEndpoint, token: String, id: String, name: String, expectedName: String) async throws -> TimelineInfo
    func removeTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String) async throws -> Int64
    func tags(endpoint: ServerEndpoint, token: String) async throws -> TagCatalog
    func createTag(endpoint: ServerEndpoint, token: String, draft: TagDraft) async throws -> TagInfo
    func updateTag(endpoint: ServerEndpoint, token: String, id: String, update: TagUpdate, expectedRevision: String) async throws -> TagSaved
    func deleteTag(endpoint: ServerEndpoint, token: String, id: String, expectedRevision: String) async throws -> Int64
    func tagUsage(endpoint: ServerEndpoint, token: String, id: String) async throws -> TagUsage
    func setMessageTags(endpoint: ServerEndpoint, token: String, ids: [String], add: [String], remove: [String]) async throws -> [TagChange]
    func copyTags(endpoint: ServerEndpoint, token: String, expectedRevision: String, from: String, to: String, ids: [String]) async throws -> TagCopyResult
    func integrations(endpoint: ServerEndpoint, token: String) async throws -> [IntegrationToken]
    func createIntegration(endpoint: ServerEndpoint, token: String, name: String, scope: TokenScope, timeline: String?) async throws -> IssuedToken
    func regenerateIntegration(endpoint: ServerEndpoint, token: String, id: String) async throws -> IssuedToken
    func revokeIntegration(endpoint: ServerEndpoint, token: String, id: String) async throws
    func accessPolicy(endpoint: ServerEndpoint, token: String, password: String?) async throws -> AccessPolicy
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64) async throws -> MessagesPage
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64, afterFavorite: Int64) async throws -> MessagesPage
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64, afterFavorite: Int64, liveOnly: Bool, afterTag: Int64?) async throws -> MessagesPage
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64, afterFavorite: Int64, liveOnly: Bool) async throws -> MessagesPage
    func setFavorite(endpoint: ServerEndpoint, token: String, id: String, value: Bool) async throws -> FavoriteChange
    func editText(endpoint: ServerEndpoint, token: String, original: MessagePayload, text: String) async throws -> MessagePayload
    func editText(endpoint: ServerEndpoint, token: String, original: MessagePayload, text: String, dismissedPreviews: [String]) async throws -> MessagePayload
    func textHistory(endpoint: ServerEndpoint, token: String, message: String, before: Int64?) async throws -> TextHistoryPage
    func message(endpoint: ServerEndpoint, token: String, sequence: Int64) async throws -> MessagePayload?
    func message(endpoint: ServerEndpoint, token: String, sequence: Int64, liveOnly: Bool) async throws -> MessagePayload?
    func retract(endpoint: ServerEndpoint, token: String, id: String) async throws
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile, progress: @escaping @Sendable (Int64, Int64) -> Void) async throws -> MessagePayload
    func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data
    func attachment(endpoint: ServerEndpoint, token: String, file: FileInfo) async throws -> Data
    func thumbnail(endpoint: ServerEndpoint, token: String, message: MessagePayload) async throws -> Data
    func reconcileImagePreviews(endpoint: ServerEndpoint, token: String, ids: Set<String>) async throws -> Set<String>
    func pauseImagePreviews()
    func forgetImagePreview(endpoint: ServerEndpoint, token: String, id: String)
    func retireImagePreviews(endpoint: ServerEndpoint, token: String)
}

struct FerryClient: FerryServicing {
    nonisolated enum ClientError: LocalizedError, Equatable {
        case unauthorized
        case rejected(String)
        case invalidResponse
        case plainFeedOnly

        var errorDescription: String? {
            switch self {
            case .unauthorized: "This device is no longer connected."
            case .rejected(let message): message
            case .invalidResponse: "The Ferry Server returned an invalid response."
            case .plainFeedOnly: "Update your Ferry server for paged history and search."
            }
        }
    }

    let session: URLSession
    let thumbnailSession: URLSession?
    let imagePreviews: ImagePreviewCache
    init(session: URLSession = .shared, imagePreviews: ImagePreviewCache? = nil) {
        self.session = session
        self.imagePreviews = imagePreviews ?? ImagePreviewCache()
        let config = session.configuration
        guard config.identifier == nil else { thumbnailSession = nil; return }
        config.urlCache = nil
        config.urlCredentialStorage = nil
        config.httpCookieStorage = nil
        thumbnailSession = URLSession(configuration: config)
    }

    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim {
        try await json(endpoint: endpoint, path: "/api/v1/access/join", method: "POST", token: nil,
                       body: try JSONSerialization.data(withJSONObject: ["password": password, "device_name": name]),
                       deviceKind: nativeDeviceKind)
    }

    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device {
        try await sessionInfo(endpoint: endpoint, token: token).device
    }

    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionPayload {
        imagePreviews.maintenance()
        let request = ForegroundHTTP.request(endpoint.route(path: "/api/v1/session"), token: token)
        let (data, response) = try await session.data(for: request, delegate: NoTransferRedirect())
        var payload: SessionPayload = try decode(data, response, authenticated: true)
        if let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
           let value = object["time_zone"] {
            // Empty represents malformed metadata; nil specifically means an older server.
            payload.time_zone = value as? String ?? ""
        }
        guard payload.max_file_bytes.map(FileLimitFormat.valid) ?? true else { throw ClientError.invalidResponse }
        let headers = response as? HTTPURLResponse
        payload.supportsHistory = headers?.value(forHTTPHeaderField: "X-Ferry-History") == "1"
        payload.supportsPreviewDismissal = headers?.value(forHTTPHeaderField: "X-Ferry-Preview-Dismissal") == "1"
        payload.supportsTextHistory = headers?.value(forHTTPHeaderField: "X-Ferry-Text-History") == "1"
        payload.supportsMessageForward = headers?.value(forHTTPHeaderField: "X-Ferry-Message-Forward") == "1"
        payload.supportsImageLimit = headers?.value(forHTTPHeaderField: "X-Ferry-Image-Limit") == "1"
        payload.supportsImagePreviews = headers?.value(forHTTPHeaderField: "X-Ferry-Image-Previews") == "1"
        guard payload.max_image_bytes.map(ImageLimitFormat.valid) ?? !payload.supportsImageLimit else { throw ClientError.invalidResponse }
        payload.senderNames = headers?.value(forHTTPHeaderField: "X-Ferry-Sender-Names") == "1"
        payload.senderPhotos = headers?.value(forHTTPHeaderField: "X-Ferry-Sender-Photos") == "1"
        payload.replies = headers?.value(forHTTPHeaderField: "X-Ferry-Replies") == "1"
        payload.replyGroups = headers?.value(forHTTPHeaderField: "X-Ferry-Reply-Groups") == "1"
        return payload
    }

    func setDeviceName(endpoint: ServerEndpoint, token: String, device: String, name: String?) async throws {
        guard ProfileIdentity.validID(device) else { throw ClientError.invalidResponse }
        let body = try name.map { try JSONSerialization.data(withJSONObject: ["name": $0]) }
        let data = try await profileWrite(endpoint: endpoint, token: token, path: "/api/v1/devices/\(device)/name", body: body, type: "application/json")
        if let name {
            struct Receipt: Decodable { let display_name: String }
            guard let receipt = try? JSONDecoder().decode(Receipt.self, from: data), receipt.display_name == name else { throw ClientError.invalidResponse }
        }
    }

    func setDevicePhoto(endpoint: ServerEndpoint, token: String, device: String, jpeg: Data?) async throws {
        guard ProfileIdentity.validID(device), (jpeg?.count ?? 0) <= 256 << 10 else { throw ClientError.invalidResponse }
        let data = try await profileWrite(endpoint: endpoint, token: token, path: "/api/v1/devices/\(device)/photo", body: jpeg, type: "image/jpeg")
        if jpeg != nil {
            struct Receipt: Decodable { let photo: String }
            guard let receipt = try? JSONDecoder().decode(Receipt.self, from: data), ProfileIdentity.validPhoto(receipt.photo) else { throw ClientError.invalidResponse }
        }
    }

    func devicePhoto(endpoint: ServerEndpoint, token: String, device: String) async throws -> Data {
        guard ProfileIdentity.validID(device) else { throw ClientError.invalidResponse }
        let request = ForegroundHTTP.request(endpoint.route(path: "/api/v1/devices/\(device)/photo"), token: token)
        let file = try await ForegroundHTTP.fetch(request, session: session, name: "photo", limit: 256 << 10)
        return try withExtendedLifetime(file) { try Data(contentsOf: file.url) }
    }

    private func profileWrite(endpoint: ServerEndpoint, token: String, path: String, body: Data?, type: String) async throws -> Data {
        var request = ForegroundHTTP.request(endpoint.route(path: path), token: token)
        request.httpMethod = body == nil ? "DELETE" : "PUT"
        request.httpBody = body
        if body != nil { request.setValue(type, forHTTPHeaderField: "Content-Type") }
        let (data, response) = try await session.data(for: request, delegate: NoTransferRedirect())
        guard let http = response as? HTTPURLResponse else { throw ClientError.invalidResponse }
        guard http.statusCode == (body == nil ? 204 : 200) else {
            if http.statusCode == 401 { throw ClientError.unauthorized }
            let envelope = try? JSONDecoder().decode(APIErrorEnvelope.self, from: data)
            throw FerryAPIError(status: http.statusCode, code: envelope?.error.code ?? "", message: envelope?.error.message ?? "Profile could not be updated.")
        }
        return data
    }

    func devices(endpoint: ServerEndpoint, token: String) async throws -> [ConnectedDevice] {
        let request = ForegroundHTTP.request(endpoint.route(path: "/api/v1/devices"), token: token)
        let (data, response) = try await session.data(for: request, delegate: NoTransferRedirect())
        guard let http = response as? HTTPURLResponse else { throw ClientError.invalidResponse }
        if http.statusCode == 401 { throw ClientError.unauthorized }
        guard http.statusCode == 200 else { throw TransferIssue("Devices are unavailable on this server.") }
        return try DeviceJSON.list(data)
    }

    func serverStorage(endpoint: ServerEndpoint, token: String) async throws -> ServerStorage {
        var request = ForegroundHTTP.request(endpoint.route(path: "/api/v1/server/storage"), token: token)
        request.timeoutInterval = 10
        let file = try await ForegroundHTTP.fetch(request, session: session, name: "storage", limit: 4096, timeout: 10)
        return try withExtendedLifetime(file) { try JSONDecoder().decode(ServerStorage.self, from: Data(contentsOf: file.url)) }
    }

    /// nil reads the policy; an explicitly empty password removes the shared join barrier.
    func accessPolicy(endpoint: ServerEndpoint, token: String, password: String?) async throws -> AccessPolicy {
        try await json(endpoint: endpoint, path: "/api/v1/settings/access", method: password == nil ? "GET" : "PUT", token: token,
                       body: try password.map { try JSONSerialization.data(withJSONObject: ["password": $0]) })
    }

    func notificationArrivals(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        guard after >= 0, afterRetraction >= 0 else { throw ClientError.invalidResponse }
        return try await json(endpoint: endpoint, path: "/api/v1/messages", token: token,
            query: [.init(name: "live_only", value: "1"), .init(name: "after", value: String(after)),
                    .init(name: "after_retraction", value: String(afterRetraction)), .init(name: "limit", value: String(NotifyRules.pageSize))])
    }

    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64 = 0, afterEdit: Int64 = 0) async throws -> MessagesPage {
        try await json(endpoint: endpoint, path: "/api/v1/messages", token: token,
                       query: [URLQueryItem(name: "after", value: String(after)), URLQueryItem(name: "limit", value: String(MessagesPage.limit)), URLQueryItem(name: "after_retraction", value: String(afterRetraction)), URLQueryItem(name: "after_edit", value: String(afterEdit))])
    }

    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64, afterFavorite: Int64) async throws -> MessagesPage {
        try await messages(endpoint: endpoint, token: token, after: after, afterRetraction: afterRetraction,
                           afterEdit: afterEdit, afterFavorite: afterFavorite, liveOnly: false)
    }

    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64, afterFavorite: Int64, liveOnly: Bool) async throws -> MessagesPage {
        try await messages(endpoint: endpoint, token: token, after: after, afterRetraction: afterRetraction, afterEdit: afterEdit, afterFavorite: afterFavorite, liveOnly: liveOnly, afterTag: nil)
    }

    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64, afterFavorite: Int64, liveOnly: Bool, afterTag: Int64?) async throws -> MessagesPage {
        var query: [URLQueryItem] = [.init(name: "after", value: String(after)), .init(name: "limit", value: String(MessagesPage.limit)),
            .init(name: "after_retraction", value: String(afterRetraction)), .init(name: "after_edit", value: String(afterEdit)),
            .init(name: "after_favorite", value: String(afterFavorite))]
        if liveOnly { query.append(.init(name: "live_only", value: "1")) }
        if let afterTag { query.append(.init(name: "after_tag", value: String(afterTag))) }
        return try await json(endpoint: endpoint, path: "/api/v1/messages", token: token, query: query)
    }

    func setFavorite(endpoint: ServerEndpoint, token: String, id: String, value: Bool) async throws -> FavoriteChange {
        guard ProfileIdentity.validID(id) else { throw ClientError.invalidResponse }
        let receipt: FavoriteChange = try await json(endpoint: endpoint, path: "/api/v1/messages/\(id)/favorite", method: "PUT", token: token,
            body: try JSONSerialization.data(withJSONObject: ["favorite": value]), structuredError: true)
        guard receipt.id == id, receipt.favorite == value, receipt.sequence >= 0, !value || receipt.sequence > 0 else { throw ClientError.invalidResponse }
        return receipt
    }

    func editText(endpoint: ServerEndpoint, token: String, original: MessagePayload, text: String) async throws -> MessagePayload {
        guard ProfileIdentity.validID(original.id), original.kind == .text else { throw ClientError.invalidResponse }
        return try await json(endpoint: endpoint, path: "/api/v1/messages/\(original.id)/text", method: "PUT", token: token,
                       body: try JSONSerialization.data(withJSONObject: ["text": text, "expected_edit_sequence": original.editSequence]), structuredError: true)
    }

    func message(endpoint: ServerEndpoint, token: String, sequence: Int64) async throws -> MessagePayload? {
        try await message(endpoint: endpoint, token: token, sequence: sequence, liveOnly: false)
    }

    func message(endpoint: ServerEndpoint, token: String, sequence: Int64, liveOnly: Bool) async throws -> MessagePayload? {
        guard sequence > 0 else { throw ClientError.invalidResponse }
        var query: [URLQueryItem] = [.init(name: "after", value: String(max(0, sequence - 1))), .init(name: "limit", value: "1"),
            .init(name: "after_retraction", value: "0"), .init(name: "after_edit", value: "0")]
        if liveOnly { query.append(.init(name: "live_only", value: "1")) }
        let page: MessagesPage = try await json(endpoint: endpoint, path: "/api/v1/messages", token: token, query: query)
        return page.messages.first { $0.sequence == sequence }
    }

    func retract(endpoint: ServerEndpoint, token: String, id: String) async throws {
        struct Receipt: Decodable { let retracted_id: String }
        let _: Receipt = try await json(endpoint: endpoint, path: "/api/v1/messages/\(id)", method: "DELETE", token: token)
    }

    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        try await sendText(endpoint: endpoint, token: token, text: text, expiresIn: nil)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Int?) async throws -> MessagePayload {
        try await json(endpoint: endpoint, path: "/api/v1/messages/text", method: "POST", token: token,
                       body: try MessageExpiry.textBody(text, expiresIn: expiresIn))
    }

    func sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Int?, replyTo: String, replyGroup: Bool) async throws -> MessagePayload {
        guard TimelineJSON.hex(replyTo) else { throw ClientError.invalidResponse }
        return try await json(endpoint: endpoint, path: "/api/v1/messages/text", method: "POST", token: token,
                              body: try MessageExpiry.textBody(text, expiresIn: expiresIn, replyTo: replyTo, replyGroup: replyGroup))
    }

    func multipartBody(_ file: SelectedFile, boundary: String) async throws -> TransferFile {
        let header = Data("--\(boundary)\r\nContent-Disposition: form-data; name=\"file\"; filename=\"\(safeFilename(file.name))\"\r\nContent-Type: \(safeMediaType(file.mediaType))\r\n\r\n".utf8)
        return try await TransferIO.multipart(file, header: header, trailer: Data("\r\n--\(boundary)--\r\n".utf8))
    }

    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload {
        try await sendFile(endpoint: endpoint, token: token, file: file, progress: { _, _ in })
    }

    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile, progress: @escaping @Sendable (Int64, Int64) -> Void) async throws -> MessagePayload {
        let boundary = "Ferry-\(UUID().uuidString)"
        let body = try await multipartBody(file, boundary: boundary)
        defer { withExtendedLifetime(body) {} }
        try Task.checkCancellation()
        var request = ForegroundHTTP.request(endpoint.route(path: "/api/v1/messages/file"), token: token)
        request.timeoutInterval = 75
        request.httpMethod = "POST"
        request.setValue("multipart/form-data; boundary=\(boundary)", forHTTPHeaderField: "Content-Type")
        if let batch = file.batchID { request.setValue(batch, forHTTPHeaderField: "X-Ferry-Batch-ID") }
        if let expiresIn = file.expiresIn { request.setValue(try MessageExpiry.header(expiresIn), forHTTPHeaderField: "X-Ferry-Expires-In") }
        let (data, response) = try await session.upload(for: request, fromFile: body.url, delegate: UploadProgressDelegate(report: progress))
        let message: MessagePayload = try decode(data, response, authenticated: true)
        guard message.file?.size == file.size else { throw ClientError.invalidResponse }
        return message
    }

    /// Preview bytes are bounded even if the server omits or lies about Content-Length.
    func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data {
        let request = ForegroundHTTP.request(endpoint.route(path: path), token: token)
        let file = try await ForegroundHTTP.fetch(request, session: session, name: "preview", limit: Int64(FileInfo.previewLimit))
        return try withExtendedLifetime(file) { try Data(contentsOf: file.url) }
    }

    func download(endpoint: ServerEndpoint, token: String, file: FileInfo) async throws -> TransferFile {
        let request = ForegroundHTTP.request(endpoint.route(path: file.downloadURL), token: token)
        return try await ForegroundHTTP.fetch(request, session: session, name: file.name,
                                              limit: TransferIO.fileLimit, expected: file.size)
    }

    func manifest(endpoint: ServerEndpoint, token: String, after: Int64, revision: String?) async throws -> ArchivePage {
        var query: [URLQueryItem] = [.init(name: "after", value: String(after)), .init(name: "limit", value: "16")]
        if let revision { query.append(.init(name: "revision", value: revision)) }
        let file = try await ForegroundHTTP.fetch(ForegroundHTTP.request(endpoint.route(path: "/api/v1/export", queryItems: query), token: token),
                                                 session: session, name: "manifest", limit: 8 << 20)
        let data = try withExtendedLifetime(file) { try Data(contentsOf: file.url) }
        let page = try JSONDecoder().decode(ArchivePage.self, from: data)
        try page.validate(after: after, revision: revision)
        return page
    }

    func linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String) async throws -> LinkPreviewPayload {
        guard ArchivePage.validID(id), url.utf8.count <= 4096 else { throw ClientError.invalidResponse }
        var request = ForegroundHTTP.request(endpoint.route(path: "/api/v1/messages/\(id)/link-preview"), token: token)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONEncoder().encode(["url": url])
        // Bound the envelope (including base64) on the wire, even without Content-Length.
        let response = try await ForegroundHTTP.fetch(request, session: session, name: "preview", limit: 384 << 10)
        return try withExtendedLifetime(response) { try JSONDecoder().decode(LinkPreviewPayload.self, from: Data(contentsOf: response.url)) }
    }

    func history(endpoint: ServerEndpoint, token: String, favorites: Bool, before: Int64) async throws -> HistorySnapshot {
        guard before >= 0 else { throw ClientError.invalidResponse }
        // The newest page omits `before`: the server reads an explicit 0 as a malformed cursor.
        let query: [URLQueryItem] = [.init(name: "history", value: favorites ? "favorites" : "timeline")]
            + (before > 0 ? [.init(name: "before", value: String(before))] : [])
            + [.init(name: "limit", value: String(HistoryResults.limit))]
        let request = ForegroundHTTP.request(endpoint.route(path: "/api/v1/messages", queryItems: query), token: token)
        let owner = try await ForegroundHTTP.fetch(request, session: session, name: "history", limit: 24 << 20)
        let data = try withExtendedLifetime(owner) { try Data(contentsOf: owner.url) }
        let snapshot: HistorySnapshot
        do { snapshot = try JSONDecoder().decode(HistorySnapshot.self, from: data) }
        catch DecodingError.keyNotFound(_, _) {
            // Only a well-formed plain feed with neither snapshot key can select compatibility mode.
            if let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any], object["next_before"] == nil,
               object["has_more"] == nil, (try? JSONDecoder().decode(MessagesPage.self, from: data)) != nil { throw ClientError.plainFeedOnly }
            throw ClientError.invalidResponse
        }
        try snapshot.validate(before: before, favoritesOnly: favorites)
        return snapshot
    }

    func search(endpoint: ServerEndpoint, token: String, term: String, kind: HistoryFilter, before: Int64) async throws -> HistoryResults {
        try await search(endpoint: endpoint, token: token, term: term, kind: kind, tag: nil, before: before)
    }

    func search(endpoint: ServerEndpoint, token: String, term: String, kind: HistoryFilter, tag: String?, before: Int64) async throws -> HistoryResults {
        try await search(endpoint: endpoint, token: token, term: term, kinds: kind == .all ? [] : [kind], tags: tag.map { [$0] } ?? [], before: before)
    }

    func search(endpoint: ServerEndpoint, token: String, term: String, kinds: [HistoryFilter], tags: [String], before: Int64) async throws -> HistoryResults {
        let term = term.trimmingCharacters(in: .whitespacesAndNewlines)
        guard term.utf8.count <= 256, !term.isEmpty || !kinds.isEmpty || !tags.isEmpty, before >= 0,
              !kinds.contains(.all), Set(kinds).count == kinds.count, tags.count <= TagJSON.maxTags,
              Set(tags).count == tags.count, tags.allSatisfy(ProfileIdentity.validID) else { throw TransferIssue("Choose valid filters and up to 256 UTF-8 bytes.") }
        var query: [URLQueryItem] = term.isEmpty && !tags.isEmpty ? [] : [.init(name: "q", value: term)]
        query += (kinds.isEmpty ? [.all] : kinds).map { .init(name: "kind", value: $0.rawValue) }
        query += [.init(name: "before", value: String(before)), .init(name: "limit", value: String(HistoryResults.limit))]
        query += tags.map { .init(name: "tag", value: $0) }
        let result: HistoryResults = try await json(endpoint: endpoint, path: "/api/v1/search", token: token, query: query)
        try result.validate(before: before)
        return result
    }

    func groupZip(endpoint: ServerEndpoint, token: String, batch: String, ids: [String]) async throws -> TransferFile {
        guard ProfileIdentity.validID(batch), !ids.isEmpty, ids.count <= 200, ids.allSatisfy(ProfileIdentity.validID), Set(ids).count == ids.count else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.route(path: "/api/v1/export/group-zip-link"), method: "POST", token: token,
            body: try JSONSerialization.data(withJSONObject: ["batch_id": batch, "message_ids": ids]))
        let path = try ExportGrant.path(try await SmallJSON.exchange(request, session: session, expecting: 201))
        guard !path.hasSuffix("/" + token) else { throw ClientError.invalidResponse }
        let file = try await ForegroundHTTP.fetch(Self.zipDownloadRequest(endpoint, path: path), session: session,
            name: "Ferry-group.zip", limit: TransferIO.fileLimit * 200 + (64 << 20))
        try ExportGrant.requireSealed(file)
        return file
    }

    func fileLimit(endpoint: ServerEndpoint, token: String) async throws -> Int64 {
        let reply: FileLimitReply = try await json(endpoint: endpoint, path: "/api/v1/settings/file-limit", token: token, structuredError: true)
        guard FileLimitFormat.valid(reply.max_file_bytes) else { throw ClientError.invalidResponse }
        return reply.max_file_bytes
    }

    func setFileLimit(endpoint: ServerEndpoint, token: String, bytes: Int64, expected: Int64) async throws -> Int64 {
        guard FileLimitFormat.valid(bytes), FileLimitFormat.valid(expected) else { throw TransferIssue(FileLimitFormat.rangeMessage) }
        let reply: FileLimitReply = try await json(endpoint: endpoint, path: "/api/v1/settings/file-limit", method: "PUT", token: token,
            body: try JSONSerialization.data(withJSONObject: ["max_file_bytes": bytes, "expected_max_file_bytes": expected]), structuredError: true)
        guard reply.max_file_bytes == bytes else { throw ClientError.invalidResponse }
        return reply.max_file_bytes
    }
    private struct FileLimitReply: Decodable { let max_file_bytes: Int64 }

    /// The server-wide link preview switch.
    func linkPreviews(endpoint: ServerEndpoint, token: String) async throws -> Bool {
        let reply: LinkPreviewsReply = try await json(endpoint: endpoint, path: "/api/v1/settings/link-previews", token: token, structuredError: true)
        return reply.enabled
    }

    func setLinkPreviews(endpoint: ServerEndpoint, token: String, enabled: Bool) async throws -> Bool {
        let reply: LinkPreviewsReply = try await json(endpoint: endpoint, path: "/api/v1/settings/link-previews", method: "PUT", token: token,
            body: try JSONSerialization.data(withJSONObject: ["enabled": enabled]), structuredError: true)
        guard reply.enabled == enabled else { throw ClientError.invalidResponse }
        return reply.enabled
    }
    private struct LinkPreviewsReply: Decodable { let enabled: Bool }

    private func json<T: Decodable>(endpoint: ServerEndpoint, path: String, method: String = "GET", token: String?,
                                    query: [URLQueryItem] = [], body: Data? = nil,
                                    contentType: String = "application/json",
                                    deviceKind: String? = nil, structuredError: Bool = false) async throws -> T {
        var parts = URLComponents(url: endpoint.route(path: path, queryItems: query), resolvingAgainstBaseURL: false)!
        parts.percentEncodedQuery = parts.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        guard let url = parts.url else { throw ClientError.invalidResponse }
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.httpBody = body
        request.cachePolicy = .reloadIgnoringLocalCacheData
        if body != nil { request.setValue(contentType, forHTTPHeaderField: "Content-Type") }
        if let token { request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        if let deviceKind { request.setValue(deviceKind, forHTTPHeaderField: "X-Ferry-Device-Kind") }
        let (data, response) = try await session.data(for: request)
        return try decode(data, response, authenticated: token != nil, structuredError: structuredError)
    }

    private func decode<T: Decodable>(_ data: Data, _ response: URLResponse, authenticated: Bool, structuredError: Bool = false) throws -> T {
        guard let response = response as? HTTPURLResponse else { throw ClientError.invalidResponse }
        guard (200..<300).contains(response.statusCode) else {
            if response.statusCode == 401, authenticated { throw ClientError.unauthorized }
            if let envelope = try? JSONDecoder().decode(APIErrorEnvelope.self, from: data) {
                if structuredError { throw FerryAPIError(status: response.statusCode, code: envelope.error.code, message: envelope.error.message) }
                throw ClientError.rejected(envelope.error.message)
            }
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

// Existing service doubles and older integrations retain their feed implementation.
extension FerryServicing {
    func agentProgress(endpoint: ServerEndpoint, token: String, timeline: String, epoch: String?, after: Int64?) async throws -> AgentProgressView { throw FerryClient.ClientError.invalidResponse }
    func submitInteraction(endpoint: ServerEndpoint, token: String, timeline: String, body: Data, id: String) async throws -> AIReceipt { throw TransferIssue("Agent interactions are unavailable.") }
    func interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String) async throws -> AIReceipt { throw TransferIssue("Agent interactions are unavailable.") }
    func localAI(endpoint: ServerEndpoint, token: String, enabled: Bool?, revision: String?) async throws -> LocalAIStatus { throw TransferIssue("AI compatibility is unavailable.") }
    func notificationArrivals(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        throw TransferIssue("Notifications are unavailable.")
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Int?, replyTo: String, replyGroup: Bool) async throws -> MessagePayload {
        throw TransferIssue("Replies are not supported by this client adapter.")
    }

    func integrations(endpoint: ServerEndpoint, token: String) async throws -> [IntegrationToken] { throw TransferIssue("Tokens are unavailable on this server.") }
    func createIntegration(endpoint: ServerEndpoint, token: String, name: String, scope: TokenScope, timeline: String?) async throws -> IssuedToken { throw TransferIssue("Tokens are unavailable on this server.") }
    func regenerateIntegration(endpoint: ServerEndpoint, token: String, id: String) async throws -> IssuedToken { throw TransferIssue("Tokens are unavailable on this server.") }
    func revokeIntegration(endpoint: ServerEndpoint, token: String, id: String) async throws { throw TransferIssue("Tokens are unavailable on this server.") }

    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile, progress: @escaping @Sendable (Int64, Int64) -> Void) async throws -> MessagePayload {
        try await sendFile(endpoint: endpoint, token: token, file: file)
    }

    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64, afterFavorite: Int64, liveOnly: Bool) async throws -> MessagesPage {
        try await messages(endpoint: endpoint, token: token, after: after, afterRetraction: afterRetraction, afterEdit: afterEdit, afterFavorite: afterFavorite)
    }
    func message(endpoint: ServerEndpoint, token: String, sequence: Int64, liveOnly: Bool) async throws -> MessagePayload? {
        try await message(endpoint: endpoint, token: token, sequence: sequence)
    }
    func playbackURL(endpoint: ServerEndpoint, token: String, id: String, file: FileInfo) async throws -> URL {
        throw TransferIssue("Playback is unavailable on this server.")
    }
    func linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String) async throws -> LinkPreviewPayload {
        throw FerryClient.ClientError.invalidResponse
    }
    func linkPreviews(endpoint: ServerEndpoint, token: String) async throws -> Bool { false }
    func setLinkPreviews(endpoint: ServerEndpoint, token: String, enabled: Bool) async throws -> Bool {
        throw TransferIssue("This server does not offer link previews.")
    }
    func exportZip(endpoint: ServerEndpoint, token: String, name: String, progress: @escaping @Sendable (Int64) -> Void) async throws -> TransferFile {
        throw TransferIssue("ZIP export is unavailable on this server.")
    }
    func manifest(endpoint: ServerEndpoint, token: String, after: Int64, revision: String?) async throws -> ArchivePage {
        throw TransferIssue("Folder export is unavailable on this server.")
    }
    func history(endpoint: ServerEndpoint, token: String, favorites: Bool, before: Int64) async throws -> HistorySnapshot {
        throw FerryClient.ClientError.plainFeedOnly
    }
    func search(endpoint: ServerEndpoint, token: String, term: String, kind: HistoryFilter, before: Int64) async throws -> HistoryResults {
        throw TransferIssue("Search is unavailable on this server.")
    }
    func groupZip(endpoint: ServerEndpoint, token: String, batch: String, ids: [String]) async throws -> TransferFile {
        throw TransferIssue("Group ZIP is unavailable on this server.")
    }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64, afterFavorite: Int64) async throws -> MessagesPage {
        try await messages(endpoint: endpoint, token: token, after: after, afterRetraction: afterRetraction, afterEdit: afterEdit)
    }
    func setFavorite(endpoint: ServerEndpoint, token: String, id: String, value: Bool) async throws -> FavoriteChange {
        throw TransferIssue("This server does not support favorites yet.")
    }
}

extension FerryServicing {
    func timelines(endpoint: ServerEndpoint, token: String) async throws -> [TimelineInfo] { throw FerryClient.ClientError.invalidResponse }
    func timelineDetail(endpoint: ServerEndpoint, token: String, id: String) async throws -> TimelineDetail { throw FerryClient.ClientError.invalidResponse }
    func clearTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String) async throws -> Int64 { throw FerryClient.ClientError.invalidResponse }
    func createTimeline(endpoint: ServerEndpoint, token: String, name: String) async throws -> TimelineInfo { throw FerryClient.ClientError.invalidResponse }
    func renameTimeline(endpoint: ServerEndpoint, token: String, id: String, name: String, expectedName: String) async throws -> TimelineInfo { throw FerryClient.ClientError.invalidResponse }
    func removeTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String) async throws -> Int64 { throw FerryClient.ClientError.invalidResponse }
}

extension FerryServicing {
    func revokeDevice(endpoint: ServerEndpoint, token: String, id: String) async throws { throw FerryClient.ClientError.invalidResponse }
}

extension FerryClient {
    func revokeDevice(endpoint: ServerEndpoint, token: String, id: String) async throws {
        guard ProfileIdentity.validID(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/devices/\(id)"), method: "DELETE", token: token)
        _ = try await SmallJSON.exchange(request, session: session, expecting: 204)
    }
}

extension FerryServicing {
    func retention(endpoint: ServerEndpoint, token: String, id: String, seconds: Int?) async throws -> RetentionPreview { throw FerryClient.ClientError.invalidResponse }
    func setRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Int?, expected: Int?) async throws -> Int? { throw FerryClient.ClientError.invalidResponse }
    func sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Int?) async throws -> MessagePayload {
        try await sendText(endpoint: endpoint, token: token, text: text)
    }
}

extension FerryServicing {
    func tags(endpoint: ServerEndpoint, token: String) async throws -> TagCatalog { throw FerryAPIError(status: 404, code: "not_found", message: "Tags are unavailable on this server.") }
    func createTag(endpoint: ServerEndpoint, token: String, draft: TagDraft) async throws -> TagInfo { throw FerryAPIError(status: 404, code: "not_found", message: "Tags are unavailable on this server.") }
    func updateTag(endpoint: ServerEndpoint, token: String, id: String, update: TagUpdate, expectedRevision: String) async throws -> TagSaved { throw FerryAPIError(status: 404, code: "not_found", message: "Tags are unavailable on this server.") }
    func deleteTag(endpoint: ServerEndpoint, token: String, id: String, expectedRevision: String) async throws -> Int64 { throw FerryAPIError(status: 404, code: "not_found", message: "Tags are unavailable on this server.") }
    func tagUsage(endpoint: ServerEndpoint, token: String, id: String) async throws -> TagUsage { throw FerryAPIError(status: 404, code: "not_found", message: "Tags are unavailable on this server.") }
    func setMessageTags(endpoint: ServerEndpoint, token: String, ids: [String], add: [String], remove: [String]) async throws -> [TagChange] { throw FerryAPIError(status: 404, code: "not_found", message: "Tags are unavailable on this server.") }
    func copyTags(endpoint: ServerEndpoint, token: String, expectedRevision: String, from: String, to: String, ids: [String]) async throws -> TagCopyResult { throw FerryAPIError(status: 404, code: "not_found", message: "Tags are unavailable on this server.") }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64, afterFavorite: Int64, liveOnly: Bool, afterTag: Int64?) async throws -> MessagesPage {
        try await messages(endpoint: endpoint, token: token, after: after, afterRetraction: afterRetraction, afterEdit: afterEdit, afterFavorite: afterFavorite, liveOnly: liveOnly)
    }
}

extension FerryServicing {
    func search(endpoint: ServerEndpoint, token: String, term: String, kind: HistoryFilter, tag: String?, before: Int64) async throws -> HistoryResults {
        guard tag == nil else { throw TransferIssue("Tag search is unavailable.") }
        return try await search(endpoint: endpoint, token: token, term: term, kind: kind, before: before)
    }
}

extension FerryServicing {
    func search(endpoint: ServerEndpoint, token: String, term: String, kinds: [HistoryFilter], tags: [String], before: Int64) async throws -> HistoryResults {
        guard kinds.count <= 1, tags.count <= 1 else { throw TransferIssue("Several filters are unavailable.") }
        return try await search(endpoint: endpoint, token: token, term: term, kind: kinds.first ?? .all, tag: tags.first, before: before)
    }
}

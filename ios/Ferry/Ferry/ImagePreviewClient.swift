import Foundation

extension FerryClient {
    func thumbnail(endpoint: ServerEndpoint, token: String, message: MessagePayload) async throws -> Data {
        guard let file = message.file, file.canPreview, ProfileIdentity.validID(message.id),
              file.downloadURL == "/api/v1/files/\(message.id)" else { throw ClientError.invalidResponse }
        let scope = ImagePreviewDisk.scope(origin: endpoint.origin, token: token)
        return try await imagePreviews.load(scope: scope, id: message.id,
            validate: { ids in try await validateImagePreviews(endpoint: endpoint, token: token, ids: ids) }) {
                let request = ForegroundHTTP.request(endpoint.route(path: "/api/v1/files/\(message.id)/thumbnail"), token: token)
                return try await Self.fetchThumbnail(request, session: session)
            }
    }

    func reconcileImagePreviews(endpoint: ServerEndpoint, token: String, ids: Set<String>) async throws -> Set<String> {
        try await imagePreviews.reconcile(scope: ImagePreviewDisk.scope(origin: endpoint.origin, token: token),
            ids: ids, force: true) { batch in
                try await validateImagePreviews(endpoint: endpoint, token: token, ids: batch)
            }
    }
    func pauseImagePreviews() { imagePreviews.pause() }
    func forgetImagePreview(endpoint: ServerEndpoint, token: String, id: String) {
        imagePreviews.forget(scope: ImagePreviewDisk.scope(origin: endpoint.origin, token: token), id: id)
    }
    func retireImagePreviews(endpoint: ServerEndpoint, token: String) {
        imagePreviews.retire(scope: ImagePreviewDisk.scope(origin: endpoint.origin, token: token))
    }

    private func validateImagePreviews(endpoint: ServerEndpoint, token: String, ids: [String]) async throws -> Set<String> {
        guard ids.count <= 256, ids.allSatisfy(ProfileIdentity.validID) else { throw ClientError.invalidResponse }
        let body = try JSONEncoder().encode(["ids": ids])
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/image-previews/validate"),
            method: "POST", token: token, body: body)
        let data = try await SmallJSON.exchange(request, session: session, expecting: 200, limit: 16 << 10)
        struct Reply: Decodable { let valid_ids: [String] }
        let reply = try JSONDecoder().decode(Reply.self, from: data).valid_ids
        let result = Set(reply)
        guard result.count == reply.count, result.isSubset(of: Set(ids)) else { throw ClientError.invalidResponse }
        return result
    }

    nonisolated private static func validPreviewDate(_ value: String) -> Bool {
        let formatter = ISO8601DateFormatter()
        if formatter.date(from: value) != nil { return true }
        formatter.formatOptions.insert(.withFractionalSeconds)
        return formatter.date(from: value) != nil
    }

    /// Stream a bounded response without letting URLSession's HTTP cache retain private image bytes.
    @concurrent private static func fetchThumbnail(_ request: URLRequest, session: URLSession) async throws -> ImagePreviewDownload {
        let config = session.configuration
        guard config.identifier == nil else { throw ClientError.invalidResponse }
        config.urlCache = nil; config.urlCredentialStorage = nil; config.httpCookieStorage = nil
        let transport = URLSession(configuration: config)
        defer { transport.invalidateAndCancel() }
        let (bytes, response) = try await transport.bytes(for: request, delegate: NoTransferRedirect())
        defer { bytes.task.cancel() }
        guard let http = response as? HTTPURLResponse, http.url == request.url,
              http.expectedContentLength <= Int64(ImagePreviewDisk.maximumEntry) else { throw ClientError.invalidResponse }
        guard http.statusCode == 200 else {
            if http.statusCode == 401 { throw ClientError.unauthorized }
            throw TransferIssue("Could not load an image thumbnail. Open the image or save the original.")
        }
        guard http.mimeType?.lowercased() == "image/jpeg",
              let rawExpiry = http.value(forHTTPHeaderField: "X-Ferry-Preview-Expires-At"),
              validPreviewDate(rawExpiry),
              let rawAge = http.value(forHTTPHeaderField: "X-Ferry-Preview-Max-Age"),
              let age = TimeInterval(rawAge), age > 0, age <= ImagePreviewDisk.maximumAge else {
            throw ClientError.invalidResponse
        }
        let expires = Date().addingTimeInterval(age)
        var data = Data()
        for try await byte in bytes {
            guard data.count < ImagePreviewDisk.maximumEntry else { throw ClientError.invalidResponse }
            data.append(byte)
        }
        try Task.checkCancellation()
        guard !data.isEmpty, expires > Date() else { throw ClientError.invalidResponse }
        return ImagePreviewDownload(data: data, expires: expires)
    }
}

extension FerryServicing {
    func thumbnail(endpoint: ServerEndpoint, token: String, message: MessagePayload) async throws -> Data {
        throw TransferIssue("Update the Ferry server to load lightweight image previews.")
    }
    func reconcileImagePreviews(endpoint: ServerEndpoint, token: String, ids: Set<String>) async throws -> Set<String> { [] }
    func pauseImagePreviews() {}
    func forgetImagePreview(endpoint: ServerEndpoint, token: String, id: String) {}
    func retireImagePreviews(endpoint: ServerEndpoint, token: String) {}
}

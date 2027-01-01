import Foundation

@MainActor protocol FileUploading {
    var session: URLSession { get }
}

extension FileUploading {
    func upload<Receipt: Decodable>(endpoint: ServerEndpoint, token: String, file: SelectedFile,
                                     progress: @escaping @Sendable (Int64, Int64) -> Void) async throws -> Receipt {
        let boundary = "Ferry-\(UUID().uuidString)"
        let body = try await file.multipartBody(boundary: boundary)
        defer { withExtendedLifetime(body) {} }
        try Task.checkCancellation()
        var request = ForegroundHTTP.request(endpoint.route(path: "/api/v1/messages/file"), token: token)
        request.timeoutInterval = 75
        request.httpMethod = "POST"
        request.setValue("multipart/form-data; boundary=\(boundary)", forHTTPHeaderField: "Content-Type")
        if let batch = file.batchID { request.setValue(batch, forHTTPHeaderField: "X-Ferry-Batch-ID") }
        if let expiresIn = file.expiresIn { request.setValue(try MessageExpiry.header(expiresIn), forHTTPHeaderField: "X-Ferry-Expires-In") }
        let (data, response) = try await session.upload(for: request, fromFile: body.url, delegate: UploadProgressDelegate(report: progress))
        return try decode(data, response, authenticated: true)
    }

    func decode<T: Decodable>(_ data: Data, _ response: URLResponse, authenticated: Bool, structuredError: Bool = false) throws -> T {
        guard let response = response as? HTTPURLResponse else { throw FerryClientError.invalidResponse }
        guard (200..<300).contains(response.statusCode) else {
            if response.statusCode == 401, authenticated { throw FerryClientError.unauthorized }
            if let envelope = try? JSONDecoder().decode(APIErrorEnvelope.self, from: data) {
                if structuredError { throw FerryAPIError(status: response.statusCode, code: envelope.error.code, message: envelope.error.message) }
                throw FerryClientError.rejected(envelope.error.message)
            }
            throw FerryClientError.invalidResponse
        }
        do { return try JSONDecoder().decode(T.self, from: data) }
        catch { throw FerryClientError.invalidResponse }
    }
}

extension SelectedFile {
    /// The app and its extension build the same upload body. The app sends it itself, the
    /// extension leaves it to the system (`ShareOutbox`).
    @MainActor func multipartBody(boundary: String) async throws -> TransferFile {
        let header = Self.multipartHeader(boundary: boundary, name: name, mediaType: mediaType)
        return try await TransferIO.multipart(self, header: header, trailer: Self.multipartTrailer(boundary: boundary))
    }

    nonisolated static func multipartHeader(boundary: String, name: String, mediaType: String) -> Data {
        Data("--\(boundary)\r\nContent-Disposition: form-data; name=\"file\"; filename=\"\(safeFilename(name))\"\r\nContent-Type: \(safeMediaType(mediaType))\r\n\r\n".utf8)
    }

    nonisolated static func multipartTrailer(boundary: String) -> Data {
        Data("\r\n--\(boundary)--\r\n".utf8)
    }

    /// A media type goes into a multipart header line, so anything that could
    /// end that line or is not a plain `type/subtype` falls back to bytes.
    private nonisolated static func safeMediaType(_ value: String) -> String {
        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "!#$&^_.+-/"))
        guard value.split(separator: "/").count == 2, value.unicodeScalars.allSatisfy(allowed.contains) else {
            return "application/octet-stream"
        }
        return value
    }

    private nonisolated static func safeFilename(_ value: String) -> String {
        value.replacingOccurrences(of: "\\", with: "_").replacingOccurrences(of: "\"", with: "_")
            .replacingOccurrences(of: "\r", with: "_").replacingOccurrences(of: "\n", with: "_")
    }
}

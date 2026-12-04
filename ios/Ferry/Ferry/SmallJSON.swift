import Foundation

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

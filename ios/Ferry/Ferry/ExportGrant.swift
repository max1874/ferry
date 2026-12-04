import Foundation

nonisolated enum ExportGrant {
    static func path(_ data: Data) throws -> String {
        struct Link: Decodable { let url: String; let expires_at: String }
        guard let link = try? JSONDecoder().decode(Link.self, from: data),
              link.url.wholeMatch(of: /\/api\/v1\/export\/downloads\/[A-Za-z0-9_-]{43}/) != nil else {
            throw TransferIssue("Invalid ZIP ticket.")
        }
        return link.url
    }
    /// A failed streaming response must never be offered as a completed archive.
    static func requireSealed(_ file: TransferFile) throws {
        let input = try TransferIO.regularFile(file.url)
        defer { try? input.close() }
        let length = try input.seekToEnd()
        guard length >= 22 else { throw TransferIssue("The ZIP ended early.") }
        try input.seek(toOffset: length > 65_557 ? length - 65_557 : 0)
        let tail = [UInt8](try input.readToEnd() ?? Data())
        for index in stride(from: tail.count - 22, through: 0, by: -1) {
            guard Array(tail[index..<(index + 4)]) == [0x50, 0x4b, 0x05, 0x06] else { continue }
            let comment = Int(tail[index + 20]) | (Int(tail[index + 21]) << 8)
            if index + 22 + comment == tail.count { return }
        }
        throw TransferIssue("The ZIP ended early. Retry the export.")
    }
}

extension FerryClient {
    static func zipLinkRequest(_ endpoint: ServerEndpoint, token: String) -> URLRequest {
        SmallJSON.request(endpoint.route(path: "/api/v1/export/zip-link"), method: "POST", token: token)
    }
    static func zipDownloadRequest(_ endpoint: ServerEndpoint, path: String) -> URLRequest {
        var request = URLRequest(url: endpoint.route(path: path), cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 60)
        request.setValue("application/zip", forHTTPHeaderField: "Accept")
        request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        request.httpShouldHandleCookies = false
        return request
    }
    func exportZip(endpoint: ServerEndpoint, token: String, name: String, progress: @escaping @Sendable (Int64) -> Void) async throws -> TransferFile {
        let path = try ExportGrant.path(try await SmallJSON.exchange(Self.zipLinkRequest(endpoint, token: token), session: session, expecting: 201))
        guard !path.hasSuffix("/" + token) else { throw ClientError.invalidResponse }
        let file = try await ForegroundHTTP.fetch(Self.zipDownloadRequest(endpoint, path: path), session: session,
                                                  name: name, limit: .max, progress: progress)
        try ExportGrant.requireSealed(file)
        return file
    }
}

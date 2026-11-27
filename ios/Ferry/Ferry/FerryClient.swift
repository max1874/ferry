import Foundation
import UIKit

@MainActor
protocol FerryServicing {
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64, afterEdit: Int64?, afterFavorite: Int64?) async throws -> MessagesPage
    func editText(endpoint: ServerEndpoint, token: String, message: MessagePayload, text: String) async throws -> MessagePayload
    func favorite(endpoint: ServerEndpoint, token: String, id: String, value: Bool) async throws -> FavoriteChange
    func accessPolicy(endpoint: ServerEndpoint, token: String, password: String?) async throws -> AccessPolicy
    func retract(endpoint: ServerEndpoint, token: String, id: String) async throws
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload
    func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data
    func imagePreview(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data
}

struct FerryClient: FerryServicing {
    enum ClientError: LocalizedError, Equatable {
        case unauthorized
        case rejected(String)
        case invalidResponse

        var errorDescription: String? {
            switch self {
            case .unauthorized: "This device is no longer connected."
            case .rejected(let message): message
            case .invalidResponse: "The Ferry Server returned an invalid response."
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

    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device {
        let payload: SessionPayload = try await json(endpoint: endpoint, path: "/api/v1/session", token: token)
        return payload.device
    }

    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64 = 0,
                  afterEdit: Int64? = nil, afterFavorite: Int64? = nil) async throws -> MessagesPage {
        var query = [URLQueryItem(name: "after", value: String(after)), URLQueryItem(name: "limit", value: "200"),
                     URLQueryItem(name: "after_retraction", value: String(afterRetraction))]
        if let afterEdit { query.append(URLQueryItem(name: "after_edit", value: String(afterEdit))) }
        if let afterFavorite { query.append(URLQueryItem(name: "after_favorite", value: String(afterFavorite))) }
        return try await json(endpoint: endpoint, path: "/api/v1/messages", token: token, query: query)
    }

    func editText(endpoint: ServerEndpoint, token: String, message: MessagePayload, text: String) async throws -> MessagePayload {
        try await json(endpoint: endpoint, path: "/api/v1/messages/\(message.id)/text", method: "PUT", token: token,
                       body: try JSONSerialization.data(withJSONObject: ["text": text, "expected_edit_sequence": message.editSequence]))
    }

    func favorite(endpoint: ServerEndpoint, token: String, id: String, value: Bool) async throws -> FavoriteChange {
        try await json(endpoint: endpoint, path: "/api/v1/messages/\(id)/favorite", method: "PUT", token: token,
                       body: try JSONSerialization.data(withJSONObject: ["favorite": value]))
    }

    // nil reads the policy; an explicitly empty password removes the shared join barrier.
    func accessPolicy(endpoint: ServerEndpoint, token: String, password: String?) async throws -> AccessPolicy {
        try await json(endpoint: endpoint, path: "/api/v1/settings/access", method: password == nil ? "GET" : "PUT", token: token,
                       body: try password.map { try JSONSerialization.data(withJSONObject: ["password": $0]) })
    }

    func retract(endpoint: ServerEndpoint, token: String, id: String) async throws {
        struct Receipt: Decodable { let retracted_id: String }
        let _: Receipt = try await json(endpoint: endpoint, path: "/api/v1/messages/\(id)", method: "DELETE", token: token)
    }

    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        try await json(endpoint: endpoint, path: "/api/v1/messages/text", method: "POST", token: token,
                       body: try JSONSerialization.data(withJSONObject: ["text": text]))
    }

    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload {
        let data: Data
        switch file.contents {
        case .pasted(let pasted):
            guard pasted.count <= SelectedFile.maximumBytes else { throw ClientError.rejected("Files must be 64 MB or smaller.") }
            data = pasted
        case .file(let url):
            data = try await read(url)
        }
        try Task.checkCancellation()
        let boundary = "Ferry-\(UUID().uuidString)"
        var body = Data("--\(boundary)\r\nContent-Disposition: form-data; name=\"file\"; filename=\"\(safeFilename(file.name))\"\r\nContent-Type: \(safeMediaType(file.mediaType))\r\n\r\n".utf8)
        body.append(data)
        body.append(Data("\r\n--\(boundary)--\r\n".utf8))
        return try await json(endpoint: endpoint, path: "/api/v1/messages/file", method: "POST", token: token,
                              body: body, contentType: "multipart/form-data; boundary=\(boundary)", batchID: file.batchID)
    }

    func imagePreview(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data {
        var request = URLRequest(url: endpoint.url(path: path, queryItems: []))
        request.cachePolicy = .reloadIgnoringLocalCacheData
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        return try await Self.boundedPreview(session: session, request: request, limit: FileInfo.previewLimit)
    }

    @concurrent private static func boundedPreview(session: URLSession, request: URLRequest, limit: Int) async throws -> Data {
        let (bytes, response) = try await session.bytes(for: request)
        guard let response = response as? HTTPURLResponse else { throw ClientError.invalidResponse }
        if response.statusCode == 401 { throw ClientError.unauthorized }
        guard response.statusCode == 200, response.expectedContentLength <= limit else { throw ClientError.invalidResponse }
        var data = Data()
        for try await byte in bytes {
            guard data.count < limit else { throw ClientError.rejected("Image exceeds the preview limit.") }
            data.append(byte)
        }
        return data
    }

    /// Attachment bytes, not JSON: `download_url` is a server-supplied path and
    /// the endpoint owns the origin, so a message cannot point the App at a
    /// different host.
    func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data {
        var request = URLRequest(url: endpoint.url(path: path, queryItems: []))
        request.cachePolicy = .reloadIgnoringLocalCacheData
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let (data, response) = try await session.data(for: request)
        guard let response = response as? HTTPURLResponse else { throw ClientError.invalidResponse }
        guard (200..<300).contains(response.statusCode) else {
            if response.statusCode == 401 { throw ClientError.unauthorized }
            throw ClientError.invalidResponse
        }
        return data
    }

    private func json<T: Decodable>(endpoint: ServerEndpoint, path: String, method: String = "GET", token: String?,
                                    query: [URLQueryItem] = [], body: Data? = nil,
                                    contentType: String = "application/json",
                                    deviceKind: String? = nil, batchID: String? = nil) async throws -> T {
        var request = URLRequest(url: endpoint.url(path: path, queryItems: query))
        request.httpMethod = method
        request.httpBody = body
        request.cachePolicy = .reloadIgnoringLocalCacheData
        if body != nil { request.setValue(contentType, forHTTPHeaderField: "Content-Type") }
        if let token { request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        if let batchID { request.setValue(batchID, forHTTPHeaderField: "X-Ferry-Batch-ID") }
        if let deviceKind { request.setValue(deviceKind, forHTTPHeaderField: "X-Ferry-Device-Kind") }
        let (data, response) = try await session.data(for: request)
        guard let response = response as? HTTPURLResponse else { throw ClientError.invalidResponse }
        guard (200..<300).contains(response.statusCode) else {
            if response.statusCode == 401, token != nil { throw ClientError.unauthorized }
            if let envelope = try? JSONDecoder().decode(APIErrorEnvelope.self, from: data) { throw ClientError.rejected(envelope.error.message) }
            throw ClientError.invalidResponse
        }
        do { return try JSONDecoder().decode(T.self, from: data) }
        catch { throw ClientError.invalidResponse }
    }

    private func read(_ url: URL) async throws -> Data {
        let readTask = Task.detached(priority: .userInitiated) {
            let accessing = url.startAccessingSecurityScopedResource()
            defer { if accessing { url.stopAccessingSecurityScopedResource() } }
            let handle = try FileHandle(forReadingFrom: url)
            defer { try? handle.close() }
            var data = Data()
            while true {
                try Task.checkCancellation()
                guard let chunk = try handle.read(upToCount: 256 << 10), !chunk.isEmpty else { break }
                guard data.count + chunk.count <= SelectedFile.maximumBytes else {
                    throw ClientError.rejected("Files must be 64 MB or smaller.")
                }
                data.append(chunk)
            }
            return data
        }
        return try await withTaskCancellationHandler {
            try await readTask.value
        } onCancel: {
            readTask.cancel()
        }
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

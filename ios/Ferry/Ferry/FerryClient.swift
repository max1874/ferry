import Foundation
import UIKit

@MainActor
protocol FerryServicing {
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device
    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionPayload
    func fileLimit(endpoint: ServerEndpoint, token: String) async throws -> Int64
    func setFileLimit(endpoint: ServerEndpoint, token: String, bytes: Int64, expected: Int64) async throws -> Int64
    func download(endpoint: ServerEndpoint, token: String, file: FileInfo) async throws -> TransferFile
    func accessPolicy(endpoint: ServerEndpoint, token: String, password: String?) async throws -> AccessPolicy
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage
    func retract(endpoint: ServerEndpoint, token: String, id: String) async throws
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload
    func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data
}

struct FerryClient: FerryServicing {
    nonisolated enum ClientError: LocalizedError, Equatable {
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
        try await sessionInfo(endpoint: endpoint, token: token).device
    }

    func sessionInfo(endpoint: ServerEndpoint, token: String) async throws -> SessionPayload {
        let payload: SessionPayload = try await json(endpoint: endpoint, path: "/api/v1/session", token: token)
        guard payload.max_file_bytes.map(FileLimitFormat.valid) ?? true else { throw ClientError.invalidResponse }
        return payload
    }

    /// nil reads the policy; an explicitly empty password removes the shared join barrier.
    func accessPolicy(endpoint: ServerEndpoint, token: String, password: String?) async throws -> AccessPolicy {
        try await json(endpoint: endpoint, path: "/api/v1/settings/access", method: password == nil ? "GET" : "PUT", token: token,
                       body: try password.map { try JSONSerialization.data(withJSONObject: ["password": $0]) })
    }

    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64 = 0) async throws -> MessagesPage {
        try await json(endpoint: endpoint, path: "/api/v1/messages", token: token,
                       query: [URLQueryItem(name: "after", value: String(after)), URLQueryItem(name: "limit", value: String(MessagesPage.limit)), URLQueryItem(name: "after_retraction", value: String(afterRetraction)), URLQueryItem(name: "after_edit", value: "0")])
    }

    func retract(endpoint: ServerEndpoint, token: String, id: String) async throws {
        struct Receipt: Decodable { let retracted_id: String }
        let _: Receipt = try await json(endpoint: endpoint, path: "/api/v1/messages/\(id)", method: "DELETE", token: token)
    }

    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        try await json(endpoint: endpoint, path: "/api/v1/messages/text", method: "POST", token: token,
                       body: try JSONSerialization.data(withJSONObject: ["text": text]))
    }

    func multipartBody(_ file: SelectedFile, boundary: String) async throws -> TransferFile {
        let header = Data("--\(boundary)\r\nContent-Disposition: form-data; name=\"file\"; filename=\"\(safeFilename(file.name))\"\r\nContent-Type: \(safeMediaType(file.mediaType))\r\n\r\n".utf8)
        return try await TransferIO.multipart(file, header: header, trailer: Data("\r\n--\(boundary)--\r\n".utf8))
    }

    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload {
        let boundary = "Ferry-\(UUID().uuidString)"
        let body = try await multipartBody(file, boundary: boundary)
        defer { withExtendedLifetime(body) {} }
        try Task.checkCancellation()
        var request = ForegroundHTTP.request(endpoint.url(path: "/api/v1/messages/file"), token: token)
        request.timeoutInterval = 75
        request.httpMethod = "POST"
        request.setValue("multipart/form-data; boundary=\(boundary)", forHTTPHeaderField: "Content-Type")
        let (data, response) = try await session.upload(for: request, fromFile: body.url, delegate: NoTransferRedirect())
        let message: MessagePayload = try decode(data, response, authenticated: true)
        guard message.file?.size == file.size else { throw ClientError.invalidResponse }
        return message
    }

    /// Preview bytes are bounded even if the server omits or lies about Content-Length.
    func attachment(endpoint: ServerEndpoint, token: String, path: String) async throws -> Data {
        let request = ForegroundHTTP.request(endpoint.url(path: path), token: token)
        let file = try await ForegroundHTTP.fetch(request, session: session, name: "preview", limit: Int64(FileInfo.previewLimit))
        return try withExtendedLifetime(file) { try Data(contentsOf: file.url) }
    }

    func download(endpoint: ServerEndpoint, token: String, file: FileInfo) async throws -> TransferFile {
        let request = ForegroundHTTP.request(endpoint.url(path: file.downloadURL), token: token)
        return try await ForegroundHTTP.fetch(request, session: session, name: file.name,
                                              limit: TransferIO.fileLimit, expected: file.size)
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

    private func json<T: Decodable>(endpoint: ServerEndpoint, path: String, method: String = "GET", token: String?,
                                    query: [URLQueryItem] = [], body: Data? = nil,
                                    contentType: String = "application/json",
                                    deviceKind: String? = nil, structuredError: Bool = false) async throws -> T {
        var request = URLRequest(url: endpoint.url(path: path, queryItems: query))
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

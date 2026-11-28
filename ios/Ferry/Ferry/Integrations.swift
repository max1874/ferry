import Foundation

nonisolated enum TokenScope: String, Decodable, Sendable {
    case read, readWrite = "read_write", ai = "ai_bridge"
    var label: String {
        switch self { case .read: "Read only"; case .readWrite: "Read and write"; case .ai: "AI token" }
    }
}

/// Metadata only. A token row never carries its secret.
nonisolated struct IntegrationToken: Decodable, Equatable, Identifiable, Sendable {
    let id: String
    let name: String
    let scope: TokenScope
    let last4: String
    let timelineID: String?

    fileprivate enum CodingKeys: String, CodingKey { case id, name, scope, last4, timelineID = "timeline_id", token }

    init(from decoder: Decoder) throws {
        let keys = try decoder.container(keyedBy: CodingKeys.self)
        id = try keys.decode(String.self, forKey: .id)
        let raw = try keys.decode(String.self, forKey: .name)
        scope = try keys.decode(TokenScope.self, forKey: .scope)
        last4 = try keys.decode(String.self, forKey: .last4)
        timelineID = try keys.decodeIfPresent(String.self, forKey: .timelineID)
        guard TimelineJSON.hex(id), !raw.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              last4.wholeMatch(of: /[A-Za-z0-9_-]{4}/) != nil, (scope == .ai) == (timelineID != nil),
              timelineID.map(TimelineJSON.hex) ?? true else {
            throw DecodingError.dataCorruptedError(forKey: .id, in: keys, debugDescription: "Invalid token details")
        }
        name = IntegrationJSON.redact(raw)
    }
}

/// Returned once, on creation or regeneration. Held only by the open token manager; never logged,
/// persisted or encoded. Every textual and reflected form omits the secret.
nonisolated struct IssuedToken: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    let token: IntegrationToken
    let secret: String
    var description: String { "IssuedToken(\(token.id))" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: ["token": token], displayStyle: .struct) }
}

/// The server's AI binding as seen by this joined device. Readiness comes from here, not from a timeline name.
nonisolated struct LocalAIStatus: Decodable, Equatable, Sendable {
    let enabled: Bool
    let timelineID: String
    let timelineName: String
    let revision: String
    let canOperate: Bool
    let online: Bool

    private enum CodingKeys: String, CodingKey {
        case enabled, revision, online, commands
        case timelineID = "timeline_id", timelineName = "timeline_name", canOperate = "can_operate"
    }
    private struct Command: Decodable { let command: String }

    init(from decoder: Decoder) throws {
        let keys = try decoder.container(keyedBy: CodingKeys.self)
        enabled = try keys.decode(Bool.self, forKey: .enabled)
        timelineID = try keys.decode(String.self, forKey: .timelineID)
        timelineName = try keys.decode(String.self, forKey: .timelineName)
        revision = try keys.decode(String.self, forKey: .revision)
        canOperate = try keys.decode(Bool.self, forKey: .canOperate)
        online = try keys.decode(Bool.self, forKey: .online)
        _ = try keys.decode([Command].self, forKey: .commands)
        let bound = timelineID.isEmpty ? !enabled
            : TimelineJSON.hex(timelineID) && !timelineName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        guard !revision.isEmpty, bound else {
            throw DecodingError.dataCorruptedError(forKey: .revision, in: keys, debugDescription: "Invalid AI settings")
        }
    }
}

nonisolated enum IntegrationJSON {
    static func redact(_ name: String) -> String {
        name.replacing(/ferry_int_[A-Za-z0-9_-]{43}/, with: "[redacted]")
    }

    static func validSecret(_ secret: String, last4: String) -> Bool {
        secret.wholeMatch(of: /ferry_int_[A-Za-z0-9_-]{43}/) != nil && secret.hasSuffix(last4)
    }

    /// A list row that carries a secret is a protocol violation, not data to keep.
    static func list(_ data: Data) throws -> [IntegrationToken] {
        struct Row: Decodable {
            let token: IntegrationToken
            init(from decoder: Decoder) throws {
                let keys = try decoder.container(keyedBy: IntegrationToken.CodingKeys.self)
                guard !keys.contains(.token) else {
                    throw DecodingError.dataCorruptedError(forKey: .token, in: keys, debugDescription: "A token list must not contain secrets")
                }
                token = try IntegrationToken(from: decoder)
            }
        }
        struct List: Decodable { let tokens: [Row] }
        guard let rows = try? JSONDecoder().decode(List.self, from: data).tokens.map(\.token),
              Set(rows.map(\.id)).count == rows.count else { throw TransferIssue("Invalid token details.") }
        return rows
    }

    static func issued(_ data: Data) throws -> IssuedToken {
        struct Secret: Decodable { let token: String }
        guard let meta = try? JSONDecoder().decode(IntegrationToken.self, from: data),
              let secret = try? JSONDecoder().decode(Secret.self, from: data).token,
              validSecret(secret, last4: meta.last4) else { throw TransferIssue("Invalid issued token.") }
        return IssuedToken(token: meta, secret: secret)
    }

    static func ai(_ data: Data) throws -> LocalAIStatus {
        guard let status = try? JSONDecoder().decode(LocalAIStatus.self, from: data) else { throw TransferIssue("Invalid AI settings.") }
        return status
    }

    static func createBody(name: String, scope: TokenScope, timeline: String?) throws -> Data {
        guard !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, redact(name) == name,
              (scope == .ai) == (timeline != nil), timeline.map(TimelineJSON.hex) ?? true else {
            throw TransferIssue("Choose a name that does not contain a token, and a valid access scope.")
        }
        var body: [String: String] = ["name": name, "scope": scope.rawValue]
        if let timeline { body["timeline_id"] = timeline }
        return try JSONSerialization.data(withJSONObject: body)
    }

    static func aiBody(enabled: Bool, revision: String) throws -> Data {
        try JSONSerialization.data(withJSONObject: ["enabled": enabled, "revision": revision] as [String: Any])
    }
}

extension FerryClient {
    func integrations(endpoint: ServerEndpoint, token: String) async throws -> [IntegrationToken] {
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/settings/integrations"), method: "GET", token: token)
        return try IntegrationJSON.list(try await SmallJSON.exchange(request, session: session, expecting: 200))
    }

    func createIntegration(endpoint: ServerEndpoint, token: String, name: String, scope: TokenScope, timeline: String?) async throws -> IssuedToken {
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/settings/integrations"), method: "POST", token: token,
                                        body: try IntegrationJSON.createBody(name: name, scope: scope, timeline: timeline))
        return try IntegrationJSON.issued(try await SmallJSON.exchange(request, session: session, expecting: 201))
    }

    func regenerateIntegration(endpoint: ServerEndpoint, token: String, id: String) async throws -> IssuedToken {
        guard TimelineJSON.hex(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/settings/integrations/\(id)/regenerate"), method: "POST", token: token)
        return try IntegrationJSON.issued(try await SmallJSON.exchange(request, session: session, expecting: 200))
    }

    func revokeIntegration(endpoint: ServerEndpoint, token: String, id: String) async throws {
        guard TimelineJSON.hex(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/settings/integrations/\(id)"), method: "DELETE", token: token)
        _ = try await SmallJSON.exchange(request, session: session, expecting: 204)
    }

    /// nil reads the binding; a value writes it against the revision the user reviewed.
    func localAI(endpoint: ServerEndpoint, token: String, enabled: Bool?, revision: String?) async throws -> LocalAIStatus {
        let url = endpoint.url(path: "/api/v1/settings/local-ai")
        let request: URLRequest
        if let enabled {
            guard let revision else { throw ClientError.invalidResponse }
            request = SmallJSON.request(url, method: "PUT", token: token, body: try IntegrationJSON.aiBody(enabled: enabled, revision: revision))
        } else { request = SmallJSON.request(url, method: "GET", token: token) }
        return try IntegrationJSON.ai(try await SmallJSON.exchange(request, session: session, expecting: 200))
    }
}

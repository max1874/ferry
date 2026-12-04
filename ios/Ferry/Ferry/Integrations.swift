import Foundation

nonisolated enum TokenScope: String, Decodable, Sendable {
    case read, readWrite = "read_write"
    var label: String {
        switch self { case .read: "Read only"; case .readWrite: "Read and write" }
    }
}

/// Metadata only. A token row never carries its secret.
nonisolated struct IntegrationToken: Decodable, Equatable, Identifiable, Sendable {
    let id: String
    let name: String
    let scope: TokenScope
    let last4: String
    let timelineID: String?
    /// The issuing device and last use, which every device's list carries. An issued token is this device's own.
    var deviceID: String?
    let deviceName: String?
    let lastUsed: Date?

    fileprivate enum CodingKeys: String, CodingKey {
        case id, name, scope, last4, timelineID = "timeline_id", token
        case deviceID = "device_id", deviceName = "device_name", lastUsed = "last_used_at"
    }

    init(from decoder: Decoder) throws {
        let keys = try decoder.container(keyedBy: CodingKeys.self)
        id = try keys.decode(String.self, forKey: .id)
        let raw = try keys.decode(String.self, forKey: .name)
        scope = try keys.decode(TokenScope.self, forKey: .scope)
        last4 = try keys.decode(String.self, forKey: .last4)
        timelineID = try keys.decodeIfPresent(String.self, forKey: .timelineID)
        deviceID = try keys.decodeIfPresent(String.self, forKey: .deviceID)
        deviceName = try keys.decodeIfPresent(String.self, forKey: .deviceName)
        let used = try keys.decodeIfPresent(String.self, forKey: .lastUsed)
        lastUsed = used.flatMap(DeviceJSON.instant)
        guard ProfileIdentity.validID(id), !raw.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              last4.wholeMatch(of: /[A-Za-z0-9_-]{4}/) != nil, timelineID == nil, (used == nil) == (lastUsed == nil) else {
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
                guard !keys.contains(.token), keys.contains(.deviceID), keys.contains(.deviceName) else {
                    throw DecodingError.dataCorruptedError(forKey: .token, in: keys, debugDescription: "A token list carries no secret and names its device")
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

    static func createBody(name: String, scope: TokenScope, timeline: String?) throws -> Data {
        guard !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, redact(name) == name,
              timeline == nil else {
            throw TransferIssue("Choose a name that does not contain a token, and a valid access scope.")
        }
        let body: [String: String] = ["name": name, "scope": scope.rawValue]
        return try JSONSerialization.data(withJSONObject: body)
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
        guard ProfileIdentity.validID(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/settings/integrations/\(id)/regenerate"), method: "POST", token: token)
        return try IntegrationJSON.issued(try await SmallJSON.exchange(request, session: session, expecting: 200))
    }

    func revokeIntegration(endpoint: ServerEndpoint, token: String, id: String) async throws {
        guard ProfileIdentity.validID(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/settings/integrations/\(id)"), method: "DELETE", token: token)
        _ = try await SmallJSON.exchange(request, session: session, expecting: 204)
    }

}

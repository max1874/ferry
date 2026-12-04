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
              last4.wholeMatch(of: /[A-Za-z0-9_-]{4}/) != nil, (scope == .ai) == (timelineID != nil), timelineID.map(ProfileIdentity.validID) ?? true, (used == nil) == (lastUsed == nil) else {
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
    /// What the live connector advertises, each name with its slash. Choosing one only fills the draft.
    let commands: [AICommand]
    /// 1 only while the live connector negotiated media v1; online alone is not enough for file turns.
    let mediaVersion: Int?

    private enum CodingKeys: String, CodingKey {
        case enabled, revision, online, commands
        case timelineID = "timeline_id", timelineName = "timeline_name", canOperate = "can_operate", mediaVersion = "media_version"
    }
    private struct Command: Decodable { let command: String; let description: String }

    init(from decoder: Decoder) throws {
        let keys = try decoder.container(keyedBy: CodingKeys.self)
        enabled = try keys.decode(Bool.self, forKey: .enabled)
        timelineID = try keys.decode(String.self, forKey: .timelineID)
        timelineName = try keys.decode(String.self, forKey: .timelineName)
        revision = try keys.decode(String.self, forKey: .revision)
        canOperate = try keys.decode(Bool.self, forKey: .canOperate)
        online = try keys.decode(Bool.self, forKey: .online)
        var seen = Set<String>()
        commands = try keys.decode([Command].self, forKey: .commands).map { entry in
            let name = "/" + (entry.command.hasPrefix("/") ? String(entry.command.dropFirst()) : entry.command)
            guard entry.command.wholeMatch(of: /\/?[a-z][a-z0-9_]*/) != nil, seen.insert(name).inserted else {
                throw DecodingError.dataCorruptedError(forKey: .commands, in: keys, debugDescription: "Invalid command list")
            }
            return AICommand(command: name, description: entry.description)
        }
        if keys.contains(.mediaVersion) {
            guard try keys.decode(Int.self, forKey: .mediaVersion) == 1 else {
                throw DecodingError.dataCorruptedError(forKey: .mediaVersion, in: keys, debugDescription: "Invalid media version")
            }
            mediaVersion = 1
        } else { mediaVersion = nil }
        let bound = timelineID.isEmpty ? !enabled
            : TimelineJSON.hex(timelineID) && !timelineName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        guard !revision.isEmpty, bound else {
            throw DecodingError.dataCorruptedError(forKey: .revision, in: keys, debugDescription: "Invalid AI settings")
        }
    }
}

/// A command the live connector advertises, e.g. `/status`. Only Send submits it.
nonisolated struct AICommand: Equatable, Hashable, Sendable {
    let command: String
    let description: String
}

/// A turn's server state. Only the issuing device can read its receipt.
nonisolated struct AIReceipt: Equatable, Sendable {
    let id: String
    let state: String
}

/// A literal prompt (even with a leading slash), an advertised command, or a reply button's opaque choice.
nonisolated enum AIKind: String, Sendable { case prompt, command, action }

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
              (scope == .ai) == (timeline != nil), timeline.map(ProfileIdentity.validID) ?? true else {
            throw TransferIssue("Choose a name that does not contain a token, and a valid access scope.")
        }
        var body: [String: String] = ["name": name, "scope": scope.rawValue]
        if let timeline { body["timeline_id"] = timeline }
        return try JSONSerialization.data(withJSONObject: body)
    }

    static func ai(_ data: Data) throws -> LocalAIStatus {
        guard let status = try? JSONDecoder().decode(LocalAIStatus.self, from: data) else { throw TransferIssue("Invalid AI settings.") }
        return status
    }

    static func aiBody(enabled: Bool, revision: String) throws -> Data {
        try JSONSerialization.data(withJSONObject: ["enabled": enabled, "revision": revision] as [String: Any])
    }

    static let receiptStates: Set<String> = ["queued", "claimed", "completed", "failed", "cancelled", "unknown"]

    /// A receipt must name the submission it answers, in a known state. Anything else is not an outcome.
    static func receipt(_ data: Data, expected: String) throws -> AIReceipt {
        struct Wire: Decodable { let id: String; let state: String }
        guard let wire = try? JSONDecoder().decode(Wire.self, from: data), wire.id == expected, receiptStates.contains(wire.state) else {
            throw TransferIssue("Invalid interaction receipt.")
        }
        return AIReceipt(id: wire.id, state: wire.state)
    }

    /// One explicit turn. An action carries only its opaque choice; a file prompt names the acknowledged uploads in order.
    /// `replyTo`: text prompts only, never with files; the server derives the connector's reference text.
    /// `replyGroup` quotes the `replyTo` file's whole send; the connector still gets that file.
    static func interactionBody(id: String, revision: String, kind: AIKind, text: String?, callback: String?,
                                files: [String] = [], replyTo: String? = nil, replyGroup: Bool = false) throws -> Data {
        guard TimelineJSON.hex(id), (kind == .action) == (callback != nil), (text == nil) == (callback != nil),
              callback.map(TimelineJSON.hex) ?? true, files.isEmpty || kind == .prompt, files.count <= 16,
              Set(files).count == files.count, files.allSatisfy(TimelineJSON.hex),
              replyTo == nil || (kind == .prompt && files.isEmpty && TimelineJSON.hex(replyTo ?? "")),
              !replyGroup || replyTo != nil else {
            throw TransferIssue("Invalid interaction.")
        }
        var body: [String: Any] = ["id": id, "revision": revision, "kind": kind.rawValue]
        if let text { body["text"] = text }
        if let replyTo { body["reply_to"] = replyTo }
        if replyGroup { body["reply_to_group"] = true }
        if let callback { body["callback_data"] = callback }
        if !files.isEmpty { body["file_ids"] = files }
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


    /// Submits one deliberate turn to the managed timeline: 201 admits it, 200 returns the existing receipt of an
    /// identical submission. The caller reconciles an uncertain outcome by receipt and never resends.
    func submitInteraction(endpoint: ServerEndpoint, token: String, timeline: String, body: Data, id: String) async throws -> AIReceipt {
        guard TimelineJSON.hex(timeline), TimelineJSON.hex(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/timelines/\(timeline)/interactions"), method: "POST", token: token, body: body)
        return try IntegrationJSON.receipt(try await SmallJSON.exchange(request, session: session, expecting: 201, orAlso: 200), expected: id)
    }

    /// Reads this device's own interaction by ID. It never dispatches the turn again.
    func interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String) async throws -> AIReceipt {
        guard TimelineJSON.hex(timeline), TimelineJSON.hex(id) else { throw ClientError.invalidResponse }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/timelines/\(timeline)/interactions/\(id)"), method: "GET", token: token)
        return try IntegrationJSON.receipt(try await SmallJSON.exchange(request, session: session, expecting: 200), expected: id)
    }


    func agentProgress(endpoint: ServerEndpoint, token: String, timeline: String, epoch: String?, after: Int64?) async throws -> AgentProgressView {
        guard TimelineJSON.hex(timeline), (epoch == nil) == (after == nil), epoch.map(TimelineJSON.hex) ?? true, (after ?? 0) >= 0
        else { throw ClientError.invalidResponse }
        var query: [URLQueryItem] = []
        if let epoch, let after { query = [.init(name: "epoch", value: epoch), .init(name: "after", value: String(after))] }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/timelines/\(timeline)/ai/progress", queryItems: query), method: "GET", token: token)
        // 64 turns of 64 blocks: allow far more than one small JSON reply.
        return try AgentProgressView.decode(try await SmallJSON.exchange(request, session: session, expecting: 200, limit: 8 << 20))
    }

}

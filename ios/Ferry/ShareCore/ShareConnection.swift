import Foundation

/// A timeline a share can go to.
nonisolated struct ShareTimeline: Codable, Equatable, Identifiable, Sendable {
    let id: String
    let name: String
}

/// Installed by the app only after authentication. No token or draft crosses the
/// App Group. The extension reads the existing Keychain item.
nonisolated struct ShareConnection: Codable, Equatable, Sendable {
    let origin: String
    let deviceID: String
    let expiresIn: Int?
    /// The ordinary timeline last open in the app. nil in a record from before 1.0.17.
    var destination: ShareTimeline?
    var fileLimit: Int64?
    /// True when the local password is enabled, so share confirmations keep the timeline name private.
    var locked: Bool?

    var hidesTimeline: Bool { locked != false }

    static let unavailable = TransferIssue("Open FerryDrop and connect to your server before sharing.")
    static let changed = TransferIssue("Your connection or settings changed. Share again.")
    static let fallback = ShareTimeline(id: ServerEndpoint.defaultTimeline, name: "Default")

    static var location: URL? {
        FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: ShareOutbox.group)?
            .appending(path: "Library/Caches/FerryShare.json")
    }

    static func remove(at file: URL?) throws {
        guard let file else { return }
        do { try FileManager.default.removeItem(at: file) }
        catch let error as CocoaError where error.code == .fileNoSuchFile { }
    }

    func save(to file: URL) throws {
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try JSONEncoder().encode(self).write(to: file, options: [.atomic, .completeFileProtection])
    }

    static func load(from file: URL? = location) throws -> ShareConnection {
        guard let file, let data = try? Data(contentsOf: file) else { throw unavailable }
        return try decode(data)
    }

    static func decode(_ data: Data) throws -> ShareConnection {
        guard let record = try? JSONDecoder().decode(Self.self, from: data),
              (try? ServerEndpoint(record.origin).origin) == record.origin,
              !record.deviceID.isEmpty, MessageExpiry.valid(record.expiresIn) else { throw unavailable }
        return record
    }

    /// Single source of truth for confirming the saved connection still matches and yields a non-empty token.
    static func verify(_ current: ShareConnection, matches expected: ShareConnection, token: String?) throws -> String {
        guard current.origin == expected.origin, current.deviceID == expected.deviceID else { throw changed }
        guard let token, !token.isEmpty else { throw unavailable }
        return token
    }
}

/// Re-read both stores before any write, including after a long multipart copy.
struct ShareConnectionStore {
    var file: URL? = ShareConnection.location
    var credentials: CredentialStoring = KeychainCredentialStore()

    func token(for connection: ShareConnection) throws -> String {
        let current = try ShareConnection.load(from: file)
        return try ShareConnection.verify(current, matches: connection, token: try credentials.token(for: connection.origin))
    }
}

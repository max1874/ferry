import Foundation

/// A timeline a share can go to.
nonisolated struct ShareTimeline: Codable, Equatable, Identifiable, Sendable {
    let id: String
    let name: String
}

extension [TimelineInfo] {
    var shareable: [ShareTimeline] { filter { !$0.protected }.map { ShareTimeline(id: $0.id, name: $0.name) } }
}

/// Installed by the app only after authentication. No token, draft or unlocked
/// flag crosses the App Group. The extension reads the existing Keychain item.
struct ShareConnection: Codable, Equatable {
    let origin: String
    let deviceID: String
    let lockRecord: Data
    let expiresIn: Int?
    /// The ordinary timelines and file limit the app last read, so a share asks the server nothing before it is sent.
    var timelines: [ShareTimeline]?
    var fileLimit: Int64?

    nonisolated static let unavailable = TransferIssue("Open FerryDrop and connect to your server before sharing.")
    static let changed = TransferIssue("Your connection or settings changed. Close this sheet and share again.")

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
        guard let file, let data = try? Data(contentsOf: file),
              let record = try? JSONDecoder().decode(Self.self, from: data),
              (try? ServerEndpoint(record.origin).origin) == record.origin,
              !record.deviceID.isEmpty, MessageExpiry.valid(record.expiresIn),
              record.lockRecord.isEmpty || record.lockRecord.count == 48 else { throw unavailable }
        return record
    }
}

/// Re-read both stores before any write, including after a long multipart copy.
struct ShareConnectionStore {
    var file: URL? = ShareConnection.location
    var credentials: CredentialStoring = KeychainCredentialStore()

    func token(for connection: ShareConnection) throws -> String {
        guard try ShareConnection.load(from: file) == connection else { throw ShareConnection.changed }
        guard let token = try credentials.token(for: connection.origin), !token.isEmpty else { throw ShareConnection.unavailable }
        return token
    }
}

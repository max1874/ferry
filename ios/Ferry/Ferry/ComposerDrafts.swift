import CryptoKit
import Foundation

/// Only authenticated identity and timeline IDs select a draft. Credentials are never stored here.
nonisolated struct ComposerDraftScope: Hashable, Sendable {
    let origin: String
    let device: String
    let timeline: String
}

/// Private, bounded text files. Drafts do not join backups, exports or attachment queues.
@MainActor final class ComposerDraftStore {
    static let maximumBytes = 1_048_576
    private static let installationKey = "ferry.composerDraft.installation.v1"
    private let location: URL?
    private let installation: String
    private nonisolated struct Owner: Codable, Equatable, Sendable {
        let device: String
        let credentialDigest: String
    }

    init(defaults: UserDefaults) {
        location = nil
        if let saved = defaults.string(forKey: Self.installationKey), UUID(uuidString: saved) != nil {
            installation = saved
        } else {
            installation = UUID().uuidString
            defaults.set(installation, forKey: Self.installationKey)
        }
    }

    init(directory: URL) {
        location = directory
        installation = ""
    }

    func load(_ scope: ComposerDraftScope) throws -> String {
        let file = try fileURL(scope)
        do {
            let attributes = try FileManager.default.attributesOfItem(atPath: file.path)
            guard let size = attributes[.size] as? NSNumber, size.int64Value >= 0, size.int64Value <= Int64(Self.maximumBytes) else {
                throw TransferIssue("The saved draft exceeds the 1 MiB local limit.")
            }
            let bytes = try Data(contentsOf: file)
            guard bytes.count <= Self.maximumBytes, let text = String(data: bytes, encoding: .utf8) else {
                throw TransferIssue("The saved draft is not readable UTF-8 text.")
            }
            return text
        } catch where Self.missing(error) {
            return ""
        }
    }

    func save(_ text: String, for scope: ComposerDraftScope) throws {
        guard text.utf8.count <= Self.maximumBytes else {
            throw TransferIssue("Drafts larger than 1 MiB cannot be saved locally. Shorten or copy this text before leaving.")
        }
        let file = try fileURL(scope)
        if text.isEmpty {
            do { try FileManager.default.removeItem(at: file) }
            catch where Self.missing(error) {}
            return
        }
        try prepareRoot()
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data(text.utf8).write(to: file, options: [.atomic, .completeFileProtection])
    }

    func hasSavedDrafts(_ scope: ComposerDraftScope) throws -> Bool {
        do {
            return try FileManager.default.contentsOfDirectory(at: profileURL(scope), includingPropertiesForKeys: nil)
                .contains { $0.pathExtension == "txt" }
        } catch where Self.missing(error) {
            return false
        }
    }

    /// An opaque binding allows a cold-start 401 to retire only the last verified credential's owner.
    func rememberOwner(_ scope: ComposerDraftScope, credential: String) throws {
        let owner = Owner(device: scope.device, credentialDigest: Self.digest(Data(credential.utf8)))
        try prepareRoot()
        try JSONEncoder().encode(owner).write(to: ownerURL(origin: scope.origin), options: [.atomic, .completeFileProtection])
    }

    func owner(origin: String, credential: String) throws -> ComposerDraftScope? {
        guard let owner = try readOwner(origin: origin),
              owner.credentialDigest == Self.digest(Data(credential.utf8)) else { return nil }
        return ComposerDraftScope(origin: origin, device: owner.device, timeline: ServerEndpoint.defaultTimeline)
    }

    /// Retiring one server identity removes its timelines only, never another identity's pointer.
    func retire(_ scope: ComposerDraftScope) throws {
        do { try FileManager.default.removeItem(at: profileURL(scope)) }
        catch where Self.missing(error) {}
        if try readOwner(origin: scope.origin)?.device == scope.device {
            do { try FileManager.default.removeItem(at: ownerURL(origin: scope.origin)) }
            catch where Self.missing(error) {}
        }
    }

    private func readOwner(origin: String) throws -> Owner? {
        do {
            let file = try ownerURL(origin: origin)
            let handle = try FileHandle(forReadingFrom: file)
            defer { try? handle.close() }
            let bytes = try handle.read(upToCount: 4097) ?? Data()
            guard bytes.count <= 4096 else { throw TransferIssue("The saved draft identity is unreadable.") }
            let owner = try JSONDecoder().decode(Owner.self, from: bytes)
            guard ProfileIdentity.validID(owner.device), owner.credentialDigest.count == 64,
                  owner.credentialDigest.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }) else {
                throw TransferIssue("The saved draft identity is unreadable.")
            }
            return owner
        } catch where Self.missing(error) {
            return nil
        }
    }

    private func ownerURL(origin: String) throws -> URL {
        try root().appending(path: "owner-" + Self.digest(Data(origin.utf8)) + ".json")
    }

    private func prepareRoot() throws {
        var folder = try root()
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try folder.setResourceValues(values)
    }

    private func root() throws -> URL {
        if let location { return location }
        return try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                           appropriateFor: nil, create: true)
            .appending(path: "FerryComposerDrafts/v1/" + installation, directoryHint: .isDirectory)
    }

    private func profileURL(_ scope: ComposerDraftScope) throws -> URL {
        let identity = try JSONEncoder().encode([scope.origin, scope.device])
        return try root().appending(path: Self.digest(identity), directoryHint: .isDirectory)
    }

    private func fileURL(_ scope: ComposerDraftScope) throws -> URL {
        try profileURL(scope).appending(path: Self.digest(Data(scope.timeline.utf8)) + ".txt")
    }

    private static func digest(_ value: Data) -> String {
        SHA256.hash(data: value).map { String(format: "%02x", $0) }.joined()
    }

    private static func missing(_ error: Error) -> Bool {
        guard let error = error as? CocoaError else { return false }
        return error.code == .fileNoSuchFile || error.code == .fileReadNoSuchFile
    }
}

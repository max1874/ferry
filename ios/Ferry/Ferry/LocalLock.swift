import CommonCrypto
import CryptoKit
import Foundation
import Observation
import Security

/// A UI gate, not encryption or a server credential. The only persisted value is
/// a v1 record: 16 random salt bytes followed by a PBKDF2-SHA256 verifier.
@MainActor @Observable
final class LocalLock {
    private static let key = "ferry.localLock.v1"
    private let defaults: UserDefaults
    private(set) var enabled: Bool
    private(set) var locked: Bool
    private var epoch = UUID()
    private var active = true
    /// Called on the main actor as soon as the persisted privacy policy changes.
    @ObservationIgnored var privacyChanged: (() -> Void)?

    var hidesNotificationPreviews: Bool { enabled || defaults.object(forKey: Self.key) != nil }

    init(defaults: UserDefaults) {
        self.defaults = defaults
        let exists = defaults.object(forKey: Self.key) != nil
        enabled = exists
        locked = exists // never restore an unlocked flag
    }

    func setActive(_ active: Bool) {
        self.active = active
        if !active { epoch = UUID() }
    }

    func close() {
        epoch = UUID()
        locked = enabled
    }

    func unlock(_ password: String) async throws {
        guard active, locked else { throw CancellationError() }
        let attempt = epoch
        try await verify(password)
        try validate(attempt)
        locked = false
    }

    /// Checks the current password on this device without changing the lock. Nothing is sent anywhere.
    func verifyCurrent(_ password: String) async throws {
        guard active, !locked, enabled else { throw CancellationError() }
        let attempt = epoch
        try await verify(password)
        try validate(attempt)
    }

    /// nil disables; changing and disabling both authenticate against the old record.
    func configure(current: String, replacement: String?) async throws {
        guard active, !locked else { throw CancellationError() }
        let attempt = epoch
        if enabled { try await verify(current) }
        if let replacement {
            var salt = [UInt8](repeating: 0, count: 16)
            guard SecRandomCopyBytes(kSecRandomDefault, salt.count, &salt) == errSecSuccess else {
                throw FerryClient.ClientError.rejected("Could not generate a local password salt.")
            }
            let hash = try await Self.verifier(replacement, salt: salt)
            try validate(attempt)
            defaults.set(Data(salt) + hash, forKey: Self.key)
            enabled = true
        } else {
            try validate(attempt)
            defaults.removeObject(forKey: Self.key)
            enabled = false
        }
        epoch = UUID()
        privacyChanged?()
    }

    private func verify(_ password: String) async throws {
        guard let record = defaults.data(forKey: Self.key), record.count == 48 else {
            throw FerryClient.ClientError.rejected("The local lock record is unavailable.")
        }
        let hash = try await Self.verifier(password, salt: Array(record.prefix(16)))
        guard SymmetricKey(data: hash) == SymmetricKey(data: record.suffix(32)) else {
            throw FerryClient.ClientError.rejected("Incorrect local password.")
        }
    }

    private func validate(_ attempt: UUID) throws {
        try Task.checkCancellation()
        guard epoch == attempt else { throw CancellationError() }
    }

    private nonisolated static func verifier(_ password: String, salt: [UInt8]) async throws -> Data {
        guard (1...1024).contains(password.utf8.count) else {
            throw FerryClient.ClientError.rejected("Use a local password of 1–1024 UTF-8 bytes.")
        }
        return try await Task.detached(priority: .userInitiated) {
            var key = [UInt8](repeating: 0, count: 32)
            let result = password.withCString { chars in
                CCKeyDerivationPBKDF(CCPBKDFAlgorithm(kCCPBKDF2), chars, password.utf8.count, salt, salt.count,
                                      CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), 600_000, &key, 32)
            }
            guard result == kCCSuccess else { throw FerryClient.ClientError.rejected("Local password verification failed.") }
            return Data(key)
        }.value
    }
}

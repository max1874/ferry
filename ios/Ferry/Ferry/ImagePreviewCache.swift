import Foundation
import CryptoKit

/// Encoded JPEG thumbnails only. Scope filenames contain hashes, never credentials or server URLs.
actor ImagePreviewDisk {
    private static let formatVersion: UInt64 = 2
    nonisolated static let maximumEdge = 2048
    nonisolated static let maximumEntry = 384 << 10
    nonisolated static let maximumAge: TimeInterval = 60 * 24 * 60 * 60
    nonisolated static let maximumBytes = 128 << 20
    nonisolated static let maximumEntries = 1024
    private let directory: URL?
    private let now: @Sendable () -> Date
    private let byteBudget: Int
    private let entryBudget: Int

    init(directory: URL?, now: @escaping @Sendable () -> Date = Date.init,
         byteBudget: Int = ImagePreviewDisk.maximumBytes, entryBudget: Int = ImagePreviewDisk.maximumEntries) {
        self.directory = directory; self.now = now
        self.byteBudget = byteBudget; self.entryBudget = entryBudget
    }
    nonisolated static func scope(origin: String, token: String) -> String {
        SHA256.hash(data: Data((origin + "\0" + token).utf8)).map { String(format: "%02x", $0) }.joined()
    }
    nonisolated static func defaultDirectory() -> URL? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
            .appending(path: "ImagePreviews", directoryHint: .isDirectory)
    }
    private func path(_ scope: String, _ id: String) throws -> URL? {
        guard scope.wholeMatch(of: /[0-9a-f]{64}/) != nil, ProfileIdentity.validID(id) else {
            throw FerryClient.ClientError.invalidResponse
        }
        return directory?.appending(path: scope + "_" + id + ".preview")
    }
    private struct Header { let saved: UInt64; let expires: UInt64; let count: Int }
    private func header(_ url: URL) -> Header? {
        guard let file = try? FileHandle(forReadingFrom: url) else { return nil }
        defer { try? file.close() }
        guard let data = try? file.read(upToCount: 24), data.count == 24 else { return nil }
        func integer(_ start: Int, _ count: Int) -> UInt64 {
            data[start..<(start + count)].reduce(0) { ($0 << 8) | UInt64($1) }
        }
        let saved = integer(4, 8), expires = integer(12, 8), count = integer(20, 4)
        let current = now().timeIntervalSince1970 * 1000
        guard integer(0, 4) == Self.formatVersion, count > 0, count <= UInt64(Self.maximumEntry),
              Double(saved) <= current, Double(expires) > current, expires > saved,
              expires - saved <= UInt64(Self.maximumAge * 1000),
              (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) == Int(count) + 24 else { return nil }
        return Header(saved: saved, expires: expires, count: Int(count))
    }
    private func remove(_ file: URL) throws {
        if FileManager.default.fileExists(atPath: file.path) { try FileManager.default.removeItem(at: file) }
    }
    func prune() throws {
        guard let directory, FileManager.default.fileExists(atPath: directory.path) else { return }
        let files = try FileManager.default.contentsOfDirectory(at: directory,
            includingPropertiesForKeys: [.fileSizeKey, .contentModificationDateKey])
        var live: [(url: URL, size: Int, access: Date)] = []
        for file in files where file.lastPathComponent.wholeMatch(of: /[0-9a-f]{64}_[0-9a-f]{32}\.preview/) != nil {
            guard let meta = header(file) else { try remove(file); continue }
            let access = try file.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate ?? .distantPast
            live.append((file, meta.count + 24, access))
        }
        live.sort { $0.access > $1.access }
        var bytes = 0
        for (index, file) in live.enumerated() {
            bytes += file.size
            if index >= entryBudget || bytes > byteBudget { try remove(file.url) }
        }
    }
    private func scopedIDs(_ scope: String) throws -> Set<String> {
        guard let directory, FileManager.default.fileExists(atPath: directory.path) else { return [] }
        let files = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        return Set(files.compactMap { file in
            let name = file.lastPathComponent
            guard name.hasPrefix(scope + "_"), name.hasSuffix(".preview") else { return nil }
            let id = String(name.dropFirst(scope.count + 1).dropLast(8))
            return ProfileIdentity.validID(id) ? id : nil
        })
    }
    func ids(_ scope: String) throws -> Set<String> {
        try prune()
        return try scopedIDs(scope)
    }
    func expires(_ scope: String, _ id: String) throws -> Date? {
        guard let file = try path(scope, id), let meta = header(file) else { return nil }
        return Date(timeIntervalSince1970: Double(meta.expires) / 1000)
    }
    func currentDate() -> Date { now() }
    func read(_ scope: String, _ id: String) throws -> Data? {
        guard let file = try path(scope, id) else { return nil }
        guard let meta = header(file) else { try remove(file); return nil }
        let handle = try FileHandle(forReadingFrom: file)
        defer { try? handle.close() }
        try handle.seek(toOffset: 24)
        guard let data = try handle.read(upToCount: meta.count), data.count == meta.count else {
            try remove(file); return nil
        }
        try FileManager.default.setAttributes([.modificationDate: now()], ofItemAtPath: file.path)
        return data
    }
    func write(_ scope: String, _ id: String, data: Data, expires: Date) throws {
        guard data.count > 0, data.count <= UInt64(Self.maximumEntry) else { throw FerryClient.ClientError.invalidResponse }
        guard let file = try path(scope, id), var directory else { return }
        let saved = now()
        guard expires > saved, expires.timeIntervalSince(saved) <= Self.maximumAge else { throw FerryClient.ClientError.invalidResponse }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        var values = URLResourceValues(); values.isExcludedFromBackup = true
        try directory.setResourceValues(values)
        var encoded = Data()
        func append(_ value: UInt64, bytes: Int) {
            for shift in stride(from: (bytes - 1) * 8, through: 0, by: -8) {
                encoded.append(UInt8(truncatingIfNeeded: value >> shift))
            }
        }
        append(Self.formatVersion, bytes: 4)
        append(UInt64(saved.timeIntervalSince1970 * 1000), bytes: 8)
        append(UInt64(expires.timeIntervalSince1970 * 1000), bytes: 8)
        append(UInt64(data.count), bytes: 4)
        encoded.append(data)
        try encoded.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        try FileManager.default.setAttributes([.modificationDate: saved], ofItemAtPath: file.path)
        try prune()
    }
    func forget(_ scope: String, _ id: String) throws {
        if let file = try path(scope, id) { try remove(file) }
    }
    func forget(_ scope: String, _ ids: Set<String>) throws {
        for id in ids { try forget(scope, id) }
    }
    func retire(_ scope: String) throws {
        try forget(scope, scopedIDs(scope))
    }
}

nonisolated struct ImagePreviewDownload: Sendable {
    let data: Data
    let expires: Date
    let canPersist: Bool
}

/// This main-actor coordinator owns cancellation/generation state; filesystem work runs on its disk actor.
@MainActor final class ImagePreviewCache {
    private let disk: ImagePreviewDisk
    private let reads = PreviewReadLane()
    private let validation = PreviewReadLane()
    private let removals = PreviewReadLane()
    private var revision: UInt64 = 0
    private var admissionRevision: UInt64 = 0
    private var validated: Set<String> = []
    private var activeRead: (scope: String, id: String)?
    private var activeReadRemoved = false
    private var pendingDeletedIDs: [String: Set<String>] = [:]
    private var pendingRetirements: [String: UUID] = [:]
    private var expirations: [String: [String: Date]] = [:]

    init(disk: ImagePreviewDisk = ImagePreviewDisk(directory: ImagePreviewDisk.defaultDirectory())) { self.disk = disk }
    func maintenance() { Task { [disk] in try? await disk.prune() } }
    func pause() { revision &+= 1; validated = [] }
    func forget(scope: String, id: String) {
        admissionRevision &+= 1
        validated.remove(scope)
        if activeRead?.scope == scope && activeRead?.id == id { activeReadRemoved = true }
        pendingDeletedIDs[scope, default: []].insert(id)
        expirations[scope]?[id] = nil
        Task { try? await flushRemovals(scope) }
    }
    func retire(scope: String) {
        pause()
        pendingRetirements[scope] = UUID()
        expirations[scope] = nil
        Task { try? await flushRemovals(scope) }
    }
    private func flushRemovals(_ scope: String) async throws {
        try await removals.read {
            // Do not admit disk bytes while a recall or connection retirement still needs cleanup.
            while let retirement = pendingRetirements[scope] {
                try await disk.retire(scope)
                if pendingRetirements[scope] == retirement { pendingRetirements[scope] = nil }
            }
            while let ids = pendingDeletedIDs.removeValue(forKey: scope) {
                do { try await disk.forget(scope, ids) }
                catch {
                    pendingDeletedIDs[scope, default: []].formUnion(ids)
                    throw error
                }
            }
        }
    }
    private func check(_ ticket: UInt64, scope: String, id: String? = nil) throws {
        try Task.checkCancellation()
        guard ticket == revision, !(id != nil && activeRead?.scope == scope && activeRead?.id == id && activeReadRemoved) else {
            throw CancellationError()
        }
    }
    private func performReconciliation(scope: String, ids extra: Set<String>,
                                       validate: @MainActor ([String]) async throws -> Set<String>) async throws -> Set<String> {
        let ticket = revision
        let admission = admissionRevision
        validated.remove(scope)
        try await flushRemovals(scope)
        let now = await disk.currentDate()
        let expired = Set(expirations[scope, default: [:]].filter { $0.value <= now }.keys)
        let ids = (try await disk.ids(scope)).union(extra)
        let ordered = ids.sorted()
        var valid: Set<String> = []
        for start in stride(from: 0, to: ordered.count, by: 256) {
            let batch = Array(ordered[start..<min(start + 256, ordered.count)])
            let reply = try await validate(batch)
            guard reply.isSubset(of: Set(batch)) else { throw FerryClient.ClientError.invalidResponse }
            valid.formUnion(reply)
            try check(ticket, scope: scope)
        }
        try check(ticket, scope: scope)
        let missing = ids.subtracting(valid)
        if let activeRead, activeRead.scope == scope, missing.contains(activeRead.id) {
            activeReadRemoved = true
        }
        let removed = missing.union(expired)
        if !removed.isEmpty { pendingDeletedIDs[scope, default: []].formUnion(removed) }
        // Server-confirmed invalidations still apply to memory if disk cleanup must be retried.
        let cleaned = (try? await flushRemovals(scope)) != nil
        try check(ticket, scope: scope)
        expirations[scope] = expirations[scope, default: [:]].filter { ids.contains($0.key) && !removed.contains($0.key) }
        if cleaned, admission == admissionRevision { validated.insert(scope) }
        return removed
    }
    func reconcile(scope: String, ids: Set<String>, force: Bool,
                   validate: @escaping @MainActor ([String]) async throws -> Set<String>) async throws -> Set<String> {
        try await validation.read {
            guard force || !validated.contains(scope) else { return [] }
            var inventory = ids
            if let activeRead, activeRead.scope == scope, !activeReadRemoved { inventory.insert(activeRead.id) }
            return try await performReconciliation(scope: scope, ids: inventory, validate: validate)
        }
    }
    func load(scope: String, id: String, validate: @escaping @MainActor ([String]) async throws -> Set<String>,
              fetch: @escaping @MainActor () async throws -> ImagePreviewDownload) async throws -> Data {
        try await reads.read {
            let ticket = revision
            activeRead = (scope, id); activeReadRemoved = false
            defer { activeRead = nil; activeReadRemoved = false }
            let cached: Data? = try await validation.read {
                try check(ticket, scope: scope, id: id)
                // A recall elsewhere during validation withholds admission; validate once more.
                for _ in 0..<2 where !validated.contains(scope) {
                    _ = try await performReconciliation(scope: scope, ids: [], validate: validate)
                }
                try check(ticket, scope: scope, id: id)
                guard validated.contains(scope) else { throw CancellationError() }
                guard let data = try await disk.read(scope, id),
                      let expires = try await disk.expires(scope, id) else { return nil }
                try check(ticket, scope: scope, id: id)
                expirations[scope, default: [:]][id] = expires
                return data
            }
            if let cached { return cached }
            let preview = try await fetch()
            try check(ticket, scope: scope, id: id)
            if preview.canPersist {
                do {
                    try await disk.write(scope, id, data: preview.data, expires: preview.expires)
                    try check(ticket, scope: scope, id: id)
                } catch {
                    if (try? check(ticket, scope: scope, id: id)) == nil { forget(scope: scope, id: id) }
                    throw error
                }
            }
            expirations[scope, default: [:]][id] = preview.expires
            return preview.data
        }
    }
}

import Darwin
import Foundation
import Synchronization

// Require real descriptors, stable identities, exact ASCII names and atomic
// publication. All traversal below the picked directory uses pinned dirfds.
private nonisolated func diskError() -> POSIXError { POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
private nonisolated func conflict(_ name: String) -> TransferIssue {
    TransferIssue("Cannot verify \(name). Use a different local folder or move the conflict yourself. No unverified file will be deleted.")
}
private nonisolated struct NodeID: Codable, Equatable, Sendable {
    let dev: Int32, ino: UInt64, created: Int64, nanos: Int
    init(_ s: stat) {
        dev = s.st_dev; ino = s.st_ino; created = Int64(s.st_birthtimespec.tv_sec); nanos = s.st_birthtimespec.tv_nsec
    }
}
private nonisolated struct Version: Equatable, Sendable {
    let id: NodeID, bytes: Int64, changed: Int64, nanos: Int
}
private nonisolated struct Node: Sendable {
    let fd: FileHandle, version: Version
    var raw: Int32 { fd.fileDescriptor }
    var id: NodeID { version.id }
    init(_ raw: Int32, name: String?, directory: Bool) throws {
        guard raw >= 0 else { throw diskError() }
        fd = FileHandle(fileDescriptor: raw, closeOnDealloc: true)
        var info = stat()
        guard fstat(raw, &info) == 0, ferry_expected_type(&info, directory),
              name.map({ ferry_exact_name(raw, $0) }) ?? true else { throw conflict(name ?? "folder") }
        version = Version(id: NodeID(info), bytes: info.st_size, changed: Int64(info.st_ctimespec.tv_sec), nanos: info.st_ctimespec.tv_nsec)
    }
    func child(_ name: String, directory: Bool = false, create: Bool = false) throws -> Node? {
        guard !["", ".", ".."].contains(name), !name.contains("/"), !name.utf8.contains(0) else { throw conflict(name) }
        let raw = ferry_open_child(self.raw, name, directory, create)
        if raw < 0 && errno == ENOENT && !create { return nil }
        return try Node(raw, name: name, directory: directory)
    }
    func directory(_ name: String) throws -> (Node, Bool) {
        if let found = try child(name, directory: true) { return (found, false) }
        guard mkdirat(raw, name, 0o700) == 0 else { throw diskError() }
        guard let node = try child(name, directory: true) else { throw conflict(name) }
        return (node, true)
    }
    func sync() throws { guard fsync(raw) == 0 else { throw diskError() } }
    func stamp(size: Int64) throws -> TransferIO.Stamp {
        guard version.bytes == size else { throw conflict("file length") }
        try fd.seek(toOffset: 0)
        return try TransferIO.read(fd, limit: size, expected: size)
    }
}
private nonisolated struct Receipt: Codable, Sendable {
    let id: NodeID, stamp: TransferIO.Stamp
    func matches(_ node: Node) throws -> Bool {
        guard id == node.id, stamp.bytes == node.version.bytes else { return false }
        return try node.stamp(size: stamp.bytes) == stamp
    }
}
private nonisolated struct Publication: Codable, Sendable {
    var current: Receipt?, pending: Receipt?, scratch: String?, scratchID: NodeID?
}

nonisolated final class ArchiveDestination: Sendable {
    private let picked: URL, parent: Node, root: Node, files: Node, marker: Node
    private let rootName: String, markerBytes: Data, journal: URL
    static let transcriptName = "conversation.txt"
    private static let markerName = ".ferry-export-v1"
    private let checked = Mutex<[String: Version]>([:])

    init(picked: URL, archive: String) throws {
        guard picked.isFileURL, ArchivePage.validID(archive) else { throw conflict("archive ID") }
        self.picked = picked; rootName = "Ferry-" + archive; markerBytes = Data("Ferry export v1\n\(archive)\n".utf8)
        parent = try Node(ferry_open_directory(picked.path), name: nil, directory: true)
        let (r, new) = try parent.directory(rootName); root = r
        // Never adopt a pre-existing unmarked directory, even an empty one.
        guard let m = try r.child(Self.markerName, create: new) else { throw conflict(rootName) }
        if new { try m.fd.write(contentsOf: markerBytes); try m.sync(); try r.sync(); try parent.sync() }
        marker = m; try m.fd.seek(toOffset: 0)
        guard try m.fd.read(upToCount: markerBytes.count + 1) == markerBytes else { throw conflict(Self.markerName) }
        files = try r.directory("files").0
        let base = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        // Archive ID alone is not sufficient: scope private receipts to this marker's identity.
        let key = "\(archive)-\(m.id.dev)-\(m.id.ino)-\(m.id.created)-\(m.id.nanos)"
        var folder = base.appending(path: "FerryExportReceipts/" + key, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        var values = URLResourceValues(); values.isExcludedFromBackup = true; try folder.setResourceValues(values)
        journal = folder
    }

    // Synchronous provider accessor. No coordination claim crosses an await;
    // no MainActor state or unprotected captured result in the callback.
    static func coordinate<T: Sendable>(_ folder: URL, _ body: @escaping @Sendable () throws -> T) throws -> T {
        let coordinator = NSFileCoordinator(filePresenter: nil), result = Mutex<Result<T, Error>?>(nil)
        var failure: NSError?
        coordinator.coordinate(writingItemAt: folder, options: .forMerging, error: &failure) { actual in
            let answer = Result {
                guard actual.standardizedFileURL == folder.standardizedFileURL else { throw conflict("folder location") }
                return try body()
            }
            result.withLock { $0 = answer }
        }
        if let failure { throw failure }
        guard let answer = result.withLock({ $0 }) else { throw conflict("folder access") }
        return try answer.get()
    }
    private func verifyRoot() throws {
        try Task.checkCancellation()
        let actual = try Node(ferry_open_directory(picked.path), name: nil, directory: true)
        guard actual.id == parent.id, try parent.child(rootName, directory: true)?.id == root.id,
              try root.child("files", directory: true)?.id == files.id, let m = try root.child(Self.markerName), m.id == marker.id,
              try m.fd.read(upToCount: markerBytes.count + 1) == markerBytes else { throw conflict(rootName) }
    }
    private func ledger(_ name: String) -> URL { journal.appendingPathComponent(name + ".json") }
    private func load(_ name: String) throws -> Publication {
        do { return try JSONDecoder().decode(Publication.self, from: Data(contentsOf: ledger(name))) }
        catch let error as CocoaError where error.code == .fileReadNoSuchFile { return Publication() }
    }
    private func persist(_ plan: Publication, _ name: String) throws {
        let url = ledger(name)
        try JSONEncoder().encode(plan).write(to: url, options: .atomic)
        let handle = try FileHandle(forWritingTo: url); defer { try? handle.close() }; try handle.synchronize()
        try Node(ferry_open_directory(journal.path), name: nil, directory: true).sync()
    }
    private func unlink(_ part: String, id: NodeID, in dir: Node) throws {
        guard part.hasPrefix(".ferry-part-"), let entry = try dir.child(part) else { return }
        guard entry.id == id else { throw conflict(part) }
        guard unlinkat(dir.raw, part, 0) == 0 else { throw diskError() }
    }
    // Reconcile only verified IDs and bytes, never infer completion from existence.
    private func confirmed(_ name: String, in dir: Node, track: Bool = true) throws -> Receipt? {
        let plan = try load(name), node = try dir.child(name)
        let committed: Receipt?
        if let node {
            if let next = plan.pending, try next.matches(node) { committed = next }
            else if let old = plan.current, try old.matches(node) { committed = old }
            else { throw conflict(name) }
        } else { committed = nil }
        if let part = plan.scratch, let id = plan.scratchID {
            if let scratch = try dir.child(part) {
                if scratch.id == id { try unlink(part, id: id, in: dir) }
                else if name == Self.transcriptName, let next = plan.pending, next.id == committed?.id,
                        let old = plan.current, try old.matches(scratch) {
                    // A completed atomic exchange left the previous verified transcript here.
                    try unlink(part, id: old.id, in: dir)
                } else { throw conflict(part) }
            }
            try persist(Publication(current: committed), name)
        }
        if track, let node, name != Self.transcriptName { checked.withLock { $0[name] = node.version } }
        return committed
    }
    // The interrupted attachment may since have been recalled. Recover its
    // recorded scratch even when its ID is absent from today's manifest.
    func recover() throws {
        try Self.coordinate(picked) { [self] in
            try verifyRoot()
            let receipts = try FileManager.default.contentsOfDirectory(at: journal, includingPropertiesForKeys: nil)
            for url in receipts where url.pathExtension == "json" {
                try Task.checkCancellation()
                let leaf = url.deletingPathExtension().lastPathComponent
                // A legacy receipt belongs only to its old leaf. Leave even a pending
                // exchange untouched: its scratch may hold the displaced document.
                if leaf == "conversa.txt" { continue }
                let isTranscript = leaf == Self.transcriptName
                guard isTranscript || (ArchivePage.validID(String(leaf.prefix(32))) && leaf.dropFirst(32).first == "-") else { throw conflict("private receipt") }
                if try load(leaf).scratch != nil { _ = try confirmed(leaf, in: isTranscript ? root : files, track: false) }
            }
        }
    }
    func alreadySaved(_ leaf: String, size: Int64) throws -> Bool {
        try Self.coordinate(picked) { [self] in
            try verifyRoot()
            guard let receipt = try confirmed(leaf, in: files) else { return false }
            guard receipt.stamp.bytes == size else { throw conflict(leaf) }; return true
        }
    }
    nonisolated struct Prepared: Sendable {
        fileprivate let name: String, plan: Publication, version: Version, previous: Version?
        fileprivate var transcript: Bool { name == ArchiveDestination.transcriptName }
    }
    func prepare(_ source: TransferFile, size: Int64, attachment: String?) throws -> Prepared {
        try Self.coordinate(picked) { [self] in
            try verifyRoot()
            let name = attachment ?? Self.transcriptName, dir = attachment == nil ? root : files
            let old = try confirmed(name, in: dir)
            guard attachment == nil || old == nil else { throw conflict(name) }
            let previous = try dir.child(name)?.version
            guard previous?.id == old?.id else { throw conflict(name) }
            let part = ".ferry-part-" + UUID().uuidString
            guard let node = try dir.child(part, create: true) else { throw conflict(part) }
            var plan = Publication(current: old, scratch: part, scratchID: node.id)
            do {
                try persist(plan, name)
                let input = try FileHandle(forReadingFrom: source.url); defer { try? input.close() }
                let digest = try TransferIO.read(input, into: node.fd, limit: size, expected: size)
                try node.sync(); try node.fd.close()
                guard let staged = try dir.child(part), staged.id == node.id, try staged.stamp(size: size) == digest else { throw conflict(part) }
                plan.pending = Receipt(id: staged.id, stamp: digest); try persist(plan, name)
                return Prepared(name: name, plan: plan, version: staged.version, previous: previous)
            } catch { try unlink(part, id: node.id, in: dir); throw error }
        }
    }
    func discardStage(_ work: Prepared) throws {
        try Self.coordinate(picked) { [self] in
            let dir = work.transcript ? root : files
            // Never remove the displaced previous transcript or an unknown file.
            if let part = work.plan.scratch, let scratch = try dir.child(part), scratch.id == work.version.id {
                try unlink(part, id: scratch.id, in: dir)
            }
        }
    }
    func commit(_ work: Prepared) throws {
        try Self.coordinate(picked) { [self] in
            try verifyRoot()
            let dir = work.transcript ? root : files, name = work.name
            guard let part = work.plan.scratch, let next = work.plan.pending,
                  try dir.child(part)?.version == work.version,
                  try dir.child(name)?.version == work.previous else { throw conflict(name) }
            if work.transcript {
                for (leaf, version) in checked.withLock({ $0 }) {
                    try Task.checkCancellation()
                    guard try files.child(leaf)?.version == version else { throw conflict(leaf) }
                }
            }
            try Task.checkCancellation()
            if work.plan.current?.stamp == next.stamp {
                try unlink(part, id: next.id, in: dir)
                try persist(Publication(current: work.plan.current), name); return
            }
            // Never truncate or unlink the transcript. Exchange keeps the displaced
            // bytes until the new final file AND the old transcript are verified.
            let swapping = work.plan.current != nil
            guard ferry_publish_at(dir.raw, part, name, swapping) == 0 else { throw diskError() }
            try dir.sync()
            if swapping, let old = work.plan.current {
                guard let displaced = try dir.child(part), try old.matches(displaced) else {
                    // Even a non-cooperating writer racing the exchange has not lost its file.
                    if try dir.child(name)?.id == next.id, try dir.child(part) != nil {
                        guard ferry_publish_at(dir.raw, part, name, true) == 0 else { throw conflict(part) }
                    }
                    throw conflict(name)
                }
            }
            guard let final = try dir.child(name), try next.matches(final) else { throw conflict(name) }
            if let old = work.plan.current { try unlink(part, id: old.id, in: dir) }
            try dir.sync(); try persist(Publication(current: next), name)
            if !work.transcript { checked.withLock { $0[name] = final.version } }
        }
    }
}

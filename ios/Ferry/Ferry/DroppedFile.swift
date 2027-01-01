import Foundation
import UniformTypeIdentifiers

nonisolated struct DropIssue: LocalizedError, Sendable {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}

/// A private copy of a dropped file, or of a photo or video picked in Photos.
/// The system's own file exists only inside the load callback, long before
/// Send, so the queue holds this copy and deletes it with the last entry that
/// refers to it.
nonisolated final class DroppedFile: Equatable, Sendable {
    static func == (lhs: DroppedFile, rhs: DroppedFile) -> Bool { lhs === rhs }

    private let owner: TransferFile
    var url: URL { owner.url }

    init(copying source: URL, name: String?, limit: Int64 = TransferIO.fileLimit, check: () throws -> Void = {}) throws {
        try check()
        let values = try source.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
        guard values.isRegularFile == true, values.isSymbolicLink != true, let size = values.fileSize else { throw DropIssue("Drop files, not folders.") }
        guard (0...limit).contains(Int64(size)) else { throw TransferIO.overLimit(source.lastPathComponent, limit: limit) }
        let leaf = Self.named(name.flatMap { $0.isEmpty ? nil : $0 } ?? source.lastPathComponent, ending: source.pathExtension)
        let copy = try TransferFile(name: leaf), output = try copy.create()
        defer { try? output.close() }
        let input = try TransferIO.regularFile(source); defer { try? input.close() }
        try TransferIO.read(input, into: output, limit: limit, expected: Int64(size), hashing: false, check: check)
        try output.close()
        try check()
        owner = copy
    }

    /// A title may end in something like "2026.12", which only looks like an extension.
    static func named(_ leaf: String, ending: String) -> String {
        func known(_ ending: String) -> Bool { UTType(filenameExtension: ending)?.isDynamic == false }
        let current = (leaf as NSString).pathExtension
        let missing = current.isEmpty ? !ending.isEmpty : !known(current) && known(ending)
        return missing ? leaf + "." + ending : leaf
    }
}

/// What a dropped item offers that Ferry can queue: a file, never text or a link on its own.
enum DropIntake {
    static let types: [UTType] = [.fileURL, .image, .movie, .pdf, .audio]

    /// Prefers the file representation the system delivers over a raw file URL.
    /// A drag from Files may offer both; text alone is not a file drag.
    static func fileType(of provider: NSItemProvider) -> UTType? {
        let offersURL = provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier)
        return provider.registeredTypeIdentifiers.compactMap { UTType($0) }.first { type in
            !type.conforms(to: .url) && (offersURL ? type.conforms(to: .data) : types.dropFirst().contains { type.conforms(to: $0) })
        }
    }

    /// Copies one dropped item into the queue's private storage. A pasted image has no
    /// meaningful file name; `keepsFileName` is for sources whose files do.
    static func load(_ provider: NSItemProvider, limit: Int64 = TransferIO.fileLimit, preferredType: UTType? = nil,
                     keepsFileName: Bool = false) async throws -> SelectedFile {
        try await load(provider, preferredType: preferredType, keepsFileName: keepsFileName) { url, name, mediaType, check in
            try queued(DroppedFile(copying: url, name: name, limit: limit, check: check), mediaType: mediaType)
        }
    }

    static func load<Output: Sendable>(
        _ provider: NSItemProvider,
        preferredType: UTType? = nil,
        keepsFileName: Bool = false,
        receive: @escaping @Sendable (_ url: URL, _ name: String?, _ mediaType: String?, _ check: () throws -> Void) throws -> Output
    ) async throws -> Output {
        let pasted = keepsFileName ? nil : preferredType.flatMap { $0.preferredFilenameExtension }.map { "image." + $0 }
        let name = provider.suggestedName ?? pasted
        let job = ProviderLoad<Output>()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                guard job.install(continuation) else { return }
                if let type = preferredType ?? fileType(of: provider) {
                    job.watch(provider.loadFileRepresentation(forTypeIdentifier: type.identifier) { @Sendable url, error in
                        job.complete(Result {
                            try job.check()
                            if let error { throw error }
                            guard let url else { throw DropIssue("The dropped file could not be read.") }
                            return try receive(url, name, preferredType?.preferredMIMEType, job.check)
                        })
                    })
                } else if provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) {
                    provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier, options: nil) { @Sendable item, error in
                        job.complete(Result {
                            try job.check()
                            if let error { throw error }
                            let url = (item as? URL) ?? (item as? Data).flatMap { URL(dataRepresentation: $0, relativeTo: nil) }
                            guard let url, url.isFileURL else { throw DropIssue("Drop files, not links.") }
                            let scoped = url.startAccessingSecurityScopedResource()
                            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                            guard scoped else { throw DropIssue("Ferry did not receive access to this dropped URL. Use Attach file instead.") }
                            return try receive(url, nil, nil, job.check)
                        })
                    }
                } else { job.complete(.failure(DropIssue("Drop files, not text or links."))) }
            }
        } onCancel: { job.cancel() }
    }

    nonisolated static func queued(_ copy: DroppedFile, mediaType: String? = nil) throws -> SelectedFile {
        let size = try copy.url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        return SelectedFile(dropped: copy, size: Int64(size), mediaType: mediaType)
    }
}

// The provider callback can outlive the awaiting task; cancellation retires both its continuation and any copy.
nonisolated final class ProviderLoad<Value: Sendable>: @unchecked Sendable {
    private let lock = NSLock()
    private var stopped = false
    private var progress: Progress?
    private var waiter: CheckedContinuation<Value, Error>?
    func install(_ c: CheckedContinuation<Value, Error>) -> Bool {
        lock.lock(); let active = !stopped; if active { waiter = c }; lock.unlock()
        if !active { c.resume(throwing: CancellationError()) }; return active
    }
    func watch(_ p: Progress) {
        lock.lock(); let cancel = stopped; if !cancel, waiter != nil { progress = p }; lock.unlock()
        if cancel { p.cancel() }
    }
    func check() throws { lock.lock(); defer { lock.unlock() }; if stopped { throw CancellationError() } }
    func complete(_ result: Result<Value, Error>) {
        lock.lock(); let c = waiter; waiter = nil; progress = nil; lock.unlock(); c?.resume(with: result)
    }
    func cancel() {
        lock.lock(); stopped = true; let p = progress, c = waiter; waiter = nil; progress = nil; lock.unlock()
        c?.resume(throwing: CancellationError()); p?.cancel()
    }
}

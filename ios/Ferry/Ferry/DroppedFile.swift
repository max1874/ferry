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

    /// The queue lives only in memory, so copies left by an earlier process belong
    /// to no entry: they are removed the first time this process takes a drop.
    private static let base: Result<URL, Error> = Result {
        let fileManager = FileManager.default
        let parent = fileManager.temporaryDirectory.appending(path: "FerryDrops", directoryHint: .isDirectory)
        if fileManager.fileExists(atPath: parent.path) { try fileManager.removeItem(at: parent) }
        try fileManager.createDirectory(at: parent, withIntermediateDirectories: true)
        return parent
    }

    let url: URL
    private let directory: URL

    /// Copies `source` now; call it inside the provider's callback. `name` is the
    /// name the sender sees; the source's extension is kept when the name has none.
    init(copying source: URL, name: String?) throws {
        let values = try source.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
        guard values.isRegularFile == true, let size = values.fileSize else { throw DropIssue("Drop files, not folders.") }
        guard Int64(size) <= SelectedFile.maximumBytes else { throw DropIssue("Files must be 64 MB or smaller.") }
        var leaf = (name?.isEmpty == false ? name! : source.lastPathComponent).unicodeScalars
            .map { CharacterSet.controlCharacters.contains($0) || "/\\:".unicodeScalars.contains($0) ? "_" : String($0) }.joined()
        if ["", ".", ".."].contains(leaf) { leaf = "file" }
        if (leaf as NSString).pathExtension.isEmpty, !source.pathExtension.isEmpty { leaf += "." + source.pathExtension }
        let fileManager = FileManager.default
        directory = try Self.base.get().appending(path: UUID().uuidString, directoryHint: .isDirectory)
        url = directory.appending(path: leaf, directoryHint: .notDirectory)
        try fileManager.createDirectory(at: directory, withIntermediateDirectories: false)
        do { try fileManager.copyItem(at: source, to: url) } catch {
            try? fileManager.removeItem(at: directory)
            throw error
        }
    }

    deinit { try? FileManager.default.removeItem(at: directory) }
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

    /// Copies one dropped item into the queue's private storage.
    static func load(_ provider: NSItemProvider) async throws -> SelectedFile {
        let name = provider.suggestedName
        if let type = fileType(of: provider) {
            return try await withCheckedThrowingContinuation { continuation in
                _ = provider.loadFileRepresentation(forTypeIdentifier: type.identifier) { @Sendable url, error in
                    continuation.resume(with: Result {
                        if let error { throw error }
                        guard let url else { throw DropIssue("The dropped file could not be read.") }
                        return try queued(DroppedFile(copying: url, name: name))
                    })
                }
            }
        }
        guard provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) else { throw DropIssue("Drop files, not text or links.") }
        return try await withCheckedThrowingContinuation { continuation in
            provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier, options: nil) { @Sendable item, error in
                continuation.resume(with: Result {
                    if let error { throw error }
                    let url = (item as? URL) ?? (item as? Data).flatMap { URL(dataRepresentation: $0, relativeTo: nil) }
                    guard let url, url.isFileURL else { throw DropIssue("Drop files, not links.") }
                    let scoped = url.startAccessingSecurityScopedResource()
                    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                    return try queued(DroppedFile(copying: url, name: nil))
                })
            }
        }
    }

    nonisolated static func queued(_ copy: DroppedFile) throws -> SelectedFile {
        let size = try copy.url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        return SelectedFile(dropped: copy, size: Int64(size))
    }
}

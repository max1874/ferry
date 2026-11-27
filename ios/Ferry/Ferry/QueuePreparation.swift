import CoreTransferable
import Foundation
import Observation
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

private nonisolated func snapshot(_ url: URL, name: String?, requireGrant: Bool = false, check: () throws -> Void = {}) throws -> SelectedFile {
    try check(); try Task.checkCancellation()
    guard url.isFileURL else { throw TransferIssue("Drop files, not links.") }
    let scoped = url.startAccessingSecurityScopedResource()
    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
    guard scoped || !requireGrant else { throw TransferIssue("Ferry did not receive access to this dropped URL. Use Attach file instead.") }
    let info = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
    guard info.isRegularFile == true, info.isSymbolicLink != true, let bytes = info.fileSize else { throw TransferIssue("Choose a readable file, not a folder.") }
    guard (0...TransferIO.fileLimit).contains(Int64(bytes)) else { throw TransferIO.tooLarge }
    var leaf = name.flatMap { $0.isEmpty ? nil : $0 } ?? url.lastPathComponent
    if (leaf as NSString).pathExtension.isEmpty, !url.pathExtension.isEmpty { leaf += "." + url.pathExtension }
    let owned = try TransferFile(name: leaf), output = try owned.create()
    defer { try? output.close() }
    let input = try TransferIO.regularFile(url); defer { try? input.close() }
    try TransferIO.read(input, into: output, limit: TransferIO.fileLimit, expected: Int64(bytes), hashing: false, check: check)
    try output.close(); try check(); try Task.checkCancellation()
    return SelectedFile(url: owned.url, name: owned.url.lastPathComponent, size: Int64(bytes), owner: owned)
}

private nonisolated struct PickedMedia: Transferable {
    let file: SelectedFile
    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .data) { item in
            try PickedMedia(file: snapshot(item.file, name: nil))
        }
    }
}

// NSItemProvider's temporary representation is valid ONLY inside the callback.
// Copy there, chunk by chunk. Cancellation also releases the awaiter if the
// provider never calls back; a late copy cannot enter a new queue/session.
private nonisolated final class DropLoad: @unchecked Sendable {
    private let lock = NSLock()
    private var stopped = false
    private var progress: Progress?
    private var waiter: CheckedContinuation<SelectedFile, Error>?
    func install(_ c: CheckedContinuation<SelectedFile, Error>) -> Bool {
        lock.lock(); let active = !stopped; if active { waiter = c }; lock.unlock()
        if !active { c.resume(throwing: CancellationError()) }; return active
    }
    func watch(_ p: Progress) {
        lock.lock(); let cancel = stopped; if !cancel, waiter != nil { progress = p }; lock.unlock()
        if cancel { p.cancel() }
    }
    func check() throws { lock.lock(); defer { lock.unlock() }; if stopped { throw CancellationError() } }
    func complete(_ result: Result<SelectedFile, Error>) {
        lock.lock(); let c = waiter; waiter = nil; progress = nil; lock.unlock(); c?.resume(with: result)
    }
    func cancel() {
        lock.lock(); stopped = true; let p = progress, c = waiter; waiter = nil; progress = nil; lock.unlock()
        c?.resume(throwing: CancellationError()); p?.cancel()
    }
}

@MainActor @Observable final class QueuePreparation {
    private(set) var task: Task<Void, Never>?
    func stop() { task?.cancel() }
    var busy: Bool { task != nil }

    private func prepare(count: Int, model: AppModel, get: @escaping @MainActor (Int) async throws -> SelectedFile) -> Bool {
        guard !busy, !model.isSending else { model.fileImportFailed(TransferIssue("Wait for the current operation. No files added.")); return false }
        guard model.canQueue(count) else { return false }
        let session = model.sessionID
        task = Task {
            defer { task = nil }
            var errors: [String] = []
            for i in 0..<count {
                do {
                    try Task.checkCancellation()
                    let file = try await get(i)
                    try Task.checkCancellation()
                    guard model.isActive, !model.localLock.locked, model.sessionID == session else { return }
                    model.queueSnapshot(file)
                } catch {
                    if Task.isCancelled { break }
                    errors.append("Item \(i + 1): \(error.localizedDescription)")
                }
            }
            if Task.isCancelled { errors.append("Preparation stopped. Already queued files were kept.") }
            if !errors.isEmpty, model.isActive, !model.localLock.locked, model.currentDevice != nil, model.sessionID == session {
                model.fileImportFailed(TransferIssue(errors.joined(separator: "\n")))
            }
        }
        return true
    }
    func photos(_ items: [PhotosPickerItem], model: AppModel) {
        _ = prepare(count: items.count, model: model) { index in
            guard let media = try await items[index].loadTransferable(type: PickedMedia.self) else { throw TransferIssue("Photo or video unavailable.") }
            return media.file
        }
    }
    static let dropTypes: [UTType] = [.fileURL, .image, .movie, .pdf, .audio]
    func drop(_ providers: [NSItemProvider], model: AppModel) -> Bool {
        prepare(count: providers.count, model: model) { i in
            let provider = providers[i], job = DropLoad(), name = provider.suggestedName
            return try await withTaskCancellationHandler {
                try await withCheckedThrowingContinuation { c in
                    guard job.install(c) else { return }
                    let offersURL = provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier)
                    // Prefer the system-delivered file representation over a raw URL.
                    // Text alone is not a file drag, but a Files drag may offer both.
                    let representation = provider.registeredTypeIdentifiers.compactMap { UTType($0) }.first { type in
                        !type.conforms(to: .url) && (offersURL ? type.conforms(to: .data) : Self.dropTypes.dropFirst().contains(where: { type.conforms(to: $0) }))
                    }
                    if representation == nil && offersURL {
                        provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier, options: nil) { @Sendable item, error in
                            job.complete(Result {
                                if let error { throw error }
                                let url = (item as? URL) ?? (item as? Data).flatMap { URL(dataRepresentation: $0, relativeTo: nil) }
                                guard let url else { throw TransferIssue("No readable dropped file.") }
                                return try snapshot(url, name: nil, requireGrant: true, check: job.check)
                            })
                        }
                    } else if let type = representation {
                        job.watch(provider.loadFileRepresentation(forTypeIdentifier: type.identifier) { @Sendable url, error in
                            job.complete(Result {
                                if let error { throw error }; guard let url else { throw TransferIssue("No readable dropped file.") }
                                return try snapshot(url, name: name, check: job.check)
                            })
                        })
                    } else { job.complete(.failure(TransferIssue("Drop files, not text or links."))) }
                }
            } onCancel: { job.cancel() }
        }
    }
}

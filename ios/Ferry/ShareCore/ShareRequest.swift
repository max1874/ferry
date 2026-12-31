import UIKit
import UniformTypeIdentifiers

/// All-or-nothing intake. A URL supplied as a file is never sent as a text message.
enum ShareRequest {
    case files([SelectedFile])
    case text(String)

    static func load(_ providers: [NSItemProvider], limit: Int64) async throws -> Self {
        guard !providers.isEmpty else { throw TransferIssue("Share a file, photo, text or link.") }
        var messages: [(provider: NSItemProvider, link: Bool)] = []
        var files: [SelectedFile] = []
        for provider in providers {
            try Task.checkCancellation()
            let types = provider.registeredTypeIdentifiers.compactMap { UTType($0) }
            let fileURL = provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier)
            if let type = DropIntake.fileType(of: provider) {
                files.append(try await type.conforms(to: .image) ? photo(provider, types: types, limit: limit)
                    : document(provider, type: type, limit: limit))
            } else if fileURL {
                files.append(try await DropIntake.load(provider, limit: limit))
            } else if provider.hasItemConformingToTypeIdentifier(UTType.url.identifier) {
                messages.append((provider, true))
            } else if provider.hasItemConformingToTypeIdentifier(UTType.plainText.identifier), provider.suggestedName == nil {
                messages.append((provider, false))
            } else if let type = types.first(where: { $0.conforms(to: .data) && !$0.conforms(to: .url) }) {
                files.append(try await document(provider, type: type, limit: limit))
            } else {
                throw TransferIssue("This item can’t be shared. Choose a file, photo, text or link.")
            }
        }
        // Ignore captions without loading them when the source also offers attachments.
        if !files.isEmpty { return .files(files) }
        var parts: [(text: String, link: Bool)] = []
        for message in messages {
            try Task.checkCancellation()
            let text = try await readText(message.provider, link: message.link)
            if !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { parts.append((text, message.link)) }
        }
        // Many apps repeat the link at the end of the text they share beside it.
        let texts = parts.filter { !$0.link }
        let kept = parts.filter { part in !part.link || !texts.contains { $0.text.contains(part.text) } }
        return try await textMessage(kept.map(\.text).joined(separator: "\n"), limit: limit)
    }

    private static func photo(_ provider: NSItemProvider, types: [UTType], limit: Int64) async throws -> SelectedFile {
        // Photos lists a converted JPEG ahead of the HEIC original.
        if let type = types.first(where: { $0.conforms(to: .heic) || $0.conforms(to: .heif) })
            ?? types.first(where: { $0.conforms(to: .image) && $0.preferredFilenameExtension != nil }) {
            return try await document(provider, type: type, limit: limit)
        }
        // An image held in memory names no format, and its file representation is an object archive.
        let job = ProviderLoad<SelectedFile>(), suggested = provider.suggestedName
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                guard job.install(continuation) else { return }
                provider.loadItem(forTypeIdentifier: UTType.image.identifier, options: nil) { @Sendable item, error in
                    job.complete(Result {
                        try job.check()
                        if let error { throw error }
                        if let url = item as? URL {
                            let scoped = url.startAccessingSecurityScopedResource()
                            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                            return try DropIntake.queued(DroppedFile(copying: url, name: suggested, limit: limit, check: job.check))
                        }
                        // A camera photo is stored sideways. Only JPEG says so in a way every client reads.
                        let image = item as? UIImage, upright = image?.imageOrientation == .up
                        let name = upright ? "image.png" : "image.jpg"
                        guard let data = upright ? image?.pngData() : image?.jpegData(compressionQuality: 0.95) else {
                            throw TransferIssue("This image could not be read.")
                        }
                        guard Int64(data.count) <= limit else { throw TransferIO.overLimit(name, limit: limit) }
                        return SelectedFile(pasted: data, name: name, mediaType: upright ? "image/png" : "image/jpeg")
                    })
                }
            }
        } onCancel: { job.cancel() }
    }

    private static func document(_ provider: NSItemProvider, type: UTType, limit: Int64) async throws -> SelectedFile {
        // The extension may be handling its first file. Foundation needs temporary
        // storage before it can hand us a file URL, even before our own copy starts.
        let fm = FileManager.default
        try fm.createDirectory(at: fm.temporaryDirectory, withIntermediateDirectories: true)
        // A document-only provider may grant a short-lived original URL. Request
        // it before asking Foundation to export a second temporary copy.
        if type.conforms(to: .pdf), !provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier),
           let item = try await originalPDF(provider, type: type, limit: limit) {
            return item
        }
        try Task.checkCancellation()
        do {
            return try await DropIntake.load(provider, limit: limit, preferredType: type, keepsFileName: true)
        } catch let error as NSError where error.domain == NSItemProvider.errorDomain &&
            error.code == NSItemProvider.ErrorCode.itemUnavailableError.rawValue {
            try Task.checkCancellation()
            // A remote PDF provider can supply the original bytes even when Foundation
            // cannot make its temporary file. Never follow paths embedded in the error.
            guard type.conforms(to: .pdf) else { throw unavailableFile }
            return try await pdfData(provider, type: type, limit: limit)
        }
    }

    private static let unavailableFile = TransferIssue("Couldn’t read the file from the source app. Save it to Files and share it from there.")

    // Some share extensions receive the original item instead of a temporary
    // representation. A granted URL is only valid during this callback.
    private static func originalPDF(_ provider: NSItemProvider, type: UTType, limit: Int64) async throws -> SelectedFile? {
        let job = ProviderLoad<SelectedFile?>()
        let name = provider.suggestedName
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                guard job.install(continuation) else { return }
                provider.loadItem(forTypeIdentifier: type.identifier, options: nil) { @Sendable item, error in
                    job.complete(Result {
                        try job.check()
                        guard error == nil else { return nil }
                        if let data = item as? Data, !data.isEmpty {
                            return try snapshotPDF(data, name: name, limit: limit, check: job.check)
                        }
                        guard let url = item as? URL, url.isFileURL, url.startAccessingSecurityScopedResource() else { return nil }
                        defer { url.stopAccessingSecurityScopedResource() }
                        do {
                            let file = try DroppedFile(copying: url, name: name, limit: limit, check: job.check)
                            return try DropIntake.queued(file, mediaType: "application/pdf")
                        } catch let issue as CocoaError where issue.code == .fileReadNoSuchFile || issue.code == .fileNoSuchFile {
                            // An expired grant can still have an exportable representation.
                            return nil
                        }
                    })
                }
            }
        } onCancel: { job.cancel() }
    }

    private static func pdfData(_ provider: NSItemProvider, type: UTType, limit: Int64) async throws -> SelectedFile {
        let job = ProviderLoad<SelectedFile>()
        let missing = unavailableFile, name = provider.suggestedName
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                guard job.install(continuation) else { return }
                job.watch(provider.loadDataRepresentation(forTypeIdentifier: type.identifier) { @Sendable data, error in
                    job.complete(Result {
                        try job.check()
                        guard error == nil, let data, !data.isEmpty else { throw missing }
                        return try snapshotPDF(data, name: name, limit: limit, check: job.check)
                    })
                })
            }
        } onCancel: { job.cancel() }
    }

    nonisolated private static func snapshotPDF(_ data: Data, name: String?, limit: Int64, check: () throws -> Void) throws -> SelectedFile {
        var leaf = name?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if leaf.isEmpty { leaf = "Document" }
        leaf = DroppedFile.named(leaf, ending: "pdf")
        let size = Int64(data.count)
        guard size <= limit else { throw TransferIO.overLimit(leaf, limit: limit) }
        try check()
        let owner = try TransferFile(name: leaf), output = try owner.create()
        defer { try? output.close() }
        for start in stride(from: data.startIndex, to: data.endIndex, by: 256 << 10) {
            try check()
            let end = min(start + (256 << 10), data.endIndex)
            try output.write(contentsOf: data[start..<end])
        }
        try output.close()
        try check()
        return SelectedFile(snapshot: owner, size: size, mediaType: "application/pdf")
    }

    static func textMessage(_ text: String, limit: Int64) async throws -> Self {
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw TransferIssue("Share nonempty text.")
        }
        let size = Int64(text.utf8.count)
        if size <= 65_536 { return .text(text) }
        let name = "Shared text.txt"
        guard size <= limit else { throw TransferIO.overLimit(name, limit: limit) }
        let file = try await snapshotText(text, name: name, size: size)
        return .files([file])
    }

    // A shared document follows the server's file limit, independently of clipboard paste limits.
    @concurrent private static func snapshotText(_ text: String, name: String, size: Int64) async throws -> SelectedFile {
        try Task.checkCancellation()
        let owner = try TransferFile(name: name), output = try owner.create()
        defer { try? output.close() }
        var source = text
        try source.withUTF8 { bytes in
            for start in stride(from: 0, to: bytes.count, by: 256 << 10) {
                try Task.checkCancellation()
                let end = min(start + (256 << 10), bytes.count)
                try output.write(contentsOf: Data(bytes[start..<end]))
            }
        }
        try output.close()
        try Task.checkCancellation()
        return SelectedFile(snapshot: owner, size: size, mediaType: "text/plain")
    }

    private static func readText(_ provider: NSItemProvider, link: Bool) async throws -> String {
        let job = ProviderLoad<String>()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                guard job.install(continuation) else { return }
                if link {
                    // NSURL providers can serialize public.url as a property list.
                    // Ask Foundation for a typed URL instead of treating the bytes as UTF-8.
                    job.watch(provider.loadObject(ofClass: URL.self) { @Sendable url, error in
                        job.complete(Result {
                            try job.check()
                            if let error { throw error }
                            guard let url, let scheme = url.scheme?.lowercased(), ["http", "https"].contains(scheme),
                                  let host = url.host, !host.isEmpty else {
                                throw TransferIssue("This web link could not be read.")
                            }
                            return url.absoluteString
                        })
                    })
                } else {
                    provider.loadItem(forTypeIdentifier: UTType.plainText.identifier, options: nil) { @Sendable item, error in
                        job.complete(Result {
                            try job.check()
                            if let error { throw error }
                            guard let text = (item as? String) ?? (item as? Data).flatMap({ String(data: $0, encoding: .utf8) }) else {
                                throw TransferIssue("This text could not be read.")
                            }
                            return text
                        })
                    }
                }
            }
        } onCancel: { job.cancel() }
    }
}

/// What one share sends. Files that belong together carry the same batch ID.
struct ShareQueue {
    private(set) var files: [SelectedFile] = []
    private(set) var text: String?

    init(_ request: ShareRequest, expiresIn: Int?) {
        switch request {
        case .text(let value): text = value
        case .files(let selection):
            var batch: String? = nil
            files = selection.enumerated().map { index, file in
                // Each group must fit in a downloadable ZIP. A trailing singleton stands alone.
                if index.isMultiple(of: TimelineJSON.maxGroupFiles) {
                    batch = selection.count - index > 1 ? OutboxItem.newID() : nil
                }
                var entry = file
                entry.batchID = batch
                entry.expiresIn = expiresIn
                return entry
            }
        }
    }
}

/// Takes one share from the source app into the outbox. Asks the server nothing, so the share sheet never waits for it.
@MainActor struct ShareIntake {
    var store = ShareConnectionStore()
    var outbox = ShareOutbox.shared

    /// All or nothing. What went wrong is already on its way to the user when this throws.
    func send(_ providers: [NSItemProvider]) async throws {
        let connection: ShareConnection, token: String
        do {
            connection = try ShareConnection.load(from: store.file)
            token = try store.token(for: connection)
        } catch {
            ShareOutbox.notify(ShareConnection.unavailable.message)
            throw error
        }
        do {
            let request = try await ShareRequest.load(providers, limit: connection.fileLimit ?? TransferIO.fileLimit)
            try await send(ShareQueue(request, expiresIn: connection.expiresIn), connection: connection, token: token)
        } catch {
            outbox.refuse(OutboxItem.owner(origin: connection.origin, token: token), origin: connection.origin, reason: error.localizedDescription)
            throw error
        }
    }

    /// Copies every body into the outbox, then hands them to the system together.
    private func send(_ queue: ShareQueue, connection: ShareConnection, token: String) async throws {
        let timeline = connection.destination ?? ShareConnection.fallback
        let target = try ServerEndpoint(connection.origin).scoped(timeline.id)
        var items: [OutboxItem] = []
        func add(_ name: String, path: String, type: String, body: TransferFile, size: Int64, file: SelectedFile? = nil) throws {
            let item = OutboxItem(id: OutboxItem.newID(), owner: OutboxItem.owner(origin: connection.origin, token: token),
                                  origin: connection.origin, timelineName: timeline.name,
                                  name: name, url: target.content(path: path), contentType: type, size: size,
                                  isImage: file?.mediaType.hasPrefix("image/") == true, batchID: file?.batchID, expiresIn: connection.expiresIn)
            try outbox.add(item, body: body)
            items.append(item)
        }
        do {
            if let text = queue.text {
                let bytes = try MessageExpiry.textBody(text, expiresIn: connection.expiresIn), body = try TransferFile()
                try bytes.write(to: body.url)
                try add("Message", path: "/api/v1/messages/text", type: "application/json", body: body, size: Int64(bytes.count))
            }
            for file in queue.files {
                let boundary = "Ferry-\(UUID().uuidString)"
                try add(file.name, path: "/api/v1/messages/file", type: "multipart/form-data; boundary=\(boundary)",
                        body: await file.multipartBody(boundary: boundary), size: file.size, file: file)
            }
            // The copy can take long enough for the connection to change.
            guard try store.token(for: connection) == token else { throw ShareConnection.changed }
            try outbox.send(items, token: token)
        } catch {
            outbox.remove(items)
            throw error
        }
    }
}

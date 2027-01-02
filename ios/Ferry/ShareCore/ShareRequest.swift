import UIKit
import UniformTypeIdentifiers

/// A shared file written once into its final multipart body, ready to move into `ShareOutbox`.
nonisolated struct StagedFile: Sendable {
    let body: TransferFile
    let name: String
    let size: Int64
    let mediaType: String
    let boundary: String

    static func copying(_ source: URL, name: String?, mediaType: String?, limit: Int64, check: () throws -> Void) throws -> Self {
        try check()
        let values = try source.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
        guard values.isRegularFile == true, values.isSymbolicLink != true, let rawSize = values.fileSize else {
            throw DropIssue("Drop files, not folders.")
        }
        let size = Int64(rawSize)
        guard (0...limit).contains(size) else { throw TransferIO.overLimit(source.lastPathComponent, limit: limit) }
        let leaf = TransferFile.safeLeaf(DroppedFile.named(name.flatMap { $0.isEmpty ? nil : $0 } ?? source.lastPathComponent, ending: source.pathExtension))
        let resolvedType = mediaType ?? (UTType(filenameExtension: (leaf as NSString).pathExtension)?.preferredMIMEType ?? "application/octet-stream")
        let boundary = "Ferry-\(UUID().uuidString)"
        let body = try TransferFile(), output = try body.create()
        defer { try? output.close() }
        let input = try TransferIO.regularFile(source); defer { try? input.close() }
        try output.write(contentsOf: SelectedFile.multipartHeader(boundary: boundary, name: leaf, mediaType: resolvedType))
        try TransferIO.read(input, into: output, limit: limit, expected: size, hashing: false, check: check)
        try output.write(contentsOf: SelectedFile.multipartTrailer(boundary: boundary))
        try output.close()
        try check()
        return Self(body: body, name: leaf, size: size, mediaType: resolvedType, boundary: boundary)
    }

    static func wrapping(_ data: Data, name: String, mediaType: String, limit: Int64, check: () throws -> Void) throws -> Self {
        let leaf = TransferFile.safeLeaf(name)
        let size = Int64(data.count)
        guard size <= limit else { throw TransferIO.overLimit(leaf, limit: limit) }
        try check()
        let boundary = "Ferry-\(UUID().uuidString)"
        let body = try TransferFile(), output = try body.create()
        defer { try? output.close() }
        try output.write(contentsOf: SelectedFile.multipartHeader(boundary: boundary, name: leaf, mediaType: mediaType))
        for start in stride(from: data.startIndex, to: data.endIndex, by: 256 << 10) {
            try check()
            let end = min(start + (256 << 10), data.endIndex)
            try output.write(contentsOf: data[start..<end])
        }
        try output.write(contentsOf: SelectedFile.multipartTrailer(boundary: boundary))
        try output.close()
        try check()
        return Self(body: body, name: leaf, size: size, mediaType: mediaType, boundary: boundary)
    }

    @concurrent static func wrappingText(_ text: String, name: String, size: Int64) async throws -> Self {
        try Task.checkCancellation()
        let boundary = "Ferry-\(UUID().uuidString)"
        let body = try TransferFile(), output = try body.create()
        defer { try? output.close() }
        try output.write(contentsOf: SelectedFile.multipartHeader(boundary: boundary, name: name, mediaType: "text/plain"))
        var source = text
        try source.withUTF8 { bytes in
            for start in stride(from: 0, to: bytes.count, by: 256 << 10) {
                try Task.checkCancellation()
                let end = min(start + (256 << 10), bytes.count)
                try output.write(contentsOf: Data(bytes[start..<end]))
            }
        }
        try output.write(contentsOf: SelectedFile.multipartTrailer(boundary: boundary))
        try output.close()
        try Task.checkCancellation()
        return Self(body: body, name: name, size: size, mediaType: "text/plain", boundary: boundary)
    }
}

/// One share staged in a single pass for `ShareOutbox`.
nonisolated enum StagedShare: Sendable {
    case files([StagedFile])
    case text(String)
}

/// Controls whether a shared item becomes an in-memory/temp `SelectedFile` or a ready multipart `StagedFile`.
private nonisolated struct ShareSink<Item: Sendable>: Sendable {
    let fromURL: @Sendable (_ url: URL, _ name: String?, _ mediaType: String?, _ limit: Int64, _ check: () throws -> Void) throws -> Item
    let fromPDFData: @Sendable (_ data: Data, _ name: String, _ limit: Int64, _ check: () throws -> Void) throws -> Item
    let fromImageData: @Sendable (_ data: Data, _ name: String, _ mediaType: String, _ limit: Int64, _ check: () throws -> Void) throws -> Item
    let fromLongText: @Sendable (_ text: String, _ name: String, _ size: Int64) async throws -> Item
}

/// All-or-nothing intake. A URL supplied as a file is never sent as a text message.
enum ShareRequest {
    case files([SelectedFile])
    case text(String)

    static func load(_ providers: [NSItemProvider], limit: Int64) async throws -> Self {
        switch try await intake(providers, limit: limit, sink: selectedSink) {
        case .files(let files): .files(files)
        case .text(let text): .text(text)
        }
    }

    static func stage(_ providers: [NSItemProvider], limit: Int64) async throws -> StagedShare {
        switch try await intake(providers, limit: limit, sink: stagedSink) {
        case .files(let files): .files(files)
        case .text(let text): .text(text)
        }
    }

    private enum Parsed<Item: Sendable> {
        case files([Item])
        case text(String)
    }

    private static let selectedSink = ShareSink<SelectedFile>(
        fromURL: { url, name, mediaType, limit, check in
            try DropIntake.queued(DroppedFile(copying: url, name: name, limit: limit, check: check), mediaType: mediaType)
        },
        fromPDFData: { data, leaf, limit, check in
            try snapshotPDF(data, leaf: leaf, limit: limit, check: check)
        },
        fromImageData: { data, name, mediaType, limit, _ in
            guard Int64(data.count) <= limit else { throw TransferIO.overLimit(name, limit: limit) }
            return SelectedFile(pasted: data, name: name, mediaType: mediaType)
        },
        fromLongText: { text, name, size in
            try await snapshotText(text, name: name, size: size)
        }
    )

    private static let stagedSink = ShareSink<StagedFile>(
        fromURL: { url, name, mediaType, limit, check in
            try StagedFile.copying(url, name: name, mediaType: mediaType, limit: limit, check: check)
        },
        fromPDFData: { data, leaf, limit, check in
            try StagedFile.wrapping(data, name: leaf, mediaType: "application/pdf", limit: limit, check: check)
        },
        fromImageData: { data, name, mediaType, limit, check in
            try StagedFile.wrapping(data, name: name, mediaType: mediaType, limit: limit, check: check)
        },
        fromLongText: { text, name, size in
            try await StagedFile.wrappingText(text, name: name, size: size)
        }
    )

    private static func intake<Item: Sendable>(_ providers: [NSItemProvider], limit: Int64, sink: ShareSink<Item>) async throws -> Parsed<Item> {
        guard !providers.isEmpty else { throw TransferIssue("Share a file, photo, text or link.") }
        var messages: [(provider: NSItemProvider, link: Bool)] = []
        var files: [Item] = []
        for provider in providers {
            try Task.checkCancellation()
            let types = provider.registeredTypeIdentifiers.compactMap { UTType($0) }
            let fileURL = provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier)
            if let type = DropIntake.fileType(of: provider) {
                files.append(try await type.conforms(to: .image) ? photo(provider, types: types, limit: limit, sink: sink)
                    : document(provider, type: type, limit: limit, sink: sink))
            } else if fileURL {
                files.append(try await DropIntake.load(provider) { url, name, mediaType, check in
                    try sink.fromURL(url, name, mediaType, limit, check)
                })
            } else if provider.hasItemConformingToTypeIdentifier(UTType.url.identifier) {
                messages.append((provider, true))
            } else if provider.hasItemConformingToTypeIdentifier(UTType.plainText.identifier), provider.suggestedName == nil {
                messages.append((provider, false))
            } else if let type = types.first(where: { $0.conforms(to: .data) && !$0.conforms(to: .url) }) {
                files.append(try await document(provider, type: type, limit: limit, sink: sink))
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
        return try await parsedText(kept.map(\.text).joined(separator: "\n"), limit: limit, sink: sink)
    }

    private static func photo<Item: Sendable>(_ provider: NSItemProvider, types: [UTType], limit: Int64, sink: ShareSink<Item>) async throws -> Item {
        // Photos lists a converted JPEG ahead of the HEIC original.
        if let type = types.first(where: { $0.conforms(to: .heic) || $0.conforms(to: .heif) })
            ?? types.first(where: { $0.conforms(to: .image) && $0.preferredFilenameExtension != nil }) {
            return try await document(provider, type: type, limit: limit, sink: sink)
        }
        // An image held in memory names no format, and its file representation is an object archive.
        let job = ProviderLoad<Item>(), suggested = provider.suggestedName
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
                            return try sink.fromURL(url, suggested, nil, limit, job.check)
                        }
                        // A camera photo is stored sideways. Only JPEG says so in a way every client reads.
                        let image = item as? UIImage, upright = image?.imageOrientation == .up
                        let name = upright ? "image.png" : "image.jpg"
                        guard let data = upright ? image?.pngData() : image?.jpegData(compressionQuality: 0.95) else {
                            throw TransferIssue("This image could not be read.")
                        }
                        return try sink.fromImageData(data, name, upright ? "image/png" : "image/jpeg", limit, job.check)
                    })
                }
            }
        } onCancel: { job.cancel() }
    }

    private static func document<Item: Sendable>(_ provider: NSItemProvider, type: UTType, limit: Int64, sink: ShareSink<Item>) async throws -> Item {
        // The extension may be handling its first file. Foundation needs temporary
        // storage before it can hand us a file URL, even before our own copy starts.
        let fm = FileManager.default
        try fm.createDirectory(at: fm.temporaryDirectory, withIntermediateDirectories: true)
        // A document-only provider may grant a short-lived original URL. Request
        // it before asking Foundation to export a second temporary copy.
        if type.conforms(to: .pdf), !provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier),
           let item = try await originalPDF(provider, type: type, limit: limit, sink: sink) {
            return item
        }
        try Task.checkCancellation()
        do {
            return try await DropIntake.load(provider, preferredType: type, keepsFileName: true) { url, name, mediaType, check in
                try sink.fromURL(url, name, mediaType, limit, check)
            }
        } catch let error as NSError where error.domain == NSItemProvider.errorDomain &&
            error.code == NSItemProvider.ErrorCode.itemUnavailableError.rawValue {
            try Task.checkCancellation()
            // A remote PDF provider can supply the original bytes even when Foundation
            // cannot make its temporary file. Never follow paths embedded in the error.
            guard type.conforms(to: .pdf) else { throw unavailableFile }
            return try await pdfData(provider, type: type, limit: limit, sink: sink)
        }
    }

    private static let unavailableFile = TransferIssue("Couldn’t read the file from the source app. Save it to Files and share it from there.")

    private nonisolated static func pdfLeaf(_ name: String?) -> String {
        var leaf = name?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if leaf.isEmpty { leaf = "Document" }
        return DroppedFile.named(leaf, ending: "pdf")
    }

    // Some share extensions receive the original item instead of a temporary
    // representation. A granted URL is only valid during this callback.
    private static func originalPDF<Item: Sendable>(_ provider: NSItemProvider, type: UTType, limit: Int64, sink: ShareSink<Item>) async throws -> Item? {
        let job = ProviderLoad<Item?>()
        let name = provider.suggestedName
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                guard job.install(continuation) else { return }
                provider.loadItem(forTypeIdentifier: type.identifier, options: nil) { @Sendable item, error in
                    job.complete(Result {
                        try job.check()
                        guard error == nil else { return nil }
                        if let data = item as? Data, !data.isEmpty {
                            return try sink.fromPDFData(data, pdfLeaf(name), limit, job.check)
                        }
                        guard let url = item as? URL, url.isFileURL, url.startAccessingSecurityScopedResource() else { return nil }
                        defer { url.stopAccessingSecurityScopedResource() }
                        do {
                            return try sink.fromURL(url, name, "application/pdf", limit, job.check)
                        } catch let issue as CocoaError where issue.code == .fileReadNoSuchFile || issue.code == .fileNoSuchFile {
                            // An expired grant can still have an exportable representation.
                            return nil
                        }
                    })
                }
            }
        } onCancel: { job.cancel() }
    }

    private static func pdfData<Item: Sendable>(_ provider: NSItemProvider, type: UTType, limit: Int64, sink: ShareSink<Item>) async throws -> Item {
        let job = ProviderLoad<Item>()
        let missing = unavailableFile, name = provider.suggestedName
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                guard job.install(continuation) else { return }
                job.watch(provider.loadDataRepresentation(forTypeIdentifier: type.identifier) { @Sendable data, error in
                    job.complete(Result {
                        try job.check()
                        guard error == nil, let data, !data.isEmpty else { throw missing }
                        return try sink.fromPDFData(data, pdfLeaf(name), limit, job.check)
                    })
                })
            }
        } onCancel: { job.cancel() }
    }

    nonisolated private static func snapshotPDF(_ data: Data, leaf: String, limit: Int64, check: () throws -> Void) throws -> SelectedFile {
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
        switch try await parsedText(text, limit: limit, sink: selectedSink) {
        case .files(let files): .files(files)
        case .text(let value): .text(value)
        }
    }

    private static func parsedText<Item: Sendable>(_ text: String, limit: Int64, sink: ShareSink<Item>) async throws -> Parsed<Item> {
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw TransferIssue("Share nonempty text.")
        }
        let size = Int64(text.utf8.count)
        if size <= 65_536 { return .text(text) }
        let name = "Shared text.txt"
        guard size <= limit else { throw TransferIO.overLimit(name, limit: limit) }
        let file = try await sink.fromLongText(text, name, size)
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

/// What the sender sees in the compact confirmation capsule over the source app.
nonisolated enum ShareProgress: Equatable, Sendable {
    case sending
    case sent(timeline: String?)
    case continuing
    case failed(String)

    var text: String {
        switch self {
        case .sending: "Sending…"
        case .sent(let timeline): timeline.map { "Sent to \($0)" } ?? "Sent to FerryDrop"
        case .continuing: "Sending in background"
        case .failed(let message): message
        }
    }

    var isFinished: Bool {
        if case .sending = self { return false }
        return true
    }
}

/// Takes one share from the source app into the outbox in a single pass, then waits briefly for the server's
/// confirmation so everyday LAN shares confirm on screen while slow or offline ones continue in the background.
@MainActor struct ShareIntake {
    nonisolated static let confirmWait: Duration = .milliseconds(1800)
    nonisolated static let failureCaption = "Not sent. Open FerryDrop."

    var store = ShareConnectionStore()
    var outbox = ShareOutbox.shared

    func take(_ providers: [NSItemProvider]) async {
        _ = await run(providers, wait: .zero)
    }

    /// All or nothing before handover. Once handed to `ShareOutbox`, cancelling the UI never withdraws the upload.
    func run(_ providers: [NSItemProvider], wait: Duration = Self.confirmWait,
             onHandedOver: (@Sendable () -> Void)? = nil) async -> ShareProgress {
        let file = store.file
        let outbox = outbox
        let credentials = store.credentials
        let readToken: @Sendable (String) async throws -> String? = if credentials is KeychainCredentialStore {
            { origin in try KeychainCredentialStore.readToken(for: origin) }
        } else {
            { @MainActor origin in try credentials.token(for: origin) }
        }
        return await Self.run(providers, file: file, outbox: outbox, wait: wait,
                              readToken: readToken, onHandedOver: onHandedOver)
    }

    /// Production entry point for the share extension: resolves App Group containers, reads Keychain
    /// credentials, hands off to `ShareOutbox` and records refusals off `@MainActor` so the
    /// confirmation capsule renders on its first frame without stalling UIKit presentation.
    static func runExtension(_ providers: [NSItemProvider],
                             wait: Duration = Self.confirmWait,
                             onHandedOver: (@Sendable () -> Void)? = nil) async -> ShareProgress {
        let (file, outbox) = await Self.resolveProductionContainers()
        return await run(providers, file: file, outbox: outbox, wait: wait,
                         readToken: { origin in try KeychainCredentialStore.readToken(for: origin) },
                         onHandedOver: onHandedOver)
    }

    @concurrent nonisolated private static func resolveProductionContainers() async -> (URL?, ShareOutbox) {
        (ShareConnection.location, ShareOutbox.shared)
    }

    @concurrent nonisolated private static func loadConnectionAndToken(
        file: URL?,
        readToken: @Sendable (String) async throws -> String?
    ) async throws -> (ShareConnection, String) {
        let connection = try ShareConnection.load(from: file)
        let token = try await validatedToken(for: connection, file: file, readToken: readToken)
        return (connection, token)
    }

    @concurrent nonisolated private static func validatedToken(
        for expected: ShareConnection,
        file: URL?,
        readToken: @Sendable (String) async throws -> String?
    ) async throws -> String {
        let current = try ShareConnection.load(from: file)
        let token = try await readToken(expected.origin)
        return try ShareConnection.verify(current, matches: expected, token: token)
    }

    @concurrent nonisolated private static func recordRefusal(_ reason: String, in outbox: ShareOutbox) async {
        await outbox.refuse(reason)
    }

    private static func run(_ providers: [NSItemProvider], file: URL?,
                            outbox: ShareOutbox, wait: Duration,
                            readToken: @escaping @Sendable (String) async throws -> String?,
                            onHandedOver: (@Sendable () -> Void)?) async -> ShareProgress {
        do {
            let (connection, token) = try await loadConnectionAndToken(file: file, readToken: readToken)
            let timeline = connection.destination ?? ShareConnection.fallback
            let target = try ServerEndpoint(connection.origin).scoped(timeline.id)
            let textURL = target.content(path: "/api/v1/messages/text")
            let fileURL = target.content(path: "/api/v1/messages/file")
            let staged = try await ShareRequest.stage(providers, limit: connection.fileLimit ?? TransferIO.fileLimit)
            return try await Self.send(staged, connection: connection, timeline: timeline,
                                       textURL: textURL, fileURL: fileURL, token: token, outbox: outbox,
                                       wait: wait, verifyToken: { try await validatedToken(for: connection, file: file, readToken: readToken) },
                                       onHandedOver: onHandedOver)
        } catch {
            let reason = Task.isCancelled ? "The share was interrupted. Share it again." : error.localizedDescription
            await recordRefusal(reason, in: outbox)
            return .failed(Self.failureCaption)
        }
    }

    /// Moves every staged body into the outbox, hands them to the system together, and waits briefly for answers.
    @concurrent private static func send(_ staged: StagedShare, connection: ShareConnection,
                                         timeline: ShareTimeline, textURL: URL, fileURL: URL,
                                         token: String, outbox: ShareOutbox, wait: Duration,
                                         verifyToken: @Sendable () async throws -> String,
                                         onHandedOver: (@Sendable () -> Void)?) async throws -> ShareProgress {
        var items: [OutboxItem] = []
        func add(_ name: String, url: URL, type: String, body: TransferFile, size: Int64,
                 isImage: Bool = false, batchID: String? = nil) throws {
            let item = OutboxItem(id: OutboxItem.newID(), owner: OutboxItem.owner(origin: connection.origin, token: token),
                                  origin: connection.origin, timelineName: timeline.name,
                                  name: name, url: url, contentType: type, size: size,
                                  isImage: isImage, batchID: batchID, expiresIn: connection.expiresIn)
            try outbox.add(item, body: body)
            items.append(item)
        }
        do {
            switch staged {
            case .text(let text):
                let bytes = try MessageExpiry.textBody(text, expiresIn: connection.expiresIn), body = try TransferFile()
                try bytes.write(to: body.url)
                try add("Message", url: textURL, type: "application/json", body: body, size: Int64(bytes.count))
            case .files(let files):
                var batch: String? = nil
                for (index, file) in files.enumerated() {
                    if index.isMultiple(of: TimelineJSON.maxGroupFiles) {
                        batch = files.count - index > 1 ? OutboxItem.newID() : nil
                    }
                    try add(file.name, url: fileURL,
                            type: "multipart/form-data; boundary=\(file.boundary)",
                            body: file.body, size: file.size,
                            isImage: file.mediaType.hasPrefix("image/"), batchID: batch)
                }
            }
            // The copy can take long enough for the connection to change or the host app to background.
            try Task.checkCancellation()
            guard try await verifyToken() == token else { throw ShareConnection.changed }
            try Task.checkCancellation()

            var pending = Set(items.map(\.id))
            let (answers, yieldAnswer) = AsyncStream.makeStream(of: (String, OutboxItem.Outcome?).self)
            let listener = outbox.addAnswerListener { id, outcome in yieldAnswer.yield((id, outcome)) }
            defer {
                outbox.removeAnswerListener(listener)
                yieldAnswer.finish()
            }
            try outbox.send(items, token: token)
            // Past this point the system owns the upload. Do not remove items if the UI closes or times out.
            onHandedOver?()

            guard wait > .zero else { return .continuing }
            return await withTaskCancellationHandler {
                let timer = Task {
                    try? await Task.sleep(for: wait)
                    yieldAnswer.finish()
                }
                defer { timer.cancel() }
                for await (id, outcome) in answers {
                    guard pending.remove(id) != nil else { continue }
                    if case .failed = outcome { return .failed(Self.failureCaption) }
                    if pending.isEmpty { return .sent(timeline: connection.hidesTimeline ? nil : timeline.name) }
                }
                return .continuing
            } onCancel: {
                yieldAnswer.finish()
            }
        } catch {
            outbox.remove(items)
            throw error
        }
    }
}

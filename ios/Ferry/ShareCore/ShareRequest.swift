import UIKit
import UniformTypeIdentifiers

/// All-or-nothing intake. A URL supplied as a file is never sent as a text message.
enum ShareRequest {
    case files([SelectedFile])
    case text(String)

    private enum Item {
        case file(UTType?), image, link, text
    }

    /// Files win over a caption or link beside them, as on Android. Text and its link are one message.
    static func load(_ providers: [NSItemProvider], limit: Int64) async throws -> Self {
        let items = try providers.map { ($0, try item($0)) }
        var sources: [(NSItemProvider, Item)] = [], links: [NSItemProvider] = [], texts: [NSItemProvider] = []
        for (provider, item) in items {
            switch item {
            case .file, .image: sources.append((provider, item))
            case .link: links.append(provider)
            case .text: texts.append(provider)
            }
        }
        guard sources.count <= TransferIO.queueLimit, !sources.isEmpty || (links.count <= 1 && texts.count <= 1 && !items.isEmpty) else {
            throw TransferIssue("Share 1–\(TransferIO.queueLimit) files or a single text or link.")
        }
        var files: [SelectedFile] = []
        for (provider, item) in sources {
            try Task.checkCancellation()
            if case .file(let type) = item {
                files.append(try await DropIntake.load(provider, limit: limit, preferredType: type, keepsFileName: true))
            } else {
                files.append(try await readImage(provider, limit: limit))
            }
        }
        if !files.isEmpty { return .files(files) }
        var message = ""
        if let text = texts.first { message = try await readText(text) }
        if let provider = links.first {
            let link = try await readLink(provider)
            if !message.contains(link) { message += (message.isEmpty ? "" : "\n") + link }
        }
        return try textMessage(message)
    }

    private static func item(_ provider: NSItemProvider) throws -> Item {
        let types = provider.registeredTypeIdentifiers.compactMap { UTType($0) }
        if let type = DropIntake.fileType(of: provider) {
            guard type.conforms(to: .image) else { return .file(type) }
            // Photos lists a converted JPEG ahead of the HEIC original.
            if let original = types.first(where: { $0.conforms(to: .heic) || $0.conforms(to: .heif) }) { return .file(original) }
            // An image held in memory names no format, and its file representation is an object archive.
            guard type.preferredMIMEType == nil else { return .file(type) }
            return types.first { $0.conforms(to: .image) && $0.preferredMIMEType != nil }.map { .file($0) } ?? .image
        }
        if provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) { return .file(nil) }
        if provider.hasItemConformingToTypeIdentifier(UTType.url.identifier) { return .link }
        if provider.hasItemConformingToTypeIdentifier(UTType.plainText.identifier), provider.suggestedName == nil { return .text }
        if let type = types.first(where: { $0.conforms(to: .data) && !$0.conforms(to: .url) }) { return .file(type) }
        throw TransferIssue("This item can’t be shared. Choose a file, photo, text or link.")
    }

    static func textMessage(_ text: String) throws -> Self {
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, text.utf8.count <= 65_536 else {
            throw TransferIssue("Share nonempty text up to 64 KiB.")
        }
        return .text(text)
    }

    private static func readImage(_ provider: NSItemProvider, limit: Int64) async throws -> SelectedFile {
        try await read { job in
            provider.loadItem(forTypeIdentifier: UTType.image.identifier, options: nil) { @Sendable item, error in
                job.complete(Result {
                    try job.check()
                    if let error { throw error }
                    if let url = item as? URL { return try DropIntake.queued(DroppedFile(copying: url, name: nil, limit: limit, check: job.check)) }
                    guard let data = (item as? UIImage)?.pngData() else { throw TransferIssue("This image could not be read.") }
                    guard Int64(data.count) <= limit else { throw TransferIO.overLimit("image.png", limit: limit) }
                    return SelectedFile(pasted: data, name: "image.png", mediaType: "image/png")
                })
            }
        }
    }

    /// A provider may archive its URL, so only NSURL itself can decode every form that apps register.
    private static func readLink(_ provider: NSItemProvider) async throws -> String {
        try await read { job in
            job.watch(provider.loadObject(ofClass: URL.self) { @Sendable url, error in
                job.complete(Result {
                    try job.check()
                    if let error { throw error }
                    guard let url, let scheme = url.scheme?.lowercased(), ["http", "https"].contains(scheme), url.host != nil else {
                        throw TransferIssue("This web link could not be read.")
                    }
                    return url.absoluteString
                })
            })
        }
    }

    private static func readText(_ provider: NSItemProvider) async throws -> String {
        try await read { job in
            provider.loadItem(forTypeIdentifier: UTType.plainText.identifier, options: nil) { @Sendable item, error in
                job.complete(Result {
                    try job.check()
                    if let error { throw error }
                    guard let value = (item as? String) ?? (item as? Data).flatMap({ String(data: $0, encoding: .utf8) }) else {
                        throw TransferIssue("This text could not be read.")
                    }
                    return value
                })
            }
        }
    }

    private static func read<Value: Sendable>(_ start: (ProviderLoad<Value>) -> Void) async throws -> Value {
        let job = ProviderLoad<Value>()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                guard job.install(continuation) else { return }
                start(job)
            }
        } onCancel: { job.cancel() }
    }
}

/// A file leaves the queue only on its own receipt. A partial retry keeps the
/// original destination and batch ID and resumes with the unconfirmed suffix.
struct ShareQueue {
    private(set) var files: [SelectedFile] = []
    private(set) var text: String?
    private var receipts: Set<String> = []
    var confirmed: Int { receipts.count }
    private let expiresIn: Int?
    private(set) var expiryIgnored = false
    private(set) var downgraded = 0
    private(set) var bytesSent: Int64 = 0
    var isEmpty: Bool { files.isEmpty && text == nil }
    var finished: Bool { isEmpty || expiryIgnored }

    init(_ request: ShareRequest, expiresIn: Int?) {
        self.expiresIn = expiresIn
        switch request {
        case .text(let value): text = value
        case .files(let selection):
            let batch = selection.count > 1 ? UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased() : nil
            files = selection.map { file in
                var entry = file
                entry.batchID = batch
                entry.expiresIn = expiresIn
                return entry
            }
        }
    }

    func progress(for file: SelectedFile) -> UploadProgress {
        UploadProgress(file: file.id, position: confirmed + 1, count: confirmed + files.count, name: file.name,
                       done: bytesSent, size: file.size, total: bytesSent + files.reduce(0) { $0 + $1.size })
    }

    mutating func confirm(_ receipt: ShareReceipt) throws {
        guard TimelineJSON.hex(receipt.id), receipt.sequence > 0, !receipts.contains(receipt.id) else { throw FerryClientError.invalidResponse }
        if let first = files.first, receipt.kind == "file", let file = receipt.file, file.size == first.size {
            if first.mediaType.hasPrefix("image/"), file.presentation == "file" { downgraded += 1 }
            bytesSent += first.size
            files.removeFirst()
        } else if let text, receipt.kind == "text", receipt.text == text {
            self.text = nil
        } else {
            throw FerryClientError.invalidResponse
        }
        if expiresIn != nil, MessageExpiry.instant(receipt.expires_at) == nil { expiryIgnored = true }
        receipts.insert(receipt.id)
    }
}

nonisolated struct ShareReceipt: Decodable {
    nonisolated struct File: Decodable { let size: Int64; let presentation: String? }
    let id: String
    let sequence: Int64
    let kind: String
    let text: String?
    let file: File?
    let expires_at: String?
}

struct ShareClient: FileUploading {
    let session: URLSession
    let connection: ShareConnection
    let store: ShareConnectionStore
    let token: String
    let endpoint: ServerEndpoint

    init(connection: ShareConnection, session: URLSession, store: ShareConnectionStore) throws {
        self.store = store
        self.connection = connection
        self.session = session
        token = try store.token(for: connection)
        endpoint = try ServerEndpoint(connection.origin)
    }

    func validate() throws {
        try Task.checkCancellation()
        guard try store.token(for: connection) == token else { throw ShareConnection.changed }
    }

    func fileLimit() async throws -> Int64 {
        struct Session: Decodable {
            struct Device: Decodable { let id: String }
            let device: Device
            let max_file_bytes: Int64?
        }
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/session"), method: "GET", token: token)
        let data = try await SmallJSON.exchange(request, session: session, expecting: 200)
        let info = try JSONDecoder().decode(Session.self, from: data)
        guard info.device.id == connection.deviceID else { throw ShareConnection.changed }
        let limit = info.max_file_bytes ?? SelectedFile.maximumBytes
        guard FileLimitFormat.valid(limit) else { throw FerryClientError.invalidResponse }
        return limit
    }

    func catalog() async throws -> [TimelineInfo] {
        try validate()
        let request = SmallJSON.request(endpoint.url(path: "/api/v1/timelines"), method: "GET", token: token)
        let data = try await SmallJSON.exchange(request, session: session, expecting: 200)
        return try TimelineJSON.catalog(data).filter { !$0.protected }
    }

    func destination(_ selected: TimelineInfo) async throws -> ServerEndpoint {
        guard !selected.protected, try await catalog().contains(selected) else {
            throw TransferIssue("The timeline changed. Close this sheet and share again.")
        }
        return try endpoint.scoped(selected.id)
    }

    func send(_ text: String, to target: ServerEndpoint) async throws -> ShareReceipt {
        try validate()
        let body = try MessageExpiry.textBody(text, expiresIn: connection.expiresIn)
        let request = SmallJSON.request(target.content(path: "/api/v1/messages/text"), method: "POST", token: token, body: body)
        let data = try await SmallJSON.exchange(request, session: session, expecting: 201, limit: 512 << 10)
        return try JSONDecoder().decode(ShareReceipt.self, from: data)
    }
}

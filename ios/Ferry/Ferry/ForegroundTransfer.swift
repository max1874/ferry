import Foundation
import CryptoKit
import Darwin

nonisolated struct TransferIssue: LocalizedError, Sendable {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}

// One owner per temp directory. File picker presentations and queued drops retain
// their owner until dismiss/removal. Recover process-death leftovers at next use.
nonisolated final class TransferFile: Equatable, Identifiable, Sendable {
    static func == (lhs: TransferFile, rhs: TransferFile) -> Bool { lhs === rhs }
    private static let base: Result<URL, Error> = Result {
        let fm = FileManager.default
        let parent = fm.temporaryDirectory.appending(path: "FerryForegroundTransfers", directoryHint: .isDirectory)
        // This is a private, app-only directory (not an App Group).
        if fm.fileExists(atPath: parent.path) { try fm.removeItem(at: parent) }
        try fm.createDirectory(at: parent, withIntermediateDirectories: true)
        return parent
    }
    let directory: URL
    let url: URL
    init(name: String = "bytes") throws {
        directory = try Self.base.get().appending(path: UUID().uuidString, directoryHint: .isDirectory)
        url = directory.appendingPathComponent(Self.safeLeaf(name), isDirectory: false)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
    }

    /// Strips path separators, colons, control characters and dot-directory names so a filename is safe on disk and in multipart headers.
    static func safeLeaf(_ name: String) -> String {
        let leaf = name.unicodeScalars.map { CharacterSet.controlCharacters.contains($0) || "/\\:".unicodeScalars.contains($0) ? "_" : String($0) }.joined()
        return ["", ".", ".."].contains(leaf) ? "file" : leaf
    }
    deinit { try? FileManager.default.removeItem(at: directory) }

    func create() throws -> FileHandle {
        let fd = ferry_create_private_file(url.path)
        guard fd >= 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
        return FileHandle(fileDescriptor: fd, closeOnDealloc: true)
    }
}

nonisolated enum TransferIO {
    /// The largest file any server may store or serve: the bound of the server-wide setting. Uploads are also
    /// checked against the server's current setting, `AppModel.maxFileBytes`, before they are queued or sent.
    static let fileLimit = FerryFileLimit.maxBytes
    static let pasteLimit: Int64 = 64 << 20
    static let queueLimit = 16
    static let tooLarge = TransferIssue("Files must be \(FileLimitFormat.formatLimit(fileLimit)) or smaller.")

    /// A file over the server's current maximum file size, named so a list of failures stays readable.
    static func overLimit(_ name: String, limit: Int64) -> TransferIssue {
        TransferIssue("“\(name)” is too large. The limit on this server is \(FileLimitFormat.formatLimit(limit)) per file.")
    }

    struct Stamp: Codable, Equatable, Sendable {
        let bytes: Int64
        let sha256: String
    }

    @discardableResult static func read(_ input: FileHandle, into output: FileHandle? = nil,
                                        limit: Int64, expected: Int64? = nil,
                                        hashing: Bool = true, check: () throws -> Void = {}) throws -> Stamp {
        var hash = SHA256(), bytes: Int64 = 0
        while true {
            try Task.checkCancellation(); try check()
            let copied = try autoreleasepool { () throws -> Bool in
                guard let chunk = try input.read(upToCount: 256 << 10), !chunk.isEmpty else { return false }
                bytes += Int64(chunk.count)
                guard bytes <= limit else { throw tooLarge }
                if let expected, bytes > expected { throw TransferIssue("File is larger than declared.") }
                try output?.write(contentsOf: chunk)
                if hashing { hash.update(data: chunk) }
                return true
            }
            if !copied { break }
        }
        guard expected == nil || expected == bytes else { throw TransferIssue("File size changed or the transfer was incomplete.") }
        return Stamp(bytes: bytes, sha256: hash.finalize().map { String(format: "%02x", $0) }.joined())
    }

    static func regularFile(_ url: URL) throws -> FileHandle {
        let fd = ferry_read_regular(url.path)
        guard fd >= 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
        return FileHandle(fileDescriptor: fd, closeOnDealloc: true)
    }

    @concurrent static func multipart(_ file: SelectedFile, header: Data, trailer: Data) async throws -> TransferFile {
        guard (0...fileLimit).contains(file.size) else { throw tooLarge }
        let part = try TransferFile(), output = try part.create()
        defer { try? output.close() }
        try output.write(contentsOf: header)
        switch file.contents {
        case .file(let url):
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            let coordinator = NSFileCoordinator(filePresenter: nil)
            var failure: NSError?, answer: Result<Void, Error>?
            coordinator.coordinate(readingItemAt: url, options: [], error: &failure) { actual in
                answer = Result {
                    let input = try regularFile(actual); defer { try? input.close() }
                    guard try input.seekToEnd() <= UInt64(fileLimit) else { throw tooLarge }
                    try input.seek(toOffset: 0)
                    _ = try read(input, into: output, limit: fileLimit, expected: file.size, hashing: false)
                }
            }
            if let failure { throw failure }
            guard let answer else { throw TransferIssue("The file provider did not provide a readable file.") }
            try answer.get()
        case .dropped(let owner):
            // Immutable app-private bytes, not a URL granted by a file provider.
            try withExtendedLifetime(owner) {
                let input = try regularFile(owner.url); defer { try? input.close() }
                try read(input, into: output, limit: fileLimit, expected: file.size, hashing: false)
            }
        case .snapshot(let owner, _):
            try withExtendedLifetime(owner) {
                let input = try regularFile(owner.url); defer { try? input.close() }
                try read(input, into: output, limit: fileLimit, expected: file.size, hashing: false)
            }
        case .pasted(let data):
            guard data.count <= pasteLimit else { throw TransferIssue("Pasted files must be 64 MiB or smaller.") }
            try output.write(contentsOf: data)
        }
        try Task.checkCancellation()
        try output.write(contentsOf: trailer)
        try output.close()
        return part
    }
}

nonisolated class NoTransferRedirect: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) { completionHandler(nil) }
}

// The request body bytes URLSession has sent, at most once per thousandth of the body and at its end. Only the
// session's serial delegate queue calls it, so `step` needs no lock.
nonisolated final class UploadProgressDelegate: NoTransferRedirect, @unchecked Sendable {
    private let report: @Sendable (_ sent: Int64, _ expected: Int64) -> Void
    private var step: Int64 = -1
    init(report: @escaping @Sendable (_ sent: Int64, _ expected: Int64) -> Void) { self.report = report }
    func urlSession(_ session: URLSession, task: URLSessionTask, didSendBodyData bytesSent: Int64,
                    totalBytesSent: Int64, totalBytesExpectedToSend: Int64) {
        guard totalBytesExpectedToSend > 0 else { return }
        let next = min(totalBytesSent, totalBytesExpectedToSend) * 1000 / totalBytesExpectedToSend
        guard next != step else { return }
        step = next
        report(totalBytesSent, totalBytesExpectedToSend)
    }
}

/// The composer's upload bar, like the Web's and Android's: which file of the queue is going out and the bytes of the
/// whole queue. `done` counts the bytes of the files this send already confirmed, `written` those of the file in flight.
nonisolated struct UploadProgress: Equatable, Sendable {
    let file: UUID
    let position: Int
    let count: Int
    let name: String
    let done: Int64
    let size: Int64
    let total: Int64
    private(set) var written: Int64 = 0
    /// Every byte of the request body is out: the server may hold the file even if no answer arrives.
    private(set) var bodySent = false

    init(file: UUID, position: Int, count: Int, name: String, done: Int64, size: Int64, total: Int64) {
        self.file = file; self.position = position; self.count = count; self.name = name
        self.done = done; self.size = size; self.total = total
    }

    var label: String { "Sending \(position) of \(count): \(name)" }
    var fraction: Double { total > 0 ? min(1, max(0, Double(done + written) / Double(total))) : 0 }
    /// The file in flight alone, for its tile.
    var fileFraction: Double { size > 0 ? min(1, Double(written) / Double(size)) : 0 }
    var filePercent: Int { Int(fileFraction * 100) }

    /// URLSession's count for this file's request body (multipart header and trailer included); it never moves back.
    mutating func record(sent: Int64, of expected: Int64) {
        guard expected > 0, sent >= 0 else { return }
        let share = Double(min(sent, expected)) / Double(expected)
        written = max(written, min(size, Int64(Double(size) * share)))
        if sent >= expected { bodySent = true }
    }
}

/// Which written byte counts a download reports: the first, one per MiB crossed, and the exact total at the end.
nonisolated struct ByteProgress: Equatable, Sendable {
    private(set) var reported: Int64 = -1
    mutating func advance(to bytes: Int64, final: Bool) -> Bool {
        guard bytes != reported, final || reported < 0 || bytes >> 20 != reported >> 20 else { return false }
        reported = bytes
        return true
    }
}

// A session's default delegate queue is serial. Only its callbacks mutate this
// sink. Reject excess bytes before writing, even with no Content-Length.
private nonisolated final class DownloadSink: NoTransferRedirect, URLSessionDataDelegate, @unchecked Sendable {
    private let output: FileHandle, limit: Int64, expected: Int64?
    private let completion: AsyncThrowingStream<Void, Error>.Continuation
    private let progress: (@Sendable (Int64) -> Void)?
    private var steps = ByteProgress()
    private var accepted = false
    private var bytes: Int64 = 0, declared: Int64?, problem: Error?
    init(output: FileHandle, limit: Int64, expected: Int64?, progress: (@Sendable (Int64) -> Void)?,
         completion: AsyncThrowingStream<Void, Error>.Continuation) {
        self.output = output; self.limit = limit; self.expected = expected; self.progress = progress; self.completion = completion
    }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping @Sendable (URLSession.ResponseDisposition) -> Void) {
        do {
            guard let http = response as? HTTPURLResponse else { throw FerryClientError.invalidResponse }
            if http.statusCode == 401 { throw FerryClientError.unauthorized }
            guard http.statusCode == 200 else { throw TransferIssue("Ferry Server returned HTTP \(http.statusCode).") }
            if let header = http.value(forHTTPHeaderField: "Content-Length") {
                guard let length = Int64(header), (0...limit).contains(length), expected == nil || expected == length else { throw TransferIssue("Unexpected download length.") }
                declared = length
            }
            accepted = true; completionHandler(.allow)
        } catch { problem = error; completionHandler(.cancel) }
    }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard problem == nil else { return }
        do {
            guard Int64(data.count) <= (expected ?? declared ?? limit) - bytes else { throw TransferIssue("Download is larger than declared.") }
            try output.write(contentsOf: data); bytes += Int64(data.count)
            if let progress, steps.advance(to: bytes, final: false) { progress(bytes) }
        } catch { problem = error; dataTask.cancel() }
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        do {
            if let error = problem ?? error { throw error }
            guard accepted, (expected == nil || expected == bytes), (declared == nil || declared == bytes), try output.offset() == UInt64(bytes) else { throw TransferIssue("Incomplete download.") }
            try output.close()
            if let progress, steps.advance(to: bytes, final: true) { progress(bytes) }
            completion.finish()
        } catch { try? output.close(); completion.finish(throwing: error) }
    }
}

nonisolated enum ForegroundHTTP {
    static func request(_ url: URL, token: String) -> URLRequest {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 60)
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        request.httpShouldHandleCookies = false
        return request
    }

    @concurrent static func fetch(_ request: URLRequest, session: URLSession, name: String,
                                  limit: Int64, expected: Int64? = nil, timeout: TimeInterval? = nil, progress: (@Sendable (Int64) -> Void)? = nil) async throws -> TransferFile {
        if let expected, !(0...limit).contains(expected) { throw TransferIO.tooLarge }
        try Task.checkCancellation()
        let file = try TransferFile(name: name)
        let (stream, completion) = AsyncThrowingStream<Void, Error>.makeStream()
        let sink = try DownloadSink(output: file.create(), limit: limit, expected: expected, progress: progress, completion: completion)
        let config = session.configuration
        guard config.identifier == nil else { throw TransferIssue("Only foreground transfers are supported.") }
        if let timeout { config.timeoutIntervalForResource = timeout }
        config.urlCache = nil; config.urlCredentialStorage = nil; config.httpCookieStorage = nil
        let transport = URLSession(configuration: config, delegate: sink, delegateQueue: nil)
        defer { transport.invalidateAndCancel() }
        let task = transport.dataTask(with: request)
        try await withTaskCancellationHandler {
            try Task.checkCancellation(); task.resume()
            for try await _ in stream {}
            try Task.checkCancellation()
        } onCancel: { task.cancel() }
        return file
    }
}

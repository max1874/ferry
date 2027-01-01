import CryptoKit
import Foundation
import UserNotifications

/// One shared item handed to the system. Its body and this record stay in the App Group until the server has it.
nonisolated struct OutboxItem: Codable, Equatable, Identifiable, Sendable {
    nonisolated enum Outcome: Codable, Equatable, Sendable {
        /// Not confirmed. The body is kept, and sending it again cannot store it twice.
        case failed(String)
        /// Stored, with something the sender must know.
        case notice(String)
        /// Never left the phone, and nothing is kept to send again.
        case refused(String)
    }

    /// Also the send ID, which lets the server recognize a repeat.
    let id: String
    /// Names the sign-in the share belongs to. No other may send it.
    let owner: String
    let origin: String
    let timelineName: String
    let name: String
    let url: URL
    let contentType: String
    let size: Int64
    let isImage: Bool
    let batchID: String?
    let expiresIn: Int?
    var session = ""
    var deadline = Date.distantPast
    var outcome: Outcome?

    var failed: Bool { if case .failed = outcome { true } else { false } }
    var refused: Bool { if case .refused = outcome { true } else { false } }

    /// A refused share belongs to no sign-in: there may be none, and nothing of it can be sent.
    func belongs(to owner: String?) -> Bool { refused || self.owner == owner }

    static func owner(origin: String, token: String) -> String {
        SHA256.hash(data: Data("\(origin)\n\(token)".utf8)).map { String(format: "%02x", $0) }.joined()
    }

    static func newID() -> String { UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased() }

    func request(token: String) throws -> URLRequest {
        var request = ForegroundHTTP.request(url, token: token)
        request.httpMethod = "POST"
        request.setValue(contentType, forHTTPHeaderField: "Content-Type")
        request.setValue(id, forHTTPHeaderField: "X-Ferry-Send-ID")
        if let batchID { request.setValue(batchID, forHTTPHeaderField: "X-Ferry-Batch-ID") }
        // A text carries its expiry in the body.
        if let expiresIn, contentType.hasPrefix("multipart/") {
            request.setValue(try MessageExpiry.header(expiresIn), forHTTPHeaderField: "X-Ferry-Expires-In")
        }
        return request
    }

    /// nil when the server has the item and there is nothing to say.
    func outcome(status: Int?, answer: Data, error: Error?) -> Outcome? {
        guard let status else {
            return .failed(error is CancellationError || (error as? URLError)?.code == .cancelled
                ? "Sending was interrupted." : "Couldn’t reach \(origin).")
        }
        if (200..<300).contains(status) {
            struct Receipt: Decodable {
                struct File: Decodable { let presentation: String? }
                let id: String
                let file: File?
                let expires_at: String?
            }
            guard error == nil, let receipt = try? JSONDecoder().decode(Receipt.self, from: answer), TimelineJSON.hex(receipt.id) else {
                return .failed("Ferry Server returned an unexpected answer.")
            }
            if expiresIn != nil, MessageExpiry.instant(receipt.expires_at) == nil { return .notice(MessageExpiry.ignored) }
            if isImage, receipt.file?.presentation == "file" {
                return .notice("“\(name)” was sent as a file. To keep larger photos as images, change Maximum image size in Settings → Timeline & sending.")
            }
            return nil
        }
        let refusal = (try? JSONDecoder().decode(APIErrorEnvelope.self, from: answer))?.error
        if status == 409, refusal?.code == "already_sent" { return nil }
        if status == 413 { return .failed("“\(name)” is larger than this server accepts.") }
        if status == 401 { return .failed("This device is no longer connected to \(origin).") }
        return .failed(refusal?.message ?? "Ferry Server returned HTTP \(status).")
    }
}

/// Shares that outlive the share sheet. The system uploads each body on its own, repeats it when the connection
/// drops, and hands the answer to whichever of the extension and the app is running, waking the app if neither is.
nonisolated final class ShareOutbox: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    static let group = "group.com.max1874.ferrydrop.share"
    static let shared = ShareOutbox(directory: FileManager.default
        .containerURL(forSecurityApplicationGroupIdentifier: group)?.appending(path: "Library/Application Support/ShareOutbox"))

    static let notification = "ferry.share"
    /// The slowest upload the server accepts, in bytes per second.
    private static let slowest: Int64 = (64 << 20) / 300

    private let directory: URL?
    private let lock = NSLock()
    private var sessions: [String: URLSession] = [:]
    private var answers: [String: Data] = [:]
    private var wakeups: [String: @Sendable () -> Void] = [:]
    private var settled: @Sendable () -> Void = { Task { await ShareOutbox.notify() } }
    private var listeners: [UUID: @Sendable (String, OutboxItem.Outcome?) -> Void] = [:]

    private let configuration: @Sendable (String) -> URLSessionConfiguration

    init(directory: URL?, configuration: @escaping @Sendable (String) -> URLSessionConfiguration = ShareOutbox.background) {
        self.directory = directory
        self.configuration = configuration
    }

    private static func background(_ name: String) -> URLSessionConfiguration {
        let config = URLSessionConfiguration.background(withIdentifier: name)
        config.sharedContainerIdentifier = group
        config.sessionSendsLaunchEvents = true
        config.isDiscretionary = false
        return config
    }

    /// Called after an outcome is stored. Until the app sets this, a notification says it.
    func onSettled(_ action: @escaping @Sendable () -> Void) { lock.withLock { settled = action } }

    /// Called with each settled item ID and outcome while a share confirmation is waiting.
    func addAnswerListener(_ action: @escaping @Sendable (String, OutboxItem.Outcome?) -> Void) -> UUID {
        let token = UUID()
        lock.withLock { listeners[token] = action }
        return token
    }

    func removeAnswerListener(_ token: UUID) {
        _ = lock.withLock { listeners.removeValue(forKey: token) }
    }

    static func notify(_ body: String = "Open FerryDrop to see what happened to it.") async {
        let content = UNMutableNotificationContent()
        content.title = "Check your share"
        content.body = body
        content.sound = .default
        // iOS drops this when notifications are not allowed. The app shows the outcome when it opens.
        try? await UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: notification, content: content, trigger: nil))
    }

    // MARK: Records

    func items() -> [OutboxItem] {
        guard let directory, let files = try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil) else { return [] }
        return files.filter { $0.pathExtension == "json" }.compactMap { load($0.deletingPathExtension().lastPathComponent) }
            .sorted { ($0.deadline, $0.id) < ($1.deadline, $1.id) }
    }

    /// Takes the body over from the caller. The item has no record, and exists for nobody else, before `send`.
    func add(_ item: OutboxItem, body: TransferFile) throws {
        let file = self.body(item.id, in: try prepared())
        try FileManager.default.moveItem(at: body.url, to: file)
        try FileManager.default.setAttributes([.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication], ofItemAtPath: file.path)
    }

    private func prepared() throws -> URL {
        guard var directory else { throw ShareConnection.unavailable }
        // The system reads the body while the phone is locked in a pocket.
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true,
            attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try directory.setResourceValues(values)
        return directory
    }

    /// Keeps why a share could not be taken, for the app to show. Its reason can name a file, so the notification does not.
    /// Returns once iOS has the notification: the extension ends right after.
    func refuse(_ reason: String) async {
        do {
            let item = OutboxItem(id: OutboxItem.newID(), owner: "", origin: "", timelineName: "", name: "", url: try prepared(), contentType: "",
                                  size: 0, isImage: false, batchID: nil, expiresIn: nil, outcome: .refused(reason))
            try save(item)
            await Self.notify()
        } catch {
            await Self.notify("It wasn’t sent. Share it again.") // Not even the reason could be stored, for example on a full phone.
        }
    }

    func remove(_ items: [OutboxItem]) {
        for item in items {
            // The record goes first: without it, a late answer changes nothing.
            if let directory {
                try? FileManager.default.removeItem(at: record(item.id, in: directory))
                try? FileManager.default.removeItem(at: body(item.id, in: directory))
            }
            guard !item.session.isEmpty else { continue }
            let session = open(item.session)
            session.getAllTasks { [self] tasks in
                if tasks.isEmpty { close(session, item.session) } else { tasks.first { $0.taskDescription == item.id }?.cancel() }
            }
        }
    }

    private func record(_ id: String, in directory: URL) -> URL { directory.appending(path: id + ".json") }
    private func body(_ id: String, in directory: URL) -> URL { directory.appending(path: id + ".body") }

    private func load(_ id: String) -> OutboxItem? {
        guard let directory, let data = try? Data(contentsOf: record(id, in: directory)) else { return nil }
        return try? JSONDecoder().decode(OutboxItem.self, from: data)
    }

    private func save(_ item: OutboxItem) throws {
        guard let directory else { throw ShareConnection.unavailable }
        try JSONEncoder().encode(item).write(to: record(item.id, in: directory),
                                             options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    // MARK: Sending

    func send(_ items: [OutboxItem], token: String) throws {
        guard let directory else { throw ShareConnection.unavailable }
        let name = Self.group + "." + UUID().uuidString
        // One connection sends in order, so the last item waits for all of them.
        let time = max(3600, TimeInterval(items.reduce(0) { $0 + $1.size } / Self.slowest))
        let requests = try items.map { ($0.id, try $0.request(token: token)) }
        do {
            for var item in items {
                item.session = name
                item.deadline = Date(timeIntervalSinceNow: time)
                item.outcome = nil
                try save(item)
            }
        } catch {
            for item in items { try? save(item) } // None was sent: each keeps the outcome it had.
            throw error
        }
        let session = open(name, time: time)
        for (id, request) in requests {
            let task = session.uploadTask(with: request, fromFile: body(id, in: directory))
            task.taskDescription = id
            task.resume()
        }
    }

    /// Collects the answers that arrived while neither process ran. An item the system has lost fails after its deadline.
    func reconnect() {
        sweep()
        for item in items() where item.outcome == nil {
            if !item.session.isEmpty { _ = open(item.session) } // An answer still on its way corrects the next line.
            if item.deadline.addingTimeInterval(60) < Date() { settle(item.id, status: nil, error: nil) }
        }
    }

    /// A preparation cut short leaves bodies without a record. A day is longer than any preparation still running.
    private func sweep() {
        guard let directory, let files = try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.creationDateKey]) else { return }
        for file in files where file.pathExtension == "body" && load(file.deletingPathExtension().lastPathComponent) == nil {
            guard let created = try? file.resourceValues(forKeys: [.creationDateKey]).creationDate, created.timeIntervalSinceNow < -86400 else { continue }
            try? FileManager.default.removeItem(at: file)
        }
    }

    func wake(_ name: String, completion: @escaping @Sendable () -> Void) {
        lock.withLock { wakeups[name] = completion }
        _ = open(name)
    }

    private func open(_ name: String, time: TimeInterval = 3600) -> URLSession {
        lock.withLock {
            if let session = sessions[name] { return session }
            let config = configuration(name)
            config.httpMaximumConnectionsPerHost = 1
            config.timeoutIntervalForResource = time
            config.urlCache = nil; config.urlCredentialStorage = nil; config.httpCookieStorage = nil
            let session = URLSession(configuration: config, delegate: self, delegateQueue: nil)
            session.sessionDescription = name
            sessions[name] = session
            return session
        }
    }

    func settle(_ id: String, status: Int?, answer: Data = Data(), error: Error?) {
        guard var item = load(id) else { return }
        let outcome = item.outcome(status: status, answer: answer, error: error)
        // An answer that comes late still corrects a share counted as lost. Another failure adds nothing.
        if item.outcome != nil, case .failed = outcome { return }
        item.outcome = outcome
        let notifyListeners = {
            for listener in self.lock.withLock({ Array(self.listeners.values) }) { listener(id, outcome) }
        }
        guard outcome != nil else {
            remove([item].map { var done = $0; done.session = ""; return done })
            notifyListeners()
            return
        }
        try? save(item)
        if case .notice = outcome, let directory { try? FileManager.default.removeItem(at: body(id, in: directory)) }
        // The server ignores expiries. Do not send it the rest of a share that asked for one.
        if outcome == .notice(MessageExpiry.ignored) {
            open(item.session).getAllTasks { [self] tasks in
                for task in tasks where task.taskDescription.flatMap(load)?.expiresIn != nil { task.cancel() }
            }
        }
        notifyListeners()
        lock.withLock { settled }()
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard let id = dataTask.taskDescription else { return }
        lock.withLock {
            // Bounds an answer from something that is not a Ferry Server.
            if answers[id, default: Data()].count < 1 << 20 { answers[id, default: Data()].append(data) }
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let id = task.taskDescription {
            let answer = lock.withLock { answers.removeValue(forKey: id) } ?? Data()
            settle(id, status: (task.response as? HTTPURLResponse)?.statusCode, answer: answer, error: error)
        }
        session.getAllTasks { [self] tasks in
            guard tasks.isEmpty, let name = session.sessionDescription else { return }
            // A session that woke the app still has to say that its events are over.
            if lock.withLock({ wakeups[name] == nil }) { close(session, name) }
        }
    }

    func urlSession(_ session: URLSession, didBecomeInvalidWithError error: Error?) {
        guard let name = session.sessionDescription else { return }
        lock.withLock { if sessions[name] === session { sessions[name] = nil } }
        finish(name)
    }

    func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) {
        guard let name = session.sessionDescription else { return }
        finish(name)
        session.getAllTasks { [self] in if $0.isEmpty { close(session, name) } }
    }

    private func finish(_ name: String) {
        guard let completion = lock.withLock({ wakeups.removeValue(forKey: name) }) else { return }
        DispatchQueue.main.async(execute: completion)
    }

    private func close(_ session: URLSession, _ name: String) {
        lock.withLock { if sessions[name] === session { sessions[name] = nil } }
        session.finishTasksAndInvalidate()
    }
}

import Foundation
import Observation

@MainActor @Observable final class ShareModel {
    private let providers: [NSItemProvider]
    private let session: URLSession
    private let store: ShareConnectionStore
    private let outbox: ShareOutbox
    let finish: (Bool) -> Void
    private(set) var connection: ShareConnection?
    private(set) var needsPassword = false
    private(set) var timelines: [ShareTimeline] = []
    var selection: String?
    private(set) var queue: ShareQueue?
    private(set) var error: String?
    private var client: ShareClient?
    private(set) var work: Task<Void, Never>?
    var busy: Bool { work != nil }

    init(providers: [NSItemProvider], store: ShareConnectionStore = ShareConnectionStore(), outbox: ShareOutbox = .shared,
         config: URLSessionConfiguration = .ephemeral, finish: @escaping (Bool) -> Void) {
        self.store = store
        self.outbox = outbox
        self.providers = providers
        self.finish = finish
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        session = URLSession(configuration: config)
    }

    func start() {
        guard !busy, queue == nil else { return }
        do {
            let current = try ShareConnection.load(from: store.file)
            connection = current
            error = nil
            needsPassword = !current.lockRecord.isEmpty
            if !needsPassword { prepare(password: "") }
        } catch { self.error = error.localizedDescription }
    }

    func prepare(password: String) {
        guard let connection, !busy, queue == nil else { return }
        error = nil
        work = Task {
            defer { work = nil }
            do {
                if !connection.lockRecord.isEmpty {
                    try await LocalLock.verify(password, record: connection.lockRecord)
                    try Task.checkCancellation()
                    needsPassword = false
                }
                let client = try ShareClient(connection: connection, session: session, store: store)
                let timelines = try await client.timelines()
                let request = try await ShareRequest.load(providers, limit: connection.fileLimit ?? TransferIO.fileLimit)
                try client.validate()
                self.client = client
                self.timelines = timelines
                queue = ShareQueue(request, expiresIn: connection.expiresIn)
            } catch {
                self.error = Task.isCancelled ? "Preparation interrupted. Try again." : error.localizedDescription
                return
            }
            // With one possible destination, choosing FerryDrop in the share sheet was the decision to send.
            if timelines.count == 1, let only = timelines.first {
                selection = only.id
                await deliver(to: only)
            }
        }
    }

    func send() {
        guard !busy, let selected = timelines.first(where: { $0.id == selection }) else { return }
        error = nil
        work = Task {
            defer { work = nil }
            await deliver(to: selected)
        }
    }

    /// The sheet closes as soon as the system has the share. `ShareOutbox` reports what happens to it.
    private func deliver(to timeline: ShareTimeline) async {
        guard let client, let queue else { return }
        do {
            try await client.send(queue, to: timeline, through: outbox)
            finish(true)
        } catch {
            self.error = Task.isCancelled ? "Not sent. Try again." : error.localizedDescription
        }
    }

    func interrupt() { work?.cancel() }

    func stop() {
        interrupt()
        session.invalidateAndCancel()
        queue = nil
        client = nil
    }
}

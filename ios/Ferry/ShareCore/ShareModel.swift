import Foundation
import Observation

@MainActor @Observable final class ShareModel {
    private let providers: [NSItemProvider]
    private let session: URLSession
    private let store: ShareConnectionStore
    let finish: (Bool) -> Void
    private(set) var connection: ShareConnection?
    private(set) var needsPassword = false
    private(set) var timelines: [TimelineInfo] = []
    var selection: String?
    private(set) var queue: ShareQueue?
    private(set) var destination: TimelineInfo?
    var attempted: Bool { destination != nil }
    private(set) var sent = false
    private(set) var error: String?
    private(set) var progress: UploadProgress?
    private var client: ShareClient?
    private(set) var work: Task<Void, Never>?
    var busy: Bool { work != nil }

    init(providers: [NSItemProvider], store: ShareConnectionStore = ShareConnectionStore(),
         config: URLSessionConfiguration = .ephemeral, finish: @escaping (Bool) -> Void) {
        self.store = store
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
            defer { work = nil; progress = nil }
            do {
                if !connection.lockRecord.isEmpty {
                    try await LocalLock.verify(password, record: connection.lockRecord)
                    try Task.checkCancellation()
                    needsPassword = false
                }
                let client = try ShareClient(connection: connection, session: session, store: store)
                let limit = try await client.fileLimit()
                let timelines = try await client.catalog()
                let request = try await ShareRequest.load(providers, limit: limit)
                try client.validate()
                self.client = client
                self.timelines = timelines
                queue = ShareQueue(request, expiresIn: connection.expiresIn)
            } catch {
                self.error = Task.isCancelled ? "Preparation interrupted. Try again." : error.localizedDescription
                return
            }
            // With one possible destination, choosing FerryDrop in the share sheet was the decision to send.
            if timelines.count == 1, let client, let only = timelines.first {
                selection = only.id
                await deliver(to: only, with: client)
            }
        }
    }

    func send() {
        guard !busy, let client, let selected = timelines.first(where: { $0.id == selection }),
              destination == nil || destination == selected, queue?.finished == false else { return }
        error = nil
        work = Task {
            defer { work = nil; progress = nil }
            await deliver(to: selected, with: client)
        }
    }

    private func deliver(to selected: TimelineInfo, with client: ShareClient) async {
        var pendingReceipt = false
        do {
            let target = try await client.destination(selected)
            destination = selected
            if let text = queue?.text {
                pendingReceipt = true
                let receipt = try await client.send(text, to: target)
                try queue?.confirm(receipt)
            }
            while queue?.finished == false, let file = queue?.files.first {
                try client.validate()
                progress = queue?.progress(for: file)
                pendingReceipt = true
                let receipt: ShareReceipt = try await client.upload(endpoint: target, token: client.token, file: file, validate: client.validate, structuredError: true) {
                    [weak self] sent, total in
                    Task { @MainActor in
                        guard let self, self.progress?.file == file.id else { return }
                        self.progress?.record(sent: sent, of: total)
                    }
                }
                try queue?.confirm(receipt)
                pendingReceipt = false
            }
            if let queue, queue.downgraded == 0, !queue.expiryIgnored {
                sent = true
                // A LAN send can end before the sheet has settled. Leave the result up long enough to read.
                try? await Task.sleep(for: .seconds(1))
                finish(true)
            }
        } catch {
            self.error = (Task.isCancelled ? "Send interrupted." : error.localizedDescription)
                + (pendingReceipt && !Self.refused(error) ? " Check the timeline before retrying. This item may have arrived." : "")
        }
    }

    /// A check before the upload, or the server, said no. A 5xx can follow a stored message.
    private static func refused(_ error: Error) -> Bool {
        switch error {
        case let error as FerryAPIError: error.isDefiniteRefusal
        case is TransferIssue, FerryClientError.unauthorized: true
        default: false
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

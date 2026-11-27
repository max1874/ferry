import Foundation
import Observation
import UIKit

@MainActor @Observable
final class AppModel {
    enum Phase: Equatable { case setup, connecting, connected, offline }

    var serverAddress: String {
        didSet {
            guard serverAddress != oldValue else { return }
            accessPassword = ""
            // A response belongs to the address that started it. If the user
            // edits that address while connecting, the old request may finish,
            // but it must no longer be allowed to replace the new input.
            if phase == .connecting, serverAddress != endpoint?.origin {
                generation = UUID()
                endpoint = nil
                token = nil
                currentDevice = nil
                phase = .setup
            }
        }
    }
    var deviceName: String
    var accessPassword = ""
    var draft = "" { didSet { draftRevision &+= 1 } }
    private(set) var phase: Phase = .setup
    private(set) var currentDevice: Device?
    private(set) var messages: [MessagePayload] = []
    let localLock: LocalLock
    private(set) var files: [SelectedFile] = []
    var selectedFile: SelectedFile? { files.first }
    private(set) var favorites: [String: FavoriteChange] = [:]
    private var editCursor: Int64 = 0
    private var favoriteCursor: Int64 = 0
    private(set) var statusMessage: String?
    private(set) var sendError: String?
    private(set) var credentialWarning: String?
    private(set) var isSending = false
    /// Decoded attachments, keyed by message id. A `nil` value means the fetch
    /// or the decode failed and the row should stay on its file card instead of
    /// retrying on every redraw.
    private(set) var images: [String: UIImage?] = [:]

    private let client: any FerryServicing
    private let credentials: CredentialStoring
    private let defaults: UserDefaults
    private var endpoint: ServerEndpoint?
    private var token: String?
    private var cursor: Int64 = 0
    private var retractionCursor: Int64 = 0
    private var retracted: Set<String> = []
    private(set) var retracting: Set<String> = []
    private var generation = UUID()
    private var loadingImages: [String: UUID] = [:]
    private var pollTask: Task<Void, Never>?
    private var sendTask: Task<MessagePayload, Error>?
    private var draftRevision: UInt64 = 0
    private(set) var isActive = true
    private static let serverKey = "ferry.server.origin"

    init(client: any FerryServicing = FerryClient(), credentials: CredentialStoring = KeychainCredentialStore(),
         defaults: UserDefaults = .standard) {
        localLock = LocalLock(defaults: defaults)
        self.client = client
        self.credentials = credentials
        self.defaults = defaults
        serverAddress = defaults.string(forKey: Self.serverKey) ?? "http://127.0.0.1:8080"
        deviceName = UIDevice.current.name
    }

    var canSend: Bool {
        !isSending && (selectedFile != nil || !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
    }

    func start() async {
        guard isActive, !localLock.locked, phase == .setup, let endpoint = try? ServerEndpoint(serverAddress) else { return }
        do {
            guard let stored = try credentials.token(for: endpoint.origin) else { return }
            let current = resetSession(endpoint: endpoint, token: stored)
            phase = .connecting
            await authenticate(generation: current)
        } catch {
            statusMessage = error.localizedDescription
        }
    }

    func connect() async {
        guard isActive, !localLock.locked else { return }
        let current: UUID
        let endpoint: ServerEndpoint
        do {
            endpoint = try ServerEndpoint(serverAddress)
            current = resetSession(endpoint: endpoint, token: nil)
        } catch { statusMessage = error.localizedDescription; return }
        phase = .connecting
        statusMessage = nil
        do {
            let claim = try await client.join(endpoint: endpoint, password: accessPassword, name: deviceName)
            guard current == generation else { return }
            token = claim.token
            currentDevice = claim.device
            defaults.set(endpoint.origin, forKey: Self.serverKey)
            serverAddress = endpoint.origin
            do { try credentials.save(token: claim.token, for: endpoint.origin) }
            catch { credentialWarning = error.localizedDescription }
            accessPassword = ""
            phase = .connected
            await refreshMessages(generation: current)
            startPolling()
        } catch { handle(error, generation: current) }
    }

    func send() async {
        guard isActive, !localLock.locked, let endpoint, let token, canSend else { return }
        if files.isEmpty && draft.utf8.count > 65536 {
            sendError = "Text exceeds 65,536 UTF-8 bytes. Shorten it or queue it as a .txt file."
            return
        }
        let current = generation
        // Tag unassigned entries only. A retry keeps its original membership,
        // even if new files were queued after a partial failure.
        let count = files.filter { !$0.assignedToSend }.count
        let batch = count > 1 ? UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased() : nil
        for i in files.indices where !files[i].assignedToSend {
            files[i].batchID = batch
            files[i].assignedToSend = true
        }
        let sending = files.map(\.id)
        let sentDraft = draft
        let sentDraftRevision = draftRevision
        isSending = true
        sendError = nil
        defer {
            if current == generation {
                sendTask = nil
                isSending = false
            }
        }
        do {
            if sending.isEmpty {
                let task = Task { try await client.sendText(endpoint: endpoint, token: token, text: sentDraft) }
                sendTask = task
                let message = try await task.value
                guard current == generation else { return }
                append(message)
                if sentDraftRevision == draftRevision { draft = "" }
            } else {
                for id in sending {
                    guard isActive, current == generation, !Task.isCancelled else { return }
                    guard let file = files.first(where: { $0.id == id }) else { continue }
                    let task = Task { try await client.sendFile(endpoint: endpoint, token: token, file: file) }
                    sendTask = task
                    let message = try await task.value
                    guard current == generation else { return }
                    append(message)
                    removeFile(id) // only acknowledged entries leave the queue
                }
            }
        } catch is CancellationError {
            return
        } catch let error as URLError where error.code == .cancelled {
            return
        } catch {
            guard current == generation else { return }
            if error as? FerryClient.ClientError == .unauthorized {
                handle(error, generation: current)
            } else {
                sendError = error.localizedDescription
                if error is URLError || error as? FerryClient.ClientError == .invalidResponse { phase = .offline }
            }
        }
    }

    func retract(_ message: MessagePayload) async {
        guard isActive, !localLock.locked, !retracting.contains(message.id), let endpoint, let token else { return }
        let current = generation
        retracting.insert(message.id)
        sendError = nil
        defer { if current == generation { retracting.remove(message.id) } }
        do {
            try await client.retract(endpoint: endpoint, token: token, id: message.id)
            guard current == generation else { return }
            removeMessage(message.id)
        } catch is CancellationError {
            return
        } catch {
            guard current == generation else { return }
            if error as? FerryClient.ClientError == .unauthorized { handle(error, generation: current) }
            else { sendError = "Could not recall message: \(error.localizedDescription)" }
        }
    }

    private func removeMessage(_ id: String) {
        retracted.insert(id)
        messages.removeAll { $0.id == id }
        images.removeValue(forKey: id)
        favorites.removeValue(forKey: id)
    }

    func selectFiles(_ urls: [URL]) {
        var failures: [String] = []
        for url in urls {
            selectFile(url)
            if let sendError { failures.append("\(url.lastPathComponent): \(sendError)") }
        }
        sendError = failures.isEmpty ? nil : failures.joined(separator: "\n")
    }

    func selectFile(_ url: URL) {
        let accessing = url.startAccessingSecurityScopedResource()
        defer { if accessing { url.stopAccessingSecurityScopedResource() } }
        do {
            let values = try url.resourceValues(forKeys: [.fileSizeKey, .nameKey])
            let size = Int64(values.fileSize ?? 0)
            guard size <= SelectedFile.maximumBytes else { throw FerryClient.ClientError.rejected("Files must be 64 MB or smaller.") }
            files.append(SelectedFile(url: url, name: values.name ?? url.lastPathComponent, size: size))
            sendError = nil
        } catch { sendError = error.localizedDescription }
    }

    /// Pasted content joins the same foreground queue as picked documents.
    func pasteImage(_ image: PastedImage) {
        guard Int64(image.data.count) <= SelectedFile.maximumBytes else {
            sendError = "Files must be 64 MB or smaller."
            return
        }
        files.append(SelectedFile(pasted: image.data, name: "image.\(image.filenameExtension)", mediaType: image.mediaType))
        sendError = nil
    }

    func queueTextFile(_ text: String) {
        guard text.utf8.count <= SelectedFile.maximumBytes else {
            sendError = "Files must be 64 MB or smaller."
            return
        }
        let name = "paste-\(UUID().uuidString.prefix(8).lowercased()).txt"
        files.append(SelectedFile(pasted: Data(text.utf8), name: name, mediaType: "text/plain"))
        sendError = nil
    }

    func removeFile(_ id: UUID) { files.removeAll { $0.id == id } }
    func clearSelectedFile() { if let first = files.first { removeFile(first.id) } }

    func fileImportFailed(_ error: Error) { sendError = error.localizedDescription }

    func disconnect() {
        guard let endpoint else { phase = .setup; return }
        let removalError: String?
        do {
            try credentials.removeToken(for: endpoint.origin)
            removalError = nil
        } catch {
            removalError = error.localizedDescription
        }
        _ = resetSession(endpoint: endpoint, token: nil)
        phase = .setup
        statusMessage = removalError
    }

    func setActive(_ active: Bool) {
        isActive = active
        localLock.setActive(active)
        if active {
            guard !localLock.locked else { return }
            if phase == .connected || phase == .offline { startPolling() }
            else { Task { await start() } }
        } else {
            pollTask?.cancel()
            pollTask = nil
            sendTask?.cancel()
        }
    }

    /// Inactive may just be a system picker. Only a real background transition
    /// ends an unlock. Preserve unsent work in memory behind the gate.
    func enterBackground() {
        localLock.close()
        setActive(false)
        guard localLock.locked else { return }
        generation = UUID()
        accessPassword = ""
        retracting = []
        loadingImages = [:]
        isSending = false
        if phase == .connecting { phase = .setup }
    }

    /// Fetches an image attachment once. The row asks on appear; a message that
    /// already has an entry -- decoded or failed -- is never fetched again, and
    /// a response that outlives its session is discarded rather than written
    /// into the timeline that replaced it.
    func loadImage(for message: MessagePayload) async {
        guard isActive, !localLock.locked, let file = message.file, file.canPreview else { return }
        guard images[message.id] == nil else { return }
        guard let endpoint, let token else { return }
        let current = generation
        let ticket = UUID()
        loadingImages[message.id] = ticket
        defer { if loadingImages[message.id] == ticket { loadingImages.removeValue(forKey: message.id) } }
        do {
            let data = try await client.imagePreview(endpoint: endpoint, token: token, path: file.downloadURL)
            guard current == generation, loadingImages[message.id] == ticket, !retracted.contains(message.id) else { return }
            try Task.checkCancellation()
            images[message.id] = .some(data.count <= FileInfo.previewLimit ? ImageSample.decode(data, maxPixel: 1600) : nil)
        } catch {
            guard current == generation, !retracted.contains(message.id) else { return }
            guard !Task.isCancelled, loadingImages[message.id] == ticket else { return }
            if error as? FerryClient.ClientError == .unauthorized { handle(error, generation: current) }
            else { images[message.id] = .some(nil) }
        }
    }

    /// Attachment bytes for saving. Unlike `loadImage` this is not cached: a
    /// file is fetched when the user asks to save it and released with the
    /// export, so a 64 MB attachment does not sit in memory for the session.
    func fileData(for message: MessagePayload) async -> Data? {
        guard isActive, !localLock.locked, let file = message.file, let endpoint, let token else { return nil }
        let current = generation
        do {
            let data = try await client.attachment(endpoint: endpoint, token: token, path: file.downloadURL)
            guard current == generation, !retracted.contains(message.id) else { return nil }
            return data
        } catch {
            guard current == generation else { return nil }
            if error as? FerryClient.ClientError == .unauthorized {
                handle(error, generation: current)
            } else {
                sendError = error.localizedDescription
            }
            return nil
        }
    }

    private func resetSession(endpoint: ServerEndpoint, token: String?) -> UUID {
        pollTask?.cancel()
        pollTask = nil
        sendTask?.cancel()
        sendTask = nil
        generation = UUID()
        self.endpoint = endpoint
        self.token = token
        currentDevice = nil
        messages = []
        images = [:]
        loadingImages = [:]
        cursor = 0
        retractionCursor = 0
        editCursor = 0
        favoriteCursor = 0
        favorites = [:]
        retracted = []
        retracting = []
        draft = ""
        isSending = false
        files = []
        sendError = nil
        credentialWarning = nil
        return generation
    }

    private func authenticate(generation current: UUID) async {
        guard let endpoint, let token else { return }
        do {
            let device = try await client.currentDevice(endpoint: endpoint, token: token)
            guard current == generation else { return }
            currentDevice = device
            phase = .connected
            statusMessage = nil
            await refreshMessages(generation: current)
            startPolling()
        } catch is CancellationError {
            return
        } catch let error as URLError where error.code == .cancelled {
            return
        } catch { handle(error, generation: current) }
    }

    private func startPolling() {
        guard isActive, !localLock.locked, pollTask == nil, token != nil else { return }
        let current = generation
        pollTask = Task { [weak self] in
            while !Task.isCancelled {
                await self?.refreshMessages(generation: current)
                try? await Task.sleep(for: .seconds(2))
            }
        }
    }

    private func refreshMessages(generation current: UUID) async {
        guard isActive, !localLock.locked, current == generation, let endpoint, let token else { return }
        do {
            let page = try await client.messages(endpoint: endpoint, token: token, after: cursor, afterRetraction: retractionCursor,
                                                 afterEdit: editCursor, afterFavorite: favoriteCursor)
            guard current == generation else { return }
            page.retractedIDs.forEach(removeMessage)
            page.messages.forEach(append)
            page.edits.forEach(append)
            page.favorites.forEach(mergeFavorite)
            cursor = max(cursor, page.nextCursor)
            retractionCursor = max(retractionCursor, page.nextRetractionCursor)
            editCursor = max(editCursor, page.nextEditCursor)
            favoriteCursor = max(favoriteCursor, page.nextFavoriteCursor)
            phase = .connected
            statusMessage = nil
        } catch is CancellationError {
            return
        } catch let error as URLError where error.code == .cancelled {
            return
        } catch { handle(error, generation: current) }
    }

    private func append(_ message: MessagePayload) {
        guard !retracted.contains(message.id) else { return }
        if let i = messages.firstIndex(where: { $0.id == message.id }) {
            if message.editSequence > messages[i].editSequence { messages[i] = message }
            return
        }
        messages.append(message)
        messages.sort { $0.sequence < $1.sequence }
    }

    private func mergeFavorite(_ change: FavoriteChange) {
        guard !retracted.contains(change.id), change.sequence >= (favorites[change.id]?.sequence ?? 0) else { return }
        favorites[change.id] = change
    }

    func edit(_ original: MessagePayload, text: String) async throws {
        let current = generation
        let result = try await inSession { endpoint, token in
            try await client.editText(endpoint: endpoint, token: token, message: original, text: text)
        }
        guard current == generation else { throw CancellationError() }
        append(result)
    }

    func favorite(_ message: MessagePayload, value: Bool) async {
        let current = generation
        do {
            let change = try await inSession { endpoint, token in
                try await client.favorite(endpoint: endpoint, token: token, id: message.id, value: value)
            }
            if current == generation { mergeFavorite(change) }
        } catch is CancellationError { } catch { if current == generation { sendError = error.localizedDescription } }
    }

    func sharedAccess(password: String?) async throws -> Bool {
        let policy = try await inSession { endpoint, token in
            try await client.accessPolicy(endpoint: endpoint, token: token, password: password)
        }
        return policy.password_required
    }

    private func inSession<T: Sendable>(_ request: @MainActor (ServerEndpoint, String) async throws -> T) async throws -> T {
        guard !localLock.locked, isActive, let endpoint, let token else { throw CancellationError() }
        let current = generation
        do {
            let result = try await request(endpoint, token)
            guard generation == current else { throw CancellationError() }
            return result
        } catch {
            guard generation == current else { throw CancellationError() }
            if error as? FerryClient.ClientError == .unauthorized { handle(error, generation: current) }
            throw error
        }
    }

    private func handle(_ error: Error, generation current: UUID) {
        guard current == generation else { return }
        statusMessage = error.localizedDescription
        if error as? FerryClient.ClientError == .unauthorized {
            guard let endpoint else { phase = .setup; return }
            try? credentials.removeToken(for: endpoint.origin)
            _ = resetSession(endpoint: endpoint, token: nil)
            phase = .setup
        } else {
            phase = token == nil ? .setup : .offline
        }
    }
}

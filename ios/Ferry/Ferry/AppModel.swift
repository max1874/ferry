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
    // A search, favorite or edit may supply a newer payload without loading the
    // original into chat. Only chat pages, sends, creations and explicit jumps add IDs.
    private var records: [String: MessagePayload] = [:]
    private var timelineIDs: [String] = []
    private var editVersions: [String: Int64] = [:]
    private var pageReads = Set<UUID>()
    private var overlappingEdits: [String: MessagePayload] = [:]
    var messages: [MessagePayload] { timelineIDs.compactMap { records[$0] } }
    var latestSequence: Int64? { timelineIDs.last.flatMap { records[$0]?.sequence } }
    let localLock: LocalLock
    let playback = AttachmentPlayback()
    let voice: VoiceRecording
    let camera: CameraCapture
    private(set) var files: [SelectedFile] = []
    var selectedFile: SelectedFile? { files.first }
    private(set) var favorites: [String: FavoriteChange] = [:]
    private var editCursor: Int64 = 0
    private var favoriteCursor: Int64 = 0
    private(set) var timelineBefore: Int64? // nil until the first snapshot succeeds; 0 at end
    private(set) var needsHistoryUpgrade = false
    private var refreshTicket: UUID?
    private var earlierTicket: UUID?
    private(set) var unknownStarRevision = 0
    private(set) var stoppingQueue = false
    private var foregroundJobs: [UUID: () -> Void] = [:]
    private(set) var statusMessage: String?
    private(set) var sendError: String?
    private(set) var credentialWarning: String?
    private(set) var isSending = false
    /// Decoded attachments, keyed by message id. A `nil` value means the fetch
    /// or the decode failed and the row should stay on its file card instead of
    /// retrying on every redraw.
    private(set) var images: [String: UIImage?] = [:]
    // The open timeline. Default unless the user picked another one from the catalog. Its protected
    // marker is kept from the moment it was opened, even if a later catalog read hides the entry.
    private(set) var timeline = TimelineInfo.defaultTimeline
    // Empty until the server lists its timelines (or when it predates named timelines).
    private(set) var timelines: [TimelineInfo] = []
    private(set) var timelineError: String?
    private(set) var timelineNotice: String?
    // A switch waiting for the user to discard the draft, queue or capture. Nothing moves meanwhile.
    private(set) var pendingTimeline: TimelineInfo?
    private(set) var clear: ClearReview?
    private(set) var exporting = false
    private var downloads = Set<UUID>()
    var isDownloading: Bool { !downloads.isEmpty }
    private var catalogTicket: UUID?
    let groups = GroupActions()
    let integrations = IntegrationsPanel()

    private let client: any FerryServicing
    private let credentials: CredentialStoring
    private let defaults: UserDefaults
    private var endpoint: ServerEndpoint?
    // Content requests address the open timeline. Each request captures this once, so a switch
    // can never redirect an operation that already started. Server-wide routes ignore the scope.
    private var content: ServerEndpoint? { try? endpoint?.scoped(timeline.id) }
    private var token: String?
    private var cursor: Int64 = 0
    private var retractionCursor: Int64 = 0
    private var retracted: Set<String> = []
    private(set) var retracting: Set<String> = []
    private let previewReads = PreviewReadLane()
    private(set) var previewMemory = LinkPreviewMemory()
    private var generation = UUID() { didSet { previewMemory = LinkPreviewMemory() } }
    var sessionID: UUID { generation }
    private var loadingImages: [String: UUID] = [:]
    private let storageClock = ContinuousClock()
    private var storageNotBefore: ContinuousClock.Instant?
    private var lastStorage: ServerStorage?
    private static let storageInterval: Duration = .seconds(60)
    private var pollTask: Task<Void, Never>?
    private var sendTask: Task<MessagePayload, Error>?
    private var draftRevision: UInt64 = 0
    private(set) var isActive = true
    private static let serverKey = "ferry.server.origin"

    init(client: any FerryServicing = FerryClient(), credentials: CredentialStoring = KeychainCredentialStore(),
         defaults: UserDefaults = .standard, voice: VoiceRecording = VoiceRecording(), camera: CameraCapture = CameraCapture()) {
        self.camera = camera
        self.voice = voice
        localLock = LocalLock(defaults: defaults)
        self.client = client
        self.credentials = credentials
        self.defaults = defaults
        serverAddress = defaults.string(forKey: Self.serverKey) ?? "http://127.0.0.1:8080"
        deviceName = UIDevice.current.name
    }

    var canSend: Bool {
        timelineBefore != nil && !timeline.protected && !isSending && !voice.busy && !camera.busy && (selectedFile != nil || !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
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
            await beginHistory(generation: current)
        } catch { handle(error, generation: current) }
    }

    func send() async {
        guard isActive, !localLock.locked, let endpoint = content, let token, canSend else { return }
        if files.isEmpty && draft.utf8.count > 65536 {
            sendError = "Text exceeds 65,536 UTF-8 bytes. Shorten it or queue it as a .txt file."
            return
        }
        let current = generation
        stoppingQueue = false
        // Tag unassigned entries only. A retry keeps its original membership,
        // even if new files were queued after a partial failure.
        let count = files.filter { !$0.assignedToSend }.count
        let batch = count > 1 ? UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased() : nil
        for i in files.indices where !files[i].assignedToSend {
            files[i].batchID = batch
            files[i].assignedToSend = true
        }
        if let preview = playback.owner, files.contains(where: { $0.id.uuidString == preview.messageID }) { playback.stop() }
        let sending = files.map(\.id)
        let sentDraft = draft
        let sentDraftRevision = draftRevision
        isSending = true
        sendError = nil
        defer {
            if current == generation {
                sendTask = nil
                isSending = false
                stoppingQueue = false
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
                    guard isActive, current == generation, !Task.isCancelled, !stoppingQueue else { return }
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
                let uncertain = error is URLError || error as? FerryClient.ClientError == .invalidResponse
                if !sending.isEmpty, let remaining = files.first {
                    sendError = "Could not confirm \(remaining.name): \(error.localizedDescription)" + (uncertain ? " Check the timeline before retrying." : "")
                } else { sendError = error.localizedDescription }
                if uncertain { phase = .offline }
            }
        }
    }

    func retract(_ message: MessagePayload) async {
        let current = generation
        sendError = nil
        do { try await recallOne(message.id) }
        catch is CancellationError { }
        catch { if current == generation { sendError = "Could not recall message: \(error.localizedDescription)" } }
    }

    func recallOne(_ id: String) async throws {
        if retracted.contains(id) { return }
        guard !retracting.contains(id) else { throw TransferIssue("Recall is already in progress.") }
        let current = generation
        if playback.owner?.messageID == id { playback.stop() }
        retracting.insert(id)
        defer { if current == generation { retracting.remove(id) } }
        try await foreground { try await $0.retract(endpoint: $1, token: $2, id: id) }
        guard current == generation else { throw CancellationError() }
        removeMessages([id])
    }

    private func removeMessages(_ ids: [String]) {
        guard !ids.isEmpty else { return }
        let removed = Set(ids)
        if let playing = playback.owner, removed.contains(playing.messageID) { playback.stop() }
        retracted.formUnion(removed)
        timelineIDs.removeAll { removed.contains($0) }
        for id in removed {
            previewMemory.forget(id)
            records.removeValue(forKey: id)
            editVersions.removeValue(forKey: id); overlappingEdits.removeValue(forKey: id)
            images.removeValue(forKey: id)
            favorites.removeValue(forKey: id)
        }
    }

    func stopQueueAfterCurrent() { stoppingQueue = true }

    func canQueue(_ count: Int) -> Bool {
        guard isActive, !localLock.locked, !timeline.protected else { return false }
        guard count > 0, count <= TransferIO.queueLimit - files.count else {
            sendError = "Queue up to 16 files. No files added."; return false
        }
        return true
    }

    func queueSnapshot(_ file: SelectedFile) {
        guard !isSending, canQueue(1) else { return }
        files.append(file); sendError = nil
    }

    func selectFiles(_ urls: [URL]) {
        guard !urls.isEmpty, canQueue(urls.count) else { return }
        var failures: [String] = []
        for url in urls {
            selectFile(url)
            if let sendError { failures.append("\(url.lastPathComponent): \(sendError)") }
        }
        sendError = failures.isEmpty ? nil : failures.joined(separator: "\n")
    }

    func selectFile(_ url: URL) {
        guard canQueue(1) else { return }
        let accessing = url.startAccessingSecurityScopedResource()
        defer { if accessing { url.stopAccessingSecurityScopedResource() } }
        do {
            let values = try url.resourceValues(forKeys: [.fileSizeKey, .nameKey, .isRegularFileKey, .isSymbolicLinkKey])
            guard values.isRegularFile == true, values.isSymbolicLink != true, let length = values.fileSize else { throw TransferIssue("Choose a readable file, not a folder.") }
            let size = Int64(length)
            guard (0...TransferIO.fileLimit).contains(size) else { throw TransferIO.tooLarge }
            files.append(SelectedFile(url: url, name: values.name ?? url.lastPathComponent, size: size))
            sendError = nil
        } catch { sendError = error.localizedDescription }
    }

    /// Pasted content joins the same foreground queue as picked documents.
    func pasteImage(_ image: PastedImage) {
        guard canQueue(1) else { return }
        guard Int64(image.data.count) <= TransferIO.pasteLimit else {
            sendError = "Pasted images must be 64 MiB or smaller."
            return
        }
        files.append(SelectedFile(pasted: image.data, name: "image.\(image.filenameExtension)", mediaType: image.mediaType))
        sendError = nil
    }

    func queueTextFile(_ text: String) {
        guard canQueue(1) else { return }
        guard text.utf8.count <= TransferIO.pasteLimit else {
            sendError = "Pasted text files must be 64 MiB or smaller."
            return
        }
        let name = "paste-\(UUID().uuidString.prefix(8).lowercased()).txt"
        files.append(SelectedFile(pasted: Data(text.utf8), name: name, mediaType: "text/plain"))
        sendError = nil
    }

    func removeFile(_ id: UUID) {
        if playback.owner?.messageID == id.uuidString { playback.stop() }
        files.removeAll { $0.id == id }
    }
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
            voice.startIfAuthorized(in: self)
            camera.advance(in: self)
            if phase == .connected || phase == .offline { startPolling() }
            else { Task { await start() } }
        } else {
            if camera.phase == .picking || camera.phase == .preparing {
                camera.cancel()
                fileImportFailed(TransferIssue("Camera interrupted. Take the photo or video again."))
            }
            if voice.phase == .recording || voice.phase == .finishing {
                voice.cancel("Recording interrupted. The unfinished voice message was discarded.")
            }
            playback.stop()
            foregroundJobs.values.forEach { $0() }
            pendingTimeline = nil
            groups.leaveConfirmation()
            // A shown secret never survives leaving the foreground; a review survives a system
            // prompt (such as password AutoFill), but not backgrounding.
            integrations.closeIfRevealing()
            refreshTicket = nil; earlierTicket = nil
            pageReads = []; overlappingEdits = [:]
            pollTask?.cancel()
            pollTask = nil
            if isSending && !files.isEmpty {
                stoppingQueue = true
                sendError = "Send interrupted. Check the timeline before retrying the remaining files."
            }
            sendTask?.cancel()
        }
    }

    /// Inactive may just be a system picker. Only a real background transition
    /// ends an unlock. Preserve unsent work in memory behind the gate.
    func enterBackground() {
        camera.cancel() // Including an unanswered system prompt, even without a configured lock.
        localLock.close()
        setActive(false)
        if voice.busy { voice.cancel() } // Revoke even a not-yet-answered permission prompt.
        if clear?.clearing != true { clear = nil } // A typed confirmation never survives backgrounding.
        integrations.closeTokens()
        guard localLock.locked else { return }
        lastStorage = nil // Drop the reading behind the lock but keep this join's probe deadline.
        generation = UUID()
        releaseHistoryRows()
        accessPassword = ""
        retracting = []
        loadingImages = [:]
        isSending = false
        clear = nil; catalogTicket = nil; downloads = []; exporting = false
        groups.reset(); integrations.reset()
        if phase == .connecting { phase = .setup }
    }

    /// Fetches an image attachment once. The row asks on appear; a message that
    /// already has an entry -- decoded or failed -- is never fetched again, and
    /// a response that outlives its session is discarded rather than written
    /// into the timeline that replaced it.
    func loadImage(for message: MessagePayload) async {
        guard !Task.isCancelled, isActive, !localLock.locked, !retracted.contains(message.id), let file = message.file, file.canPreview else { return }
        guard images[message.id] == nil else { return }
        guard let endpoint = content, let token else { return }
        let current = generation
        let ticket = UUID()
        loadingImages[message.id] = ticket
        defer { if loadingImages[message.id] == ticket { loadingImages.removeValue(forKey: message.id) } }
        do {
            let data = try await client.imagePreview(endpoint: endpoint, token: token, id: message.id, file: file)
            guard current == generation, loadingImages[message.id] == ticket, !retracted.contains(message.id) else { return }
            try Task.checkCancellation()
            // Decode off the main actor, then recheck: the session, ticket or recall may have moved meanwhile.
            var decoded: CGImage?
            if data.count <= FileInfo.previewLimit { decoded = await ImageSample.decodeInBackground(data, maxPixel: 1600) }
            guard current == generation, loadingImages[message.id] == ticket, !retracted.contains(message.id) else { return }
            try Task.checkCancellation()
            images[message.id] = .some(decoded.map { UIImage(cgImage: $0) })
        } catch {
            guard current == generation, !retracted.contains(message.id) else { return }
            guard !Task.isCancelled, loadingImages[message.id] == ticket else { return }
            if error as? FerryClient.ClientError == .unauthorized { handle(error, generation: current) }
            else { images[message.id] = .some(nil) }
        }
    }

    // Browser rows (including edited ones) do not live on as a second history.
    // The version floor and the short-lived overlap buffer are independent.
    func releaseHistoryRows() {
        let timeline = Set(timelineIDs)
        for id in records.keys.filter({ !timeline.contains($0) }) {
            records.removeValue(forKey: id); previewMemory.forget(id)
        }
        for id in Array(loadingImages.keys) where !timeline.contains(id) { loadingImages.removeValue(forKey: id) }
        for id in Array(images.keys) where !timeline.contains(id) { images.removeValue(forKey: id) }
    }

    func playbackURL(for message: MessagePayload, session: UUID) async throws -> URL {
        guard let file = message.file, file.playbackKind != nil else { throw FerryClient.ClientError.invalidResponse }
        func stillListed() -> Bool {
            session == generation && !retracting.contains(message.id) && records[message.id]?.file == file
        }
        let url = try await foreground { client, endpoint, token in
            guard stillListed() else { throw CancellationError() }
            return try await client.playbackURL(endpoint: endpoint, token: token, id: message.id, file: file)
        }
        guard stillListed() else { throw CancellationError() }
        return url
    }

    /// Only the native save picker retains this file; the timeline never caches it.
    func fileForSaving(_ message: MessagePayload) async -> TransferFile? {
        guard let file = message.file else { return nil }
        let current = generation, ticket = UUID()
        downloads.insert(ticket); defer { downloads.remove(ticket) }
        do {
            let data = try await foreground { client, endpoint, token in
                try await client.download(endpoint: endpoint, token: token, id: message.id, file: file)
            }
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
        lastStorage = nil; storageNotBefore = nil
        camera.cancel()
        voice.cancel()
        playback.stop()
        foregroundJobs.values.forEach { $0() }
        timelineBefore = nil; refreshTicket = nil; earlierTicket = nil; needsHistoryUpgrade = false; stoppingQueue = false
        unknownStarRevision = 0
        pollTask?.cancel()
        pollTask = nil
        sendTask?.cancel()
        sendTask = nil
        generation = UUID()
        self.endpoint = endpoint
        self.token = token
        currentDevice = nil
        timelineIDs = []; records = [:]; editVersions = [:]; pageReads = []; overlappingEdits = [:]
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
        timeline = .defaultTimeline; timelines = []; timelineError = nil; timelineNotice = nil; pendingTimeline = nil
        clear = nil; catalogTicket = nil; downloads = []; exporting = false
        groups.reset(); integrations.reset()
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
            await beginHistory(generation: current)
        } catch is CancellationError {
            return
        } catch let error as URLError where error.code == .cancelled {
            return
        } catch { handle(error, generation: current) }
    }

    private func beginHistory(generation current: UUID) async {
        await refreshMessages(generation: current)
        if generation == current { startPolling() }
    }

    func retryAfterUpgrade() {
        needsHistoryUpgrade = false
        startPolling()
    }

    private func startPolling() {
        guard isActive, !localLock.locked, !needsHistoryUpgrade, pollTask == nil, token != nil else { return }
        let current = generation
        pollTask = Task { [weak self] in
            while !Task.isCancelled {
                guard let more = await self?.refreshMessages(generation: current) else { return }
                if more { await Task.yield() }
                else { try? await Task.sleep(for: .seconds(2)) }
            }
        }
    }

    @discardableResult private func refreshMessages(generation current: UUID) async -> Bool {
        guard isActive, !localLock.locked, current == generation, refreshTicket == nil, let endpoint = content, let token else { return false }
        let ticket = UUID(); refreshTicket = ticket
        defer { if refreshTicket == ticket { refreshTicket = nil } }
        do {
            let pollImmediately: Bool
            if timelineBefore == nil {
                let snapshot = try await foreground { try await $0.history(endpoint: $1, token: $2, source: .timeline, before: 0) }
                guard refreshTicket == ticket, current == generation, !Task.isCancelled else { return false }
                pollImmediately = true // Start live reads at the snapshot, not at zero.
                mergeTimeline(snapshot.results.messages)
                snapshot.results.favorite_changes.forEach(mergeFavorite)
                timelineBefore = snapshot.results.next_before
                cursor = snapshot.next_cursor
                retractionCursor = snapshot.next_retraction_cursor
                editCursor = snapshot.next_edit_cursor
                favoriteCursor = snapshot.next_favorite_cursor
            } else {
                let page = try await client.messages(endpoint: endpoint, token: token, after: cursor, afterRetraction: retractionCursor,
                                                     afterEdit: editCursor, afterFavorite: favoriteCursor, limit: HistoryResults.limit)
                guard refreshTicket == ticket, current == generation, !Task.isCancelled else { return false }
                guard page.hasChangeStreams else { throw FerryClient.ClientError.pagedHistoryUnavailable }
                pollImmediately = page.hasBacklog(after: cursor, retraction: retractionCursor, edit: editCursor, favorite: favoriteCursor)
                removeMessages(page.retractedIDs)
                mergeTimeline(page.messages)
                page.edits.forEach(mergeEdit)
                for change in page.favorites {
                    let unknown = records[change.id] == nil && change.sequence > (favorites[change.id]?.sequence ?? 0)
                    mergeFavorite(change)
                    if unknown && change.favorite && favorites[change.id]?.favorite == true { unknownStarRevision &+= 1 }
                }
                cursor = max(cursor, page.nextCursor)
                retractionCursor = max(retractionCursor, page.nextRetractionCursor)
                editCursor = max(editCursor, page.nextEditCursor)
                favoriteCursor = max(favoriteCursor, page.nextFavoriteCursor)
            }
            phase = .connected
            statusMessage = nil
            return pollImmediately
        } catch is CancellationError {
            return false
        } catch let error as URLError where error.code == .cancelled {
            return false
        } catch {
            guard refreshTicket == ticket, !Task.isCancelled else { return false }
            if error as? FerryClient.ClientError == .pagedHistoryUnavailable {
                needsHistoryUpgrade = true
                pollTask?.cancel(); pollTask = nil
            }
            handle(error, generation: current)
            return false
        }
    }

    // Remember the revision, not every corrected text encountered by polling.
    // A read which *started before* a correction may still bring back the old
    // original. Retain racing edits until all such reads finish, then drop them.
    private func beginPageRead() -> UUID {
        let ticket = UUID(); pageReads.insert(ticket); return ticket
    }

    private func endPageRead(_ ticket: UUID) {
        if pageReads.remove(ticket) != nil && pageReads.isEmpty { overlappingEdits = [:] }
    }

    private func observeVersion(_ message: MessagePayload) {
        guard message.editSequence > (editVersions[message.id] ?? 0) else { return }
        editVersions[message.id] = message.editSequence
        if !pageReads.isEmpty { overlappingEdits[message.id] = message }
        previewMemory.forget(message.id)
    }

    private func mergeEdit(_ message: MessagePayload) {
        guard !retracted.contains(message.id) else { return }
        if records[message.id] != nil { mergeRecord(message) } else { observeVersion(message) }
    }

    private func mergeRecord(_ message: MessagePayload) {
        guard !retracted.contains(message.id) else { return }
        observeVersion(message)
        let current = overlappingEdits[message.id] ?? message
        guard current.editSequence >= (editVersions[message.id] ?? 0),
              current.editSequence > (records[message.id]?.editSequence ?? -1) else { return }
        records[message.id] = current
    }

    private func mergeTimeline(_ rows: [MessagePayload]) {
        guard !rows.isEmpty else { return }
        rows.forEach(mergeRecord)
        var ids = Set(timelineIDs)
        let additions = rows.filter { records[$0.id] != nil && ids.insert($0.id).inserted }
        guard !additions.isEmpty else { return }
        timelineIDs.append(contentsOf: additions.map(\.id))
        timelineIDs.sort { (records[$0]?.sequence ?? 0) < (records[$1]?.sequence ?? 0) }
    }

    private func append(_ message: MessagePayload) { mergeTimeline([message]) }

    @discardableResult func loadEarlier(willPrepend: () -> Void = {}) async throws -> Bool {
        guard let before = timelineBefore, before > 0, earlierTicket == nil else { return false }
        let ticket = UUID(), current = generation; earlierTicket = ticket
        defer { if earlierTicket == ticket { earlierTicket = nil } }
        let read = beginPageRead(); defer { endPageRead(read) }
        let snapshot = try await foreground { try await $0.history(endpoint: $1, token: $2, source: .timeline, before: before) }
        guard earlierTicket == ticket, current == generation, !Task.isCancelled else { throw CancellationError() }
        willPrepend()
        mergeTimeline(snapshot.results.messages)
        snapshot.results.favorite_changes.forEach(mergeFavorite)
        timelineBefore = snapshot.results.next_before
        return true
    }

    // Child tasks are registered before their first suspension. Both the owning
    // view and session/foreground lifecycle can stop a transfer or history read.
    private func foreground<T: Sendable>(_ work: @escaping @MainActor (any FerryServicing, ServerEndpoint, String) async throws -> T) async throws -> T {
        let id = UUID(), sessionID = generation
        try Task.checkCancellation()
        let task = Task {
            try Task.checkCancellation()
            guard sessionID == generation else { throw CancellationError() }
            return try await inSession { endpoint, token in try await work(client, endpoint, token) }
        }
        foregroundJobs[id] = { task.cancel() }
        defer { foregroundJobs.removeValue(forKey: id) }
        let result = try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
        guard !task.isCancelled, !Task.isCancelled, isActive, generation == sessionID else { throw CancellationError() }
        return result
    }

    func search(_ term: String, kind: HistoryFilter, before: Int64) async throws -> HistoryResults {
        let current = generation
        guard timelineBefore != nil else { throw TransferIssue("Load the timeline before searching.") }
        let read = beginPageRead(); defer { endPageRead(read) }
        let result = try await foreground { try await $0.search(endpoint: $1, token: $2, term: term, kind: kind, before: before) }
        guard current == generation, pageReads.contains(read), !Task.isCancelled else { throw CancellationError() }
        result.messages.forEach(mergeRecord)
        result.favorite_changes.forEach(mergeFavorite)
        return result
    }

    func loadFavorites(before: Int64) async throws -> HistorySnapshot {
        let current = generation
        guard timelineBefore != nil else { throw TransferIssue("Load the timeline before opening Favorites.") }
        let read = beginPageRead(); defer { endPageRead(read) }
        let snapshot = try await foreground { try await $0.history(endpoint: $1, token: $2, source: .favorites, before: before) }
        guard current == generation, pageReads.contains(read), !Task.isCancelled else { throw CancellationError() }
        snapshot.results.messages.forEach(mergeRecord)
        snapshot.results.favorite_changes.forEach(mergeFavorite)
        return snapshot
    }

    // Only the creation-sequence range the Favorites browser has paged through,
    // including newer stars in that range. Never infer its end from chat rows.
    func hasUnloadedStar(since mark: Int64) -> Bool {
        favorites.values.contains { $0.favorite && $0.sequence > mark && records[$0.id] == nil }
    }

    func favoriteRows(ids: Set<String>, before: Int64, since firstSnapshot: Int64) -> [MessagePayload] {
        favorites.values.compactMap { change -> MessagePayload? in
            guard change.favorite, let row = records[change.id],
                  ids.contains(row.id) || (change.sequence > firstSnapshot && row.sequence >= before) else { return nil }
            return row
        }.sorted { $0.sequence > $1.sequence }
    }

    func isCurrentHit(_ hit: MessagePayload) -> Bool {
        !retracted.contains(hit.id) && (editVersions[hit.id] ?? 0) <= hit.editSequence
    }

    func locate(_ hit: MessagePayload) async throws -> MessagePayload {
        guard hit.sequence > 0 else { throw FerryClient.ClientError.invalidResponse }
        let current = generation, recallCursor = retractionCursor
        let read = beginPageRead(); defer { endPageRead(read) }
        let page = try await foreground { client, endpoint, token in
            try await client.messages(endpoint: endpoint, token: token, after: hit.sequence - 1, afterRetraction: recallCursor, afterEdit: nil, afterFavorite: nil, limit: 1)
        }
        guard current == generation, pageReads.contains(read), !Task.isCancelled else { throw CancellationError() }
        removeMessages(page.retractedIDs)
        guard !retracted.contains(hit.id), let original = page.messages.first, original.id == hit.id, original.sequence == hit.sequence else {
            throw TransferIssue("That message is no longer available. Refresh the results.")
        }
        append(original) // Never advance the independent background poll cursors for a jump.
        guard let currentOriginal = records[hit.id] else { throw TransferIssue("That message changed. Refresh the results.") }
        return currentOriginal
    }

    // iOS document-picker URLs carry implicit scope; macOS-only bookmark
    // options are not needed. Never persist an active grant or start a transfer here.
    func rememberExportFolder(_ url: URL, session: UUID) throws {
        guard generation == session, !localLock.locked, let endpoint else { throw CancellationError() }
        guard url.startAccessingSecurityScopedResource() else { throw TransferIssue("Folder access expired. Choose the folder again.") }
        defer { url.stopAccessingSecurityScopedResource() }
        let data = try url.bookmarkData(options: [], includingResourceValuesForKeys: nil, relativeTo: nil)
        defaults.set(data, forKey: "ferry.export.folder:" + endpoint.origin)
    }

    func exportFolder() throws -> URL? {
        guard !localLock.locked, let endpoint, let data = defaults.data(forKey: "ferry.export.folder:" + endpoint.origin) else { return nil }
        var stale = false
        let url = try URL(resolvingBookmarkData: data, options: [], relativeTo: nil, bookmarkDataIsStale: &stale)
        guard !stale else { throw TransferIssue("Saved folder access expired. Choose the folder again.") }
        return url
    }

    func export(folder: URL, progress: @escaping @MainActor @Sendable (String) -> Void) async throws -> String {
        let current = generation
        exporting = true
        defer { if current == generation { exporting = false } }
        return try await foreground { client, endpoint, token in
            try await ArchiveExport.shared.run(folder: folder) { after, revision in
                try await client.manifest(endpoint: endpoint, token: token, after: after, revision: revision)
            } fetch: { id, file in
                // This is a private spool. The manifest owns the eventual public name.
                let info = FileInfo(name: "attachment", mediaType: "application/octet-stream", size: file.size, downloadURL: file.download_url)
                return try await client.download(endpoint: endpoint, token: token, id: id, file: info)
            } progress: { progress($0) }
        }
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
        mergeEdit(result)
    }

    /// Group actions need the confirmed outcome, not a status line.
    func setFavorite(_ id: String, value: Bool) async throws {
        let current = generation
        let change = try await inSession { endpoint, token in
            try await client.favorite(endpoint: endpoint, token: token, id: id, value: value)
        }
        guard current == generation else { throw CancellationError() }
        mergeFavorite(change)
    }

    func isRecalled(_ id: String) -> Bool { retracted.contains(id) }

    func favorite(_ message: MessagePayload, value: Bool) async {
        let current = generation
        do {
            let change = try await inSession { endpoint, token in
                try await client.favorite(endpoint: endpoint, token: token, id: message.id, value: value)
            }
            if current == generation { mergeFavorite(change) }
        } catch is CancellationError { } catch { if current == generation { sendError = error.localizedDescription } }
    }

    func linkPreview(for message: MessagePayload, url: String, session: UUID) async throws -> LinkPreviewPayload {
        // A search hit may predate the loaded timeline. Reject known edits/recalls;
        // the server checks that the exact token still belongs to the live message.
        let result = try await foreground { client, endpoint, token in
            try await self.previewReads.read {
                // Eligibility may have changed while waiting behind another visible row.
                guard session == self.generation, self.isActive, !self.localLock.locked, !self.timeline.protected,
                      !self.retracting.contains(message.id), self.isCurrentHit(message) else { throw CancellationError() }
                return try await client.linkPreview(endpoint: endpoint, token: token, id: message.id, url: url)
            }
        }
        guard session == generation, !retracting.contains(message.id), isCurrentHit(message) else { throw CancellationError() }
        return result
    }

    var storageSession: UUID? {
        phase == .connected && currentDevice != nil && isActive && !localLock.locked ? generation : nil
    }

    var serverStorage: ServerStorage? {
        guard storageSession != nil, let storageNotBefore, storageClock.now < storageNotBefore else { return nil }
        return lastStorage
    }

    // The view owns the task, but the join owns the cadence. Reserve before
    // suspension, including for failures and cancelled, uncooperative reads.
    func refreshServerStorageIfDue(session: UUID) async throws -> ContinuousClock.Instant {
        try Task.checkCancellation()
        guard storageSession == session else { throw CancellationError() }
        let now = storageClock.now
        if let storageNotBefore, now < storageNotBefore { return storageNotBefore }
        let reservation = now.advanced(by: Self.storageInterval)
        storageNotBefore = reservation; lastStorage = nil
        let sample: ServerStorage? = try await foreground { client, endpoint, token in
            guard self.storageSession == session else { throw CancellationError() }
            // Optional endpoint failures are unknown, not chat/authentication failures.
            return try? await client.serverStorage(endpoint: endpoint, token: token)
        }
        guard !Task.isCancelled, storageSession == session, storageNotBefore == reservation else { throw CancellationError() }
        lastStorage = sample
        let next = storageClock.now.advanced(by: Self.storageInterval)
        storageNotBefore = next
        return next
    }

    func sharedAccess(password: String?) async throws -> Bool {
        let policy = try await foreground { try await $0.accessPolicy(endpoint: $1, token: $2, password: password) }
        return policy.password_required
    }

    private func inSession<T: Sendable>(_ request: @MainActor (ServerEndpoint, String) async throws -> T) async throws -> T {
        guard !localLock.locked, isActive, let endpoint = content, let token else { throw CancellationError() }
        let current = generation
        do {
            let result = try await request(endpoint, token)
            guard generation == current else { throw CancellationError() }
            return result
        } catch {
            guard generation == current, !Task.isCancelled else { throw CancellationError() }
            if error as? FerryClient.ClientError == .unauthorized { handle(error, generation: current) }
            throw error
        }
    }

    // ---- Timelines -------------------------------------------------------------------------------

    static let switchBusy = "Wait for the current transfer or change to finish, or cancel it first."

    /// Work that must finish (or be stopped) before leaving the timeline.
    var timelineBusy: Bool {
        isSending || exporting || !downloads.isEmpty || !retracting.isEmpty || groups.busy || clear?.clearing == true
    }

    /// Unsent work that a timeline switch would discard.
    var hasUnsentWork: Bool {
        !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || !files.isEmpty || voice.busy || camera.busy
    }

    /// Read the shared catalog. A server without named timelines leaves the app on Default only.
    func loadTimelines() {
        guard isActive, !localLock.locked, currentDevice != nil, catalogTicket == nil else { return }
        let ticket = UUID(), current = generation
        catalogTicket = ticket
        Task {
            defer { if catalogTicket == ticket { catalogTicket = nil } }
            do {
                let list = try await foreground { try await $0.timelines(endpoint: $1, token: $2) }
                guard current == generation, catalogTicket == ticket else { return }
                timelines = list
                if let listed = list.first(where: { $0.id == timeline.id }) {
                    timeline = TimelineInfo(id: listed.id, name: listed.name, protected: listed.protected || timeline.protected)
                    timelineError = nil
                } else {
                    timelineError = timeline.isDefault ? nil : "“\(timeline.name)” is no longer listed on this server."
                }
            } catch {
                guard current == generation, catalogTicket == ticket, !Task.isCancelled, !Self.cancelled(error) else { return }
                if (error as? FerryAPIError)?.status == 404 { timelines = []; timelineError = nil }
                else { timelineError = "Could not load timelines: \(error.localizedDescription)" }
            }
        }
    }

    /// Switching never carries the draft, queue or a capture along. Busy work must finish first;
    /// unsent work needs an explicit discard. `preparing` covers view-owned queue preparation.
    func requestTimeline(_ target: TimelineInfo, preparing: Bool = false) {
        guard isActive, !localLock.locked, currentDevice != nil, target.id != timeline.id,
              let listed = timelines.first(where: { $0.id == target.id }) else { return }
        let next = TimelineInfo(id: listed.id, name: listed.name, protected: listed.protected || target.protected)
        if timelineBusy || preparing { timelineError = Self.switchBusy; return }
        if hasUnsentWork { pendingTimeline = next; timelineError = nil } else { openTimeline(next) }
    }

    func cancelTimelineSwitch() { pendingTimeline = nil }

    func confirmTimelineSwitch(preparing: Bool = false) {
        guard let target = pendingTimeline else { return }
        pendingTimeline = nil
        guard isActive, !localLock.locked, currentDevice != nil else { return }
        if timelineBusy || preparing { timelineError = Self.switchBusy; return }
        openTimeline(target)
    }

    /// Open Agent: the managed timeline, by its bound ID and only while the catalog lists it.
    func openAgent(_ status: LocalAIStatus) {
        guard status.enabled, timelines.contains(where: { $0.id == status.timelineID }) else { return }
        requestTimeline(TimelineInfo(id: status.timelineID, name: status.timelineName, protected: true))
    }

    /// Leave every timeline-bound request behind a new generation, then start a fresh feed.
    /// The session, server-wide settings and display preferences stay.
    private func openTimeline(_ target: TimelineInfo) {
        camera.cancel(); voice.cancel(); playback.stop()
        foregroundJobs.values.forEach { $0() }
        pollTask?.cancel(); pollTask = nil
        sendTask?.cancel(); sendTask = nil
        groups.reset()
        generation = UUID()
        timeline = target; pendingTimeline = nil; timelineError = nil; timelineNotice = nil
        clear = nil; catalogTicket = nil; exporting = false; downloads = []
        timelineBefore = nil; refreshTicket = nil; earlierTicket = nil; needsHistoryUpgrade = false; stoppingQueue = false
        unknownStarRevision = 0
        timelineIDs = []; records = [:]; editVersions = [:]; pageReads = []; overlappingEdits = [:]
        images = [:]; loadingImages = [:]
        cursor = 0; retractionCursor = 0; editCursor = 0; favoriteCursor = 0
        favorites = [:]; retracted = []; retracting = []
        draft = ""; files = []; isSending = false; sendError = nil; statusMessage = nil
        startPolling()
    }

    func dismissTimelineNotice() { timelineNotice = nil; timelineError = nil }

    // ---- Clear history ---------------------------------------------------------------------------

    func openClearHistory() {
        guard isActive, !localLock.locked, currentDevice != nil, clear == nil, timelineBefore != nil else { return }
        let review = ClearReview(), current = generation, id = timeline.id
        clear = review
        Task {
            do {
                let detail = try await foreground { try await $0.timelineDetail(endpoint: $1, token: $2, id: id) }
                guard current == generation, clear?.id == review.id else { return }
                clear?.detail = detail
            } catch {
                guard current == generation, clear?.id == review.id else { return }
                clear?.error = "Could not review this timeline: \(Self.readable(error))"
            }
        }
    }

    func closeClearHistory() {
        guard clear?.clearing != true else { return }
        clear = nil
    }

    /// `phrase` must be the exact, untranslated confirmation. The reviewed revision binds it, and a
    /// failure always requires a fresh review: nothing is retried against a newer revision.
    func confirmClearHistory(_ phrase: String) {
        guard let review = clear, let detail = review.detail, !review.clearing, phrase == TimelineJSON.clearPhrase,
              detail.id == timeline.id, isActive, !localLock.locked, !timelineBusy else { return }
        let current = generation
        clear?.clearing = true; clear?.error = nil
        Task {
            do {
                let cleared = try await foreground {
                    try await $0.clearTimeline(endpoint: $1, token: $2, id: detail.id, revision: detail.revision)
                }
                guard current == generation, clear?.id == review.id else { return }
                // Recalls arrive through the live feed from the existing cursors; nothing is reset here.
                clear = nil
                timelineNotice = "Cleared \(Self.messageCount(cleared)) from “\(detail.name)”."
            } catch {
                guard current == generation, clear?.id == review.id else { return }
                clear?.clearing = false; clear?.detail = nil
                clear?.error = (error as? FerryAPIError)?.status == 409 ? "The timeline changed. Close and review it again before clearing."
                    : "Not confirmed: \(Self.readable(error)) Close and review the latest timeline before trying again."
            }
        }
    }

    // ---- Group ZIP and settings requests -----------------------------------------------------------

    /// Only the listed originals of one displayed group; the save picker alone keeps the result.
    func groupZip(batch: String, members: [MessagePayload]) async throws -> TransferFile {
        let ticket = UUID(), current = generation
        downloads.insert(ticket); defer { downloads.remove(ticket) }
        let ids = members.map(\.id), limit = TimelineJSON.groupLimit(members.compactMap(\.file))
        let zip = try await foreground { try await $0.groupZip(endpoint: $1, token: $2, batch: batch, ids: ids, limit: limit) }
        guard current == generation else { throw CancellationError() }
        return zip
    }

    /// Settings → Integrations: server-wide routes behind the same session and foreground gate.
    func settingsRequest<T: Sendable>(_ work: @escaping @MainActor (any FerryServicing, ServerEndpoint, String) async throws -> T) async throws -> T {
        try await foreground(work)
    }

    static func messageCount(_ count: Int64) -> String { count == 1 ? "1 message" : "\(count) messages" }

    static func cancelled(_ error: Error) -> Bool {
        error is CancellationError || (error as? URLError)?.code == .cancelled
    }

    static func readable(_ error: Error) -> String {
        cancelled(error) ? "The request was interrupted." : error.localizedDescription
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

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
    /// The join form is open over a session that Cancel can return to. Nothing is left until Connect succeeds.
    private(set) var changingServer = false
    private(set) var currentDevice: Device?
    /// What this join's server advertises; reset with the session.
    private(set) var serverFeatures = ServerFeatures()
    /// The pending reply of the next text send or prompt. Cleared by a timeline switch, the lock or a new session.
    private(set) var replyDraft: ReplyDraft?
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
    /// The open timeline's tags: catalog, message tag sets, the tag stream and the Tags screen.
    let tags = TagStore()
    /// Sender photos of the open chat, by revision; reset with the session, the timeline and the lock.
    let senderPhotos = SenderPhotos()
    /// Why this installation's photo is not the server's copy; nil once they match.
    private(set) var photoShareIssue: String?
    /// Why this installation's profile name is not the server's copy; nil once they match.
    private(set) var nameShareIssue: String?
    private var photoShare: Task<Void, Never>?
    /// The parts a share run that has not started yet will reconcile; later requests join it.
    private var profileQueued: (photo: Bool, name: Bool)?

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
        expiryDefault = MessageExpiry.stored(defaults.integer(forKey: LocalPreferences.expiryDefaultKey))
    }

    var canSend: Bool {
        guard timelineBefore != nil, !isSending, !voice.busy, !camera.busy else { return false }
        // A reply carries text only, and only while its original is still valid.
        if replyDraft != nil && (replyProblem != nil || !files.isEmpty) { return false }
        // The managed timeline takes deliberate turns only, never ordinary content.
        if timeline.protected { return agentCanSend }
        return selectedFile != nil || !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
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
        // The saved server stays saved until the new join succeeds, so a failed attempt can be cancelled.
        let previous = defaults.string(forKey: Self.serverKey)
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
            // Leaving a server forgets its credential, as Change server always did.
            var leftWarning: String?
            if let previous, previous != endpoint.origin {
                do { try credentials.removeToken(for: previous) }
                catch { leftWarning = "The previous server’s saved credential could not be removed: \(error.localizedDescription)" }
            }
            do { try credentials.save(token: claim.token, for: endpoint.origin) }
            catch { credentialWarning = error.localizedDescription }
            if let leftWarning { credentialWarning = [credentialWarning, leftWarning].compactMap { $0 }.joined(separator: " ") }
            accessPassword = ""
            changingServer = false
            phase = .connected
            // Join does not advertise features; the session read does. A failed probe leaves them off, as on an older server.
            if let info = try? await client.sessionInfo(endpoint: endpoint, token: claim.token), current == generation, info.device.id == claim.device.id {
                serverFeatures = info.features
                shareProfile()
            }
            guard current == generation else { return }
            await beginHistory(generation: current)
        } catch { handle(error, generation: current) }
    }

    func send() async {
        guard isActive, !localLock.locked, let endpoint = content, let token, canSend else { return }
        if timeline.protected { sendError = nil; await sendAgent()?.value; return }
        if files.isEmpty && draft.utf8.count > 65536 {
            sendError = "Text exceeds 65,536 UTF-8 bytes. Shorten it or queue it as a .txt file."
            return
        }
        let current = generation
        stoppingQueue = false
        // One send carries one expiry: text now, newly claimed files with their batch (a retry keeps theirs).
        let expiry = expiryChoice
        // Tag unassigned entries only. A retry keeps its original membership,
        // even if new files were queued after a partial failure.
        let count = files.filter { !$0.assignedToSend }.count
        let batch = count > 1 ? UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased() : nil
        for i in files.indices where !files[i].assignedToSend {
            files[i].batchID = batch
            files[i].expiresIn = expiry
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
        // A reply names its original's ID; the server resolves the quote.
        let replyTo = sending.isEmpty ? replyDraft?.id : nil
        let replyGroup = replyTo != nil && (replyDraft?.group ?? 0) > 0
        do {
            if sending.isEmpty {
                let task = Task {
                    if let replyTo {
                        return try await client.sendText(endpoint: endpoint, token: token, text: sentDraft, expiresIn: expiry,
                                                         replyTo: replyTo, replyGroup: replyGroup)
                    }
                    return try await client.sendText(endpoint: endpoint, token: token, text: sentDraft, expiresIn: expiry)
                }
                sendTask = task
                let message = try await task.value
                guard current == generation else { return }
                append(message)
                if sentDraftRevision == draftRevision { draft = "" }
                if let replyTo, replyDraft?.id == replyTo { replyDraft = nil }
                if expiry != nil && message.expiresAt == nil { sendError = MessageExpiry.ignored; return }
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
                    if file.expiresIn != nil && message.expiresAt == nil { sendError = MessageExpiry.ignored; return }
                }
            }
            // Only a confirmed send of the text, or of the whole queue, returns the choice to the default.
            if files.isEmpty { resetExpiry() }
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

    // MARK: Sender photos

    /// Fetch one sender photo version once. A failure leaves the fallback; a reset or release cancels it.
    func requestSenderPhoto(device: String, revision: String, key: String) {
        guard serverFeatures.senderPhotos, isActive, !localLock.locked, senderPhotos.needsLoad(key) else { return }
        let current = generation, ticket = UUID()
        let task = Task {
            var image: UIImage?
            do {
                let photo = try await foreground { try await $0.devicePhoto(endpoint: $1, token: $2, device: device) }
                image = await ImageSample.decodeInBackground(photo.data, maxPixel: 96).map { UIImage(cgImage: $0) }
            } catch {
                guard current == generation else { return }
                // Interrupted, not refused: a later run start may ask again.
                if Self.cancelled(error) || Task.isCancelled { senderPhotos.finish(key, ticket: ticket, image: nil, failed: false); return }
            }
            guard current == generation else { return }
            senderPhotos.finish(key, ticket: ticket, image: image, failed: !Task.isCancelled)
        }
        senderPhotos.begin(key, ticket: ticket, task: task)
    }

    /// Make the server's copies match this installation's local photo and name, as the Web does: runs go one at a
    /// time and each reads the local values when it starts, so the last save wins; while one waits to start, further
    /// requests join it. Runs at session start (both parts) and after the photo or the name changes. Each part only
    /// when the session advertises it.
    func shareProfile(photo: Bool = true, name: Bool = true) {
        guard let device = currentDevice else { return }
        let wantPhoto = photo && serverFeatures.senderPhotos, wantName = name && serverFeatures.senderNames
        guard wantPhoto || wantName else { return }
        if let queued = profileQueued { profileQueued = (photo: queued.photo || wantPhoto, name: queued.name || wantName); return }
        profileQueued = (photo: wantPhoto, name: wantName)
        let current = generation, previous = photoShare
        photoShare = Task {
            await previous?.value
            // A cancelled run was dropped by a reset, which also cleared the queue; any queue now is a newer run's.
            guard !Task.isCancelled else { return }
            let parts = profileQueued ?? (photo: false, name: false)
            profileQueued = nil
            guard current == generation, isActive, !localLock.locked else { return }
            if parts.photo { await sharePhoto(device: device, generation: current) }
            if parts.name { await shareName(device: device, generation: current) }
        }
    }

    private func sharePhoto(device: Device, generation current: UUID) async {
        guard current == generation else { return }
        let local = defaults.data(forKey: LocalPreferences.photoKey).flatMap { $0.isEmpty ? nil : $0 }
        do {
            var remote: DevicePhoto?
            do { remote = try await foreground { try await $0.devicePhoto(endpoint: $1, token: $2, device: device.id) } }
            catch let error as FerryAPIError where error.status == 404 { remote = nil }
            guard current == generation else { return }
            if remote?.data == local {
                senderPhotos.setOwn(device: device.id, revision: remote?.revision ?? ""); photoShareIssue = nil; return
            }
            let revision = try await foreground { try await $0.setDevicePhoto(endpoint: $1, token: $2, device: device.id, jpeg: local) }
            guard current == generation else { return }
            senderPhotos.setOwn(device: device.id, revision: revision); photoShareIssue = nil
        } catch {
            guard current == generation, !Self.cancelled(error) else { return }
            photoShareIssue = "Saved on this device, but the photo was not updated on the server: \(Self.readable(error))"
        }
    }

    /// The devices list carries this device's current shared name; it is written only when it differs.
    private func shareName(device: Device, generation current: UUID) async {
        guard current == generation else { return }
        let alias = defaults.string(forKey: LocalPreferences.aliasKey) ?? ""
        do {
            let listed = try await foreground { try await $0.devices(endpoint: $1, token: $2) }
            guard current == generation else { return }
            let remote = listed.first(where: { $0.id == device.id })?.displayName
            if let update = SenderRuns.nameUpdate(local: alias, remote: remote) {
                try await foreground { try await $0.setDeviceName(endpoint: $1, token: $2, device: device.id, name: update) }
                guard current == generation else { return }
            }
            senderPhotos.setOwn(device: device.id, name: SenderRuns.sharedName(alias)); nameShareIssue = nil
        } catch {
            guard current == generation, !Self.cancelled(error) else { return }
            nameShareIssue = "Saved on this device, but the name was not updated on the server: \(Self.readable(error))"
        }
    }

    // MARK: Reply with quote

    /// The pending reply's original as the chat holds it now; nil when it left the chat.
    var replyOriginal: MessagePayload? {
        guard let replyDraft, timelineIDs.contains(replyDraft.id), !retracted.contains(replyDraft.id) else { return nil }
        return records[replyDraft.id]
    }

    /// Why the pending reply cannot be sent. Never silently turns the draft into a plain send or a command.
    var replyProblem: String? {
        guard let replyDraft else { return nil }
        guard let original = replyOriginal else { return "The original message was removed. Choose “Reply” again or cancel the reply." }
        if !replyDraft.ordinary && original.editSequence != replyDraft.editSequence {
            return "The original changed or was removed. Choose “Reply” again or cancel the reply."
        }
        return nil
    }

    /// Reply is offered on a live, confirmed chat row when the server supports replies and no files are queued.
    func canReply(to message: MessagePayload) -> Bool {
        guard serverFeatures.replies, isActive, !localLock.locked, phase == .connected, timelineBefore != nil,
              timelineIDs.contains(message.id), records[message.id] == message, !retracted.contains(message.id),
              TimelineJSON.hex(message.id), message.sequence > 0, files.isEmpty, !isSending else { return false }
        return timeline.protected ? agentReady && agent.pending == nil && agent.media == nil : true
    }

    /// A file group's Reply quotes its whole send through its first file, as on Web; nil when the group offers none.
    func groupReplyTarget(_ members: [MessagePayload]) -> GroupReply? {
        guard serverFeatures.replyGroups, let target = GroupReply(members), canReply(to: target.first) else { return nil }
        return target
    }

    /// Only the composer changes; the draft stays as it is and nothing is sent.
    /// `group`: the number of files when the reply quotes `message`'s whole send; 0 for the message alone.
    func startReply(to message: MessagePayload, group: Int = 0) {
        guard canReply(to: message), group == 0 || (group >= 2 && message.file != nil && serverFeatures.replyGroups) else { return }
        replyDraft = ReplyDraft(id: message.id, sequence: message.sequence, editSequence: message.editSequence,
                                timeline: timeline.id, ordinary: !timeline.protected, group: group)
        sendError = nil
    }

    /// Reply from a file group's menu: the composer quotes the whole group.
    func startGroupReply(_ members: [MessagePayload]) {
        guard let target = groupReplyTarget(members) else { return }
        startReply(to: target.first, group: target.count)
    }

    func cancelReply() {
        guard replyDraft != nil, !isSending else { return }
        replyDraft = nil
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
        tags.forget(removed)
    }

    func stopQueueAfterCurrent() { stoppingQueue = true }

    /// Files that may still be queued. An Agent file set counts uploads it already confirmed.
    var queueRoom: Int {
        TransferIO.queueLimit - files.count - (timeline.protected ? agent.media?.ids.count ?? 0 : 0)
    }

    func canQueue(_ count: Int) -> Bool {
        guard isActive, !localLock.locked else { return false }
        if let refusal = agentFileRefusal { sendError = refusal; return false }
        guard count > 0, count <= queueRoom else {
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

    /// Show the join form over the current chat. The session, draft and queue stay until a new join succeeds.
    func beginServerChange() {
        guard isActive, !localLock.locked, !changingServer, phase == .connected || phase == .offline else { return }
        accessPassword = ""
        statusMessage = nil
        changingServer = true
    }

    /// Return to the server in use. After a failed or abandoned join, reopen the saved session instead.
    func cancelServerChange() async {
        guard changingServer, isActive, !localLock.locked else { return }
        if let endpoint, token != nil, currentDevice != nil, phase != .connecting {
            changingServer = false
            serverAddress = endpoint.origin
            accessPassword = ""; statusMessage = nil
            return
        }
        changingServer = false
        accessPassword = ""; statusMessage = nil
        // Abandon an in-flight join: a new generation drops its late reply.
        generation = UUID(); endpoint = nil; token = nil; currentDevice = nil
        phase = .setup
        serverAddress = defaults.string(forKey: Self.serverKey) ?? ""
        await start()
    }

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
            resumeAgent()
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
            groups.leaveConfirmation(); tags.leaveConfirmation(); leaveManagement(background: false)
            // A shown secret never survives leaving the foreground; a review survives a system
            // prompt (such as password AutoFill), but not backgrounding.
            integrations.closeIfRevealing()
            refreshTicket = nil; earlierTicket = nil
            pageReads = []; overlappingEdits = [:]
            pollTask?.cancel()
            pollTask = nil
            interruptAgent()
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
        if autoCleanup?.working != .saving { resetAutoCleanup() } // Nor a counted preview; a sent write reports first.
        leaveManagement(background: true)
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
        groups.reset(); integrations.reset(); resetManagement()
        resetAutoCleanup()
        replyDraft = nil
        senderPhotos.reset(); photoShare?.cancel(); photoShare = nil; profileQueued = nil
        agent.activity = [:]; agent.activityOrder = [] // Live progress is display only; it never survives the lock.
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
        serverFeatures = ServerFeatures(); replyDraft = nil
        senderPhotos.reset(); photoShare?.cancel(); photoShare = nil; profileQueued = nil; photoShareIssue = nil; nameShareIssue = nil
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
        groups.reset(); integrations.reset(); resetManagement(); tags.reset()
        resetAgent()
        resetExpiry(); resetAutoCleanup()
        return generation
    }

    private func authenticate(generation current: UUID) async {
        guard let endpoint, let token else { return }
        do {
            let info = try await client.sessionInfo(endpoint: endpoint, token: token)
            guard current == generation else { return }
            currentDevice = info.device
            serverFeatures = info.features
            shareProfile()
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
        // The catalog also carries each timeline's auto-cleanup, which the header shows.
        if generation == current { startPolling(); loadTimelines() }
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
                self?.refreshAgentIfDue()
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
                tags.noteSnapshot(snapshot, initial: true, model: self)
            } else {
                let tagAfter = tags.cursor
                let page = try await client.messages(endpoint: endpoint, token: token, after: cursor, afterRetraction: retractionCursor,
                                                     afterEdit: editCursor, afterFavorite: favoriteCursor, afterTag: tagAfter,
                                                     limit: HistoryResults.limit)
                guard refreshTicket == ticket, current == generation, !Task.isCancelled else { return false }
                guard page.hasChangeStreams else { throw FerryClient.ClientError.pagedHistoryUnavailable }
                pollImmediately = page.hasBacklog(after: cursor, retraction: retractionCursor, edit: editCursor, favorite: favoriteCursor)
                    || page.hasTagBacklog(after: tagAfter ?? 0)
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
                tags.notePage(page, model: self)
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
        senderPhotos.note(current)
        noteMenu(current)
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
        tags.noteSnapshot(snapshot, initial: false, model: self)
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

    /// `tag` narrows to one tag available in the open timeline.
    func search(_ term: String, kind: HistoryFilter, tag: String? = nil, before: Int64) async throws -> HistoryResults {
        try await search(term, kinds: kind == .all ? [] : [kind], tags: tag.map { [$0] } ?? [], before: before)
    }

    /// Any of `kinds` (none is All) AND any of `tags`, which are available in the open timeline.
    func search(_ term: String, kinds: [HistoryFilter], tags: [String], before: Int64) async throws -> HistoryResults {
        let current = generation
        guard timelineBefore != nil else { throw TransferIssue("Load the timeline before searching.") }
        let read = beginPageRead(); defer { endPageRead(read) }
        let result = try await foreground { try await $0.search(endpoint: $1, token: $2, term: term, kinds: kinds, tags: tags, before: before) }
        guard current == generation, pageReads.contains(read), !Task.isCancelled else { throw CancellationError() }
        result.messages.forEach(mergeRecord)
        result.favorite_changes.forEach(mergeFavorite)
        tags.absorb(result.messages, mark: 0, model: self) // Search pages carry no tag mark.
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
        tags.noteSnapshot(snapshot, initial: false, model: self)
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
        try await locate(id: hit.id, sequence: hit.sequence)
    }

    /// The exact original by ID and sequence, e.g. a reply's quote. Merged into the chat without moving its cursors.
    func locate(id: String, sequence: Int64) async throws -> MessagePayload {
        guard sequence > 0 else { throw FerryClient.ClientError.invalidResponse }
        let current = generation, recallCursor = retractionCursor
        let read = beginPageRead(); defer { endPageRead(read) }
        let page = try await foreground { client, endpoint, token in
            try await client.messages(endpoint: endpoint, token: token, after: sequence - 1, afterRetraction: recallCursor, afterEdit: nil, afterFavorite: nil, limit: 1)
        }
        guard current == generation, pageReads.contains(read), !Task.isCancelled else { throw CancellationError() }
        removeMessages(page.retractedIDs)
        guard !retracted.contains(id), let original = page.messages.first, original.id == id, original.sequence == sequence else {
            throw TransferIssue("That message is no longer available. Refresh the results.")
        }
        append(original) // Never advance the independent background poll cursors for a jump.
        tags.absorb([original], mark: 0, model: self)
        guard let currentOriginal = records[id] else { throw TransferIssue("That message changed. Refresh the results.") }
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
            || agent.pending?.busy == true
            || timelineEditor?.busy == true
            || autoCleanup?.working == .saving
    }

    /// Unsent work that a timeline switch would discard.
    var hasUnsentWork: Bool {
        !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || !files.isEmpty || voice.busy || camera.busy || agent.media != nil
            || agent.pending?.unknown == true // An unresolved turn is dropped by a switch; ask first.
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
        rememberNotificationCursor() // Notifications: what this timeline showed is not news after leaving.
        camera.cancel(); voice.cancel(); playback.stop()
        foregroundJobs.values.forEach { $0() }
        pollTask?.cancel(); pollTask = nil
        sendTask?.cancel(); sendTask = nil
        groups.reset(); tags.reset()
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
        replyDraft = nil
        senderPhotos.reset()
        resetAgent()
        resetExpiry(); resetAutoCleanup()
        startPolling()
        refreshAgentIfDue()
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

    // ---- Message expiry ----------------------------------------------------------------------------
    // The composer's choice for the next send (nil: Don't expire). It follows the local default until the
    // user picks another value, and returns to it after a confirmed send and on every timeline or session
    // change; a failure keeps it. A claimed file carries its value, so a retried suffix keeps its send's expiry.

    /// Stored with the display preferences of this installation; nil is Don't expire.
    private(set) var expiryDefault: Int? = nil
    /// `.some` once the user picked a value for the next send; nil follows the default.
    private var expiryOverride: Int?? = nil

    var expiryChoice: Int? {
        if let picked = expiryOverride { return picked }
        return expiryDefault
    }

    func chooseExpiry(_ seconds: Int?) {
        guard !localLock.locked, !isSending, !timeline.protected, MessageExpiry.valid(seconds) else { return }
        expiryOverride = .some(seconds)
    }

    func setExpiryDefault(_ seconds: Int?) {
        guard !localLock.locked, MessageExpiry.valid(seconds) else { return }
        defaults.set(seconds ?? 0, forKey: LocalPreferences.expiryDefaultKey)
        expiryDefault = seconds
    }

    private func resetExpiry() { expiryOverride = nil }

    // ---- Auto-cleanup ----------------------------------------------------------------------------
    // The open timeline's server-wide retention. The catalog owns the value; the dialog reads it again,
    // previews what turning it on or shortening it deletes, and writes once against the value it showed.
    // Every reply is gated by the session generation, the dialog and its timeline. A conflict or an
    // unconfirmed write is reported, never retried.

    private(set) var autoCleanup: AutoCleanupReview?
    private var autoCleanupJob: Task<Void, Never>?

    /// The open timeline's auto-cleanup age as the catalog lists it; nil when off or not listed.
    var retentionSeconds: Int? { timelines.first { $0.id == timeline.id }?.retentionSeconds }

    /// Default, named and the managed timeline alike, once the catalog lists the open one.
    var canConfigureAutoCleanup: Bool { timelines.contains { $0.id == timeline.id } }

    func openAutoCleanup() {
        guard isActive, !localLock.locked, currentDevice != nil, phase == .connected, autoCleanup == nil,
              canConfigureAutoCleanup else { return }
        autoCleanup = AutoCleanupReview(timelineID: timeline.id, name: timeline.name)
        readAutoCleanup(note: nil)
    }

    func reloadAutoCleanup() {
        guard let review = autoCleanup, review.working == nil, review.affected == nil else { return }
        readAutoCleanup(note: nil)
    }

    func chooseAutoCleanup(_ seconds: Int?) {
        guard let review = autoCleanup, review.loaded, review.working == nil, review.affected == nil,
              MessageExpiry.valid(seconds) else { return }
        autoCleanup?.choice = seconds; autoCleanup?.error = nil
    }

    /// Unchanged closes; turning on or shortening previews first; lengthening or Off writes directly.
    func saveAutoCleanup() {
        guard let review = autoCleanup, review.loaded, review.working == nil, review.affected == nil,
              isActive, !localLock.locked, autoCleanupLive(generation, review.id) else { return }
        guard review.choice != review.current else { closeAutoCleanup(); return }
        if AutoCleanupReview.needsPreview(review.choice, current: review.current), let seconds = review.choice {
            previewAutoCleanup(seconds)
        } else {
            writeAutoCleanup()
        }
    }

    /// The confirmation step's destructive button.
    func confirmAutoCleanup() {
        guard let review = autoCleanup, review.affected != nil, review.working == nil, isActive, !localLock.locked,
              autoCleanupLive(generation, review.id) else { return }
        writeAutoCleanup()
    }

    /// Cancel on the confirmation step returns to the choices. Nothing was sent.
    func reviewAutoCleanupChoices() {
        guard let review = autoCleanup, review.affected != nil, review.working == nil else { return }
        autoCleanup?.affected = nil; autoCleanup?.error = nil
    }

    /// Cancel changes nothing. A write already sent must report its outcome first.
    func closeAutoCleanup() {
        guard autoCleanup?.working != .saving else { return }
        resetAutoCleanup()
    }

    private func resetAutoCleanup() {
        autoCleanupJob?.cancel(); autoCleanupJob = nil
        autoCleanup = nil
    }

    private func autoCleanupLive(_ session: UUID, _ review: UUID) -> Bool {
        session == generation && autoCleanup?.id == review && autoCleanup?.timelineID == timeline.id
    }

    /// Keep the header and menu in step with the value the server just reported.
    private func noteRetention(_ seconds: Int?, for id: String) {
        guard let i = timelines.firstIndex(where: { $0.id == id }), timelines[i].retentionSeconds != seconds else { return }
        timelines[i].retentionSeconds = seconds
    }

    /// The value the dialog shows and later writes against. `note` explains why it is read again.
    private func readAutoCleanup(note: String?) {
        guard let review = autoCleanup else { return }
        let current = generation, reviewID = review.id, id = review.timelineID
        autoCleanup?.working = .reading; autoCleanup?.loaded = false; autoCleanup?.affected = nil; autoCleanup?.error = note
        autoCleanupJob = Task {
            do {
                let read = try await foreground { try await $0.retention(endpoint: $1, token: $2, id: id, seconds: nil) }
                guard autoCleanupLive(current, reviewID) else { return }
                noteRetention(read.current, for: id)
                autoCleanup?.current = read.current; autoCleanup?.choice = read.current
                autoCleanup?.loaded = true; autoCleanup?.working = nil
            } catch {
                guard autoCleanupLive(current, reviewID) else { return }
                autoCleanup?.working = nil
                let api = error as? FerryAPIError
                // A removed timeline names itself; an older server answers a plain 404.
                let problem = api?.status == 404 && api?.code != "timeline_not_found"
                    ? AutoCleanupReview.unavailable : "Could not read auto-cleanup: \(Self.readable(error))"
                autoCleanup?.error = [note, problem].compactMap { $0 }.joined(separator: " ")
                if api?.code == "timeline_not_found" { loadTimelines() }
            }
        }
    }

    private func previewAutoCleanup(_ seconds: Int) {
        guard let review = autoCleanup else { return }
        let current = generation, reviewID = review.id, id = review.timelineID, shown = review.current
        autoCleanup?.working = .previewing; autoCleanup?.error = nil
        autoCleanupJob = Task {
            do {
                let preview = try await foreground { try await $0.retention(endpoint: $1, token: $2, id: id, seconds: seconds) }
                guard autoCleanupLive(current, reviewID) else { return }
                autoCleanup?.working = nil
                noteRetention(preview.current, for: id)
                guard preview.current == shown, let affected = preview.affected else {
                    // Changed elsewhere since the dialog opened: show the new value, confirm nothing.
                    autoCleanup?.current = preview.current; autoCleanup?.choice = preview.current
                    autoCleanup?.error = AutoCleanupReview.changed
                    return
                }
                autoCleanup?.affected = affected
            } catch {
                guard autoCleanupLive(current, reviewID) else { return }
                autoCleanup?.working = nil
                autoCleanup?.error = "Could not check this timeline: \(Self.readable(error))"
                if (error as? FerryAPIError)?.code == "timeline_not_found" { loadTimelines() }
            }
        }
    }

    /// One PUT bound to the value shown. A failure may follow a committed write: it is reported, never retried.
    private func writeAutoCleanup() {
        guard let review = autoCleanup, review.loaded else { return }
        let current = generation, reviewID = review.id, id = review.timelineID
        let seconds = review.choice, expected = review.current
        autoCleanup?.working = .saving; autoCleanup?.error = nil
        autoCleanupJob = Task {
            do {
                let saved = try await foreground {
                    try await $0.setRetention(endpoint: $1, token: $2, id: id, seconds: seconds, expected: expected)
                }
                guard autoCleanupLive(current, reviewID) else { return }
                noteRetention(saved, for: id)
                autoCleanupJob = nil; autoCleanup = nil
                // A catalog read that started before this write may still carry the old value: replace it.
                catalogTicket = nil
                loadTimelines()
            } catch {
                guard autoCleanupLive(current, reviewID) else { return }
                autoCleanup?.working = nil
                let api = error as? FerryAPIError
                if api?.status == 409 && api?.code == "timeline_changed" {
                    readAutoCleanup(note: AutoCleanupReview.changed)
                    return
                }
                autoCleanup?.affected = nil
                autoCleanup?.error = "Not confirmed: \(Self.readable(error)) Review the current setting before trying again."
                if api?.code == "timeline_not_found" { loadTimelines() }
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

    // ---- Manage timelines ------------------------------------------------------------------------
    // Add, Rename and Remove, as on Android and the Web. Catalog writes are server-wide; Rename and
    // Remove act only on the open, listed, ordinary timeline. A sent write reports its own outcome and
    // is never replayed; a failed removal needs a fresh review.

    static let removeBusy = "Wait for the current change or transfer to finish, then try again."
    static let removeUnsent = "Send or discard your draft, edits and queued files before permanently removing this timeline."
    static let notEditable = "This timeline is no longer listed as one you can change. Close and check the timeline menu."

    private(set) var timelineEditor: TimelineEditor?
    /// A timeline just created. The chat opens it through the switch flow once the editor has closed.
    private var addedTimeline: TimelineInfo?
    private var editorJob: Task<Void, Never>?

    /// Default and the managed timeline can never be renamed or removed.
    var canEditTimeline: Bool {
        !timeline.isDefault && !timeline.protected && timelines.contains { $0.id == timeline.id && !$0.protected }
    }

    /// `preparing` covers view-owned queue preparation, which a removal must wait for.
    func openTimelineEditor(_ mode: TimelineEdit, preparing: Bool = false) {
        guard isActive, !localLock.locked, currentDevice != nil, !timelines.isEmpty, timelineEditor == nil,
              mode == .add || canEditTimeline else { return }
        var editor = TimelineEditor(mode: mode, target: mode == .add ? nil : timeline)
        if mode == .remove && (timelineBusy || preparing || hasUnsentWork) {
            editor.error = timelineBusy || preparing ? Self.removeBusy : Self.removeUnsent
            timelineEditor = editor
            return
        }
        editor.reviewing = mode == .remove
        timelineEditor = editor
        guard mode == .remove else { return }
        let current = generation, id = timeline.id, editorID = editor.id
        editorJob = Task {
            do {
                let detail = try await foreground { try await $0.timelineDetail(endpoint: $1, token: $2, id: id) }
                guard current == generation, timelineEditor?.id == editorID else { return }
                timelineEditor?.reviewing = false
                if detail.info.isDefault || detail.info.protected { timelineEditor?.error = "This timeline cannot be removed."; return }
                timelineEditor?.detail = detail
            } catch {
                guard current == generation, timelineEditor?.id == editorID else { return }
                timelineEditor?.reviewing = false
                timelineEditor?.error = "Could not review this timeline: \(Self.readable(error))"
            }
        }
    }

    /// A review still loading may be abandoned; a write already sent must report its outcome.
    func closeTimelineEditor() {
        guard let editor = timelineEditor, !editor.busy else { return }
        editorJob?.cancel(); editorJob = nil
        timelineEditor = nil
    }

    /// Add keeps the catalog reply for the switch flow; Rename keeps the ID, history and draft and never navigates.
    func saveTimelineName(_ input: String) {
        guard let editor = timelineEditor, editor.mode != .remove, !editor.busy, isActive, !localLock.locked,
              currentDevice != nil else { return }
        if let problem = TimelineJSON.nameProblem(input) { timelineEditor?.error = problem; return }
        let name = TimelineJSON.trimmedName(input), rename = editor.mode == .rename
        // The last name this device observed for the open timeline; the server compares it exactly.
        let id = timeline.id, expected = timeline.name
        if rename {
            guard canEditTimeline, editor.target?.id == id else { timelineEditor?.error = Self.notEditable; return }
            guard name != expected else { return }
        }
        let current = generation
        timelineEditor?.busy = true; timelineEditor?.error = nil
        timelineEditor?.message = rename ? "Renaming timeline…" : "Adding timeline…"
        editorJob = Task {
            do {
                let room: TimelineInfo = try await foreground { client, endpoint, token in
                    if rename {
                        return try await client.renameTimeline(endpoint: endpoint, token: token, id: id, name: name, expectedName: expected)
                    }
                    return try await client.createTimeline(endpoint: endpoint, token: token, name: name)
                }
                guard current == generation, timelineEditor?.id == editor.id else { return }
                if rename {
                    guard room.id == id else { throw TransferIssue("Invalid timeline response.") }
                    // A rename never changes auto-cleanup; keep the catalog's value whatever the reply carries.
                    timelines = timelines.map {
                        $0.id == room.id ? TimelineInfo(id: room.id, name: room.name, protected: room.protected,
                                                        retentionSeconds: $0.retentionSeconds) : $0
                    }
                    if timeline.id == room.id { timeline = TimelineInfo(id: room.id, name: room.name, protected: timeline.protected) }
                    timelineEditor = nil
                    timelineError = nil; timelineNotice = "Renamed timeline to “\(room.name)”."
                } else {
                    guard !timelines.contains(where: { $0.id == room.id }) else { throw TransferIssue("Invalid timeline response.") }
                    timelines.append(room)
                    addedTimeline = room
                    timelineEditor = nil
                }
            } catch {
                guard current == generation, timelineEditor?.id == editor.id else { return }
                timelineEditor?.busy = false; timelineEditor?.message = nil
                timelineEditor?.error = "Could not confirm the \(rename ? "rename" : "new timeline"): \(Self.readable(error))"
                if (error as? FerryAPIError)?.status == 409 { loadTimelines() }
            }
        }
    }

    /// Hands the created timeline to the chat once, after the editor has closed.
    func takeAddedTimeline() -> TimelineInfo? {
        defer { addedTimeline = nil }
        return addedTimeline
    }

    /// `phrase` must be the exact, untranslated `Delete timeline`, bound to the reviewed revision.
    func confirmRemoveTimeline(_ phrase: String, preparing: Bool = false) {
        guard let editor = timelineEditor, editor.mode == .remove, let detail = editor.detail, !editor.busy,
              phrase == TimelineJSON.removePhrase, isActive, !localLock.locked else { return }
        guard detail.id == timeline.id, canEditTimeline else { timelineEditor?.error = Self.notEditable; return }
        if timelineBusy || preparing || hasUnsentWork {
            timelineEditor?.error = timelineBusy || preparing ? Self.removeBusy : Self.removeUnsent
            return
        }
        let current = generation
        timelineEditor?.busy = true; timelineEditor?.error = nil; timelineEditor?.message = "Removing timeline…"
        editorJob = Task {
            do {
                _ = try await foreground { try await $0.removeTimeline(endpoint: $1, token: $2, id: detail.id, revision: detail.revision) }
                guard current == generation, timelineEditor?.id == editor.id else { return }
                timelines.removeAll { $0.id == detail.id }
                timelineEditor = nil
                openTimeline(timelines.first(where: \.isDefault) ?? .defaultTimeline)
                timelineNotice = "Removed “\(detail.name)”."
            } catch {
                guard current == generation, timelineEditor?.id == editor.id else { return }
                timelineEditor?.busy = false; timelineEditor?.detail = nil; timelineEditor?.message = nil
                timelineEditor?.error = "Not confirmed: \(Self.readable(error)) Close and review the latest timeline before trying again."
            }
        }
    }

    /// Leaving the foreground drops a revoke awaiting consent; backgrounding also drops a removal review
    /// whose DELETE was not sent. A name draft may wait for the user's return.
    private func leaveManagement(background: Bool) {
        devices?.confirm = nil
        guard background, timelineEditor?.mode == .remove, timelineEditor?.busy != true else { return }
        editorJob?.cancel(); editorJob = nil
        timelineEditor = nil
    }

    /// A lock or a new session: nothing from Manage timelines or Devices survives.
    private func resetManagement() {
        editorJob?.cancel(); editorJob = nil
        timelineEditor = nil; addedTimeline = nil
        closeDevices()
        tags.dropPanel()
    }

    // ---- Devices ---------------------------------------------------------------------------------
    // The Web Devices page. Joined identities are server-wide, so requests ignore the timeline scope.
    // One list or revoke runs at a time; the ticket and session gate drop a reply that outlived it.

    private(set) var devices: DevicesPanel?
    private var devicesTicket: UUID?
    private var devicesJob: Task<Void, Never>?

    func openDevices() {
        guard isActive, !localLock.locked, currentDevice != nil, let endpoint, devices == nil else { return }
        devices = DevicesPanel(address: endpoint.origin)
        refreshDevices()
    }

    func closeDevices() {
        devicesJob?.cancel(); devicesJob = nil; devicesTicket = nil
        devices = nil
    }

    /// On open and on every return to the screen.
    /// `quiet` is the periodic read while the screen is shown: it keeps the list, its buttons and a revoke's error as
    /// they are, and reports its own failure separately until the next list arrives.
    func refreshDevices(quiet: Bool = false) {
        guard let panel = devices, !panel.busy, isActive, !localLock.locked, currentDevice != nil else { return }
        if !quiet { devices?.loading = true; devices?.error = nil }
        runDevices(failure: { "Could not load devices: \(Self.readable($0))" }) { [self] live in
            let list: [ConnectedDevice]
            do { list = try await foreground { try await $0.devices(endpoint: $1, token: $2) } }
            catch let error where quiet && !(error is CancellationError) && error as? FerryClient.ClientError != .unauthorized {
                if live() { devices?.refreshError = "Could not refresh devices: \(Self.readable(error))" }
                return
            }
            guard live() else { return }
            devices?.rows = list; devices?.listedAt = Date(); devices?.refreshError = nil
            if let pending = devices?.confirm, !list.contains(where: { $0.id == pending.id }) { devices?.confirm = nil }
        }
    }

    /// Ask first. The current device is never offered.
    func requestRevoke(_ device: ConnectedDevice) {
        guard let panel = devices, !panel.busy, isActive, !localLock.locked,
              DeviceJSON.revocable(device, current: currentDevice?.id), panel.rows?.contains(where: { $0.id == device.id }) == true else { return }
        devices?.confirm = device; devices?.error = nil
    }

    func cancelRevoke() { devices?.confirm = nil }

    /// One DELETE, then the server's list again. A dropped reply may follow a committed revoke,
    /// so a failure is reported and never retried.
    func confirmRevoke() {
        guard let panel = devices, let target = panel.confirm, !panel.busy, isActive, !localLock.locked else { return }
        devices?.confirm = nil
        guard DeviceJSON.revocable(target, current: currentDevice?.id) else { return }
        devices?.revoking = target.id; devices?.error = nil
        runDevices(failure: { error in
            (error as? FerryAPIError)?.code == "cannot_revoke_device"
                ? "Ferry can’t revoke “\(target.name)”: it is this device or the last joined device."
                : "Revoke of “\(target.name)” not confirmed: \(Self.readable(error)) Refresh the list to check."
        }) { [self] live in
            var note: String?
            do { try await foreground { try await $0.revokeDevice(endpoint: $1, token: $2, id: target.id) } }
            catch let error as FerryAPIError where error.status == 404 { note = "“\(target.name)” is no longer connected." }
            guard live() else { return }
            // 204 and 404 both mean it is no longer joined. Show that at once, then read the list again.
            devices?.rows?.removeAll { $0.id == target.id }
            devices?.revoking = nil; devices?.error = note; devices?.loading = true
            do {
                let list = try await foreground { try await $0.devices(endpoint: $1, token: $2) }
                guard live() else { return }
                devices?.rows = list; devices?.listedAt = Date(); devices?.refreshError = nil
            } catch {
                guard live() else { return }
                devices?.error = [note, "Revoked “\(target.name)”. Could not load devices: \(Self.readable(error))"]
                    .compactMap { $0 }.joined(separator: " ")
            }
        }
    }

    /// Never leaves the screen busy: a reply for a closed screen or an ended session is dropped, and a
    /// request outlived by a new generation says so.
    private func runDevices(failure: @escaping @MainActor (Error) -> String,
                            work: @escaping @MainActor (_ live: @escaping @MainActor () -> Bool) async throws -> Void) {
        devicesJob?.cancel()
        let ticket = UUID(), current = generation
        devicesTicket = ticket
        devicesJob = Task {
            let live: @MainActor () -> Bool = { [self] in devicesTicket == ticket && current == generation && devices != nil }
            var problem: String?
            do { try await work(live) } catch { if live() { problem = failure(error) } }
            guard devicesTicket == ticket else { return }
            devicesJob = nil; devicesTicket = nil
            devices?.loading = false; devices?.revoking = nil
            if current != generation { devices?.error = "Device list interrupted. Refresh to check." }
            else if let problem { devices?.error = problem }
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

    // ---- Agent turns -------------------------------------------------------------------------------
    // The managed timeline takes deliberate turns through the interaction API, never ordinary content.
    // Readiness comes only from the binding read here. Only an explicit Send, reply choice or receipt
    // check makes a request; an outcome that was not confirmed is reconciled by receipt, never resent.

    private(set) var agent = AgentPanel()
    private var agentTask: Task<Void, Never>?
    private var agentTicket: UUID?
    private var agentStatusTask: Task<Void, Never>?
    private var agentStatusTicket: UUID?
    private var nextAgentRead: ContinuousClock.Instant?
    private var receiptTask: Task<Void, Never>?
    private var receiptTicket: UUID?
    private var progressTask: Task<Void, Never>?
    private var progressTicket: UUID?
    /// 403 or 404 stops watching until the managed timeline is left.
    private var progressHalted = false

    private static func newRequestID() -> String {
        (0..<16).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
    }

    /// A Ferry-coded 4xx other than 408 proves the server refused the request. Nothing else does.
    private static func definiteRefusal(_ error: Error) -> FerryAPIError? {
        guard let api = error as? FerryAPIError, !api.code.isEmpty, (400..<500).contains(api.status), api.status != 408 else { return nil }
        return api
    }

    /// Read the binding while the managed timeline is open: at most every 5 s from the poll, or on request.
    private func refreshAgentIfDue(force: Bool = false) {
        syncAgentProgress()
        guard isActive, !localLock.locked, timeline.protected, currentDevice != nil, agentStatusTicket == nil else { return }
        let now = ContinuousClock.now
        if !force, let nextAgentRead, now < nextAgentRead { return }
        nextAgentRead = now.advanced(by: .seconds(5))
        let ticket = UUID(), current = generation, id = timeline.id
        agentStatusTicket = ticket
        agentStatusTask = Task {
            defer { if agentStatusTicket == ticket { agentStatusTicket = nil; agentStatusTask = nil } }
            do {
                let status = try await foreground { try await $0.localAI(endpoint: $1, token: $2, enabled: nil, revision: nil) }
                guard agentStatusTicket == ticket, current == generation, timeline.id == id else { return }
                // Unchanged polls must not invalidate every view that reads the binding.
                if agent.status != status { agent.status = status }
                let problem: String? = status.timelineID == id ? nil : "This timeline is no longer connected to an AI connector."
                if agent.statusError != problem { agent.statusError = problem }
                for row in messages { noteMenu(row) }
            } catch {
                guard agentStatusTicket == ticket, current == generation, timeline.id == id, !Self.cancelled(error) else { return }
                agent.status = nil
                agent.statusError = (error as? FerryAPIError)?.status == 404
                    ? "AI compatibility is not available on this server." : "Status not confirmed. Refresh to check."
            }
        }
    }

    func refreshAgent() { refreshAgentIfDue(force: true) }

    /// Remember the binding revision a reply menu was first shown under; a new version shows it afresh.
    private func noteMenu(_ row: MessagePayload) {
        guard row.agent, row.replyMarkup != nil, let revision = agentStatus?.revision,
              agent.menus[row.id]?.version != row.editSequence else { return }
        agent.menus[row.id] = ShownMenu(version: row.editSequence, revision: revision)
        agent.used.remove(row.id)
    }

    /// Fills the draft only. Send decides what it is.
    func chooseCommand(_ command: AICommand) {
        guard agentReady, agent.pending == nil, AgentCommands.matches(agentStatus, draft: draft).contains(command) else { return }
        draft = command.command
    }

    /// One-shot reply choice. All siblings refer to this choice, so the whole menu is fenced at once.
    @discardableResult func chooseReply(_ message: MessagePayload, _ choice: ReplyChoice) -> Task<Void, Never>? {
        guard isActive, !localLock.locked, records[message.id] == message, timelineIDs.contains(message.id), agentChoiceReady,
              !agent.used.contains(message.id), menuLive(message),
              message.replyMarkup?.contains(where: { $0.contains(choice) }) == true else { return nil }
        agent.used.insert(message.id)
        return submitAgent(.action, text: nil, callback: choice.callbackData, draft: nil, revision: draftRevision, menu: message.id)
    }

    private func sendAgent() -> Task<Void, Never>? {
        guard let status = agentStatus, agentReady, agent.pending == nil else { return nil }
        guard files.isEmpty && agent.media == nil else { return sendAgentMedia(status) }
        let text = draft
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        if text.utf8.count > 65536 { agent.feedback = "Text exceeds 64 KiB. Shorten the message."; return nil }
        // A reply is always a prompt: the quoted original goes to the connector as reference text.
        if let reply = replyDraft {
            guard replyProblem == nil else { return nil }
            return submitAgent(.prompt, text: text, callback: nil, draft: text, revision: draftRevision, menu: nil, reply: reply.id,
                               replyGroup: reply.group > 0)
        }
        return submitAgent(AgentCommands.isCommand(status, text) ? .command : .prompt, text: text, callback: nil,
                           draft: text, revision: draftRevision, menu: nil)
    }

    private func submitAgent(_ kind: AIKind, text: String?, callback: String?, files ids: [String] = [],
                             draft: String?, revision: UInt64, menu: String?, media: Bool = false, reply: String? = nil,
                             replyGroup: Bool = false) -> Task<Void, Never>? {
        let id = Self.newRequestID()
        let body: Data
        do {
            guard let status = agentStatus else { throw TransferIssue("The connector binding is not confirmed.") }
            body = try IntegrationJSON.interactionBody(id: id, revision: status.revision, kind: kind, text: text, callback: callback,
                                                       files: ids, replyTo: reply, replyGroup: replyGroup)
        } catch {
            // Nothing left the device.
            if let menu { agent.used.remove(menu) }
            agent.feedback = "Not submitted: \(Self.readable(error))"
            return nil
        }
        let submission = AgentSubmission(id: id, draft: draft, draftRevision: revision, menu: menu, media: media, reply: reply)
        agent.pending = submission
        agent.feedback = "Submitting…"
        return startAgentExchange(submission, body: body)
    }

    private func startAgentExchange(_ submission: AgentSubmission, body: Data?) -> Task<Void, Never> {
        let ticket = UUID()
        agentTicket = ticket
        let task = Task { await agentExchange(submission, body: body, ticket: ticket) }
        agentTask = task
        return task
    }

    /// POST a new turn, or (with no body) reconcile an uncertain one by its receipt. Never resend.
    private func agentExchange(_ p: AgentSubmission, body: Data?, ticket: UUID) async {
        let current = generation, id = timeline.id, requestID = p.id
        func live() -> Bool { current == generation && agentTicket == ticket && agent.pending?.id == requestID && timeline.id == id }
        do {
            let receipt: AIReceipt = try await foreground { client, endpoint, token in
                if let body {
                    return try await client.submitInteraction(endpoint: endpoint, token: token, timeline: id, body: body, id: requestID)
                }
                return try await client.interactionReceipt(endpoint: endpoint, token: token, timeline: id, id: requestID)
            }
            guard live() else { return }
            // From here the receipt, not an admission banner, reports the outcome.
            if p.draft != nil && p.draftRevision == draftRevision { draft = "" }
            if let reply = p.reply, replyDraft?.id == reply { replyDraft = nil }
            let number = (agent.receipts.first?.number ?? 0) + 1
            if p.media { agent.media = nil }
            agent.pending = nil; agent.feedback = nil
            agent.receipts = Array(([AgentReceiptView(id: receipt.id, number: number, state: receipt.state)] + agent.receipts).prefix(4))
            agent.selected = receipt.id
            watchReceipt()
            agentTurnAdmitted(receipt.id, timeline: id, submitted: body != nil) // Notifications follow it.
        } catch {
            guard live() else { return }
            // Only a server-owned rejection is definite. A timeout, proxy error, interruption or malformed
            // receipt is not proof that no turn ran.
            if body != nil, let api = Self.definiteRefusal(error) {
                // A busy or offline refusal did not consume the choice.
                if api.status == 429 || api.code == "ai_offline" || api.code == "ai_session_busy", let menu = p.menu { agent.used.remove(menu) }
                agent.pending = nil
                agent.feedback = "Not submitted: \(Self.readable(error))"
                refreshAgentIfDue(force: true)
            } else {
                var unknown = p
                unknown.busy = false; unknown.unknown = true
                agent.pending = unknown
                agent.feedback = "Outcome unknown: \(Self.readable(error)) Check the receipt before starting another turn."
            }
        }
    }

    /// Read the receipt of an uncertain turn by its own ID. It never posts again.
    @discardableResult func checkAgentOutcome() -> Task<Void, Never>? {
        guard isActive, !localLock.locked, timeline.protected, var p = agent.pending, p.unknown, !p.busy, !p.id.isEmpty else { return nil }
        p.busy = true
        agent.pending = p
        agent.feedback = "Checking receipt…"
        return startAgentExchange(p, body: nil)
    }

    /// Leave an uncertain turn or a file draft without resending anything. The UI confirms first.
    func abandonAgentTurn() {
        let p = agent.pending
        guard p?.busy != true, p?.unknown == true || agent.media != nil else { return }
        var sent: UInt64?
        if let p, p.draft != nil { sent = p.draftRevision } else if let media = agent.media { sent = media.captionRevision }
        if sent == draftRevision { draft = "" }
        let media = agent.media != nil
        if media { for file in files { removeFile(file.id) } }
        agent.pending = nil; agent.media = nil
        agent.feedback = media ? "File draft discarded. Nothing was resent." : "Previous outcome unknown. Nothing was resent."
    }

    /// A media v1 file turn: share every queued original through the scoped upload, then submit one prompt
    /// naming the acknowledged IDs in order, with the caption (which may be empty).
    private func sendAgentMedia(_ status: LocalAIStatus) -> Task<Void, Never>? {
        guard status.mediaVersion == 1 else { agent.feedback = Self.noFileTurns; return nil }
        let existing = agent.media
        guard existing?.uploadUnknown != true else { return nil }
        if let existing, existing.revision != status.revision {
            agent.feedback = "The connector binding changed. This file draft cannot be submitted."
            return nil
        }
        let queue = files
        let total = (existing?.ids.count ?? 0) + queue.count
        let bytes = queue.reduce(existing?.bytes ?? 0) { $0 + $1.size }
        guard (1...16).contains(total), queue.allSatisfy({ $0.size <= 50 << 20 }), bytes <= 64 << 20 else {
            agent.feedback = "Choose 1–16 files, up to 50 MiB each and 64 MiB together. Nothing was submitted."
            return nil
        }
        let caption = draft
        if !caption.isEmpty && caption.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            agent.feedback = "Enter a caption or leave it empty."
            return nil
        }
        if caption.utf8.count > 65536 { agent.feedback = "Caption exceeds 64 KiB. Shorten it before sending."; return nil }
        let revision = draftRevision
        var media = existing ?? AgentMedia(total: total, batch: total > 1 ? Self.newRequestID() : nil, revision: status.revision,
                                           captionRevision: revision)
        media.total = total; media.captionRevision = revision
        let started = media
        agent.media = started
        agent.pending = AgentSubmission(id: "", draft: caption, draftRevision: revision, media: true)
        isSending = true; sendError = nil
        let ticket = UUID()
        agentTicket = ticket
        let task = Task { await uploadAgentMedia(queue, media: started, caption: caption, revision: revision, ticket: ticket) }
        agentTask = task
        return task
    }

    private func uploadAgentMedia(_ queue: [SelectedFile], media: AgentMedia, caption: String, revision: UInt64, ticket: UUID) async {
        let current = generation, id = timeline.id
        func live() -> Bool { current == generation && agentTicket == ticket && timeline.id == id }
        var ids = media.ids, bytes = media.bytes
        for entry in queue {
            guard live() else { return }
            agent.feedback = "Uploading \(ids.count + 1) of \(media.total): \(entry.name)…"
            agent.media?.inFlight = entry.name
            var tagged = entry
            tagged.batchID = media.batch
            let upload = tagged
            do {
                let message = try await foreground { try await $0.sendFile(endpoint: $1, token: $2, file: upload) }
                guard live() else { return }
                guard message.kind == .file, !ids.contains(message.id) else { throw TransferIssue("Inconsistent upload receipt.") }
                append(message)
                ids.append(message.id); bytes += entry.size // Kept even if the view changes while awaiting this ACK.
                agent.media?.ids = ids; agent.media?.bytes = bytes; agent.media?.inFlight = nil
                removeFile(entry.id)
            } catch {
                guard live() else { return }
                isSending = false
                agent.pending = nil
                // Only a server refusal proves the original was not stored.
                failAgentUpload(Self.readable(error), unknown: Self.definiteRefusal(error) == nil ? agent.media?.inFlight : nil)
                return
            }
        }
        guard live() else { return }
        isSending = false
        // The set belongs to the binding it was started under. The caption is the one sent; a later edit stays in the draft.
        guard agentStatus?.revision == media.revision, agentReady else {
            agent.pending = nil
            agent.feedback = "\(ids.count) of \(media.total) uploads confirmed. No turn submitted. Send interrupted. Review the draft before sending."
            return
        }
        agent.pending = nil
        await submitAgent(.prompt, text: caption, callback: nil, files: ids, draft: caption, revision: revision, menu: nil, media: true)?.value
    }

    private func failAgentUpload(_ reason: String, unknown name: String?) {
        if name != nil { agent.media?.uploadUnknown = true }
        agent.media?.inFlight = nil
        let confirmed = "\(agent.media?.ids.count ?? 0) of \(agent.media?.total ?? 0) uploads confirmed. No turn submitted. "
        agent.feedback = confirmed + reason
            + (name.map { " Upload outcome unknown for “\($0)”. Check the timeline; this set cannot be resent." } ?? "")
    }

    /// Follow the newest receipt for a short while; a failed read says nothing about the outcome.
    @discardableResult private func watchReceipt(manual: Bool = false) -> Task<Void, Never>? {
        receiptTask?.cancel(); receiptTask = nil; receiptTicket = nil
        for i in agent.receipts.indices where agent.receipts[i].checking { agent.receipts[i].checking = false }
        guard let start = agent.receipts.first(where: { $0.id == agent.selected }) else { return nil }
        let ticket = UUID()
        receiptTicket = ticket
        let task = Task { await followReceipt(start, manual: manual, ticket: ticket) }
        receiptTask = task
        return task
    }

    private func followReceipt(_ start: AgentReceiptView, manual: Bool, ticket: UUID) async {
        let current = generation, id = timeline.id
        func live() -> Bool { receiptTicket == ticket && current == generation && timeline.id == id && isActive }
        var entry = start, manual = manual
        while true {
            if !manual {
                // Queued or claimed only, every 3 s, up to 12 reads; a tap reads again without spending one.
                guard entry.running, !entry.unavailable, entry.remaining > 0 else { return }
                try? await Task.sleep(for: .seconds(3))
                guard !Task.isCancelled else { return }
                entry.remaining -= 1
            }
            guard live() else { return }
            entry.checking = true
            putReceipt(entry)
            let receiptID = entry.id
            do {
                let receipt: AIReceipt = try await foreground {
                    try await $0.interactionReceipt(endpoint: $1, token: $2, timeline: id, id: receiptID)
                }
                entry.state = receipt.state; entry.unavailable = false
            } catch {
                entry.unavailable = true // Keep the last reported state; the ID stays available for a check.
            }
            guard live() else { return }
            entry.checking = false
            putReceipt(entry)
            manual = false
        }
    }

    private func putReceipt(_ view: AgentReceiptView) {
        if let index = agent.receipts.firstIndex(where: { $0.id == view.id }) { agent.receipts[index] = view }
    }

    @discardableResult func checkReceipt(_ id: String? = nil) -> Task<Void, Never>? {
        guard isActive, !localLock.locked, timeline.protected, agent.pending == nil else { return nil }
        if let id, agent.receipts.contains(where: { $0.id == id }) { agent.selected = id }
        guard agent.receipts.contains(where: { $0.id == agent.selected && !$0.checking }) else { return nil }
        return watchReceipt(manual: true)
    }

    /// Leaving the foreground stops every agent request. A submission whose reply was not read becomes
    /// unknown: it may already have run, so it is reconciled by receipt and never shown as not sent.
    private func interruptAgent() {
        stopAgentProgress()
        agentTicket = nil; agentTask?.cancel(); agentTask = nil
        agentStatusTicket = nil; agentStatusTask?.cancel(); agentStatusTask = nil; nextAgentRead = nil
        receiptTicket = nil; receiptTask?.cancel(); receiptTask = nil
        agent.status = nil // Readiness is read again on return.
        for i in agent.receipts.indices where agent.receipts[i].checking { agent.receipts[i].checking = false }
        guard var p = agent.pending, p.busy else { return }
        if p.id.isEmpty {
            // Still sharing originals: no turn was submitted, but the upload in flight may have been stored.
            isSending = false
            agent.pending = nil
            failAgentUpload(Self.readable(CancellationError()), unknown: agent.media?.inFlight)
        } else {
            p.busy = false; p.unknown = true
            agent.pending = p
            agent.feedback = "Outcome unknown: interrupted. Check the receipt before starting another turn."
        }
    }

    // ---- Live progress -------------------------------------------------------------------------------
    // The same long-poll as the Web: an immediate first read, then epoch+revision cursors; at most about four
    // reads a second; on a failure the Working bubbles go (never a stale "Working…") and reads back off from
    // 2 s to 30 s. 401 ends the session; 403/404 stop until the timeline is left.

    private func syncAgentProgress() {
        guard isActive, !localLock.locked, timeline.protected, currentDevice != nil, TimelineJSON.hex(timeline.id),
              progressTicket == nil, !progressHalted else { return }
        let ticket = UUID(), current = generation, id = timeline.id
        progressTicket = ticket
        progressTask = Task { await watchAgentProgress(ticket: ticket, generation: current, timeline: id) }
    }

    private func stopAgentProgress() {
        progressTicket = nil; progressTask?.cancel(); progressTask = nil
        if !agent.progress.isEmpty { agent.progress = [] }
    }

    private func watchAgentProgress(ticket: UUID, generation current: UUID, timeline id: String) async {
        func live() -> Bool { progressTicket == ticket && current == generation && timeline.id == id && !Task.isCancelled }
        var epoch: String?, after: Int64?, delay: Duration = .zero
        while live() {
            let started = ContinuousClock.now
            do {
                let cursorEpoch = epoch, cursorAfter = after
                let view = try await foreground {
                    try await $0.agentProgress(endpoint: $1, token: $2, timeline: id, epoch: cursorEpoch, after: cursorAfter)
                }
                guard live() else { return }
                epoch = view.epoch; after = view.revision
                applyAgentProgress(view)
                delay = .zero
                try await Task.sleep(until: started.advanced(by: .milliseconds(250)), clock: .continuous)
            } catch {
                guard live() else { return }
                if error as? FerryClient.ClientError == .unauthorized { stopAgentProgress(); handle(error, generation: current); return }
                if let api = error as? FerryAPIError, api.status == 403 || api.status == 404 { progressHalted = true; stopAgentProgress(); return }
                if !agent.progress.isEmpty { agent.progress = [] }
                epoch = nil; after = nil
                delay = delay == .zero ? .seconds(2) : min(delay * 2, .seconds(30))
                try? await Task.sleep(for: delay)
            }
        }
    }

    /// Working turns replace the live bubbles; a completed turn leaves its activity under its reply.
    func applyAgentProgress(_ view: AgentProgressView) {
        let working = view.turns.filter(\.working)
        if agent.progress != working { agent.progress = working }
        var arrived = false
        for turn in view.turns where !turn.working {
            guard let reply = turn.messageID, agent.activity[reply] == nil, let summary = AgentActivity.summary(turn.blocks) else { continue }
            agent.activity[reply] = summary
            agent.activityOrder.append(reply)
            if records[reply] == nil { arrived = true }
        }
        while agent.activityOrder.count > AgentActivity.keep {
            agent.activity[agent.activityOrder.removeFirst()] = nil
        }
        // Read the reply now rather than on the next poll tick.
        if arrived { let current = generation; Task { await refreshMessages(generation: current) } }
    }

    private func resumeAgent() {
        guard isActive, !localLock.locked, timeline.protected else { return }
        refreshAgentIfDue()
        if agent.pending == nil { watchReceipt() }
    }

    /// A new session or timeline: nothing from the previous managed timeline carries over.
    private func resetAgent() {
        stopAgentProgress(); progressHalted = false
        agentTicket = nil; agentTask?.cancel(); agentTask = nil
        agentStatusTicket = nil; agentStatusTask?.cancel(); agentStatusTask = nil; nextAgentRead = nil
        receiptTicket = nil; receiptTask?.cancel(); receiptTask = nil
        agent = AgentPanel()
    }

    // ---- Notifications -----------------------------------------------------------------------------
    // Local notifications, never a push service. A check reads the forward feed of each enabled timeline the
    // user is not viewing, from a cursor seeded at the newest sequence, so old history never notifies. Only
    // cursors and preferences are stored. Checks only read: nothing is sent, resent or acknowledged.

    /// The system notification center; tests replace it.
    var notifier: any LocalNotifying = SystemNotifications()
    private(set) var notificationAccess = NotifyAccess.unknown
    /// A failed delivery, permission request or background schedule, shown in Settings → Notifications.
    private(set) var notificationIssue: String?
    /// Bumped by an explicit action (turning an option on, an admitted Agent turn); the app scene then asks iOS.
    private(set) var notificationPermissionWanted = 0
    private var notificationChecking = false
    private var notificationTicker: Task<Void, Never>?
    private var agentWaitTicket: UUID?
    private var agentWaitTask: Task<Void, Never>?
    private var agentWaitID = UIBackgroundTaskIdentifier.invalid
    private var notificationRoute: NotifyRoute?
    private var notificationRouteRead = false
    /// The latest turn this device submitted, kept across timeline switches until its receipt settles.
    private var awaitedTurn: NotifyTurn?
    private static let notificationInterval: Duration = .seconds(15)
    private static let notificationPages = 10

    private var notifySettings: NotifySettings { NotifySettings(defaults: defaults) }

    /// The open timeline counts as viewed only while the scene is active and the chat is showing.
    private func notificationViewing(_ id: String) -> Bool {
        isActive && !localLock.locked && !changingServer && (phase == .connected || phase == .offline) && timeline.id == id
    }

    /// A turn of this device that may still produce a reply: one whose submission outcome is unknown in the open
    /// managed timeline, or the latest admitted one until its receipt settles.
    private var pendingAgentTurn: NotifyTurn? {
        guard let session = notificationSession() else { return nil }
        if timeline.protected, let id = agent.pending?.id, !id.isEmpty {
            return NotifyTurn(owner: session.owner, timeline: timeline.id, receipt: id)
        }
        guard let awaitedTurn, awaitedTurn.owner == session.owner else { return nil }
        // The chat already saw this receipt settle.
        if awaitedTurn.timeline == timeline.id, let shown = agent.receipts.first(where: { $0.id == awaitedTurn.receipt }),
           !shown.running, !shown.unavailable { return nil }
        return awaitedTurn
    }

    private var agentTurnPending: Bool { pendingAgentTurn != nil }

    private func notificationSession() -> NotifySession? {
        guard let endpoint, let token, let device = currentDevice else { return nil }
        return NotifySession(endpoint: endpoint, token: token, device: device.id, cold: false)
    }

    /// A check's results apply only while the credential it used is still the session's.
    private func notificationLive(_ session: NotifySession) -> Bool {
        if session.cold { return token == nil || token == session.token }
        return token == session.token && endpoint?.origin == session.endpoint.origin
    }

    /// The scene's phase, from `FerryApp`. Leaving active ends viewing; the background keeps only allowed checks.
    func notificationScene(active: Bool, background: Bool) {
        if !active { rememberNotificationCursor() }
        if background {
            notificationTicker?.cancel(); notificationTicker = nil
            beginAgentWait()
            scheduleNotificationRefresh(signedIn: token != nil)
        } else {
            endAgentWait()
            startNotificationTicker()
            if active { Task { await refreshNotificationAccess() } }
        }
    }

    private func startNotificationTicker() {
        guard notificationTicker == nil else { return }
        notificationTicker = Task { [weak self] in
            while !Task.isCancelled, let model = self {
                await model.checkNotifications()
                try? await Task.sleep(for: AppModel.notificationInterval)
            }
        }
    }

    /// Leaving a timeline: what it showed is not news, so its cursor moves to what the chat had read.
    private func rememberNotificationCursor() {
        guard timelineBefore != nil, let endpoint, let device = currentDevice, notifySettings.tracks(timeline) else { return }
        storeNotificationCursor(NotifyCursor(message: cursor, retraction: retractionCursor), for: timeline.id,
                                owner: NotifyCursors.owner(origin: endpoint.origin, device: device.id))
    }

    private func storeNotificationCursor(_ next: NotifyCursor, for id: String, owner: String) {
        var cursors = NotifyCursors.load(defaults, owner: owner)
        cursors.advance(id, to: next)
        cursors.save(defaults)
    }

    /// One check of every enabled timeline the user is not viewing. Checks never overlap. `cold` lets a
    /// background launch use the saved Keychain credential when no session is in memory.
    @discardableResult func checkNotifications(cold: Bool = false) async -> NotifyPassResult {
        guard !notificationChecking else { return .skipped }
        notificationChecking = true
        defer { notificationChecking = false }
        let settings = notifySettings
        guard settings.anyEnabled else { NotifyCursors.clear(defaults); return .skipped }
        var found = notificationSession()
        if found == nil && cold {
            do {
                found = try await coldNotificationSession()
                if found == nil { return .signedOut }
            } catch { return .skipped }
        }
        guard let session = found else { return .skipped }
        let access = await notifier.authorization()
        if notificationAccess != access { notificationAccess = access }
        // Nothing can be shown: start again from fresh seeds once it can, never from a stale backlog.
        guard access == .allowed else { NotifyCursors.clear(defaults); return .skipped }
        guard !Task.isCancelled, notificationLive(session) else { return .skipped }
        let catalog: [TimelineInfo]
        do {
            catalog = try await client.timelines(endpoint: session.endpoint, token: session.token)
        } catch let error as FerryAPIError where error.status == 404 {
            catalog = [.defaultTimeline] // A server without named timelines.
        } catch {
            return notificationFailed(error, session: session) ? .signedOut : .skipped
        }
        guard !Task.isCancelled, notificationLive(session) else { return .skipped }
        let tracked = catalog.filter { settings.tracks($0) }
        var cursors = NotifyCursors.load(defaults, owner: session.owner)
        cursors.keep(Set(tracked.map(\.id)))
        cursors.save(defaults)
        for info in tracked where !notificationViewing(info.id) {
            guard !Task.isCancelled, notificationLive(session) else { return .skipped }
            do { try await checkTimelineNotifications(info, session: session, settings: settings) }
            catch { if notificationFailed(error, session: session) { return .signedOut } }
        }
        return .checked
    }

    private func checkTimelineNotifications(_ info: TimelineInfo, session: NotifySession, settings: NotifySettings) async throws {
        let scoped = try session.endpoint.scoped(info.id)
        guard var next = NotifyCursors.load(defaults, owner: session.owner).timelines[info.id] else {
            // The first check starts at the newest sequence, so nothing already in the history notifies.
            let snapshot = try await client.history(endpoint: scoped, token: session.token, source: .timeline, before: 0)
            guard notificationLive(session) else { throw CancellationError() }
            storeNotificationCursor(NotifyCursor(message: snapshot.next_cursor, retraction: snapshot.next_retraction_cursor),
                                    for: info.id, owner: session.owner)
            return
        }
        // Only new rows: no edit, favorite or tag streams. Recalled rows are not live.
        var newest: [NotifyKind: MessagePayload] = [:]
        for _ in 0..<Self.notificationPages {
            let after = next
            let page = try await client.messages(endpoint: scoped, token: session.token, after: after.message,
                                                 afterRetraction: after.retraction, afterEdit: nil, afterFavorite: nil,
                                                 limit: HistoryResults.limit)
            guard notificationLive(session) else { throw CancellationError() }
            for message in page.messages where message.sequence > after.message {
                if let kind = NotifyRules.kind(of: message, in: info, settings: settings, viewing: false) { newest[kind] = message }
            }
            next = NotifyCursor(message: max(after.message, page.nextCursor), retraction: max(after.retraction, page.nextRetractionCursor))
            guard page.messages.count == HistoryResults.limit, next.message > after.message else { break }
        }
        // The user may have opened this timeline meanwhile; the chat shows these rows itself.
        if !notificationViewing(info.id) {
            for kind in NotifyKind.allCases {
                guard let message = newest[kind] else { continue }
                let text = NotifyRules.text(for: kind, message: message, timeline: info, settings: settings, lockEnabled: localLock.enabled)
                do { try await notifier.post(NotifyNotice(kind: kind, text: text, origin: session.endpoint.origin, timeline: info.id)) }
                catch { notificationIssue = "Could not show a notification: \(error.localizedDescription)" }
            }
        }
        storeNotificationCursor(next, for: info.id, owner: session.owner)
    }

    /// Whether the session ended. An unreachable server or a removed timeline only skips this check.
    private func notificationFailed(_ error: Error, session: NotifySession) -> Bool {
        guard error as? FerryClient.ClientError == .unauthorized else { return false }
        // The same outcome as any other request: a revoked device loses its credential.
        if !session.cold && notificationLive(session) { handle(error, generation: generation) }
        return true
    }

    /// A background launch has no session in memory: use the saved Keychain credential, never a copy.
    /// nil means signed out; a thrown error means it cannot be read now (for example, while the device is locked).
    private func coldNotificationSession() async throws -> NotifySession? {
        if endpoint != nil {
            if token == nil && phase == .setup { return nil } // Disconnected or revoked.
            throw CancellationError() // A session is starting; a later check uses it.
        }
        guard let saved = defaults.string(forKey: Self.serverKey), let base = try? ServerEndpoint(saved),
              let stored = try credentials.token(for: base.origin) else { return nil }
        let device: Device
        do { device = try await client.currentDevice(endpoint: base, token: stored) }
        catch FerryClient.ClientError.unauthorized { return nil }
        guard endpoint == nil || token == stored else { throw CancellationError() }
        return NotifySession(endpoint: base, token: stored, device: device.id, cold: true)
    }

    /// BGAppRefreshTask. SwiftUI cancels this task when iOS expires it; checks only read.
    func backgroundRefresh() async {
        let settings = notifySettings
        let turn = settings.agentReplies ? pendingAgentTurn : nil
        if let turn, let session = notificationSession() { _ = await agentTurnSettled(turn, session: session) }
        var result = NotifyPassResult.skipped
        if settings.newMessages || turn != nil { result = await checkNotifications(cold: true) }
        if result == .signedOut { FerryBackgroundRefresh.cancel() } else { scheduleNotificationRefresh(signedIn: true) }
    }

    /// Asks iOS for an opportunistic check while New messages is on or a turn is still pending.
    private func scheduleNotificationRefresh(signedIn: Bool) {
        let settings = notifySettings
        guard settings.newMessages || (settings.agentReplies && agentTurnPending) else { FerryBackgroundRefresh.cancel(); return }
        guard signedIn else { return }
        do { try FerryBackgroundRefresh.submit(); notificationIssue = nil }
        catch let issue as TransferIssue { notificationIssue = issue.message }
        catch { notificationIssue = "Background checks are unavailable: \(error.localizedDescription)" }
    }

    /// Backgrounding with a pending turn: keep reading for the short time iOS allows, then end the task.
    private func beginAgentWait() {
        guard agentWaitTask == nil, notifySettings.agentReplies, notificationAccess != .denied,
              let turn = pendingAgentTurn, let session = notificationSession() else { return }
        let ticket = UUID()
        let id = UIApplication.shared.beginBackgroundTask(withName: "Ferry Agent reply") { [weak self] in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.endAgentWait(ticket)
            }
        }
        guard id != .invalid else { return }
        agentWaitTicket = ticket; agentWaitID = id
        agentWaitTask = Task { [weak self] in
            await self?.waitForAgent(turn, session: session)
            self?.endAgentWait(ticket)
        }
    }

    /// Expiry, completion or a return to the foreground. Each background task ends exactly once.
    private func endAgentWait(_ ticket: UUID? = nil) {
        guard ticket == nil || ticket == agentWaitTicket else { return }
        agentWaitTicket = nil
        agentWaitTask?.cancel(); agentWaitTask = nil
        if agentWaitID != .invalid { UIApplication.shared.endBackgroundTask(agentWaitID); agentWaitID = .invalid }
    }

    /// Follows the turn's receipt and checks the timelines until it settles.
    private func waitForAgent(_ turn: NotifyTurn, session: NotifySession) async {
        var settled = false
        while !Task.isCancelled, notificationLive(session) {
            if !settled { settled = await agentTurnSettled(turn, session: session) ?? false }
            guard !Task.isCancelled else { return }
            // The check after the receipt settles still reads the reply it produced.
            let result = await checkNotifications()
            switch result {
            case .signedOut: return
            case .checked where settled: return
            case .skipped where notificationAccess != .allowed: return
            default: break
            }
            try? await Task.sleep(for: .seconds(3))
        }
    }

    /// Reads the turn's receipt by its own ID; it never resends. nil when the read failed.
    private func agentTurnSettled(_ turn: NotifyTurn, session: NotifySession) async -> Bool? {
        let settled: Bool
        do {
            let read = try await client.interactionReceipt(endpoint: session.endpoint, token: session.token,
                                                           timeline: turn.timeline, id: turn.receipt)
            settled = read.state != "queued" && read.state != "claimed"
        } catch let error as FerryAPIError where error.status == 404 {
            settled = true // Never admitted: no reply will come.
        } catch {
            _ = notificationFailed(error, session: session)
            return nil
        }
        if settled && awaitedTurn == turn { awaitedTurn = nil }
        return settled
    }

    func refreshNotificationAccess() async {
        let access = await notifier.authorization()
        if notificationAccess != access { notificationAccess = access }
    }

    /// Asks iOS only while undecided, so a refusal is never asked again.
    func requestNotificationAccess() async {
        var access = await notifier.authorization()
        if access == .notDetermined {
            do { _ = try await notifier.requestAuthorization() }
            catch { notificationIssue = "Could not ask for notification permission: \(error.localizedDescription)" }
            access = await notifier.authorization()
        }
        if notificationAccess != access { notificationAccess = access }
    }

    /// Settings changed an option. Cursors of timelines no longer followed go, so following one again reseeds it.
    func notificationPreferencesChanged(turnedOn: Bool) {
        let settings = notifySettings
        notificationIssue = nil
        if !settings.anyEnabled {
            NotifyCursors.clear(defaults)
        } else if let endpoint, let device = currentDevice {
            let known = timelines.isEmpty ? [timeline] : timelines
            var cursors = NotifyCursors.load(defaults, owner: NotifyCursors.owner(origin: endpoint.origin, device: device.id))
            cursors.keep(Set(known.filter { settings.tracks($0) }.map(\.id)))
            cursors.save(defaults)
        }
        if turnedOn { notificationPermissionWanted &+= 1 }
    }

    /// An admitted (or reconciled) turn: the background wait follows it. The first one submitted while Agent replies
    /// is on may ask for permission; asking after the POST keeps the system prompt from interrupting the submission.
    private func agentTurnAdmitted(_ receipt: String, timeline id: String, submitted: Bool) {
        if let session = notificationSession() { awaitedTurn = NotifyTurn(owner: session.owner, timeline: id, receipt: receipt) }
        guard submitted, notifySettings.agentReplies, notificationAccess != .allowed, notificationAccess != .denied else { return }
        notificationPermissionWanted &+= 1
    }

    /// A tapped notification opens its timeline through the usual switch, which asks before discarding unsent work.
    func openNotification(origin: String, timeline id: String) {
        guard ServerEndpoint.validTimelineID(id) else { return }
        notificationRoute = NotifyRoute(origin: origin, timeline: id)
        notificationRouteRead = false
        resolveNotificationRoute()
    }

    /// Changes whenever a waiting route may be resolved; nil while none waits or the chat cannot switch yet.
    var notificationRouteState: NotifyRouteState? {
        guard notificationRoute != nil, isActive, !localLock.locked, currentDevice != nil, !changingServer,
              phase == .connected || phase == .offline else { return nil }
        return NotifyRouteState(catalog: timelines.map(\.id), loading: catalogTicket != nil)
    }

    func resolveNotificationRoute() {
        guard let route = notificationRoute, let state = notificationRouteState, !state.loading, let endpoint else { return }
        guard route.origin == endpoint.origin, route.timeline != timeline.id else { notificationRoute = nil; return }
        if let listed = timelines.first(where: { $0.id == route.timeline }) {
            notificationRoute = nil
            requestTimeline(listed)
        } else if !notificationRouteRead {
            notificationRouteRead = true
            loadTimelines() // Normally read when the menu opens; a tap needs it too.
        } else {
            notificationRoute = nil // No longer listed: stay on the open timeline.
        }
    }
}

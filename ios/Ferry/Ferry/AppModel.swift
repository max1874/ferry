import Foundation
import Observation
import UIKit

@MainActor @Observable
final class AppModel {
    enum Phase: Equatable { case setup, connecting, connected, offline }

    /// Selecting several messages to recall them after one confirmation. It
    /// belongs to the session that started it: a new session, a disconnect or
    /// a revoked device ends it.
    struct RecallSelection {
        enum Phase: Equatable { case selecting, recalling, stopping }
        let id = UUID()
        var context: MessageActionContext? = nil
        var ids: Set<String> = []
        var phase: Phase = .selecting
        /// Size of the last confirmed batch. Zero before the first confirmation
        /// and again once the user changes the selection, so a summary only
        /// ever describes the batch that ran.
        var attempted = 0
        /// Why each failed recall failed. A failed item stays selected.
        var failures: [String: String] = [:]
        /// Retain the reviewed IDs after a filter removes a row, so its in-flight ACK still counts.
        var reviewedIDs: Set<String> = []
        var confirmedIDs: Set<String> = []
        var confirmed: Int { confirmedIDs.count }
        var isBusy: Bool { phase != .selecting }
    }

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
    private(set) var changingServer = false
    private(set) var serverChangeConnecting = false
    private(set) var serverChangeError: String?
    var newServerAddress = "" {
        didSet {
            guard newServerAddress != oldValue else { return }
            newAccessPassword = ""
            if changingServer { retireServerChange(); serverChangeError = nil }
        }
    }
    var newDeviceName = ""
    var newAccessPassword = ""
    var serverChangeID: UUID { serverChangeTicket }
    private var serverChangeTicket = UUID()
    private var serverChangeTask: Task<AccessClaim, Error>?

    var deviceName: String
    var accessPassword = ""
    var draft = "" {
        didSet {
            draftRevision &+= 1
            if !restoringComposerDraft {
                if draftScope == nil { unboundDraftChanged = true }
                draftNeedsRestore = false
                persistComposerDraft()
            }
        }
    }
    private(set) var draftStorageIssue: String?
    private(set) var replyDraft: ReplyDraft?
    private(set) var supportsReplies = false
    private(set) var supportsReplyGroups = false
    private(set) var phase: Phase = .setup
    private(set) var timeline: TimelineInfo = .defaultTimeline
    private(set) var timelines: [TimelineInfo] = [] {
        didSet { if sessionConfirmed, !timelines.isEmpty, timelines != oldValue { publishShareConnection() } }
    }
    private(set) var timelineError: String?
    private(set) var timelineNotice: String?
    private(set) var pendingTimeline: TimelineInfo?
    private(set) var clear: ClearReview?
    private var catalogTicket: UUID?
    private(set) var currentDevice: Device?
    private(set) var maxFileBytes: Int64 = SelectedFile.maximumBytes
    private(set) var maxImageBytes: Int64 = ImageLimitFormat.defaultBytes
    private(set) var supportsImageLimit = false
    /// The server-wide link preview switch: off until the server says otherwise.
    private(set) var linkPreviews = false
    private(set) var supportsSenderNames = false
    private(set) var supportsSenderPhotos = false
    private(set) var profileShareIssue: String?
    private(set) var senderPhotos: [String: UIImage?] = [:]
    private var senderPhotoTasks: [String: Task<Data, Error>] = [:]
    private var profileSyncTask: Task<Void, Never>?
    private var profileNameDirty = false
    private var profilePhotoDirty = false
    private(set) var messages: [MessagePayload] = []
    /// Files waiting for Send, in the order one Send uploads them. Only a
    /// confirmed upload leaves the queue.
    private(set) var files: [SelectedFile] = []
    var selectedFile: SelectedFile? { files.first }
    /// Dropped or picked items are still being copied into the queue.
    var preparingFiles: Bool { prepareTask != nil }
    private(set) var statusMessage: String?
    private(set) var sendError: String?
    private var imageSendReport = ImageSendReport()
    var imageSendNotice: String? { isSending ? nil : imageSendReport.summary }
    private(set) var credentialWarning: String?
    private(set) var isSending = false
    private(set) var upload: UploadProgress?
    private var cancellingUpload = false
    private var uploadTicket = UUID()
    /// Decoded attachments, keyed by message id. A `nil` value means the fetch
    /// or the decode failed and the row should stay on its file card instead of
    /// retrying on every redraw.
    private(set) var images: [String: UIImage?] = [:]
    private(set) var fullImages: [String: UIImage?] = [:]
    private var fullImageID: String?
    private var supportsImagePreviews = false
    private var imageReconciliation: Task<Void, Never>?
    private var imageValidationFailed = false
    private var nextImageReconciliation: ContinuousClock.Instant?
    private var imageCacheOrder: [String] = []
    static let imageCacheBytes = 32 << 20
    /// Images on screen, counted per view. Eviction skips them: a visible row that lost its image
    /// would show its placeholder, load again and evict the next one, without end.
    private var shownImages: [String: Int] = [:]
    /// `nil` outside selection mode.
    private(set) var recallSelection: RecallSelection?

    private var exportTask: Task<String, Error>?
    private var exportZIPTask: Task<TransferFile, Error>?
    var exporting: Bool { exportTask != nil || exportZIPTask != nil }
    private(set) var previewMemory = LinkPreviewMemory()
    private let previewReads = PreviewReadLane()
    private var imagePreviewReads = PreviewReadLane()
    let playback = AttachmentPlayback()
    let voice: VoiceRecording
    let camera: CameraCapture
    let groups = GroupActions()
    let imageCopy = ImageCopy()
    let photoSave = PhotoSave()
    let tags = TagStore()
    var isDownloading: Bool { !downloadTasks.isEmpty }
    let localLock: LocalLock
    private var foregroundJobs: [UUID: () -> Void] = [:]
    private let client: any FerryServicing
    private let credentials: CredentialStoring
    private let shareFile: URL?
    private let outbox: ShareOutbox
    private(set) var shareOutcomes: [OutboxItem] = []
    private let defaults: UserDefaults
    private let draftStore: ComposerDraftStore
    private var draftScope: ComposerDraftScope?
    private var restoringComposerDraft = false
    private var draftNeedsRestore = false
    private var unboundDraftChanged = false
    private var draftOwnerWriteFailed = false
    private var draftRetirements: Set<ComposerDraftScope> = []
    private var endpoint: ServerEndpoint?
    private var token: String?
    private var sessionConfirmed = false
    private var restoreTimelineAtStart = true
    private var cursor: Int64 = 0
    private var retractionCursor: Int64 = 0
    private(set) var supportsTextEdits = false
    private(set) var supportsPreviewDismissal = false
    private(set) var supportsTextHistory = false
    private(set) var supportsMessageForward = false
    private var editCursor: Int64 = 0
    private var favoriteCursor: Int64 = 0
    private var usesPagedHistory = false
    private(set) var timelineBefore: Int64?
    private(set) var plainFeed = false
    private(set) var unknownStarRevision = 0
    private var earlierTask: Task<HistorySnapshot, Error>?
    private(set) var favorites: [String: FavoriteChange] = [:]
    private(set) var supportsFavorites = false
    private(set) var starring: Set<String> = []
    private var pendingEdits: [String: MessagePayload] = [:]
    private var historyRecords: [String: MessagePayload] = [:]
    private var editTasks: [String: Task<MessagePayload, Error>] = [:]
    private enum MessageState: Equatable { case visible, retracted }
    private var messageStates: [String: MessageState] = [:]
    private(set) var retracting: Set<String> = []
    private var fileLimitWrite: (id: UUID, task: Task<Int64, Error>)?
    private var imageLimitWrite: (id: UUID, task: Task<Int64, Error>)?
    private var imageLimitRevision: UInt64 = 0
    private var accessWrite: (id: UUID, task: Task<AccessPolicy, Error>)?
    private var generation = UUID() {
        didSet {
            accessWrite?.task.cancel(); accessWrite = nil
            fileLimitWrite?.task.cancel(); fileLimitWrite = nil
            imageLimitWrite?.task.cancel(); imageLimitWrite = nil
        }
    }
    var sessionID: UUID { generation }
    private var imageReads: [String: Task<Void, Never>] = [:]
    private var imageReadTickets: [String: UUID] = [:]
    private var downloadTasks: [UUID: Task<TransferFile, Error>] = [:]
    private var previewTasks: [String: Task<Data, Error>] = [:]
    private var pollTask: Task<Void, Never>?
    private let storageClock = ContinuousClock()
    private var storageNotBefore: ContinuousClock.Instant?
    private var lastStorage: ServerStorage?
    private static let storageInterval: Duration = .seconds(60)
    private var sendTask: Task<MessagePayload, Error>?
    private var forwardingMessage = false
    private var prepareTask: Task<Void, Never>?
    private var draftRevision: UInt64 = 0
    let integrations = IntegrationsPanel()
    private(set) var isActive = true
    private static let serverKey = "ferry.server.origin"
    private static let installKey = "ferry.installed"
    static let queueLimit = 16

    init(client: any FerryServicing = FerryClient(), credentials: CredentialStoring = KeychainCredentialStore(),
         defaults: UserDefaults = .standard, voice: VoiceRecording? = nil, camera: CameraCapture? = nil,
         draftStore: ComposerDraftStore? = nil, shareFile: URL? = nil,
         outbox: ShareOutbox = ShareOutbox(directory: nil)) {
        self.voice = voice ?? VoiceRecording()
        self.camera = camera ?? CameraCapture()
        self.client = client
        self.credentials = credentials
        self.shareFile = shareFile
        self.outbox = outbox
        self.defaults = defaults
        self.draftStore = draftStore ?? ComposerDraftStore(defaults: defaults)
        // Keychain tokens outlive an uninstall; UserDefaults, which holds the server and the local lock, does not.
        // A token found on a fresh install would reconnect without the lock that guarded it. An upgrade keeps
        // its server address, so only a reinstall loses the tokens, as clearing app data does on Android.
        if defaults.object(forKey: Self.installKey) == nil {
            if defaults.string(forKey: Self.serverKey) == nil { try? credentials.removeAll() }
            defaults.set(true, forKey: Self.installKey)
        }
        localLock = LocalLock(defaults: defaults)
        expiryDefault = MessageExpiry.stored(defaults.integer(forKey: LocalPreferences.expiryDefaultKey))
        serverAddress = defaults.string(forKey: Self.serverKey) ?? "http://127.0.0.1:8080"
        deviceName = UIDevice.current.name
        localLock.privacyChanged = { [weak self] in
            self?.notifier.clear()
            self?.updateShareLock()
        }
        if localLock.hidesNotificationPreviews { notifier.clear() }
    }

    /// Only a confirmed device can take shares. Retire the old record first, so a
    /// failed write cannot leave another server behind.
    private func publishShareConnection() {
        guard let shareFile else { return }
        do {
            let previous = try? ShareConnection.load(from: shareFile)
            try ShareConnection.remove(at: shareFile)
            guard sessionConfirmed, let endpoint, let currentDevice, let token,
                  try credentials.token(for: endpoint.origin) == token else { return }
            let expiry = !plainFeed && featureEnabled(LocalPreferences.expiringMessagesKey) ? expiryDefault : nil
            // The ordinary timeline last open. Agent takes no shares, and what a removed timeline would get goes to Default.
            let last = !timeline.protected ? timeline.id : previous?.deviceID == currentDevice.id ? previous?.destination?.id : nil
            let room = timelines.first { $0.id == last && !$0.protected } ?? .defaultTimeline
            try ShareConnection(origin: endpoint.origin, deviceID: currentDevice.id, expiresIn: expiry,
                                destination: ShareTimeline(id: room.id, name: room.name), fileLimit: maxFileBytes,
                                locked: localLock.enabled).save(to: shareFile)
            // A share for another server or an earlier sign-in can no longer be sent.
            outbox.remove(outbox.items().filter { !$0.belongs(to: shareOwner) })
        } catch {
            credentialWarning = "Could not update sharing: \(error.localizedDescription)"
        }
    }

    /// Updates the local-lock privacy flag in place when offline so changing the password never breaks sharing.
    private func updateShareLock() {
        if sessionConfirmed {
            publishShareConnection()
            return
        }
        guard let shareFile, var record = try? ShareConnection.load(from: shareFile) else { return }
        record.locked = localLock.enabled
        do {
            try ShareConnection.remove(at: shareFile)
            try record.save(to: shareFile)
        } catch {
            credentialWarning = "Could not update sharing: \(error.localizedDescription)"
        }
    }

    /// The next share follows a switch at once: the server's confirmation can take a while, or never come.
    private func retargetShares() {
        guard let shareFile, !timeline.protected, var record = try? ShareConnection.load(from: shareFile) else { return }
        record.destination = ShareTimeline(id: timeline.id, name: timeline.name)
        do {
            try ShareConnection.remove(at: shareFile)
            try record.save(to: shareFile)
        } catch {
            credentialWarning = "Could not update sharing: \(error.localizedDescription)"
        }
    }

    // Shares the system is still uploading, or could not deliver, after the share sheet closed.

    func sharesSettled() {
        // A visible app says it itself.
        if UIApplication.shared.applicationState == .active { showShareOutcomes() } else { Task { await ShareOutbox.notify() } }
    }

    private var shareOwner: String? {
        guard let endpoint, let token else { return nil }
        return OutboxItem.owner(origin: endpoint.origin, token: token)
    }

    func showShareOutcomes() {
        guard !localLock.locked else { return }
        let owner = shareOwner
        shareOutcomes = outbox.items().filter { $0.outcome != nil && $0.belongs(to: owner) }
    }

    /// Outcomes put off with Not Now come back with the next activation.
    func postponeShares() { shareOutcomes = [] }

    func removeShares() {
        outbox.remove(shareOutcomes)
        shareOutcomes = []
    }

    func retryShares() {
        // The list may have changed since the alert appeared: read it again.
        let asked = Set(shareOutcomes.map(\.id)), owner = shareOwner
        shareOutcomes = []
        guard let token else { return }
        let items = outbox.items().filter { asked.contains($0.id) && $0.outcome != nil && $0.belongs(to: owner) }
        do { try outbox.send(items.filter(\.failed), token: token) }
        catch { statusMessage = error.localizedDescription; return }
        outbox.remove(items.filter { !$0.failed })
    }

    /// Synchronous writes belong to the authenticated scope, never to a late network callback.
    @discardableResult private func persistComposerDraft() -> Bool {
        guard let scope = draftScope else {
            if unboundDraftChanged { draftStorageIssue = "Connect to this server before this draft can be saved locally." }
            return !unboundDraftChanged
        }
        guard !draftNeedsRestore, scope.origin == endpoint?.origin, scope.device == currentDevice?.id,
              scope.timeline == timeline.id, sessionConfirmed, let token else { return false }
        do {
            if draftOwnerWriteFailed {
                try draftStore.rememberOwner(scope, credential: token)
                draftOwnerWriteFailed = false
            }
            try draftStore.save(draft, for: scope)
            if draftRetirements.isEmpty { draftStorageIssue = nil }
            return true
        } catch {
            draftStorageIssue = "Could not save this draft locally. \(Self.readable(error))"
            return false
        }
    }

    private func restoreComposerDraft() {
        guard let endpoint, let device = currentDevice, ProfileIdentity.validID(device.id) else { return }
        let scope = ComposerDraftScope(origin: endpoint.origin, device: device.id, timeline: timeline.id)
        guard scope != draftScope else { return }
        if let previous = draftScope {
            closeComposerDraft(retiring: previous.origin != scope.origin || previous.device != scope.device)
        }
        draftScope = scope
        do {
            if let token { try draftStore.rememberOwner(scope, credential: token) }
            draftOwnerWriteFailed = false
        } catch {
            draftOwnerWriteFailed = true
            draftStorageIssue = "Could not save this draft's local identity. \(Self.readable(error))"
        }
        // Typing or explicitly clearing while authentication was offline is newer than disk.
        if unboundDraftChanged {
            unboundDraftChanged = false
            persistComposerDraft()
        } else { readComposerDraft() }
    }

    private func readComposerDraft() {
        guard let scope = draftScope else { return }
        do {
            let saved = try draftStore.load(scope)
            restoringComposerDraft = true
            draft = saved
            restoringComposerDraft = false
            draftNeedsRestore = false
            if draftRetirements.isEmpty && !draftOwnerWriteFailed { draftStorageIssue = nil }
        } catch {
            draftNeedsRestore = true
            draftStorageIssue = "Could not restore this draft. \(Self.readable(error))"
        }
    }

    func retryComposerDraft() {
        guard isActive, !localLock.locked else { return }
        retryDraftRetirements()
        if draftNeedsRestore { readComposerDraft() }
        if !draftNeedsRestore { persistComposerDraft() }
    }

    private func retryDraftRetirements() {
        for scope in draftRetirements {
            do { try draftStore.retire(scope); draftRetirements.remove(scope) }
            catch { draftStorageIssue = "Could not remove the previous profile's local drafts. \(Self.readable(error))" }
        }
    }

    /// Called by the existing Change server action, including drafts in timelines not currently open.
    func requiresServerChangeConfirmation() -> Bool {
        if !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || !files.isEmpty { return true }
        do {
            guard let scope = try knownComposerDraftScope() else { return false }
            return try draftStore.hasSavedDrafts(scope)
        } catch { return true }
    }

    private func knownComposerDraftScope() throws -> ComposerDraftScope? {
        if let draftScope { return draftScope }
        guard let endpoint else { return nil }
        if let device = currentDevice, ProfileIdentity.validID(device.id) {
            return ComposerDraftScope(origin: endpoint.origin, device: device.id, timeline: endpoint.timeline)
        }
        guard let token else { return nil }
        return try draftStore.owner(origin: endpoint.origin, credential: token)
    }

    /// Resetting in-memory UI must never publish an empty draft to its previous timeline.
    private func closeComposerDraft(retiring: Bool) {
        var scope = draftScope
        if retiring, scope == nil {
            do { scope = try knownComposerDraftScope() }
            catch { draftStorageIssue = "Could not identify the retired draft owner. \(Self.readable(error))" }
        }
        if let scope {
            if retiring {
                draftRetirements.insert(scope)
                retryDraftRetirements()
            } else { persistComposerDraft() }
        }
        draftScope = nil
        draftNeedsRestore = false
        draftOwnerWriteFailed = false
        unboundDraftChanged = false
        restoringComposerDraft = true
        draft = ""
        restoringComposerDraft = false
    }

    var canSend: Bool {
        (!timeline.protected || agentCanSend) && (replyDraft == nil || replyProblem == nil && files.isEmpty) && sessionConfirmed && isActive && !localLock.locked && !isSending && !preparingFiles && !voice.busy && !camera.busy && (!files.isEmpty || agent.media != nil || !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
    }

    /// How many more files the queue takes; the Photos picker stops a selection there.
    var queueRoom: Int { max(0, Self.queueLimit - files.count - (agent.media?.ids.count ?? 0)) }

    var canAddFiles: Bool { agentFilesAllowed && replyDraft == nil && !isSending && !preparingFiles && !voice.busy && !camera.busy && queueRoom > 0 }

    func start() async {
        guard isActive, !localLock.locked, phase == .setup, let endpoint = try? ServerEndpoint(serverAddress) else { return }
        do {
            guard let stored = try credentials.token(for: endpoint.origin) else { return }
            // A launch notification may precede the first view and session.
            // Preserve only a route for this saved connection, never a server change.
            let notification = notificationRoute
            let current = resetSession(endpoint: endpoint, token: stored)
            if let notification, notification.origin == endpoint.origin {
                openNotification(origin: notification.origin, timeline: notification.timeline)
            }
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
            // Sharing must not keep using the previous server while this session is still unconfirmed.
            publishShareConnection()
            accessPassword = ""
            // The legacy join receipt stays device/token; the session advertises the upload limit.
            await authenticate(generation: current)
        } catch { handle(error, generation: current) }
    }

    /// Sends every queued file in order, then the text as the message after them,
    /// each confirmed before the next starts. A failure keeps that file, the rest
    /// and the text, so a retry never resends what the server already confirmed.
    /// Files queued meanwhile wait for the next Send.
    func send() async {
        guard let endpoint, let token, canSend else { return }
        if timeline.protected { if let task = sendAgent() { await task.value }; return }
        // "Keep as text" can leave a draft the server must refuse; say how to send it instead.
        let hasText = !draft.allSatisfy(\.isWhitespace)
        guard !hasText || draft.utf8.count <= 65_536 else {
            sendError = "Text is limited to 64 KiB. Shorten it, or cut it and paste it again to queue it as a .txt file. Your draft was kept."
            return
        }
        let current = generation
        if let preview = playback.owner, files.contains(where: { $0.id.uuidString == preview.messageID }) { playback.stop() }
        if !files.contains(where: { $0.assignedToSend }) { imageSendReport = ImageSendReport() }
        let expiry = expiryChoice
        let newCount = files.filter { !$0.assignedToSend }.count
        let batch = newCount > 1 ? UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased() : nil
        for index in files.indices where !files[index].assignedToSend {
            files[index].batchID = batch; files[index].assignedToSend = true; files[index].expiresIn = expiry
        }
        let sending = files.map(\.id)
        let replyTo = sending.isEmpty ? replyDraft?.id : nil
        let replyGroup = replyTo != nil && (replyDraft?.group ?? 0) > 0
        let sentDraft = draft
        let sentDraftRevision = draftRevision
        isSending = true
        sendError = nil
        cancellingUpload = false
        uploadTicket = UUID()
        defer {
            if current == generation {
                sendTask = nil
                isSending = false
                if cancellingUpload { reportCancelledUpload(sending: sending) }
                cancellingUpload = false
                upload = nil
            }
        }
        do {
            let total = files.reduce(Int64(0)) { $0 + $1.size }
            var confirmed: Int64 = 0
            for (index, id) in sending.enumerated() {
                guard current == generation, !Task.isCancelled, !cancellingUpload else { return }
                guard let file = files.first(where: { $0.id == id }) else { continue }
                guard file.size <= maxFileBytes else { throw TransferIO.overLimit(file.name, limit: maxFileBytes) }
                upload = UploadProgress(file: id, position: index + 1, count: sending.count, name: file.name, done: confirmed, size: file.size, total: total)
                let progress = uploadReporter(file: id)
                let task = Task { [client] in try await client.sendFile(endpoint: endpoint, token: token, file: file, progress: progress) }
                sendTask = task
                let message = try await task.value
                guard current == generation else { return }
                append([ownReceipt(message)])
                imageSendReport.record(original: file, receipt: message)
                files.removeAll { $0.id == id }
                confirmed += file.size
                // The text still to come expires with its files, on a retry too.
                if !hasText { resetExpiry() }
                if file.expiresIn != nil && message.expiresAt == nil { sendError = MessageExpiry.ignored; return }
            }
            guard hasText, !Task.isCancelled, !cancellingUpload, isActive else { return }
            let task = Task { [client] in
                if let replyTo {
                    return try await client.sendText(endpoint: endpoint, token: token, text: sentDraft, expiresIn: expiry, replyTo: replyTo, replyGroup: replyGroup)
                }
                return try await client.sendText(endpoint: endpoint, token: token, text: sentDraft, expiresIn: expiry)
            }
            sendTask = task
            let message = try await task.value
            guard current == generation else { return }
            append([ownReceipt(message)])
            if sentDraftRevision == draftRevision { draft = "" }
            if let replyTo, replyDraft?.id == replyTo { replyDraft = nil }
            resetExpiry()
            if expiry != nil && message.expiresAt == nil { sendError = MessageExpiry.ignored }
        } catch is CancellationError {
            return
        } catch let error as URLError where error.code == .cancelled {
            return
        } catch {
            guard current == generation else { return }
            if error as? FerryClient.ClientError == .unauthorized {
                handle(error, generation: current)
            } else {
                // A lost connection leaves unknown whether the server stored the file.
                let uncertain = error is URLError || error as? FerryClient.ClientError == .invalidResponse
                if let remaining = files.first(where: { sending.contains($0.id) }) {
                    sendError = "Could not confirm \(remaining.name): \(error.localizedDescription)" +
                        (uncertain ? " Check the timeline before retrying." : "")
                } else if !sending.isEmpty {
                    sendError = "The files were sent, but not your text: \(error.localizedDescription)" +
                        (uncertain ? " Check the timeline before retrying." : "")
                } else {
                    sendError = error.localizedDescription
                }
                if uncertain { phase = .offline }
            }
        }
    }

    /// A file Send is under way, its closing text included. The composer keeps what it is sending until then.
    var sendingFiles: Bool { upload != nil }
    /// The file in flight is not confirmed yet. False once only the text is left, even if another file was queued meanwhile.
    var uploadingFile: Bool { files.contains { $0.id == upload?.file } }

    /// Stops the file in flight now. Confirmed files stay sent; the rest, the interrupted one included, and the text
    /// stay for another Send. The send reports it once it has unwound.
    func cancelUpload() {
        if timeline.protected, agent.pending?.id == "" {
            interruptAgent(); refreshAgentIfDue(force: true); return
        }
        guard isSending, uploadingFile, !cancellingUpload else { return }
        cancellingUpload = true
        sendTask?.cancel()
    }

    /// The byte count of one file's upload, from URLSession's delegate queue to the bar. A late callback for an
    /// earlier file, or after the send ended, changes nothing.
    private func uploadReporter(file: UUID) -> @Sendable (Int64, Int64) -> Void {
        let ticket = uploadTicket
        let report: @Sendable (Int64, Int64) -> Void = { [weak self] sent, expected in
            Task { @MainActor [weak self] in guard self?.uploadTicket == ticket else { return }; self?.uploadSent(sent, of: expected, file: file) }
        }
        return report
    }

    private func uploadSent(_ sent: Int64, of expected: Int64, file: UUID) {
        guard var bar = upload, bar.file == file else { return }
        bar.record(sent: sent, of: expected)
        upload = bar
    }

    private func reportCancelledUpload(sending: [UUID]) {
        let queued = files.filter { sending.contains($0.id) }.count
        guard queued > 0 else { // The last file was confirmed before Stop took effect.
            if !draft.allSatisfy(\.isWhitespace) { sendError = "Upload cancelled. The files were sent; your text was not." }
            return
        }
        var note = "Upload cancelled. \(sending.count - queued) of \(sending.count) sent; \(files.count) still queued."
        // Its whole body went out: the server may have stored it without answering yet.
        if let bar = upload, bar.bodySent, let interrupted = files.first(where: { $0.id == bar.file }) {
            note += " \(interrupted.name) was cancelled after its upload finished. Check the timeline before sending it again."
        }
        sendError = note
    }

    // MARK: Reply with quote

    /// The pending reply's original as the chat holds it now; nil when it left the chat.
    var replyOriginal: MessagePayload? {
        guard let replyDraft, replyDraft.timeline == timeline.id, !isRecalled(replyDraft.id) else { return nil }
        return messages.first { $0.id == replyDraft.id }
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
    func canReply(to message: MessagePayload, in context: MessageActionContext? = nil) -> Bool {
        let listed = context.map { $0.contains(message, in: self) } ?? messages.contains(message)
        guard supportsReplies, isActive, !localLock.locked, phase == .connected, timelineBefore != nil,
              listed, !isRecalled(message.id), recallSelection == nil, !preparingFiles, !voice.busy, !camera.busy,
              TimelineJSON.hex(message.id), message.sequence > 0, files.isEmpty, !isSending else { return false }
        return !timeline.protected || agentReady && agent.pending == nil && agent.media == nil
    }

    /// A file group's Reply quotes its whole send through its first file, as on Web; nil when the group offers none.
    func groupReplyTarget(_ members: [MessagePayload], in context: MessageActionContext? = nil) -> GroupReply? {
        // The protocol quotes the whole send. A result window cannot prove it contains every sibling.
        guard context == nil, supportsReplyGroups, let target = GroupReply(members),
              canReply(to: target.first) else { return nil }
        return target
    }

    /// Only the composer changes; the draft stays as it is and nothing is sent.
    /// `group`: the number of files when the reply quotes `message`'s whole send; 0 for the message alone.
    func startReply(to message: MessagePayload, group: Int = 0) {
        guard canReply(to: message), group == 0 || (group >= 2 && message.file != nil && supportsReplyGroups) else { return }
        replyDraft = ReplyDraft(id: message.id, sequence: message.sequence, editSequence: message.editSequence,
                                timeline: timeline.id, ordinary: !timeline.protected, group: group)
        sendError = nil
    }

    /// Reply from a file group's menu: the composer quotes the whole group.
    func startGroupReply(_ members: [MessagePayload], in context: MessageActionContext? = nil) {
        guard let target = groupReplyTarget(members, in: context) else { return }
        startReply(to: target.first, group: target.count)
    }

    func cancelReply() {
        guard replyDraft != nil, !isSending, agent.pending?.busy != true else { return }
        replyDraft = nil
    }

    func retract(_ message: MessagePayload, in context: MessageActionContext? = nil) async {
        guard isActive, !localLock.locked, recallSelection == nil, !retracting.contains(message.id),
              context.map({ $0.contains(message, in: self) }) ?? isCurrentHit(message),
              let endpoint, let token else { return }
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
            else { sendError = "Could not delete message: \(error.localizedDescription)" }
        }
    }

    /// Results supply their own live rows; nil is the ordinary chat. IDs never fall back across surfaces.
    func startRecallSelection(in context: MessageActionContext? = nil, selecting ids: Set<String> = []) {
        let rows = context.map { $0.rows(in: self) } ?? messages
        guard isActive, !localLock.locked, recallSelection == nil, !rows.isEmpty,
              retracting.isEmpty, !isSending else { return }
        recallSelection = RecallSelection(context: context, ids: ids.intersection(rows.map(\.id)))
    }

    var recallRows: [MessagePayload] {
        guard let selection = recallSelection else { return [] }
        return selection.context.map { $0.rows(in: self) } ?? messages
    }

    var selectedMessages: [MessagePayload] {
        MessageSelection.ordered(recallRows, ids: recallSelection?.ids ?? [])
    }

    func selectionIsCurrent(_ id: UUID) -> Bool {
        guard let selection = recallSelection, selection.id == id else { return false }
        return selection.context?.isCurrent(in: self) ?? true
    }

    func selectionContains(_ message: MessagePayload, selection id: UUID) -> Bool {
        selectionIsCurrent(id) && recallSelection?.ids.contains(message.id) == true &&
            recallRows.contains { MessageForwardCopy.matchesSource($0, original: message) }
    }

    func reconcileRecallSelection() {
        guard var selection = recallSelection else { return }
        guard selectionIsCurrent(selection.id) else { recallSelection = nil; return }
        let visible = Set(recallRows.map(\.id))
        selection.ids.formIntersection(visible)
        selection.failures = selection.failures.filter { selection.ids.contains($0.key) }
        recallSelection = selection
    }

    /// A query or view exit retires even a running batch. Its in-flight request may settle, but no next ID starts.
    func leaveRecallSelection(context id: UUID) {
        if recallSelection?.context?.id == id { recallSelection = nil }
    }

    func toggleRecallSelection(_ id: String) {
        toggleRecallSelection([id])
    }

    func toggleRecallSelection(_ ids: Set<String>) {
        reconcileRecallSelection()
        guard var selection = recallSelection, !selection.isBusy else { return }
        let eligible = ids.intersection(recallRows.map(\.id))
        guard !eligible.isEmpty else { return }
        if eligible.isSubset(of: selection.ids) { selection.ids.subtract(eligible) }
        else { selection.ids.formUnion(eligible) }
        for id in eligible { selection.failures[id] = nil }
        selection.attempted = 0; selection.reviewedIDs = []; selection.confirmedIDs = []
        recallSelection = selection
    }

    func recallReview() -> MessageRecallReview? {
        reconcileRecallSelection()
        guard let selection = recallSelection, !selection.isBusy, !selection.ids.isEmpty else { return nil }
        return MessageRecallReview(selection: selection.id, ids: selection.ids)
    }

    /// Before a batch, Cancel changes nothing. During one it stops after the
    /// request already sent: that request may have committed, so it resolves,
    /// and no further request starts.
    func cancelRecallSelection() {
        guard var selection = recallSelection else { return }
        if selection.isBusy {
            selection.phase = .stopping
            recallSelection = selection
        } else {
            recallSelection = nil
        }
    }

    /// Recalls the confirmed selection one message at a time through the same
    /// request as `retract`. A success leaves the selection with its row; a
    /// failure stays selected with its reason, so a retry sends only those.
    func recallSelected(confirming review: MessageRecallReview? = nil) async {
        reconcileRecallSelection()
        guard var selection = recallSelection, !selection.isBusy, !selection.ids.isEmpty,
              isActive, !localLock.locked, let endpoint, let token else { return }
        if let review {
            guard review.selection == selection.id, review.ids == selection.ids else { return }
        }
        let current = generation, selectionID = selection.id
        // Freeze visible originals in conversation order, never row positions or hidden chat copies.
        let ids = selectedMessages.map(\.id)
        selection.ids = Set(ids)
        selection.phase = .recalling
        selection.attempted = ids.count
        selection.reviewedIDs = Set(ids); selection.confirmedIDs = []
        selection.failures = [:]
        recallSelection = selection
        for id in ids {
            reconcileRecallSelection()
            guard current == generation, selectionIsCurrent(selectionID),
                  let live = recallSelection, live.phase == .recalling else { break }
            guard live.ids.contains(id) else { continue } // Removed from the originating result meanwhile.
            do {
                try await client.retract(endpoint: endpoint, token: token, id: id)
                guard current == generation else { return }
                removeMessage(id)
            } catch is CancellationError {
                break
            } catch {
                guard current == generation else { return }
                if error as? FerryClient.ClientError == .unauthorized {
                    handle(error, generation: current)
                    return
                }
                if recallSelection?.id == selectionID, recallSelection?.ids.contains(id) == true {
                    recallSelection?.failures[id] = error.localizedDescription
                }
            }
        }
        guard current == generation, var finished = recallSelection, finished.id == selectionID else { return }
        finished.phase = .selecting
        recallSelection = finished.ids.isEmpty && finished.context == nil ? nil : finished
    }

    private func removeMessage(_ id: String) {
        if playback.owner?.messageID == id { playback.stop() }
        previewMemory.forget(id)
        messageStates[id] = .retracted
        tags.forget([id])
        messages.removeAll { $0.id == id }
        images.removeValue(forKey: id)
        fullImages.removeValue(forKey: id)
        cancelImageRead(id); cancelImageRead("full:" + id)
        if let endpoint, let token { client.forgetImagePreview(endpoint: endpoint, token: token, id: id) }
        pendingEdits[id] = nil
        historyRecords[id] = nil
        favorites[id] = nil
        // A recalled item leaves the selection with its row. Outside a running
        // batch, selection ends once nothing is left to act on.
        if var selection = recallSelection {
            let wasSelected = selection.ids.remove(id) != nil
            if selection.reviewedIDs.contains(id) { selection.confirmedIDs.insert(id) }
            selection.failures[id] = nil
            if !selection.isBusy, selection.context == nil, messages.isEmpty || (wasSelected && selection.ids.isEmpty) {
                recallSelection = nil
            } else {
                recallSelection = selection
            }
        }
    }

    /// Room for `count` more files. A refusal adds none of them.
    func canQueue(_ count: Int) -> Bool {
        guard replyDraft == nil else { sendError = "Cancel the reply to add files."; return false }
        if let refusal = agentFileRefusal { sendError = refusal; return false }
        guard isActive, !localLock.locked else { return false }
        guard !preparingFiles else { sendError = "Wait for the files being prepared. No files added."; return false }
        guard count > 0, count <= queueRoom else {
            sendError = "Queue up to \(Self.queueLimit) files. No files added."
            return false
        }
        return true
    }

    /// Captures use private, immutable files retained by the same queue through Send and retry.
    func queueSnapshot(_ file: SelectedFile) throws {
        guard !isSending, canQueue(1) else { throw TransferIssue("The capture could not join the queue.") }
        guard file.size > 0, file.size <= maxFileBytes else { throw TransferIO.overLimit(file.name, limit: maxFileBytes) }
        files.append(file); sendError = nil
    }

    /// Picked files join the queue in the picker's order; nothing is sent until Send.
    func selectFiles(_ urls: [URL]) {
        guard !urls.isEmpty, canQueue(urls.count) else { return }
        var failures: [String] = []
        for url in urls {
            sendError = nil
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
            let values = try url.resourceValues(forKeys: [.fileSizeKey, .nameKey])
            let size = Int64(values.fileSize ?? 0)
            guard (0...maxFileBytes).contains(size) else { throw TransferIO.overLimit(url.lastPathComponent, limit: maxFileBytes) }
            files.append(SelectedFile(url: url, name: values.name ?? url.lastPathComponent, size: size))
            sendError = nil
        } catch { sendError = error.localizedDescription }
    }

    /// A file representation is copied while the provider owns it; no encoded image is held for Send.
    func pasteImageProvider(_ provider: NSItemProvider) {
        guard let type = ImagePasteIntake.type(of: provider) else { return }
        let limit = maxFileBytes
        _ = prepareFiles(count: 1) { _ in
            try await DropIntake.load(provider, limit: limit, preferredType: type)
        }
    }

    /// Fallback for a pasteboard that offers only in-memory image data.
    func pasteImage(_ image: PastedImage) {
        guard canQueue(1) else { return }
        guard Int64(image.data.count) <= maxFileBytes else {
            sendError = TransferIO.overLimit("Pasted image", limit: maxFileBytes).localizedDescription
            return
        }
        if Int64(image.data.count) > TransferIO.pasteLimit {
            let limit = maxFileBytes
            _ = prepareFiles(count: 1) { _ in try await ImagePasteIntake.snapshot(image, limit: limit) }
        } else {
            files.append(SelectedFile(pasted: image.data, name: "image.\(image.filenameExtension)", mediaType: image.mediaType))
            sendError = nil
        }
    }

    /// A paste only queues an opaque UTF-8 file; Send still owns publication and the text draft is unchanged.
    func queueTextFile(_ text: String) {
        guard canQueue(1) else { return }
        let size = Int64(text.utf8.count), limit = min(maxFileBytes, TransferIO.pasteLimit)
        guard size <= limit else { sendError = TransferIO.overLimit("Pasted text", limit: limit).localizedDescription; return }
        let name = "paste-\(UUID().uuidString.prefix(8).lowercased()).txt"
        files.append(SelectedFile(pasted: Data(text.utf8), name: name, mediaType: "text/plain"))
        sendError = nil
    }

    /// Files dropped on the timeline are copied in drop order, then queued.
    /// Returns whether the drop was accepted; nothing is sent until Send.
    func drop(_ providers: [NSItemProvider]) -> Bool {
        guard currentDevice != nil, recallSelection == nil else { return false }
        let limit = maxFileBytes
        return prepareFiles(count: providers.count) { index in try await DropIntake.load(providers[index], limit: limit) }
    }

    /// Copies `count` dropped or picked items into the queue one at a time, so
    /// they join in the order given however long each copy takes. Returns
    /// whether the batch was accepted. An item that fails is reported by its
    /// position and the rest still join.
    func prepareFiles(count: Int, load: @escaping @MainActor (Int) async throws -> SelectedFile) -> Bool {
        guard canQueue(count) else { return false }
        let current = generation
        sendError = nil
        prepareTask = Task {
            var failures: [String] = []
            for index in 0..<count {
                do {
                    try Task.checkCancellation()
                    let file = try await load(index)
                    // A copy finishing after a disconnect or a new session is discarded with its file.
                    guard current == generation else { return }
                    try Task.checkCancellation()
                    guard file.size <= maxFileBytes else { throw TransferIO.overLimit(file.name, limit: maxFileBytes) }
                    files.append(file)
                } catch {
                    guard current == generation else { return }
                    if Task.isCancelled { break }
                    failures.append("Item \(index + 1): \(error.localizedDescription)")
                }
            }
            guard current == generation else { return }
            prepareTask = nil
            var report: [String] = failures.isEmpty ? [] : ["Not queued:"] + failures
            if Task.isCancelled { report.append("Preparation stopped. Files already queued were kept.") }
            if !report.isEmpty { sendError = report.joined(separator: "\n") }
        }
        return true
    }

    /// Stops after the item being copied. What already joined the queue stays.
    func stopPreparing() { prepareTask?.cancel() }

    func removeFile(_ id: SelectedFile.ID) {
        if playback.owner?.messageID == id.uuidString { playback.stop() }
        files.removeAll { $0.id == id }
    }

    func clearSelectedFile() { if let first = files.first { removeFile(first.id) } }

    func clearFiles() {
        guard !isSending else { return }
        if playback.owner?.local == true { playback.stop() }
        files = []
    }

    func fileImportFailed(_ error: Error) { sendError = error.localizedDescription }

    // ---- Message expiry ----------------------------------------------------------------------------
    // The composer's choice for the next send (nil: Don't expire). It follows the local default until the
    // user picks another value, and returns to it after a confirmed send and on every timeline or session
    // change; a failure keeps it. A claimed file carries its value, so a retried suffix keeps its send's expiry.

    /// Stored with the display preferences of this installation; nil is Don't expire.
    private(set) var expiryDefault: Int? = nil
    /// `.some` once the user picked a value for the next send; nil follows the default.
    private var expiryOverride: Int?? = nil

    var expiryChoice: Int? {
        // Expiring messages turned off on this device: nothing is sent with an expiry, whatever the default.
        // Nor on a plain feed server, which refuses a text send that carries anything but its text.
        guard featureEnabled(LocalPreferences.expiringMessagesKey), !plainFeed else { return nil }
        if let picked = expiryOverride { return picked }
        return expiryDefault
    }

    func chooseExpiry(_ seconds: Int?) {
        guard !localLock.locked, !isSending, !timeline.protected, !plainFeed, featureEnabled(LocalPreferences.expiringMessagesKey),
              MessageExpiry.valid(seconds) else { return }
        expiryOverride = .some(seconds)
    }

    func setExpiryDefault(_ seconds: Int?) {
        guard !localLock.locked, MessageExpiry.valid(seconds) else { return }
        defaults.set(seconds ?? 0, forKey: LocalPreferences.expiryDefaultKey)
        expiryDefault = seconds
        publishShareConnection()
    }

    private func resetExpiry() { expiryOverride = nil }

    // ---- Timeline features -------------------------------------------------------------------------
    // Settings switches that hide a feature on this device only. Server state (stars, tags, expiries,
    // auto-cleanup) is never changed by them, and turning one back on needs no reload.

    func featureEnabled(_ key: String) -> Bool { LocalPreferences.enabled(key, in: defaults) }

    /// A switch changed in Settings: a feature turned off leaves its choice, dialog, screen or player here.
    func timelineFeaturesChanged() {
        publishShareConnection()
        if !featureEnabled("ferry.display.tags") { tags.dropPanel() }
        if !featureEnabled(LocalPreferences.expiringMessagesKey) { resetExpiry() }
        if !featureEnabled(LocalPreferences.autoCleanupKey) { closeAutoCleanup() }
        if !featureEnabled("ferry.display.inlineMedia"), let owner = playback.owner, !owner.local { playback.stop() }
    }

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
              canConfigureAutoCleanup, featureEnabled(LocalPreferences.autoCleanupKey) else { return }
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


    static let switchBusy = "Wait for the current transfer or change to finish, or cancel it first."

    /// Work that must finish (or be stopped) before leaving the timeline.
    var timelineBusy: Bool {
        agent.pending?.busy == true || forwardingMessage || isSending || exporting || isDownloading || !retracting.isEmpty || groups.busy || clear?.clearing == true
            || timelineEditor?.busy == true || autoCleanup?.working == .saving
    }

    /// Text survives a timeline switch; other pending work still needs a discard decision.
    var hasUnsentWork: Bool { !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || hasTransientUnsentWork }

    private var hasTransientUnsentWork: Bool {
        agent.media != nil || agent.pending?.unknown == true || replyDraft != nil || !files.isEmpty || voice.busy || camera.busy || preparingFiles
    }

    /// Read the shared catalog. A server without named timelines leaves the app on Default only.
    func openAgent(_ status: LocalAIStatus) {
        guard status.enabled, timelines.contains(where: { $0.id == status.timelineID }) else { return }
        requestTimeline(TimelineInfo(id: status.timelineID, name: status.timelineName, protected: true))
    }


    func loadTimelines() {
        // A plain feed server has no catalog route: the app stays on Default without asking.
        guard isActive, !localLock.locked, currentDevice != nil, catalogTicket == nil, !plainFeed else { return }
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

    /// Text stays with its original timeline. Busy work must finish first; queued files,
    /// replies and captures still need an explicit discard before leaving.
    func requestTimeline(_ target: TimelineInfo, preparing: Bool = false) {
        guard isActive, !localLock.locked, currentDevice != nil, target.id != timeline.id,
              let listed = timelines.first(where: { $0.id == target.id }) else { return }
        let next = TimelineInfo(id: listed.id, name: listed.name, protected: listed.protected || target.protected)
        if timelineBusy || preparing { timelineError = Self.switchBusy; return }
        guard persistComposerDraft() else { timelineError = draftStorageIssue; return }
        if hasTransientUnsentWork { pendingTimeline = next; timelineError = nil } else { openTimeline(next) }
    }

    func cancelTimelineSwitch() { pendingTimeline = nil }

    func confirmTimelineSwitch(preparing: Bool = false) {
        guard let target = pendingTimeline else { return }
        pendingTimeline = nil
        guard isActive, !localLock.locked, currentDevice != nil else { return }
        if timelineBusy || preparing { timelineError = Self.switchBusy; return }
        openTimeline(target)
    }

    /// Cancels all old content reads and starts an independently scoped feed.
    private func openTimeline(_ target: TimelineInfo) {
        guard let endpoint, let token, let scoped = try? endpoint.scoped(target.id) else { return }
        guard persistComposerDraft() else { timelineError = draftStorageIssue; return }
        let catalog = timelines
        let current = resetSession(endpoint: scoped, token: token)
        timeline = target; timelines = catalog
        retargetShares()
        restoreTimelineAtStart = false
        phase = .connecting
        Task { await authenticate(generation: current) }
    }

    func dismissTimelineNotice() { timelineNotice = nil; timelineError = nil }

    func canForward(_ message: MessagePayload) -> Bool {
        guard !plainFeed, currentHistoryRow(message) != nil,
              message.kind == .text || (supportsMessageForward && message.file != nil) else { return false }
        return timelines.contains { $0.id != timeline.id && (message.kind == .text || !$0.protected) }
    }

    func refreshForwardingDestinations() async throws {
        guard !plainFeed else { throw TransferIssue("Update the Ferry server to forward between timelines.") }
        let list = try await foreground { try await $0.timelines(endpoint: $1, token: $2) }
        timelines = list
    }

    func forwardingAgentStatus(to id: String) async throws -> LocalAIStatus {
        let status = try await foreground { try await $0.localAI(endpoint: $1, token: $2, enabled: nil, revision: nil) }
        guard status.timelineID == id else { throw TransferIssue("This timeline is no longer connected to an AI connector.") }
        return status
    }

    /// Explicit forwarding has its own operation; it never borrows or clears either timeline's draft.
    func forwardMessage(_ original: MessagePayload, to destination: TimelineInfo, requestID: String,
                        expectedBinding: String?, isCurrent: @escaping @MainActor () -> Bool = { true }) async throws -> MessageForwardOutcome {
        guard isCurrent(), !forwardingMessage, canForward(original), MessageForwardCopy.validSource(original),
              destination.id != timeline.id, original.kind == .text || !destination.protected else {
            throw TransferIssue("This message cannot be forwarded now.")
        }
        let current = generation, source = timeline.id
        forwardingMessage = true
        defer { if current == generation { forwardingMessage = false } }
        try await refreshForwardingDestinations()
        guard timelines.contains(where: { $0.id == source }),
              let target = timelines.first(where: { $0.id == destination.id }),
              target.protected == destination.protected,
              original.kind == .text || !target.protected else {
            throw TransferIssue("The destination changed or is no longer active. Refresh the timelines.")
        }
        let status: LocalAIStatus?
        if target.protected { status = try await forwardingAgentStatus(to: target.id) } else { status = nil }
        if let status {
            guard status.enabled, status.canOperate, status.online else {
                throw TransferIssue("The Agent must be enabled and online, and this device must be allowed to submit turns.")
            }
            guard status.revision == expectedBinding else {
                throw TransferIssue("The AI connector binding changed. Refresh and review the destination again.")
            }
        }
        guard let live = try await foreground({ try await $0.message(endpoint: $1, token: $2, sequence: original.sequence, liveOnly: true) }),
              MessageForwardCopy.matchesSource(live, original: original),
              !isRecalled(original.id), current == generation else {
            throw TransferIssue("The original changed or was deleted. Close and review it again.")
        }
        let body = try status.map {
            // Forwarded text is always literal, including a leading slash. It cannot choose a connector command.
            try IntegrationJSON.interactionBody(id: requestID, revision: $0.revision, kind: .prompt, text: original.text, callback: nil)
        }
        let copySupported = supportsMessageForward
        guard copySupported || original.kind == .text else {
            throw TransferIssue("Update the Ferry server to forward files between timelines.")
        }
        var dispatched = false
        do {
            let outcome: MessageForwardOutcome = try await foreground { client, endpoint, token in
                guard isCurrent() else { throw TransferIssue("The source view changed. Close and review the message again.") }
                let scoped = try endpoint.scoped(target.id)
                dispatched = true
                if let body {
                    let receipt = try await client.submitInteraction(endpoint: scoped, token: token, timeline: target.id,
                                                                     body: body, id: requestID)
                    return .agent(receipt)
                }
                let receipt: MessagePayload
                if copySupported {
                    receipt = try await client.forwardMessage(endpoint: scoped, token: token, sourceTimeline: source, original: original)
                } else {
                    receipt = try await client.forwardText(endpoint: scoped, token: token, text: original.text ?? "")
                }
                guard MessageForwardCopy.matchesReceipt(receipt, original: original) else {
                    throw FerryClient.ClientError.invalidResponse
                }
                return .shared
            }
            if case .agent(let receipt) = outcome { agentTurnAdmitted(receipt.id, timeline: target.id, submitted: true) }
            return outcome
        } catch {
            guard dispatched else { throw error }
            if Self.definiteRefusal(error) != nil || error as? FerryClient.ClientError == .unauthorized { throw error }
            return .uncertain(Self.readable(error), agentRequest: target.protected ? requestID : nil)
        }
    }

    func forwardingReceipt(_ id: String, timeline: String) async throws -> AIReceipt {
        let receipt = try await foreground {
            try await $0.interactionReceipt(endpoint: $1, token: $2, timeline: timeline, id: id)
        }
        agentTurnAdmitted(receipt.id, timeline: timeline, submitted: false)
        return receipt
    }

    // ---- Clear history ---------------------------------------------------------------------------

    func openClearHistory() {
        guard isActive, !localLock.locked, currentDevice != nil, clear == nil, timelineBefore != nil, !plainFeed, !hasUnsentWork, !timelineBusy else { return }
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
              detail.id == timeline.id, isActive, !localLock.locked, !timelineBusy, !hasUnsentWork else { return }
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

    static func messageCount(_ count: Int64) -> String { count == 1 ? "1 message" : "\(count) messages" }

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


    func settingsRequest<T: Sendable>(_ work: @escaping @MainActor (any FerryServicing, ServerEndpoint, String) async throws -> T) async throws -> T {
        try await foreground(work)
    }

    /// Server access settings belong to the session that opened Settings.
    func sharedAccess(password: String?) async throws -> Bool {
        try Task.checkCancellation()
        guard isActive, !localLock.locked, currentDevice != nil, let endpoint, let token else { throw CancellationError() }
        let current = generation
        do {
            // A submitted write belongs to this session, even when its view disappears.
            // A later read waits for it to settle; neither cancellation nor reopening replays it.
            if let pending = accessWrite {
                _ = await pending.task.result
                guard current == generation, isActive, !localLock.locked else { throw CancellationError() }
                try Task.checkCancellation()
                if accessWrite?.id == pending.id { accessWrite = nil }
            }
            let policy: AccessPolicy
            if let password {
                let id = UUID()
                let task = Task { [client] in
                    try await client.accessPolicy(endpoint: endpoint, token: token, password: password)
                }
                accessWrite = (id, task)
                defer { if accessWrite?.id == id { accessWrite = nil } }
                policy = try await task.value
            } else {
                policy = try await client.accessPolicy(endpoint: endpoint, token: token, password: nil)
            }
            guard current == generation, isActive, !localLock.locked else { throw CancellationError() }
            try Task.checkCancellation()
            return policy.password_required
        } catch {
            guard current == generation, isActive, !localLock.locked, !Task.isCancelled else { throw CancellationError() }
            if error as? FerryClient.ClientError == .unauthorized { handle(error, generation: current) }
            throw error
        }
    }

    /// The current session and its unsent work stay untouched until another server confirms a join.
    func beginServerChange() {
        guard isActive, !localLock.locked, !changingServer, !isSending, !preparingFiles,
              recallSelection?.isBusy != true else { return }
        newServerAddress = serverAddress; newDeviceName = deviceName; newAccessPassword = ""
        serverChangeError = nil; changingServer = true
    }

    private func retireServerChange() {
        serverChangeTicket = UUID()
        serverChangeTask?.cancel(); serverChangeTask = nil; serverChangeConnecting = false
    }

    func cancelServerChange() {
        retireServerChange()
        changingServer = false; newAccessPassword = ""; serverChangeError = nil
    }

    func confirmServerChange(expected: UUID? = nil) async {
        guard expected == nil || expected == serverChangeTicket else { return }
        guard changingServer, isActive, !localLock.locked, !serverChangeConnecting else { return }
        let target: ServerEndpoint
        do { target = try ServerEndpoint(newServerAddress) }
        catch { serverChangeError = error.localizedDescription; return }
        let password = newAccessPassword, name = newDeviceName, previous = endpoint?.origin
        let current = generation, ticket = UUID()
        serverChangeTicket = ticket; serverChangeConnecting = true; serverChangeError = nil
        let task = Task { [client] in try await client.join(endpoint: target, password: password, name: name) }
        serverChangeTask = task
        defer { if serverChangeTicket == ticket { serverChangeTask = nil; serverChangeConnecting = false } }
        do {
            let claim = try await task.value
            guard ticket == serverChangeTicket, current == generation, changingServer, isActive, !localLock.locked else { return }
            // Only the acknowledged replacement retires the original session and draft.
            let next = resetSession(endpoint: target, token: claim.token, retireDrafts: true)
            currentDevice = claim.device; deviceName = name; serverAddress = target.origin
            defaults.set(target.origin, forKey: Self.serverKey)
            do {
                try credentials.save(token: claim.token, for: target.origin)
                if let previous, previous != target.origin { try credentials.removeToken(for: previous) }
            } catch { credentialWarning = error.localizedDescription }
            accessPassword = ""; statusMessage = nil; phase = .connecting
            await authenticate(generation: next)
        } catch {
            guard ticket == serverChangeTicket, current == generation, changingServer, !Task.isCancelled else { return }
            serverChangeError = error.localizedDescription
        }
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
        _ = resetSession(endpoint: endpoint, token: nil, retireDrafts: true)
        phase = .setup
        statusMessage = removalError
    }

    func setActive(_ active: Bool) {
        if !active {
            pauseImagePreviews()
            fullImages = [:]
        }
        if !active { persistComposerDraft() }
        isActive = active
        if !active { interruptAgent() }
        if !active {
            tags.leaveConfirmation(); tags.dropPanel()
            closeAutoCleanup(); integrations.closeTokens(); cancelRevoke(); pendingTimeline = nil
            closeClearHistory(); closeTimelineEditor()
        }
        if !active {
            if voice.phase == .recording || voice.phase == .finishing { voice.cancel("Recording interrupted. The unfinished voice message was discarded.") }
            if camera.phase == .picking || camera.phase == .preparing { camera.cancel(); fileImportFailed(TransferIssue("Camera interrupted. Take the photo or video again.")) }
        }
        if !active { playback.stop(); earlierTask?.cancel(); exportTask?.cancel(); exportZIPTask?.cancel() }
        if !active { foregroundJobs.values.forEach { $0() }; groups.leaveConfirmation() }
        localLock.setActive(active)
        if active && !localLock.locked {
            outbox.reconnect()
            showShareOutcomes()
            resumeAgent()
            voice.startIfAuthorized(in: self); camera.advance(in: self)
            if token != nil && phase != .setup {
                startPolling()
                // A share relies on both without asking the server. Without an answer the last ones stay.
                loadTimelines()
                Task { _ = try? await readFileLimit() }
            } else { Task { await start() } }
        } else {
            pollTask?.cancel()
            pollTask = nil
            // Ferry does not transfer in the background. The upload in flight may still
            // have arrived, so it stays queued with the rest.
            if uploadingFile {
                sendError = "Send interrupted. Check the timeline before retrying the remaining files."
            } else if sendingFiles && !timeline.protected {
                sendError = "The files were sent. Check the timeline before sending your text again."
            }
            sendTask?.cancel()
            prepareTask?.cancel()
            downloadTasks.values.forEach { $0.cancel() }
            previewTasks.values.forEach { $0.cancel() }
            previewTasks = [:]; imageReads = [:]; imageReadTickets = [:]
            senderPhotoTasks.values.forEach { $0.cancel() }
            if recallSelection?.isBusy == true { cancelRecallSelection() }
        }
    }

    /// A transient inactive scene (such as a system picker) only shields the switcher.
    /// An actual background transition closes the local gate. Without one, a server change keeps
    /// what was typed (the new address is often copied from another app) and drops only its join.
    func didBackground() { voice.cancel(); camera.cancel(); if localLock.enabled { lockNow() } else { retireServerChange() } }

    func lockNow() {
        persistComposerDraft()
        interruptAgent()
        replyDraft = nil
        tags.dropPanel()
        closeAutoCleanup(); integrations.closeTokens(); cancelRevoke(); pendingTimeline = nil; closeClearHistory(); closeTimelineEditor()
        guard localLock.enabled else { return }
        // Manual locking must invalidate the validated disk set even without a scene transition.
        pauseImagePreviews()
        cancelServerChange()
        localLock.close()
        foregroundJobs.values.forEach { $0() }
        earlierTask?.cancel(); exportTask?.cancel(); exportZIPTask?.cancel()
        voice.cancel(); camera.cancel(); playback.stop()
        previewMemory = LinkPreviewMemory()
        groups.reset(); imageCopy.reset(); photoSave.reset()
        lastStorage = nil // Keep this session's probe deadline when the local gate closes.
        pollTask?.cancel(); pollTask = nil
        sendTask?.cancel(); prepareTask?.cancel()
        downloadTasks.values.forEach { $0.cancel() }
        previewTasks.values.forEach { $0.cancel() }
        previewTasks = [:]; imageReads = [:]; imageReadTickets = [:]
        senderPhotoTasks.values.forEach { $0.cancel() }
        images = [:]; fullImages = [:]; fullImageID = nil; imageCacheOrder = []; senderPhotos = [:]; accessPassword = ""
        if recallSelection?.isBusy == true { cancelRecallSelection() }
        else { recallSelection = nil }
    }

    func resumeAfterUnlock() async {
        guard isActive, !localLock.locked else { return }
        if token != nil { await authenticate(generation: generation) }
        else { await start() }
    }

    /// Rows read only server-generated thumbnails. Originals are admitted only by a selected gallery page.
    func loadImage(for message: MessagePayload) async { await loadImageRepresentation(for: message, full: false) }

    private func cancelImageRead(_ key: String) {
        imageReadTickets[key] = nil
        imageReads[key] = nil
        previewTasks.removeValue(forKey: key)?.cancel()
    }

    func loadFullImage(for message: MessagePayload) async {
        if fullImageID != message.id {
            if let old = fullImageID { cancelImageRead("full:" + old) }
            fullImageID = message.id
            fullImages = [:]
        }
        await loadImageRepresentation(for: message, full: true)
    }
    func releaseFullImage(_ id: String) {
        guard fullImageID == id else { return }
        cancelImageRead("full:" + id)
        fullImageID = nil
        fullImages = [:]
    }

    private func loadImageRepresentation(for message: MessagePayload, full: Bool) async {
        let key = full ? "full:" + message.id : message.id
        // A read ends with the row that started it, for example when that row joins a group. Whoever else
        // shows the image waits for it, then reads the image itself if that left none.
        while let read = imageReads[key] {
            await read.value
            if imageReads[key] == read { imageReads[key] = nil }
            if Task.isCancelled { return }
        }
        guard let file = message.file, file.canPreview, isActive, !localLock.locked,
              (full ? fullImages[message.id] : images[message.id]) == nil, let endpoint, let token else { return }
        let ticket = UUID(), current = generation
        imageReadTickets[key] = ticket
        let read = Task { await readImage(for: message, file: file, full: full, key: key, ticket: ticket,
                                          generation: current, endpoint: endpoint, token: token) }
        imageReads[key] = read
        await withTaskCancellationHandler { await read.value } onCancel: { read.cancel() }
    }

    private func readImage(for message: MessagePayload, file: FileInfo, full: Bool, key: String, ticket readTicket: UUID,
                           generation current: UUID, endpoint: ServerEndpoint, token: String) async {
        defer {
            if current == generation, imageReadTickets[key] == readTicket {
                imageReads[key] = nil; previewTasks[key] = nil; imageReadTickets[key] = nil
            }
        }
        func live() -> Bool {
            current == generation && imageReadTickets[key] == readTicket && isActive && !localLock.locked && !Task.isCancelled &&
                messageStates[message.id] != .retracted && (!full || fullImageID == message.id)
        }
        do {
            try await imagePreviewReads.read(priority: full) {
                guard live() else { throw CancellationError() }
                let task = Task { [client] in
                    if full { return try await client.attachment(endpoint: endpoint, token: token, file: file) }
                    return try await client.thumbnail(endpoint: endpoint, token: token, message: message)
                }
                previewTasks[key] = task
                defer { if current == generation, imageReadTickets[key] == readTicket { previewTasks[key] = nil } }
                let data = try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
                if full {
                    guard data.count <= file.previewByteLimit, Int64(data.count) == file.size else { throw FerryClient.ClientError.invalidResponse }
                } else if data.count > ImagePreviewDisk.maximumEntry { throw FerryClient.ClientError.invalidResponse }
                let decoded = await ImageSample.decodeInBackground(data, maxPixel: full ? 1600 : ImagePreviewDisk.maximumEdge)
                guard live() else { return }
                let image = decoded.map { UIImage(cgImage: $0) }
                if full { fullImages[message.id] = .some(image) }
                else { rememberImage(image, for: message.id) }
            }
        } catch {
            guard live() else { return }
            if full { fullImages[message.id] = .some(.none) }
            else { rememberImage(nil, for: message.id) }
        }
    }

    func showImage(_ id: String) { shownImages[id, default: 0] += 1 }
    func hideImage(_ id: String) {
        guard let count = shownImages[id] else { return }
        shownImages[id] = count > 1 ? count - 1 : nil
        trimImages()
    }

    /// Eviction only touches rows already released by the virtualized list, never rendered messages.
    private func rememberImage(_ image: UIImage?, for id: String) {
        images[id] = .some(image)
        imageCacheOrder.removeAll { $0 == id }; imageCacheOrder.append(id)
        trimImages()
    }
    private func trimImages() {
        func cost(_ key: String) -> Int {
            guard let value = images[key] ?? nil, let pixels = value.cgImage else { return 0 }
            return pixels.bytesPerRow * pixels.height
        }
        var bytes = imageCacheOrder.reduce(0) { $0 + cost($1) }, evicted = Set<String>()
        for key in imageCacheOrder where shownImages[key] == nil {
            guard bytes > Self.imageCacheBytes || imageCacheOrder.count - evicted.count > 64 else { break }
            bytes -= cost(key); images.removeValue(forKey: key); evicted.insert(key)
        }
        imageCacheOrder.removeAll(where: evicted.contains)
    }

    private func pauseImagePreviews() {
        imageReconciliation?.cancel()
        imageReconciliation = nil
        nextImageReconciliation = nil
        client.pauseImagePreviews()
    }

    private func reconcileImagePreviewsIfDue(generation current: UUID, endpoint: ServerEndpoint, token: String) {
        guard supportsImagePreviews, imageReconciliation == nil,
              nextImageReconciliation.map({ storageClock.now >= $0 }) ?? true else { return }
        let ids = Set(images.keys).union(fullImages.keys)
        imageReconciliation = Task { [weak self, client] in
            defer { if !Task.isCancelled { self?.imageReconciliation = nil } }
            let removed = try? await client.reconcileImagePreviews(endpoint: endpoint, token: token, ids: ids)
            guard let self, current == generation, isActive, !localLock.locked, !Task.isCancelled else { return }
            // A failed attempt leaves the disk cache unadmitted and is retried by the poll.
            guard let removed else { imageValidationFailed = true; return }
            if imageValidationFailed {
                // Images that failed while validation was unavailable load again.
                let failed = Set(images.filter { $0.value == nil }.keys)
                failed.forEach { images.removeValue(forKey: $0) }
                imageCacheOrder.removeAll(where: failed.contains)
                imageValidationFailed = false
            }
            for id in removed {
                cancelImageRead(id); cancelImageRead("full:" + id)
                images.removeValue(forKey: id)
                // The open page has resolved as unavailable, rather than loading without a request.
                if fullImageID == id { fullImages[id] = .some(.none) }
                else { fullImages.removeValue(forKey: id) }
            }
            imageCacheOrder.removeAll(where: removed.contains)
            nextImageReconciliation = storageClock.now.advanced(by: .seconds(60))
        }
    }

    /// A disk-backed download remains alive only while the native exporter owns it.
    func fileDownload(for message: MessagePayload) async -> TransferFile? {
        guard isActive, !localLock.locked, let file = message.file, let endpoint, let token else { return nil }
        let current = generation, ticket = UUID()
        let task = Task { [client] in try await client.download(endpoint: endpoint, token: token, file: file) }
        downloadTasks[ticket] = task
        defer { if current == generation { downloadTasks[ticket] = nil } }
        do {
            let result = try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
            guard current == generation, isActive, !localLock.locked, !Task.isCancelled, messageStates[message.id] != .retracted else { return nil }
            return result
        } catch {
            guard current == generation, isActive, !localLock.locked, !Task.isCancelled else { return nil }
            if error as? FerryClient.ClientError == .unauthorized { handle(error, generation: current) }
            else { sendError = error.localizedDescription }
            return nil
        }
    }

    func shareProfile(photo: Bool = true, name: Bool = true) {
        guard currentDevice != nil, isActive, !localLock.locked else { return }
        profilePhotoDirty = profilePhotoDirty || (photo && supportsSenderPhotos)
        profileNameDirty = profileNameDirty || (name && supportsSenderNames)
        guard profilePhotoDirty || profileNameDirty else { return }
        guard profileSyncTask == nil else { return }
        let current = generation
        profileSyncTask = Task {
            defer {
                if current == generation {
                    profileSyncTask = nil
                    if profileNameDirty || profilePhotoDirty { shareProfile(photo: false, name: false) }
                }
            }
            while current == generation, isActive, !localLock.locked, !Task.isCancelled, let device = currentDevice,
                  profileNameDirty || profilePhotoDirty {
                let name = profileNameDirty, photo = profilePhotoDirty
                profileNameDirty = false; profilePhotoDirty = false
                do {
                    if name {
                        let alias = (defaults.string(forKey: LocalPreferences.aliasKey) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                        try await foreground { try await $0.setDeviceName(endpoint: $1, token: $2, device: device.id, name: alias.isEmpty ? nil : alias) }
                    }
                    if photo {
                        let bytes = defaults.data(forKey: LocalPreferences.photoKey).flatMap { $0.isEmpty ? nil : $0 }
                        try await foreground { try await $0.setDevicePhoto(endpoint: $1, token: $2, device: device.id, jpeg: bytes) }
                    }
                    guard current == generation else { return }
                    profileShareIssue = nil
                } catch {
                    guard current == generation, isActive, !localLock.locked, !Task.isCancelled else { return }
                    profileShareIssue = "Saved on this device, but the server profile was not updated: \(error.localizedDescription)"
                }
            }
        }
    }

    func senderPhoto(for message: MessagePayload) -> UIImage? {
        guard let id = message.senderID, let revision = message.senderPhoto else { return nil }
        return senderPhotos[id + ":" + revision] ?? nil
    }

    func loadSenderPhoto(for message: MessagePayload) async {
        guard isActive, !localLock.locked, supportsSenderPhotos, let id = message.senderID, let revision = message.senderPhoto,
              let endpoint, let token else { return }
        let key = id + ":" + revision, current = generation
        guard senderPhotos[key] == nil, senderPhotoTasks[key] == nil else { return }
        let task = Task { [client] in try await client.devicePhoto(endpoint: endpoint, token: token, device: id) }
        senderPhotoTasks[key] = task
        defer { if current == generation { senderPhotoTasks[key] = nil } }
        do {
            let data = try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
            let image = await ImageSample.decodeInBackground(data, maxPixel: 96)
            guard current == generation, isActive, !localLock.locked, !Task.isCancelled else { return }
            senderPhotos[key] = image.map { UIImage(cgImage: $0) }
            let retained = Set((messages + Array(historyRecords.values)).compactMap { row -> String? in
                guard let device = row.senderID, let revision = row.senderPhoto else { return nil }
                return device + ":" + revision
            })
            senderPhotos = senderPhotos.filter { retained.contains($0.key) }

        } catch {
            guard current == generation, isActive, !localLock.locked, !Task.isCancelled else { return }
            senderPhotos[key] = UIImage?.none
        }
    }

    func connectedDevices() async throws -> [ConnectedDevice] {
        try await foreground { try await $0.devices(endpoint: $1, token: $2) }
    }

    var storageSession: UUID? {
        phase == .connected && currentDevice != nil && isActive && !localLock.locked ? generation : nil
    }

    var serverStorage: ServerStorage? {
        guard storageSession != nil, let storageNotBefore, storageClock.now < storageNotBefore else { return nil }
        return lastStorage
    }

    // A session owns the one-minute budget and the read itself. Reserve before awaiting so reopening the
    // view or failed requests cannot make it probe repeatedly. The read is not the asking view's child:
    // SwiftUI starts and cancels the menu's task twice as it presents, and the copy that stays waits for
    // the reservation, so a read cancelled with its view would leave the meter unknown for a minute.
    func refreshServerStorageIfDue(session: UUID) async throws -> ContinuousClock.Instant {
        try Task.checkCancellation()
        guard storageSession == session else { throw CancellationError() }
        let now = storageClock.now
        if let storageNotBefore, now < storageNotBefore { return storageNotBefore }
        let reservation = now.advanced(by: Self.storageInterval)
        storageNotBefore = reservation; lastStorage = nil
        let sample: ServerStorage? = try? await Task {
            try await self.foreground { client, endpoint, token in
                guard self.storageSession == session else { throw CancellationError() }
                // An optional storage failure is an unknown reading, not a conversation failure:
                // swallowed here, before `foreground` could treat a 401 as a revoked session.
                return try? await client.serverStorage(endpoint: endpoint, token: token)
            }
        }.value
        guard storageSession == session, storageNotBefore == reservation else { throw CancellationError() }
        lastStorage = sample
        let next = storageClock.now.advanced(by: Self.storageInterval)
        storageNotBefore = next
        try Task.checkCancellation()
        return next
    }

    func readFileLimit() async throws -> Int64 {
        let current = generation
        if let pending = fileLimitWrite {
            _ = await pending.task.result
            guard current == generation else { throw CancellationError() }
            if fileLimitWrite?.id == pending.id { fileLimitWrite = nil }
        }
        let value = try await foreground { try await $0.fileLimit(endpoint: $1, token: $2) }
        maxFileBytes = value
        publishShareConnection()
        return value
    }

    func saveFileLimit(_ bytes: Int64) async throws -> Int64 {
        try Task.checkCancellation()
        guard fileLimitWrite == nil else { throw TransferIssue("Wait for the maximum file size change to finish.") }
        let expected = maxFileBytes, current = generation, id = UUID()
        let task = Task { try await self.foreground { try await $0.setFileLimit(endpoint: $1, token: $2, bytes: bytes, expected: expected) } }
        fileLimitWrite = (id, task)
        defer { if fileLimitWrite?.id == id { fileLimitWrite = nil } }
        let value = try await task.value
        guard current == generation else { throw CancellationError() }
        maxFileBytes = value
        publishShareConnection()
        try Task.checkCancellation()
        return value
    }

    func readImageLimit() async throws -> Int64 {
        guard supportsImageLimit else { throw TransferIssue("Update the Ferry server to change maximum image size.") }
        let current = generation
        if let pending = imageLimitWrite {
            _ = await pending.task.result
            guard current == generation else { throw CancellationError() }
            if imageLimitWrite?.id == pending.id { imageLimitWrite = nil }
        }
        imageLimitRevision &+= 1
        let revision = imageLimitRevision
        let value = try await foreground { try await $0.imageLimit(endpoint: $1, token: $2) }
        guard revision == imageLimitRevision else { throw CancellationError() }
        guard ImageLimitFormat.valid(value) else { throw FerryClient.ClientError.invalidResponse }
        maxImageBytes = value
        return value
    }

    func saveImageLimit(_ bytes: Int64) async throws -> Int64 {
        try Task.checkCancellation()
        guard supportsImageLimit, ImageLimitFormat.valid(bytes) else { throw TransferIssue(ImageLimitFormat.rangeMessage) }
        guard imageLimitWrite == nil else { throw TransferIssue("Wait for the maximum image size change to finish.") }
        let current = generation, expected = maxImageBytes, id = UUID()
        imageLimitRevision &+= 1
        let task = Task { try await self.foreground { try await $0.setImageLimit(endpoint: $1, token: $2, bytes: bytes, expected: expected) } }
        imageLimitWrite = (id, task)
        defer { if imageLimitWrite?.id == id { imageLimitWrite = nil } }
        let value = try await task.value
        guard current == generation else { throw CancellationError() }
        guard value == bytes else { throw FerryClient.ClientError.invalidResponse }
        maxImageBytes = value
        try Task.checkCancellation()
        return value
    }

    /// Reads or sets the server-wide link preview switch; the server's answer is the new state.
    func refreshLinkPreviews(set enabled: Bool? = nil) async throws {
        let current = generation
        let value = try await foreground { client, endpoint, token in
            if let enabled { return try await client.setLinkPreviews(endpoint: endpoint, token: token, enabled: enabled) }
            return try await client.linkPreviews(endpoint: endpoint, token: token)
        }
        guard current == generation else { throw CancellationError() }
        linkPreviews = value
    }

    /// Own every foreground request, so a view or lifecycle exit cancels its transport.
    private func foreground<T: Sendable>(_ request: @escaping @MainActor (any FerryServicing, ServerEndpoint, String) async throws -> T) async throws -> T {
        try Task.checkCancellation()
        guard isActive, !localLock.locked, currentDevice != nil, let endpoint, let token else { throw CancellationError() }
        let current = generation, id = UUID()
        let task = Task { [client] in
            try Task.checkCancellation()
            guard current == self.generation, self.isActive, !self.localLock.locked else { throw CancellationError() }
            return try await request(client, endpoint, token)
        }
        foregroundJobs[id] = { task.cancel() }
        defer { foregroundJobs.removeValue(forKey: id) }
        do {
            let result = try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
            guard current == generation, isActive, !localLock.locked, !Task.isCancelled, !task.isCancelled else { throw CancellationError() }
            return result
        } catch {
            guard current == generation, isActive, !localLock.locked, !Task.isCancelled, !task.isCancelled else { throw CancellationError() }
            if error as? FerryClient.ClientError == .unauthorized { handle(error, generation: current) }
            throw error
        }
    }

    private func resetSession(endpoint: ServerEndpoint, token: String?, retireDrafts: Bool = false) -> UUID {
        pauseImagePreviews()
        supportsImagePreviews = false
        if retireDrafts, let previousEndpoint = self.endpoint, let previousToken = self.token {
            client.retireImagePreviews(endpoint: previousEndpoint, token: previousToken)
        }
        closeComposerDraft(retiring: retireDrafts)
        resetAgent()
        rememberNotificationCursor()
        if self.endpoint?.origin != endpoint.origin || self.token != token {
            notificationRoute = nil
            notifier.clear()
            awaitedTurn = nil; endAgentWait()
            NotifyCursors.clear(defaults)
            FerryBackgroundRefresh.cancel()
        }
        replyDraft = nil; supportsReplies = false; supportsReplyGroups = false
        resetExpiry(); resetAutoCleanup(); tags.reset()
        closeDevices()
        editorJob?.cancel(); editorJob = nil; timelineEditor = nil; addedTimeline = nil
        timeline = .defaultTimeline; timelines = []; pendingTimeline = nil; timelineError = nil; timelineNotice = nil
        clear = nil; catalogTicket = nil
        lastStorage = nil; storageNotBefore = nil
        foregroundJobs.values.forEach { $0() }
        exportTask?.cancel(); exportZIPTask?.cancel(); exportTask = nil; exportZIPTask = nil
        voice.cancel(); camera.cancel(); playback.stop()
        previewMemory = LinkPreviewMemory()
        groups.reset(); imageCopy.reset(); photoSave.reset()
        cancelServerChange()
        pollTask?.cancel()
        pollTask = nil
        sendTask?.cancel()
        sendTask = nil
        prepareTask?.cancel()
        prepareTask = nil
        generation = UUID()
        downloadTasks.values.forEach { $0.cancel() }; downloadTasks = [:]
        previewTasks.values.forEach { $0.cancel() }; previewTasks = [:]
        maxFileBytes = SelectedFile.maximumBytes
        maxImageBytes = ImageLimitFormat.defaultBytes; supportsImageLimit = false
        imageSendReport = ImageSendReport()
        linkPreviews = false
        supportsSenderNames = false; supportsSenderPhotos = false
        profileSyncTask?.cancel(); profileSyncTask = nil; profileNameDirty = false; profilePhotoDirty = false
        senderPhotoTasks.values.forEach { $0.cancel() }; senderPhotoTasks = [:]; senderPhotos = [:]; profileShareIssue = nil
        self.endpoint = endpoint
        self.token = token
        sessionConfirmed = false
        restoreTimelineAtStart = true
        currentDevice = nil
        messages = []
        images = [:]; fullImages = [:]; fullImageID = nil; imageCacheOrder = []
        imagePreviewReads = PreviewReadLane()
        imageReads = [:]; imageReadTickets = [:]
        cursor = 0
        retractionCursor = 0
        usesPagedHistory = false; timelineBefore = nil; plainFeed = false; unknownStarRevision = 0
        earlierTask?.cancel(); earlierTask = nil
        favoriteCursor = 0; favorites = [:]; supportsFavorites = false; starring = []
        historyRecords = [:]
        editCursor = 0; pendingEdits = [:]; supportsTextEdits = false
        supportsPreviewDismissal = false
        supportsTextHistory = false
        supportsMessageForward = false
        editTasks.values.forEach { $0.cancel() }; editTasks = [:]
        messageStates = [:]
        retracting = []
        recallSelection = nil
        integrations.reset()
        isSending = false; forwardingMessage = false
        upload = nil; cancellingUpload = false; uploadTicket = UUID()
        files = []
        sendError = nil
        credentialWarning = nil
        if retireDrafts {
            outbox.remove(outbox.items())
            publishShareConnection()
        }
        showShareOutcomes() // Only those of the sign-in that is open now.
        return generation
    }

    /// Only an authenticated cold start may restore the local navigation preference.
    /// A missing room falls back to Default; transport failures keep the preference for retry.
    private func restoreLastTimeline(device: Device, endpoint: ServerEndpoint, token: String, supportsHistory: Bool,
                                     generation current: UUID) async throws {
        guard restoreTimelineAtStart else { return }
        let saved = TimelineSelection.read(defaults, origin: endpoint.origin, device: device.id)
        if supportsHistory, notificationRoute == nil, !unboundDraftChanged, let saved, saved != "default" {
            let list: [TimelineInfo]
            do { list = try await client.timelines(endpoint: endpoint, token: token) }
            catch let error as FerryAPIError where error.status == 404 { list = [] }
            guard current == generation, isActive, !localLock.locked, !Task.isCancelled else { throw CancellationError() }
            // A draft or notification created while the catalog was loading is
            // newer than the navigation hint and must keep its own destination.
            if notificationRoute == nil, !unboundDraftChanged {
                timeline = list.first(where: { $0.id == saved }) ?? .defaultTimeline
                timelines = list
                self.endpoint = try endpoint.scoped(timeline.id)
            }
        }
        restoreTimelineAtStart = false
    }

    private func authenticate(generation current: UUID) async {
        guard current == generation, isActive, !localLock.locked, let endpoint, let token else { return }
        let imageRevision = imageLimitRevision
        do {
            let info = try await client.sessionInfo(endpoint: endpoint, token: token)
            guard current == generation, isActive, !localLock.locked else { return }
            if !sessionConfirmed {
                try await restoreLastTimeline(device: info.device, endpoint: endpoint, token: token,
                                              supportsHistory: info.supportsHistory, generation: current)
                guard current == generation, isActive, !localLock.locked else { return }
                usesPagedHistory = info.supportsHistory; plainFeed = !info.supportsHistory
            }
            let newlyConfirmed = !sessionConfirmed
            sessionConfirmed = true
            TimelineSelection.save(timeline.id, in: defaults, origin: endpoint.origin, device: info.device.id)
            currentDevice = info.device
            restoreComposerDraft()
            loadTimelines()
            let limit = maxFileBytes
            maxFileBytes = info.max_file_bytes.flatMap { FileLimitFormat.valid($0) ? $0 : nil } ?? SelectedFile.maximumBytes
            if newlyConfirmed || maxFileBytes != limit { publishShareConnection() }
            supportsImageLimit = info.supportsImageLimit
            supportsImagePreviews = info.supportsImagePreviews
            if imageRevision == imageLimitRevision {
                maxImageBytes = info.max_image_bytes.flatMap { ImageLimitFormat.valid($0) ? $0 : nil } ?? ImageLimitFormat.defaultBytes
            }
            linkPreviews = info.link_previews ?? false
            supportsSenderNames = info.senderNames; supportsSenderPhotos = info.senderPhotos
            supportsReplies = info.replies; supportsReplyGroups = info.replyGroups
            supportsPreviewDismissal = info.supportsPreviewDismissal
            supportsTextHistory = info.supportsTextHistory
            supportsMessageForward = info.supportsMessageForward
            shareProfile(photo: defaults.object(forKey: LocalPreferences.photoKey) != nil,
                         name: defaults.object(forKey: LocalPreferences.aliasKey) != nil)
            phase = .connected
            statusMessage = nil
            await refreshMessages(generation: current)
            startPolling()
        } catch is CancellationError {
            return
        } catch let error as URLError where error.code == .cancelled {
            return
        } catch {
            handle(error, generation: current)
            if current == generation { startPolling() }
        }
    }

    private func startPolling() {
        guard isActive, !localLock.locked, pollTask == nil, token != nil else { return }
        let current = generation
        pollTask = Task { [weak self] in
            while !Task.isCancelled {
                guard let self else { return }
                if !sessionConfirmed {
                    await authenticate(generation: current)
                    if !sessionConfirmed { try? await Task.sleep(for: .seconds(2)) }
                    continue
                }
                let more = await refreshMessages(generation: current)
                if more { await Task.yield() }
                else { try? await Task.sleep(for: .seconds(2)) }
            }
        }
    }

    @discardableResult
    private func refreshMessages(generation current: UUID) async -> Bool {
        refreshAgentIfDue()
        guard current == generation, isActive, !localLock.locked, let endpoint, let token else { return false }
        reconcileImagePreviewsIfDue(generation: current, endpoint: endpoint, token: token)
        do {
            if usesPagedHistory && timelineBefore == nil {
                do {
                    let snapshot = try await client.history(endpoint: endpoint, token: token, favorites: false, before: 0)
                    guard current == generation, isActive, !localLock.locked, !Task.isCancelled else { return false }
                    tags.noteSnapshot(snapshot, initial: true, model: self)
                    append(snapshot.results.messages)
                    followSenderProfiles(snapshot.results.messages)
                    snapshot.results.favorite_changes.forEach(mergeFavorite)
                    timelineBefore = snapshot.results.next_before
                    cursor = max(cursor, snapshot.next_cursor)
                    retractionCursor = max(retractionCursor, snapshot.next_retraction_cursor)
                    editCursor = max(editCursor, snapshot.next_edit_cursor)
                    favoriteCursor = max(favoriteCursor, snapshot.next_favorite_cursor)
                    supportsFavorites = true; supportsTextEdits = true
                    return true
                } catch FerryClient.ClientError.plainFeedOnly {
                    usesPagedHistory = false; plainFeed = true; tags.noteUnavailable()
                }
            }
            let tagMark = tags.cursor
            let page = try await client.messages(endpoint: endpoint, token: token, after: cursor, afterRetraction: retractionCursor, afterEdit: editCursor, afterFavorite: favoriteCursor, liveOnly: !plainFeed, afterTag: tagMark)
            guard current == generation, isActive, !localLock.locked, !Task.isCancelled else { return false }
            if let tagMark, (!page.hasTagStream || page.nextTagCursor < tagMark) { throw FerryClient.ClientError.invalidResponse }
            supportsTextEdits = page.supportsEdits
            supportsFavorites = page.supportsFavorites
            for change in page.favorites {
                if change.favorite && !messages.contains(where: { $0.id == change.id }) && historyRecords[change.id] == nil && change.sequence > (favorites[change.id]?.sequence ?? 0) { unknownStarRevision &+= 1 }
                mergeFavorite(change)
            }
            let more = page.hasMore(after: cursor, afterRetraction: retractionCursor, afterEdit: editCursor, afterFavorite: favoriteCursor) || tagMark.map { page.hasTagBacklog(after: $0) } == true
            page.retractedIDs.forEach(removeMessage)
            tags.notePage(page, model: self)
            append(page.messages)
            append(page.edits, allowInsert: false)
            followSenderProfiles(page.messages + page.edits)
            cursor = max(cursor, page.nextCursor)
            retractionCursor = max(retractionCursor, page.nextRetractionCursor)
            editCursor = max(editCursor, page.nextEditCursor)
            favoriteCursor = max(favoriteCursor, page.nextFavoriteCursor)
            if !usesPagedHistory && !more { timelineBefore = 0 }
            phase = .connected
            statusMessage = nil
            return more
        } catch is CancellationError {
            return false
        } catch let error as URLError where error.code == .cancelled {
            return false
        } catch {
            guard current == generation, isActive, !localLock.locked, !Task.isCancelled else { return false }
            pauseImagePreviews()
            handle(error, generation: current)
        }
        return false
    }

    /// The server resolves a sender's name and photo when it reads a row, and each row is read once. The latest
    /// read is current, so earlier rows follow it instead of showing one person under two names. This device's
    /// own rows keep `ownReceipt`'s rule.
    private func followSenderProfiles(_ rows: [MessagePayload]) {
        var latest: [String: MessagePayload] = [:]
        for row in rows { if let id = row.senderID, id != currentDevice?.id { latest[id] = row } }
        guard !latest.isEmpty else { return }
        for index in messages.indices {
            let row = messages[index]
            guard let id = row.senderID, let source = latest[id],
                  row.senderDisplayName != source.senderDisplayName || row.senderPhoto != source.senderPhoto else { continue }
            messages[index] = row.withSenderProfile(id: id, name: source.senderDisplayName, photo: source.senderPhoto)
        }
        for key in Array(historyRecords.keys) {
            guard let row = historyRecords[key], let id = row.senderID, let source = latest[id] else { continue }
            historyRecords[key] = row.withSenderProfile(id: id, name: source.senderDisplayName, photo: source.senderPhoto)
        }
    }

    /// Legacy POST receipts omit profiles. Local preferences already supply this device's own
    /// choices; retain its last known shared profile until the modern feed confirms this row.
    private func ownReceipt(_ message: MessagePayload) -> MessagePayload {
        guard message.senderID == nil, let device = currentDevice, ProfileIdentity.validID(device.id) else { return message }
        let previous = messages.first { $0.id == message.id && $0.senderID == device.id }
            ?? messages.last { $0.senderID == device.id }
        return message.withSenderProfile(id: device.id, name: previous?.senderDisplayName, photo: previous?.senderPhoto)
    }

    /// Edits update a row in place. Older polls and upload receipts cannot overwrite a newer version;
    /// deletion tombstones always win. An edit received before its original waits for that timeline row.
    private func append(_ incoming: [MessagePayload], allowInsert: Bool = true) {
        defer { for row in messages { noteMenu(row) } }
        tags.absorb(incoming, mark: 0, model: self)
        var fresh: [MessagePayload] = []
        for message in incoming {
            switch messageStates[message.id] {
            case nil where allowInsert:
                let pending = pendingEdits.removeValue(forKey: message.id)
                messageStates[message.id] = .visible
                fresh.append(pending.flatMap { $0.sequence == message.sequence && $0.editSequence > message.editSequence ? $0 : nil } ?? message)
            case nil:
                if message.editSequence > (pendingEdits[message.id]?.editSequence ?? -1) { pendingEdits[message.id] = message }
                if let old = historyRecords[message.id], message.editSequence > old.editSequence {
                    historyRecords[message.id] = message
                }
            case .visible:
                // Seen again (a send confirmation, a poll, an edit receipt): keep the newest text.
                guard let index = messages.firstIndex(where: { $0.id == message.id }) else { continue }
                let old = messages[index]
                guard message.sequence == old.sequence else { continue }
                var newest = message.editSequence > old.editSequence ? message : old
                // A feed read can refresh a profile without changing the text's edit sequence.
                // Conversely, a legacy receipt cannot erase an already known shared profile.
                if let id = message.senderID {
                    newest = newest.withSenderProfile(id: id, name: message.senderDisplayName, photo: message.senderPhoto)
                } else if let id = old.senderID {
                    newest = newest.withSenderProfile(id: id, name: old.senderDisplayName, photo: old.senderPhoto)
                }
                messages[index] = newest
            case .retracted:
                continue
            }
        }
        fresh.sort { $0.sequence < $1.sequence }
        guard let first = fresh.first else { return }
        // A send confirmation can reach us before a poll with older messages.
        let overlaps = messages.last.map { $0.sequence > first.sequence } ?? false
        messages.append(contentsOf: fresh)
        if overlaps { messages.sort { $0.sequence < $1.sequence } }
    }

    func isFavorite(_ id: String) -> Bool { favorites[id]?.favorite == true }

    private func mergeFavorite(_ change: FavoriteChange) {
        guard messageStates[change.id] != .retracted, change.sequence > (favorites[change.id]?.sequence ?? 0) else { return }
        favorites[change.id] = change
    }

    func favoriteRemoval(for message: MessagePayload) -> FavoriteRemoval? {
        FavoriteRemoval(messageID: message.id, star: favorites[message.id], session: sessionID)
    }

    func setFavorite(_ message: MessagePayload, value: Bool, confirmation: FavoriteRemoval? = nil,
                     in context: MessageActionContext? = nil) async {
        guard supportsFavorites, !starring.contains(message.id), messageStates[message.id] != .retracted,
              context.map({ $0.contains(message, in: self) }) ?? isCurrentHit(message) else { return }
        if !value {
            guard let confirmation, confirmation.applies(star: favorites[message.id], listed: context.map({ $0.contains(message, in: self) }) ?? (messages.contains { $0.id == message.id } || historyRecords[message.id] != nil), session: sessionID) else { return }
        }
        let current = generation
        starring.insert(message.id)
        defer { if current == generation { starring.remove(message.id) } }
        do {
            let change = try await foreground { client, endpoint, token in
                guard context.map({ $0.contains(message, in: self) }) ?? self.isCurrentHit(message) else { throw CancellationError() }
                return try await client.setFavorite(endpoint: endpoint, token: token, id: message.id, value: value)
            }
            guard current == generation else { return }
            mergeFavorite(change)
        } catch {
            guard current == generation, !Task.isCancelled else { return }
            sendError = "Could not update favorite: \(error.localizedDescription)"
        }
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
        guard !exporting else { throw TransferIssue("Another export is still finishing.") }
        let current = generation
        let task = Task {
            try await ArchiveExport.shared.run(folder: folder) { after, revision in
                try await self.foreground { try await $0.manifest(endpoint: $1, token: $2, after: after, revision: revision) }
            } fetch: { id, file in
                let info = FileInfo(name: "attachment", mediaType: "application/octet-stream", size: file.size, downloadURL: file.download_url)
                return try await self.foreground { try await $0.download(endpoint: $1, token: $2, file: info) }
            } progress: { if current == self.generation && self.isActive && !self.localLock.locked { progress($0) } }
        }
        exportTask = task
        defer { if current == generation { exportTask = nil } }
        return try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
    }

    static func cancelled(_ error: Error) -> Bool {
        error is CancellationError || (error as? URLError)?.code == .cancelled
    }

    func exportZip(progress: @escaping @MainActor @Sendable (Int64) -> Void) async throws -> TransferFile {
        guard !exporting else { throw TransferIssue("Another export is still finishing.") }
        let current = generation
        let task = Task {
            let page = try await self.foreground { try await $0.manifest(endpoint: $1, token: $2, after: 0, revision: nil) }
            return try await self.foreground { client, endpoint, token in
                try await client.exportZip(endpoint: endpoint, token: token, name: "Ferry-\(page.archive_id).zip") { bytes in
                    Task { @MainActor in if current == self.generation && self.isActive && !self.localLock.locked { progress(bytes) } }
                }
            }
        }
        exportZIPTask = task
        defer { if current == generation { exportZIPTask = nil } }
        return try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
    }

    func linkPreview(for message: MessagePayload, url: String, session: UUID) async throws -> LinkPreviewPayload {
        let result = try await foreground { client, endpoint, token in
            try await self.previewReads.read {
                guard session == self.generation, self.isActive, !self.localLock.locked, !self.plainFeed,
                      self.linkPreviews,
                      !self.retracting.contains(message.id), self.isCurrentHit(message) else { throw CancellationError() }
                return try await client.linkPreview(endpoint: endpoint, token: token, id: message.id, url: url)
            }
        }
        guard session == generation, linkPreviews,
              !retracting.contains(message.id), isCurrentHit(message) else { throw CancellationError() }
        return result
    }

    func playbackURL(for message: MessagePayload, session: UUID) async throws -> URL {
        guard let file = message.file, file.playbackKind != nil else { throw FerryClient.ClientError.invalidResponse }
        func stillListed() -> Bool {
            let current = messages.first { $0.id == message.id } ?? historyRecords[message.id]
            return session == generation && !retracting.contains(message.id) && !isRecalled(message.id) && current?.file == file
        }
        let url = try await foreground { client, endpoint, token in
            guard stillListed() else { throw CancellationError() }
            return try await client.playbackURL(endpoint: endpoint, token: token, id: message.id, file: file)
        }
        guard stillListed() else { throw CancellationError() }
        return url
    }

    func loadEarlier() async throws {
        guard let before = timelineBefore, before > 0, earlierTask == nil, !plainFeed else { return }
        let current = generation
        let task = Task { try await self.foreground { try await $0.history(endpoint: $1, token: $2, favorites: false, before: before) } }
        earlierTask = task
        defer { if current == generation { earlierTask = nil } }
        let snapshot = try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
        guard current == generation, !Task.isCancelled else { throw CancellationError() }
        tags.noteSnapshot(snapshot, initial: false, model: self)
        append(snapshot.results.messages)
        followSenderProfiles(snapshot.results.messages)
        snapshot.results.favorite_changes.forEach(mergeFavorite)
        timelineBefore = snapshot.results.next_before
    }

    func loadFavorites(before: Int64) async throws -> HistorySnapshot {
        guard !plainFeed else { throw FerryClient.ClientError.plainFeedOnly }
        let snapshot = try await foreground { try await $0.history(endpoint: $1, token: $2, favorites: true, before: before) }
        tags.noteSnapshot(snapshot, initial: false, model: self)
        for row in snapshot.results.messages where !isRecalled(row.id) {
            if row.editSequence >= (historyRecords[row.id]?.editSequence ?? 0) { historyRecords[row.id] = row }
        }
        snapshot.results.favorite_changes.forEach(mergeFavorite)
        followSenderProfiles(snapshot.results.messages)
        return snapshot
    }

    func hasUnloadedStar(since mark: Int64) -> Bool {
        favorites.values.contains { change in change.favorite && change.sequence > mark && historyRecords[change.id] == nil && !messages.contains(where: { $0.id == change.id }) }
    }

    func favoriteRows(ids: Set<String>, before: Int64, since firstSnapshot: Int64) -> [MessagePayload] {
        var loaded = historyRecords
        for row in messages + Array(pendingEdits.values) {
            if row.editSequence >= (loaded[row.id]?.editSequence ?? -1) { loaded[row.id] = row }
        }
        return favorites.values.compactMap { change -> MessagePayload? in
            guard change.favorite, !isRecalled(change.id), let row = loaded[change.id],
                  ids.contains(row.id) || (change.sequence > firstSnapshot && row.sequence >= before) else { return nil }
            return row
        }.sorted { $0.sequence > $1.sequence }
    }

    func search(_ term: String, kind: HistoryFilter, tag: String? = nil, before: Int64) async throws -> HistoryResults {
        try await search(term, kinds: kind == .all ? [] : [kind], tags: tag.map { [$0] } ?? [], before: before)
    }

    func search(_ term: String, kinds: [HistoryFilter], tags requestedTags: [String], before: Int64) async throws -> HistoryResults {
        guard !plainFeed else { throw FerryClient.ClientError.plainFeedOnly }
        let result = try await foreground { try await $0.search(endpoint: $1, token: $2, term: term, kinds: kinds, tags: requestedTags, before: before) }
        tags.absorb(result.messages, mark: 0, model: self)
        for row in result.messages where !isRecalled(row.id) {
            if row.editSequence >= (historyRecords[row.id]?.editSequence ?? 0) { historyRecords[row.id] = row }
        }
        result.favorite_changes.forEach(mergeFavorite)
        followSenderProfiles(result.messages)
        return result
    }

    func currentHistoryRow(_ hit: MessagePayload) -> MessagePayload? {
        guard !isRecalled(hit.id) else { return nil }
        let current = [messages.first { $0.id == hit.id }, pendingEdits[hit.id], historyRecords[hit.id]]
            .compactMap { $0 }.max { $0.editSequence < $1.editSequence }
        guard let current else { return hit }
        guard current.editSequence <= hit.editSequence else { return nil }
        // Text search membership belongs to the returned edit version; current profiles may still replace its metadata.
        if let id = current.senderID { return hit.withSenderProfile(id: id, name: current.senderDisplayName, photo: current.senderPhoto) }
        return hit
    }

    func isCurrentHit(_ hit: MessagePayload) -> Bool { currentHistoryRow(hit) != nil }

    func releaseHistoryRows() { historyRecords = [:] }

    func locate(id: String, sequence: Int64) async throws -> MessagePayload {
        guard sequence > 0, TimelineJSON.hex(id) else { throw FerryClient.ClientError.invalidResponse }
        guard let original = try await foreground({ try await $0.message(endpoint: $1, token: $2, sequence: sequence, liveOnly: !self.plainFeed) }),
              original.id == id, original.sequence == sequence, !isRecalled(id) else {
            throw TransferIssue("That message is no longer available. Refresh the results.")
        }
        append([original])
        return messages.first { $0.id == id } ?? original
    }

    func locate(_ hit: MessagePayload) async throws -> MessagePayload {
        guard let original = try await foreground({ try await $0.message(endpoint: $1, token: $2, sequence: hit.sequence, liveOnly: !self.plainFeed) }),
              original.id == hit.id, !isRecalled(hit.id) else { throw TransferIssue("That message is no longer available. Refresh the results.") }
        append([original]) // A jump never advances polling cursors or changes the draft.
        return messages.first { $0.id == hit.id } ?? original
    }

    func isRecalled(_ id: String) -> Bool { messageStates[id] == .retracted }
    static func readable(_ error: Error) -> String {
        cancelled(error) ? "The request was interrupted." : error.localizedDescription
    }

    func recallOne(_ id: String) async throws {
        guard !isRecalled(id) else { return }
        guard !retracting.contains(id) else { throw TransferIssue("Delete is already in progress.") }
        let current = generation
        retracting.insert(id)
        defer { if current == generation { retracting.remove(id) } }
        try await foreground { try await $0.retract(endpoint: $1, token: $2, id: id) }
        removeMessage(id)
    }

    /// A group action already reviewed the displayed IDs and owns its confirmation.
    func setFavorite(_ id: String, value: Bool, isCurrent: @escaping @MainActor () -> Bool = { true }) async throws {
        guard isCurrent(), supportsFavorites, !isRecalled(id) else { throw TransferIssue("The message is no longer available.") }
        let receipt = try await foreground { client, endpoint, token in
            guard isCurrent() else { throw TransferIssue("The source view changed. Review the messages again.") }
            return try await client.setFavorite(endpoint: endpoint, token: token, id: id, value: value)
        }
        mergeFavorite(receipt)
    }

    func groupZip(batch: String, members: [MessagePayload]) async throws -> TransferFile {
        guard !members.isEmpty, members.count <= 200, members.allSatisfy({ $0.file != nil && $0.batchID == batch && !isRecalled($0.id) }) else {
            throw TransferIssue("The group changed. Review the files again.")
        }
        return try await foreground { try await $0.groupZip(endpoint: $1, token: $2, batch: batch, ids: members.map(\.id)) }
    }

    /// Converted inside the session guard, so an image never leaves for the pasteboard after a lock or disconnect.
    func pasteboardItem(for message: MessagePayload) async throws -> [String: Any] {
        guard let file = message.file, !isRecalled(message.id) else { throw TransferIssue("The image was deleted.") }
        let item = try await foreground { try await PasteboardImage.item($0.attachment(endpoint: $1, token: $2, file: file)) }
        return [item.type: item.data]
    }

    func editText(_ original: MessagePayload, text: String, dismissedPreviews: [String] = [],
                  isCurrent: @escaping @MainActor () -> Bool = { true }) async throws {
        try Task.checkCancellation()
        guard isCurrent(), isActive, !localLock.locked, original.kind == .text, let endpoint, let token else { throw CancellationError() }
        guard supportsTextEdits else { throw TransferIssue("This server does not support text editing yet.") }
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, text.utf8.count <= 65_536 else {
            throw TransferIssue("Enter text up to 64 KiB.")
        }
        let removed = DismissedPreviews.adding(dismissedPreviews, to: original.dismissedPreviews)
        guard DismissedPreviews.valid(removed) else { throw TransferIssue("Too many previews were removed from this message.") }
        guard supportsPreviewDismissal || removed == original.dismissedPreviews else {
            throw TransferIssue("This server does not support removing previews yet.")
        }
        guard messageStates[original.id] != .retracted else { throw TransferIssue("This message was deleted.") }
        if !isCurrentHit(original) {
            throw FerryAPIError(status: 409, code: "edit_conflict", message: "Another device edited this message.")
        }
        guard editTasks[original.id] == nil else { throw TransferIssue("Wait for the current edit to finish.") }
        let current = generation
        // A submitted edit remains owned by the session when its sheet disappears; it is never replayed.
        let task = Task { [client] in
            guard isCurrent() else { throw TransferIssue("The source view changed. Your edit draft was kept.") }
            return try await client.editText(endpoint: endpoint, token: token, original: original, text: text, dismissedPreviews: dismissedPreviews)
        }
        editTasks[original.id] = task
        defer { if current == generation { editTasks[original.id] = nil } }
        do {
            let receipt = try await task.value
            guard current == generation, isActive, !localLock.locked else { throw CancellationError() }
            guard receipt.id == original.id, receipt.sequence == original.sequence, receipt.kind == .text,
                  receipt.text == text, receipt.editSequence > original.editSequence,
                  removed.allSatisfy(receipt.dismissedPreviews.contains) else { throw FerryClient.ClientError.invalidResponse }
            guard messageStates[original.id] != .retracted else { throw TransferIssue("This message was deleted.") }
            append([receipt], allowInsert: false)
            try Task.checkCancellation()
        } catch {
            guard current == generation, isActive, !localLock.locked, !Task.isCancelled else { throw CancellationError() }
            if error as? FerryClient.ClientError == .unauthorized { handle(error, generation: current) }
            throw error
        }
    }

    func textHistory(for original: MessagePayload, before: Int64? = nil) async throws -> TextHistoryPage {
        guard supportsTextHistory, original.kind == .text, !isRecalled(original.id) else {
            throw TransferIssue("Edit history is unavailable for this message.")
        }
        let page = try await foreground { try await $0.textHistory(endpoint: $1, token: $2, message: original.id, before: before) }
        guard !isRecalled(original.id) else { throw TransferIssue("This message was deleted.") }
        try page.validate(message: original.id, before: before)
        return page
    }

    func latestText(for original: MessagePayload) async throws -> MessagePayload {
        guard let latest = try await foreground({ try await $0.message(endpoint: $1, token: $2, sequence: original.sequence, liveOnly: !self.plainFeed) }),
              latest.id == original.id, latest.kind == .text, messageStates[original.id] != .retracted else {
            throw TransferIssue("This message was deleted.")
        }
        append([latest], allowInsert: false)
        return messages.first(where: { $0.id == latest.id && $0.editSequence >= latest.editSequence }) ?? latest
    }

    private func handle(_ error: Error, generation current: UUID) {
        guard current == generation else { return }
        statusMessage = error.localizedDescription
        if error as? FerryClient.ClientError == .unauthorized {
            guard let endpoint else { phase = .setup; return }
            try? credentials.removeToken(for: endpoint.origin)
            _ = resetSession(endpoint: endpoint, token: nil, retireDrafts: true)
            phase = .setup
        } else {
            phase = token == nil ? .setup : .offline
        }
    }
    // ---- Managed Agent timeline -------------------------------------------------------------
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
    private var progressHalted = false

    private static func newRequestID() -> String {
        (0..<16).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
    }

    private static func definiteRefusal(_ error: Error) -> FerryAPIError? {
        (error as? FerryAPIError).flatMap { $0.isDefiniteRefusal ? $0 : nil }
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
        guard isActive, !localLock.locked, messages.contains(message), agentChoiceReady,
              !agent.used.contains(message.id), menuLive(message),
              message.replyMarkup?.contains(where: { $0.contains(choice) }) == true else { return nil }
        agent.used.insert(message.id)
        return submitAgent(.action, text: nil, callback: choice.callbackData, draft: nil, revision: draftRevision, menu: message.id)
    }

    private func sendAgent() -> Task<Void, Never>? {
        guard let status = agentStatus, agentReady, agent.pending == nil else { return nil }
        if !files.isEmpty || agent.media != nil { return sendAgentMedia(status) }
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
        guard (1...16).contains(total), queue.allSatisfy({ $0.size >= 0 && $0.size <= min(maxFileBytes, 50 << 20) }), bytes <= 64 << 20 else {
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
        if existing == nil { imageSendReport = ImageSendReport() }
        agent.media = started
        agent.pending = AgentSubmission(id: "", draft: caption, draftRevision: revision, media: true)
        isSending = true; sendError = nil; uploadTicket = UUID()
        let ticket = UUID()
        agentTicket = ticket
        let task = Task { await uploadAgentMedia(queue, media: started, caption: caption, revision: revision, ticket: ticket) }
        agentTask = task
        return task
    }

    private func uploadAgentMedia(_ queue: [SelectedFile], media: AgentMedia, caption: String, revision: UInt64, ticket: UUID) async {
        let current = generation, id = timeline.id
        func live() -> Bool { current == generation && agentTicket == ticket && timeline.id == id }
        defer { if live() { upload = nil; isSending = false } }
        var ids = media.ids, bytes = media.bytes
        for entry in queue {
            guard live() else { return }
            agent.feedback = "Uploading \(ids.count + 1) of \(media.total): \(entry.name)…"
            agent.media?.inFlight = entry.name
            var tagged = entry
            tagged.batchID = media.batch
            let original = tagged
            upload = UploadProgress(file: entry.id, position: ids.count + 1, count: media.total, name: entry.name, done: bytes,
                size: entry.size, total: media.bytes + queue.reduce(0) { $0 + $1.size })
            let progress = uploadReporter(file: entry.id)
            do {
                let message = try await foreground { try await $0.sendFile(endpoint: $1, token: $2, file: original, progress: progress) }
                guard live() else { return }
                guard message.kind == .file, !ids.contains(message.id) else { throw TransferIssue("Inconsistent upload receipt.") }
                append([ownReceipt(message)])
                imageSendReport.record(original: entry, receipt: message)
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
        isSending = false; upload = nil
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
            isSending = false; upload = nil
            agent.pending = nil
            failAgentUpload("Upload interrupted.", unknown: agent.media?.inFlight)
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
            if !messages.contains(where: { $0.id == reply }) { arrived = true }
        }
        while agent.activityOrder.count > AgentActivity.keep {
            agent.activity[agent.activityOrder.removeFirst()] = nil
        }
        // Read the reply now rather than on the next poll tick.
        if arrived { let current = generation; Task { _ = await refreshMessages(generation: current) } }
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
    private var agentWaitTicket: UUID?
    private var agentWaitTask: Task<Void, Never>?
    private var agentWaitID = UIBackgroundTaskIdentifier.invalid
    private var awaitedTurn: NotifyTurn?
    private var notificationChecking = false
    private var notificationTicker: Task<Void, Never>?
    private var notificationRoute: NotifyRoute?
    private var notificationRouteRead = false
    /// The latest turn this device submitted, kept across timeline switches until its receipt settles.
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
        if timeline.protected, !notifySettings.muted.contains(timeline.id), let id = agent.pending?.id, !id.isEmpty {
            return NotifyTurn(owner: session.owner, timeline: timeline.id, receipt: id)
        }
        guard let awaitedTurn, awaitedTurn.owner == session.owner,
              !notifySettings.muted.contains(awaitedTurn.timeline) else { return nil }
        // The chat already saw this receipt settle.
        if awaitedTurn.timeline == timeline.id, let shown = agent.receipts.first(where: { $0.id == awaitedTurn.receipt }),
           !shown.running, !shown.unavailable { return nil }
        return awaitedTurn
    }

    private func notificationSession() -> NotifySession? {
        guard let endpoint, let token, let device = currentDevice else { return nil }
        return NotifySession(endpoint: endpoint, token: token, device: device.id, cold: false)
    }

    /// A check's results apply only while the credential it used is still the session's.
    private func notificationLive(_ session: NotifySession) -> Bool {
        notificationIdentityMatches(session.endpoint.origin, credential: session.token, cold: session.cold)
    }

    /// Also usable before a cold check has received the device ID needed to create NotifySession.
    private func notificationIdentityMatches(_ origin: String, credential: String, cold: Bool) -> Bool {
        guard !Task.isCancelled, defaults.string(forKey: Self.serverKey) == origin,
              (try? credentials.token(for: origin)) == credential else { return false }
        if cold && endpoint == nil { return true }
        return token == credential && endpoint?.origin == origin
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
        // The session in memory reads the plain feed: its server has neither the catalog nor the snapshot a
        // check starts from, so nothing is polled.
        if !session.cold && plainFeed { return .skipped }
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
        let tracked = catalog.filter { notifySettings.tracks($0) }
        var cursors = NotifyCursors.load(defaults, owner: session.owner)
        cursors.keep(Set(tracked.map(\.id)))
        cursors.save(defaults)
        for info in tracked where !notificationViewing(info.id) {
            guard !Task.isCancelled, notificationLive(session) else { return .skipped }
            do { try await checkTimelineNotifications(info, session: session) }
            catch { if notificationFailed(error, session: session) { return .signedOut } }
        }
        return .checked
    }

    private func checkTimelineNotifications(_ info: TimelineInfo, session: NotifySession) async throws {
        guard notificationLive(session), notifySettings.tracks(info) else { throw CancellationError() }
        let scoped = try session.endpoint.scoped(info.id)
        guard var next = NotifyCursors.load(defaults, owner: session.owner).timelines[info.id] else {
            // The first check starts at the newest sequence, so nothing already in the history notifies.
            let snapshot = try await client.history(endpoint: scoped, token: session.token, favorites: false, before: 0)
            guard notificationLive(session), notifySettings.tracks(info) else { throw CancellationError() }
            storeNotificationCursor(NotifyCursor(message: snapshot.next_cursor, retraction: snapshot.next_retraction_cursor),
                                    for: info.id, owner: session.owner)
            return
        }
        // Only new rows: no edit, favorite or tag streams. Recalled rows are not live.
        var newest: [NotifyKind: MessagePayload] = [:]
        for _ in 0..<Self.notificationPages {
            let after = next
            let page = try await client.notificationArrivals(endpoint: scoped, token: session.token, after: after.message, afterRetraction: after.retraction)
            guard notificationLive(session), notifySettings.tracks(info) else { throw CancellationError() }
            let currentSettings = notifySettings
            for message in page.messages where message.sequence > after.message {
                if let kind = NotifyRules.kind(of: message, in: info, settings: currentSettings, viewing: false) { newest[kind] = message }
            }
            next = NotifyCursor(message: max(after.message, page.nextCursor), retraction: max(after.retraction, page.nextRetractionCursor))
            guard page.messages.count == NotifyRules.pageSize, next.message > after.message else { break }
        }
        // The user may have opened this timeline meanwhile; the chat shows these rows itself.
        if !notificationViewing(info.id) {
            for kind in NotifyKind.allCases {
                guard let message = newest[kind] else { continue }
                do {
                    try await notifier.post { [weak self] in
                        guard let self, self.notificationLive(session), !self.notificationViewing(info.id) else { return nil }
                        let current = self.notifySettings
                        guard NotifyRules.kind(of: message, in: info, settings: current, viewing: false) == kind else { return nil }
                        let text = NotifyRules.text(for: kind, message: message, timeline: info, settings: current,
                                                    lockEnabled: self.localLock.hidesNotificationPreviews)
                        return NotifyNotice(kind: kind, text: text, origin: session.endpoint.origin, timeline: info.id)
                    }
                } catch { notificationIssue = "Could not show a notification: \(error.localizedDescription)" }
            }
        }
        guard notificationLive(session), notifySettings.tracks(info) else { throw CancellationError() }
        storeNotificationCursor(next, for: info.id, owner: session.owner)
    }

    /// Whether the session ended. An unreachable server or a removed timeline only skips this check.
    private func notificationFailed(_ error: Error, session: NotifySession) -> Bool {
        guard error as? FerryClient.ClientError == .unauthorized, notificationLive(session) else { return false }
        // The same outcome as any other request: a revoked device loses its credential.
        if !session.cold { handle(error, generation: generation) }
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
        catch FerryClient.ClientError.unauthorized {
            guard notificationIdentityMatches(base.origin, credential: stored, cold: true) else { throw CancellationError() }
            return nil
        }
        let session = NotifySession(endpoint: base, token: stored, device: device.id, cold: true)
        guard notificationLive(session) else { throw CancellationError() }
        return session
    }

    /// BGAppRefreshTask. SwiftUI cancels this task when iOS expires it; checks only read. Every run reads the enabled
    /// timelines: the managed one for Agent replies to any turn, from this device or another, and New messages.
    func backgroundRefresh() async {
        let turn = notifySettings.agentReplies ? pendingAgentTurn : nil
        if let turn, let session = notificationSession() { _ = await agentTurnSettled(turn, session: session) }
        let result = await checkNotifications(cold: true)
        if result == .signedOut { FerryBackgroundRefresh.cancel() } else { scheduleNotificationRefresh(signedIn: true) }
    }

    /// Asks iOS for an opportunistic check while either option is on and notifications are not refused; iOS alone
    /// decides when it runs.
    private func scheduleNotificationRefresh(signedIn: Bool) {
        guard NotifyRules.wantsBackgroundChecks(notifySettings, access: notificationAccess), !plainFeed else { FerryBackgroundRefresh.cancel(); return }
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

    /// The header control changes only this server and this installation.
    func toggleTimelineMute() {
        guard isActive, !localLock.locked, currentDevice != nil, let endpoint else { return }
        let settings = notifySettings
        guard settings.newMessages else { return }
        let unmute = !settings.tracks(timeline)
        var muted = settings.muted
        if unmute { muted.remove(timeline.id) } else { muted.insert(timeline.id) }
        let raw = defaults.string(forKey: NotifySettings.Key.muted) ?? ""
        defaults.set(NotifyMuteStore.storing(muted, origin: endpoint.origin, in: raw), forKey: NotifySettings.Key.muted)
        if unmute && !settings.allTimelines {
            var selected = settings.selected; selected.insert(timeline.id)
            defaults.set(selected.sorted().joined(separator: ","), forKey: NotifySettings.Key.selected)
        }
        notificationPreferencesChanged(turnedOn: unmute)
    }

    /// Settings changed an option. Cursors of timelines no longer followed go, so following one again reseeds it.
    func notificationPreferencesChanged(turnedOn: Bool) {
        notifier.clear()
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
        guard submitted, notifySettings.agentReplies, !notifySettings.muted.contains(id),
              notificationAccess != .allowed, notificationAccess != .denied else { return }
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

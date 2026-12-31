package com.max1874.ferry

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class ConnectionPhase { SETUP, CONNECTING, CONNECTED, OFFLINE }

enum class BulkRecallPhase { SELECTING, CONFIRMING, RUNNING, STOPPING }

data class BulkRecall(
    val selectedIds: Set<String> = emptySet(),
    val phase: BulkRecallPhase = BulkRecallPhase.SELECTING,
    val attemptSize: Int = 0,
    val failures: Map<String, String> = emptyMap(),
    val favoriteAttempt: SelectionFavoriteAttempt? = null,
    val tagAttempt: SelectionTagAttempt? = null,
    val notice: String? = null,
    val context: MessageActionContext? = null,
    val skippedIds: Set<String> = emptySet(),
) {
    val busy: Boolean get() = phase == BulkRecallPhase.RUNNING || phase == BulkRecallPhase.STOPPING
}

const val MAX_QUEUED_FILES = 16
/** How long Ferry's own system picker may stay open before returning from it asks for the local password. */
internal const val PICKER_LOCK_GRACE_MS = 5 * 60 * 1000L

/** A file waiting for Send. [error] is why its last upload was not confirmed. */
data class QueuedFile(val id: Long, val file: SelectedContent, val error: String? = null, val batchId: String? = null, val assigned: Boolean = false, val expiresIn: Long? = null)

data class ServerChangePanel(val address: String, val deviceName: String, val password: String = "",
    val connecting: Boolean = false, val error: String? = null)

internal data class ReadingPosition(val index: Int, val offset: Int, val atBottom: Boolean)

data class FerryUiState(
    val serverAddress: String = "",
    val deviceName: String,
    val password: String = "",
    val draft: String = "",
    val draftError: String? = null,
    val reply: PendingReply? = null,
    val pasteOffer: PasteOffer? = null,
    val lockConfigured: Boolean = false,
    val locked: Boolean = false,
    val lockBusy: Boolean = false,
    val lockError: String? = null,
    val lockNotice: String? = null,
    val phase: ConnectionPhase = ConnectionPhase.SETUP,
    val currentDevice: FerryDevice? = null,
    val timeline: TimelineInfo = TimelineInfo(ServerEndpoint.DEFAULT_TIMELINE, "Default"),
    val timelines: List<TimelineInfo> = emptyList(),
    /** The server has no timeline list; an empty [timelines] alone may only mean not read yet. */
    val timelinesMissing: Boolean = false,
    val timelineError: String? = null,
    val pendingTimeline: TimelineInfo? = null,
    val timelineEditor: TimelineEditor? = null,
    val clearHistory: ClearHistoryPanel? = null,
    val expiryOverride: Long? = null,
    val autoCleanup: AutoCleanupPanel? = null,
    val access: AccessPanel? = null,
    val tags: Tags = Tags(),
    val tagsPanel: TagsPanel? = null,
    val integrations: IntegrationsPanel = IntegrationsPanel(),
    val agent: AgentPanel = AgentPanel(),
    val devices: DevicesPanel? = null,
    val serverStorage: ServerStorage? = null,
    /** The last read gave nothing; no [serverStorage] alone may only mean not read yet. */
    val storageMissing: Boolean = false,
    val serverChange: ServerChangePanel? = null,
    val maxFileBytes: Long = FerryJson.LEGACY_MAX_FILE_BYTES,
    /** The session's file limit and features are read; Send waits for them, as on iOS. */
    val sessionInfoLoaded: Boolean = false,
    val fileLimit: FileLimitPanel = FileLimitPanel(),
    val maxImageBytes: Long = FerryImageLimit.DEFAULT_BYTES,
    val imageLimit: FileLimitPanel = FileLimitPanel(),
    val linkPreviewPanel: LinkPreviewPanel = LinkPreviewPanel(),
    val display: DisplayOptions = DisplayOptions(),
    val features: ServerFeatures = ServerFeatures(),
    val settingsMessage: String? = null,
    val photoBusy: Boolean = false,
    val photoDraft: PhotoDraft? = null,
    val profileBusy: Boolean = false,
    val profileError: String? = null,
    val senderPhotos: Map<String, Bitmap?> = emptyMap(),
    val messages: List<FerryMessage> = emptyList(),
    val favorites: Favorites = Favorites(),
    val viewingFavorites: Boolean = false,
    val selectText: String? = null,
    val group: GroupAction? = null,
    val search: ChatSearch? = null,
    val reveal: SearchJump? = null,
    val timelinePage: PagePosition = PagePosition(),
    val favoritePage: PagePosition = PagePosition(),
    val favoriteRows: List<FerryMessage> = emptyList(),
    val legacyFeed: Boolean = false,
    val export: ExportPanel? = null,
    val voice: VoiceTake? = null,
    val pendingCamera: PendingCamera? = null,
    val editSupported: Boolean = false,
    val edit: MessageEdit? = null,
    val forward: MessageForward? = null,
    /** Sent in this order by one Send; only a confirmed upload leaves the queue. */
    val files: List<QueuedFile> = emptyList(),
    val stoppingUploads: Boolean = false,
    val upload: UploadProgress? = null,
    val preparingFile: Boolean = false,
    val isSending: Boolean = false,
    val recalling: Set<String> = emptySet(),
    val bulkRecall: BulkRecall? = null,
    val messageActionRevision: Long = 0,
    val downloadingMessageId: String? = null,
    val downloadProgress: DownloadProgress? = null,
    val savedDownload: SavedDownload? = null,
    /** The message the current or latest download belongs to; null for a group. */
    val lastSave: MessageSave? = null,
    /** Row completion actions last until this timeline/session is closed or locked. */
    val savedDownloads: Map<String, SavedDownload> = emptyMap(),
    val downloadError: String? = null,
    val downloadAsk: DownloadAsk? = null,
    val imageCopy: ImageCopyNote? = null,
    val statusMessage: String? = null,
    val sendError: String? = null,
    val photoFallbackIds: Set<Long> = emptySet(),
    val credentialWarning: String? = null,
    // Decoded attachments by message id. A present-but-null value means the
    // fetch or decode failed and the row keeps its file card rather than
    // retrying on every recomposition.
    val images: Map<String, Bitmap?> = emptyMap(),
    val fullImages: Map<String, Bitmap?> = emptyMap(),
) {
    val photosAsFilesNotice: String? get() = if (isSending) null else photosAsFilesNotice(photoFallbackIds.size)
    val replyProblem: String? get() = reply?.let { pendingReplyProblem(it, messages) }
    val timelineId: String get() = timeline.id
    val timelineProtected: Boolean get() = timeline.protected
    val agentStatus: LocalAiStatus? get() = agent.status?.takeIf { timelineProtected && it.timelineId == timelineId }
    val agentReady: Boolean get() = agentStatus?.let { it.enabled && it.canOperate && it.online } == true &&
        bulkRecall == null && edit == null && forward == null && !capturing && !locked && phase == ConnectionPhase.CONNECTED && timelinePage.before != null
    val agentChoiceReady: Boolean get() = agentReady && agent.pending == null && agent.media == null && draft.isEmpty() && files.isEmpty()
    val agentFiles: Boolean get() = agentStatus?.mediaVersion == 1
    val agentFilesAllowed: Boolean get() = !timelineProtected || agentFiles && agent.pending == null && agent.media?.uploadUnknown != true

    val timelineBusy: Boolean get() = forward?.busy == true || agent.pending?.busy == true || isSending || downloadingMessageId != null || export?.busy == true ||
        bulkRecall?.busy == true || group?.busy == true || recalling.isNotEmpty() || timelineEditor?.busy == true || clearHistory?.busy == true || autoCleanup?.saving == true
    val hasTransientWork: Boolean get() = agent.media != null || agent.pending?.unknown == true || reply != null || files.isNotEmpty() || preparingFile || capturing || edit != null
    val hasUnsentWork: Boolean get() = draft.isNotEmpty() || hasTransientWork
    val cameraTicket: String? get() = pendingCamera?.ticket
    internal val capturing: Boolean get() = voice != null || cameraTicket != null
    internal val captureEligible: Boolean get() = agentFilesAllowed && activePreviewSurface == PreviewSurface.Timeline && bulkRecall == null &&
        (legacyFeed || timelinePage.before != null) && reply == null && !isSending && !preparingFile && files.size < MAX_QUEUED_FILES
    val actionMessages: List<FerryMessage> get() = messages + favoriteRows + search?.hits.orEmpty()
    val editTarget: FerryMessage.Text? get() = edit?.let { editor -> actionMessages.find { it.id == editor.id } as? FerryMessage.Text }
    internal val canReadStorage: Boolean get() = !locked && display.showStorageIndicator && phase == ConnectionPhase.CONNECTED &&
        currentDevice != null && access == null && devices == null && bulkRecall == null && serverChange == null && edit == null
    val canChangeServer: Boolean get() = !locked && phase in setOf(ConnectionPhase.CONNECTED, ConnectionPhase.OFFLINE) &&
        !isSending && !preparingFile && bulkRecall == null && edit == null && recalling.isEmpty() && downloadingMessageId == null
    val canAddFiles: Boolean get() = agentFilesAllowed && reply == null && !capturing && !locked && serverChange == null && edit == null && forward == null && !isSending && !preparingFile && files.size < MAX_QUEUED_FILES
    val canSend: Boolean
        get() = (!timelineProtected || agentReady && agent.pending == null && agent.media?.uploadUnknown != true && (files.isEmpty() && agent.media == null || agentFiles)) && (reply == null || replyProblem == null && files.isEmpty()) && !capturing && sessionInfoLoaded && (legacyFeed || timelinePage.before != null) && !locked && serverChange == null && edit == null && forward == null && !isSending && !preparingFile && phase != ConnectionPhase.SETUP &&
            (files.isNotEmpty() || agent.media != null || draft.any { !it.isWhitespace() })
}

class FerryViewModel(
    private val service: FerryService,
    private val credentials: CredentialStore,
    private val settings: SettingsStore,
    private val contentStore: ContentStore,
    defaultDeviceName: String,
    private val externalScope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val elapsedMillis: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val exportDestination: ExportDestination? = null,
    private val downloads: DownloadHost? = null,
    private val draftStore: ComposerDraftStore = MemoryComposerDraftStore(),
    private val pasteCacheDir: File = File(System.getProperty("java.io.tmpdir")),
    private val copiedImages: CopiedImages? = null,
    private val outbox: ShareOutbox? = null,
    private val sendShares: () -> Unit = {},
) : ViewModel() {
    private fun hasOpeningLock(): Boolean = try { settings.read() != null } catch (_: Exception) { true }
    private val initiallyLocked = hasOpeningLock()
    private val restoredDisplay = runCatching { settings.display }
    private val mutableState = MutableStateFlow(
        FerryUiState(
            serverAddress = settings.origin.orEmpty(),
            deviceName = settings.deviceName?.takeIf { it.isNotBlank() } ?: defaultDeviceName,
            display = restoredDisplay.getOrDefault(DisplayOptions()),
            locked = initiallyLocked, lockConfigured = initiallyLocked,
            settingsMessage = restoredDisplay.exceptionOrNull()?.let { "Could not read display settings: ${it.message}" },
        ),
    )
    val state: StateFlow<FerryUiState> = mutableState.asStateFlow()

    private val scope: CoroutineScope get() = externalScope ?: viewModelScope
    private var endpoint: ServerEndpoint? = null
    private var token: String? = null
    private var cursor = 0L
    private var retractionCursor = 0L
    private var editCursor = 0L
    private val favoriteJobs = mutableMapOf<String, Job>()
    // An edit can arrive before its creation row during catch-up. Retain it only until that row is read.
    private val pendingEdits = mutableMapOf<String, FerryMessage>()
    private var editJob: Job? = null
    private var editHistoryJob: Job? = null
    private var editHistoryRequest = 0L
    private var forwardJob: Job? = null
    private val retracted = mutableSetOf<String>()
    private var generation = 0L
    private var sessionGeneration = 0L
    private var lockRevision = 0L
    private var lockJob: Job? = null
    private var pendingPick: PickRequest? = null
    private var pendingPickUris: List<String?>? = null
    /** When Ferry left for its own picker with a lock set; the lock is deferred, not skipped. */
    private var pickerLeftAt: Long? = null
    private var draftRevision = 0L
    private var draftScope: ComposerDraftScope? = null
    private var draftDirty = false
    private var fileRevision = 0L
    private var nextFileId = 0L
    private var nextVoiceTicket = 0L
    private var camera: CameraShot? = null
    private var cameraJob: Job? = null
    private var cameraReady: SelectedContent? = null
    private var capture: VoiceCapture? = null
    private var voiceLimit: Job? = null
    private var pickerTicket: String? = null
    private var selectionJob: Job? = null
    private var dragGrant: Closeable? = null
    private var serverChangeJob: Job? = null
    private var serverChangeRevision = 0L
    private var sessionJob: Job? = null
    private var storageHeaderVisible = false
    private var nextStorageRead = 0L
    private var storageJob: Job? = null
    private var devicesJob: Job? = null
    private var devicesRevision = 0L
    private var devicesGeneration = -1L
    private var accessJob: Job? = null
    private var accessWriting = false
    private var fileLimitJob: Job? = null
    private var fileLimitWriting = false
    private var fileLimitRevision = 0L
    private var imageLimitJob: Job? = null
    private var imageLimitWriting = false
    private var imageLimitRevision = 0L
    private var linkPreviewJob: Job? = null
    private var linkPreviewWriting = false
    private var linkPreviewRevision = 0L
    private var sessionInfoJob: Job? = null
    private val metadata = PreviewMemory<LinkPreview> { it.image?.allocationByteCount ?: 0 }
    private val videoImages = PreviewMemory<Bitmap> { it.allocationByteCount }
    private var imageLane = ImageReadLane()
    private val shownImages = mutableMapOf<String, Int>()
    private var imageReconciliation: Job? = null
    private var imageValidationFailed = false
    private var nextImageReconciliation = 0L
    private val imageJobs = mutableMapOf<String, Job>()
    private var photoTicket: String? = null
    private var photoRevision = 0L
    private var photoJob: Job? = null
    private var profileRevision = 0L
    private var profileJob: Job? = null
    private val loadingSenderPhotos = mutableSetOf<String>()
    private var restoreJob: Job? = null
    private var pollJob: Job? = null
    private var sendJob: Job? = null
    private var sendTicket = 0L
    private var tokenJob: Job? = null
    private var aiJob: Job? = null
    private var agentJob: Job? = null
    private var agentStatusJob: Job? = null
    private var receiptJob: Job? = null
    private var nextAgentRead = 0L
    private var timelineJob: Job? = null
    private var editorJob: Job? = null
    private var downloadJob: Job? = null
    private var downloadTicket = 0L
    private var imageCopyJob: Job? = null
    private var downloadAskGeneration = -1L
    private var exportJob: Job? = null
    private var playbackJob: Job? = null
    private var groupJob: Job? = null
    private var searchJob: Job? = null
    private var searchRevision = 0L
    private val pageJobs = mutableMapOf<History, Job>()
    private var favoriteHeadDirty = false
    private var bulkRecallJob: Job? = null
    private val loadingImages = mutableSetOf<String>()
    private var galleryImageLease: Any? = null
    private var galleryImages = emptyList<String>()
    private var active = true
    private var started = false

    fun start() {
        if (started || !active || mutableState.value.locked) return
        started = true
        val origin = settings.origin ?: return
        val parsed = runCatching { ServerEndpoint.parse(origin) }.getOrElse {
            mutableState.update { state -> state.copy(statusMessage = it.message, phase = ConnectionPhase.SETUP) }
            return
        }
        val storedToken = try {
            credentials.token(parsed.origin)
        } catch (error: Exception) {
            mutableState.update { it.copy(statusMessage = readable(error), phase = ConnectionPhase.SETUP) }
            return
        } ?: return
        // onCreate can deliver a notification before start(). Its origin was
        // checked against the saved connection; only this cold start preserves it.
        val notification = noticeTarget
        resetSession(parsed, storedToken)
        if (notification != null) openFromNotification(parsed.origin, notification)
        mutableState.update { it.copy(phase = ConnectionPhase.CONNECTING, statusMessage = null) }
        startRestoring()
    }

    fun updateServerAddress(value: String) {
        if (mutableState.value.locked) return
        if (value == mutableState.value.serverAddress) return
        if (mutableState.value.phase == ConnectionPhase.CONNECTING) invalidateSession()
        mutableState.update { it.copy(serverAddress = value, phase = ConnectionPhase.SETUP, statusMessage = null) }
    }

    fun updateDeviceName(value: String) = mutableState.update { if (it.locked) it else it.copy(deviceName = value, statusMessage = null) }
    fun updatePassword(value: String) = mutableState.update { if (it.locked) it else it.copy(password = value, statusMessage = null) }
    fun updateDraft(value: String) {
        if (mutableState.value.locked || mutableState.value.serverChange != null || mutableState.value.edit != null || mutableState.value.forward != null) return
        draftRevision++
        mutableState.update { it.copy(draft = value, sendError = null) }
        draftDirty = true
        persistComposerDraft()
    }

    private fun persistComposerDraft(): Boolean {
        val key = draftScope
        if (key == null) {
            if (draftDirty) mutableState.update { it.copy(draftError = "This draft change is only in memory until Ferry reconnects and verifies this device. Keep the app open or copy your text before closing.") }
            return !draftDirty
        }
        if (!draftDirty || state.value.locked) return !draftDirty
        return try {
            draftStore.write(key, state.value.draft)
            token?.let { draftStore.activate(key.origin, key.device, composerCredentialFingerprint(it)) }
            draftDirty = false
            mutableState.update { it.copy(draftError = null) }
            true
        } catch (error: Exception) {
            mutableState.update { it.copy(draftError = "Could not save this draft on this device: ${readable(error)} Keep this timeline open or copy the text before leaving.") }
            false
        }
    }

    /** Restore only after the server identifies this device and the local opening is unlocked. */
    private fun restoreComposerDraft() {
        val server = endpoint ?: return
        val current = state.value
        val device = current.currentDevice ?: return
        if (current.locked) return
        val key = ComposerDraftScope(server.origin, device.id, current.timelineId)
        if (draftScope == key) return
        val editedBeforeIdentity = draftScope == null && draftDirty
        draftScope = key
        draftRevision++
        if (editedBeforeIdentity) {
            // Offline typing (including an explicit clear) wins over an older saved value.
            persistComposerDraft()
            return
        }
        draftDirty = false
        try {
            val text = draftStore.read(key).orEmpty()
            mutableState.update { it.copy(draft = text, draftError = null) }
        } catch (error: Exception) {
            // An unreadable saved value must not become a later automatic empty write.
            mutableState.update { it.copy(draft = "", draftError = "Could not restore this device's saved draft: ${readable(error)}") }
            return
        }
        try {
            token?.let { draftStore.activate(key.origin, key.device, composerCredentialFingerprint(it)) }
        } catch (error: Exception) {
            draftDirty = true
            mutableState.update { it.copy(draftError = "Could not save this draft on this device: ${readable(error)}") }
        }
    }

    private fun retireComposerDrafts(origin: String?, device: String?, credentialFingerprint: String? = null): String? {
        if (origin == null) return null
        return runCatching { draftStore.retire(origin, device, credentialFingerprint) }.exceptionOrNull()?.let {
            "This connection's saved drafts could not be removed: ${readable(it)}"
        }
    }

    fun connect() {
        val snapshot = mutableState.value
        if (!active || snapshot.locked || snapshot.serverChange != null) return
        val parsed = try {
            ServerEndpoint.parse(snapshot.serverAddress)
        } catch (error: Exception) {
            mutableState.update { it.copy(statusMessage = readable(error)) }
            return
        }
        val name = try {
            normalizedDeviceName(snapshot.deviceName)
        } catch (error: Exception) {
            mutableState.update { it.copy(statusMessage = readable(error)) }
            return
        }
        val oldDraftScope = draftScope
        val current = resetSession(parsed, null)
        mutableState.update {
            it.copy(
                serverAddress = parsed.origin,
                deviceName = name,
                phase = ConnectionPhase.CONNECTING,
                statusMessage = null,
            )
        }
        sessionJob = scope.launch {
            try {
                val claim = service.join(parsed, name, snapshot.password)
                if (current != generation) return@launch
                endpoint = parsed
                token = claim.token
                settings.origin = parsed.origin
                settings.shareDestination = ShareDestination(shareOwner(parsed.origin, claim.token)).encode()
                settings.deviceName = name
                val warning = runCatching { credentials.save(parsed.origin, claim.token) }.exceptionOrNull()?.let(::readable)
                mutableState.update {
                    it.copy(
                        password = "",
                        phase = ConnectionPhase.CONNECTED,
                        currentDevice = claim.device,
                        credentialWarning = warning,
                    )
                }
                if (oldDraftScope != null && (oldDraftScope.origin != parsed.origin || oldDraftScope.device != claim.device.id)) {
                    retireComposerDrafts(oldDraftScope.origin, oldDraftScope.device)?.let { error ->
                        mutableState.update { it.copy(credentialWarning = listOfNotNull(it.credentialWarning, error).joinToString(" ")) }
                    }
                }
                restoreComposerDraft()
                readSessionInfo(current)
                refresh(current)
                startPolling()
            } catch (error: Exception) {
                handle(error, current, authenticated = false)
            }
        }
    }

    // A picker can return after rotation, process death or a server change. Only this session
    // may consume its result; canceling the picker leaves the files already queued intact.
    fun beginFilePick(): String = java.util.UUID.randomUUID().toString().also { pickerTicket = it }

    fun finishFilePick(ticket: String?, uris: List<String?>) {
        if (ticket == null || ticket != pickerTicket) return
        pickerTicket = null
        if (uris.isNotEmpty() && canPrepare(uris.size)) prepare(uris) { contentStore.describe(it) }
    }

    /**
     * Snapshot a pasted image to private disk while its read grant is valid; it joins the
     * queue. Missing provider MIME falls back to the clip's declared image type; the server decides photo/file presentation from the actual size.
     */
    fun pasteContent(uri: String, declaredType: String? = null, lease: Closeable? = null) {
        if (!canPrepare(1)) { lease?.close(); return }
        val limit = state.value.maxFileBytes
        prepare(listOf(uri)) {
            val file = lease.use { _ -> contentStore.snapshot(it, pasteCacheDir, limit) }
            if (declaredType != null && !file.mediaType.startsWith("image/")) file.copy(mediaType = declaredType) else file
        }
    }

    /**
     * Only explicit Paste calls this; ordinary typing and IME edits keep their text draft.
     * False leaves the paste to the field, so a paste that cannot become a file is never lost.
     */
    fun longPaste(text: String, start: Int, end: Int): Boolean {
        if (mutableState.value.locked) return true
        if (!active || !mutableState.value.display.offerTextFile || !exceedsMessageLimit(text) || !canPrepare(1)) return false
        if (mutableState.value.display.paste == PasteChoice.Queue) queueText(text)
        else mutableState.update { it.copy(pasteOffer = PasteOffer(text, it.draft, start, end)) }
        return true
    }

    /** Declining is the ordinary paste, over the selection it was made on, unless the draft has moved on. */
    fun finishPaste(queue: Boolean) {
        val offer = mutableState.value.pasteOffer ?: return
        mutableState.update { it.copy(pasteOffer = null) }
        if (!active) return
        if (queue && canPrepare(1)) queueText(offer.text)
        else if (!queue && mutableState.value.draft == offer.draft) {
            updateDraft(offer.draft.replaceRange(offer.start, offer.end, offer.text))
        }
    }

    private fun queueText(text: String) {
        val name = "Pasted text.txt"
        val limit = mutableState.value.maxFileBytes
        if (text.length.toLong() > limit) { rejectDrop(fileTooLargeMessage(name, limit)); return }
        val bytes = try { text.toByteArray(Charsets.UTF_8) } catch (_: OutOfMemoryError) {
            rejectDrop("Not enough memory for this paste. Attach a file instead."); return
        }
        if (bytes.size.toLong() > limit) { rejectDrop(fileTooLargeMessage(name, limit)); return }
        val file = SelectedContent("", name, "text/plain", bytes.size.toLong(), bytes)
        mutableState.update { it.copy(files = it.files + QueuedFile(++nextFileId, file), sendError = null) }
    }

    fun rejectDrop(reason: String): Boolean {
        mutableState.update { it.copy(sendError = reason) }
        return false
    }

    private fun canPrepare(count: Int): Boolean {
        val state = mutableState.value
        if (state.reply != null) return rejectDrop("Cancel the reply to add files.")
        if (!state.agentFilesAllowed) return rejectDrop(if (!state.agentFiles)
            "This connector does not support file turns. Files are not sent to the connector or uploaded to Ferry."
            else "Wait for the current turn to settle. No files added.")
        if (!active || state.locked || state.currentDevice == null || state.bulkRecall != null) return false
        if (state.capturing || state.isSending || state.preparingFile) return rejectDrop("Wait for the current operation to finish. No files added.")
        if (count > MAX_QUEUED_FILES - state.files.size - (state.agent.media?.ids?.size ?: 0)) return rejectDrop("Queue up to $MAX_QUEUED_FILES files. No files added.")
        return count > 0
    }

    /**
     * Copies every dropped file under the drag's one read grant, then releases it. Nothing is
     * sent until Send. A null entry is a dropped item that is not a file; it is reported, not queued.
     */
    fun dropContent(uris: List<String?>, cacheDir: File, acquireGrant: () -> Closeable?): Boolean {
        if (!active || !canPrepare(uris.size)) return false
        if (uris.all { it == null }) return rejectDrop("Drop files, not text, links or folders.")
        val grant = try { acquireGrant() } catch (_: SecurityException) { null }
            ?: return rejectDrop("Ferry did not receive permission to read the dropped files.")
        val limit = mutableState.value.maxFileBytes
        prepare(uris, grant) { contentStore.stageDrop(it, cacheDir, limit) }
        return true
    }

    private fun prepare(uris: List<String?>, grant: Closeable? = null, read: suspend (String) -> SelectedContent) {
        val selection = ++fileRevision
        dragGrant = grant
        mutableState.update { it.copy(preparingFile = true, sendError = null) }
        selectionJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val errors = mutableListOf<String>()
            try {
                for ((index, uri) in uris.withIndex()) {
                    var pending: SelectedContent? = null
                    try {
                        requireNotNull(uri) { "Not a file." }
                        // Assign inside IO so cancellation on dispatch back to main cannot lose a descriptor.
                        withContext(ioDispatcher) { pending = read(uri) }
                        if (selection != fileRevision) return@launch
                        val file = checkNotNull(pending)
                        require(!directoryType(file.mediaType)) { "Folders cannot be sent." }
                        checkUploadSize(file.size, mutableState.value.maxFileBytes, file.name)
                        val entry = QueuedFile(++nextFileId, file)
                        mutableState.update { it.copy(files = it.files + entry) }
                        pending = null
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (selection != fileRevision) return@launch
                        errors += "${pending?.name ?: "Item ${index + 1}"}: ${readable(error)}"
                        mutableState.update { it.copy(sendError = "Not queued:\n" + errors.joinToString("\n")) }
                    } finally {
                        pending?.droppedFile?.close()
                    }
                }
            } finally {
                if (selection == fileRevision) {
                    releaseDragGrant()
                    mutableState.update { it.copy(preparingFile = false) }
                }
            }
        }
    }

    private fun releaseDragGrant() {
        dragGrant?.close()
        dragGrant = null
    }

    fun cancelPreparation() {
        fileRevision++
        selectionJob?.cancel()
        selectionJob = null
        releaseDragGrant()
        mutableState.update { it.copy(preparingFile = false,
            sendError = if (it.preparingFile) "Stopped preparing files. Already queued files were kept." else it.sendError) }
    }

    /** The drag's read grant belongs to the activity; once it stops, an unfinished copy cannot continue. */
    fun cancelPendingDrop() {
        if (dragGrant == null) return
        cancelPreparation()
        rejectDrop("Drop interrupted. Already queued files were kept; drop any remaining files again.")
    }

    fun removeFile(id: Long) {
        val state = mutableState.value
        if (state.capturing || state.locked || state.isSending || state.preparingFile) return
        val entry = state.files.find { it.id == id } ?: return
        mutableState.update { it.copy(files = it.files.filterNot { file -> file.id == id }, sendError = null) }
        entry.file.droppedFile?.close()
    }

    fun clearFiles() {
        if (mutableState.value.capturing || mutableState.value.locked || mutableState.value.isSending) return
        discardSelection()
        mutableState.update { it.copy(sendError = null) }
    }

    private fun discardSelection() {
        cancelPreparation()
        mutableState.value.files.forEach { it.file.droppedFile?.close() }
        mutableState.update { it.copy(files = emptyList()) }
    }

    /** Lets the upload in flight finish (it may already be stored) and starts no further one. */
    fun stopUploads() {
        mutableState.update { if (it.isSending && it.files.isNotEmpty()) it.copy(stoppingUploads = true) else it }
    }

    /** Stops the file in flight now. Confirmed files stay sent; the rest, the interrupted one included,
     * and the text stay for another Send. */
    fun cancelUploads() {
        if (state.value.timelineProtected && state.value.agent.pending?.id == "") {
            interruptAgent(); refreshAgentIfDue(force = true); return
        }
        val s = state.value
        val upload = s.upload ?: return
        if (!s.isSending || s.files.isEmpty()) return
        sendTicket++
        sendJob?.cancel(); sendJob = null
        mutableState.update { state ->
            // Its whole body was written: the server may have stored it without answering yet.
            val files = if (!upload.bodySent) state.files else state.files.mapIndexed { i, entry ->
                if (i == 0) entry.copy(error = "Cancelled after the upload finished. Check the timeline before sending it again.") else entry }
            state.copy(files = files, isSending = false, stoppingUploads = false, upload = null,
                sendError = "Upload cancelled. ${upload.position - 1} of ${upload.count} sent; ${files.size} still queued.")
        }
    }

    // Closes the disk snapshots of queued drops; the superclass implementation is empty.
    override fun onCleared() = invalidateSession()

    fun send() {
        val parsed = endpoint ?: return
        val credential = token ?: return
        var snapshot = mutableState.value
        if (!snapshot.canSend) return
        if (snapshot.timelineProtected) { sendAgent(); return }
        val hasText = snapshot.draft.any { !it.isWhitespace() }
        if (hasText && exceedsMessageLimit(snapshot.draft)) {
            rejectDrop("Text is limited to 64 KiB. Shorten it, or cut it and paste it again to queue it as a .txt file. Your draft was kept."); return
        }
        val continuingPhotoSummary = snapshot.files.any { it.assigned }
        val expiry = snapshot.expiryChoice.takeIf { it > 0 }
        val newCount = snapshot.files.count { !it.assigned }
        val batch = if (newCount > 1) java.util.UUID.randomUUID().toString().replace("-", "") else null
        mutableState.update { it.copy(files = it.files.map { file ->
            if (!file.assigned) file.copy(assigned = true, batchId = batch, expiresIn = expiry) else file
        }) }
        snapshot = mutableState.value
        val current = generation
        val sentDraftRevision = draftRevision
        val ticket = ++sendTicket
        val first = snapshot.files.firstOrNull()
        val upload = first?.let { UploadProgress(ticket, 1, snapshot.files.size, it.file.name, 0, 0, it.file.size,
            if (snapshot.files.any { entry -> entry.file.size == null }) null else snapshot.files.sumOf { entry -> entry.file.size!! }) }
        mutableState.update { it.copy(isSending = true, stoppingUploads = false, sendError = null, upload = upload,
            photoFallbackIds = if (continuingPhotoSummary) it.photoFallbackIds else emptySet()) }
        sendJob?.cancel()
        sendJob = scope.launch {
            try {
                // The queue as it was when Send was pressed, in order, then the text as the message after it.
                for ((index, entry) in snapshot.files.withIndex()) {
                    if (current != generation || ticket != sendTicket) return@launch
                    if (mutableState.value.stoppingUploads) {
                        mutableState.update { it.copy(sendError = "Stopped. ${it.files.size} file(s) still queued.") }
                        return@launch
                    }
                    if (index > 0) mutableState.update { state -> state.copy(upload = state.upload?.next(entry.file.name, entry.file.size)) }
                    val progress: (Long) -> Unit = { written ->
                        mutableState.update { state ->
                            val bar = state.upload
                            if (current != generation || ticket != sendTicket || bar?.ticket != ticket) state
                            else state.copy(upload = bar.copy(written = maxOf(bar.written, written)))
                        }
                    }
                    val message = service.sendExpiringFile(parsed, credential, entry.file, mutableState.value.maxFileBytes, entry.batchId, entry.expiresIn, progress)
                    if (current != generation || ticket != sendTicket) return@launch
                    append(ownReceipt(message))
                    confirmUploadedFile(entry, message)
                    entry.file.droppedFile?.close()
                    // The text still to come expires with its files, on a retry too.
                    if (!hasText) resetExpiryChoice()
                    if (entry.expiresIn != null && message.expiresAt == null) { expiryIgnored(); return@launch }
                }
                if (!hasText) return@launch
                if (mutableState.value.stoppingUploads) {
                    mutableState.update { it.copy(sendError = "Stopped. The files were sent; your text was not.") }
                    return@launch
                }
                val reply = snapshot.reply
                val message = if (reply == null) service.sendText(parsed, credential, snapshot.draft, expiry)
                    else service.sendReply(parsed, credential, snapshot.draft, expiry, reply.id, reply.group > 0)
                if (current != generation || ticket != sendTicket) return@launch
                append(ownReceipt(message))
                if (sentDraftRevision == draftRevision && state.value.draft == snapshot.draft) updateDraft("")
                mutableState.update { if (it.reply == snapshot.reply) it.copy(reply = null) else it }
                resetExpiryChoice()
                if (expiry != null && message.expiresAt == null) expiryIgnored()
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                if (current == generation && ticket == sendTicket) {
                    if (isUnauthorized(error)) handle(error, current, authenticated = true)
                    else mutableState.update { state ->
                        // The head was not confirmed: it keeps its reason and the rest wait behind it.
                        val head = state.files.firstOrNull()
                        if (head == null) state.copy(sendError = if (snapshot.files.isEmpty()) readable(error)
                            else "The files were sent, but not your text: ${readable(error)} Check the timeline before retrying.")
                        else state.copy(files = listOf(head.copy(error = readable(error))) + state.files.drop(1),
                            sendError = "${snapshot.files.size - state.files.size} of ${snapshot.files.size} sent. " +
                                "${head.file.name} was not confirmed. Check the timeline before retrying.")
                    }
                }
            } finally {
                if (current == generation && ticket == sendTicket) mutableState.update { it.copy(isSending = false, stoppingUploads = false, upload = null) }
            }
        }
    }

    /** Count only acknowledged originals. Confirmed queue IDs are never counted again on retry. */
    private fun confirmUploadedFile(entry: QueuedFile, message: FerryMessage) {
        val asFile = entry.file.mediaType.startsWith("image/") &&
            (message as? FerryMessage.File)?.file?.presentation == FilePresentation.File
        mutableState.update { it.copy(files = it.files.filterNot { file -> file.id == entry.id },
            photoFallbackIds = if (asFile) it.photoFallbackIds + entry.id else it.photoFallbackIds) }
    }

    fun canReply(message: FerryMessage): Boolean {
        val s = state.value
        if (!s.features.replies || s.locked || s.currentDevice == null || s.bulkRecall != null || s.edit != null || s.files.isNotEmpty() ||
            s.capturing || s.activePreviewSurface == null || message.id in s.recalling || message.id in retracted) return false
        if (!s.admitsMessageAction(message, s.messageActionContext)) return false
        return active && !s.isSending && !s.preparingFile && (!s.timelineProtected || s.agentReady && s.agent.pending == null && s.agent.media == null)
    }

    fun beginReply(message: FerryMessage, context: MessageActionContext = state.value.messageActionContext) =
        beginResultReply(message, context)

    /** Reply explicitly opens the original composer; merely opening a menu or selecting never navigates. */
    private fun beginResultReply(message: FerryMessage, context: MessageActionContext, groupSize: Int = 0) {
        if (context != state.value.messageActionContext || !canReply(message)) return
        fun put(original: FerryMessage) {
            if (canReply(original)) mutableState.update { it.copy(reply = PendingReply(original.id, original,
                agent = it.timelineProtected, timeline = it.timelineId, group = groupSize)) }
        }
        if (context.surface == PreviewSurface.Timeline) { put(message); return }
        scope.launch {
            try {
                if (revealOriginal(message.id, message.sequence, group = groupSize > 0, context = context)) {
                    state.value.messages.find { it.id == message.id }?.let(::put)
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (state.value.messageActionContext == context) mutableState.update {
                    it.copy(sendError = "Could not open the reply: ${readable(error)}")
                }
            }
        }
    }

    /** A group's Reply: its first file stands for the whole send, on a server that accepts reply_to_group. */
    fun canReplyGroup(members: List<FerryMessage.File>): Boolean {
        // reply_to_group resolves the whole server batch, never just a filtered subset.
        // Results keep each member's individual Reply; only chat offers the whole-send action.
        if (state.value.messageActionContext.surface != PreviewSurface.Timeline) return false
        val target = groupReplyTarget(members) ?: return false
        return state.value.features.replyGroups && canReply(target)
    }

    fun beginGroupReply(members: List<FerryMessage.File>, context: MessageActionContext = state.value.messageActionContext) {
        if (context != state.value.messageActionContext || !canReplyGroup(members) ||
            members.any { !state.value.admitsMessageAction(it, context) }) return
        beginResultReply(groupReplyTarget(members) ?: return, context, members.size)
    }

    fun cancelReply() = mutableState.update { if (it.reply == null || it.isSending || it.agent.pending?.busy == true) it else it.copy(reply = null) }

    /** A quote's tap: jump to the original, even when older than the loaded chat (the play bar's Go to message). */
    suspend fun openQuoted(ref: ReplyRef): Boolean {
        if (!ref.live) return false
        return revealOriginal(ref.id, checkNotNull(ref.sequence), group = ref.group)
    }

    fun canForward(message: FerryMessage): Boolean = canForwardSources(listOf(message), selecting = false)

    private fun canForwardSources(messages: List<FerryMessage>, selecting: Boolean): Boolean {
        val s = state.value
        val allText = messages.all { it is FerryMessage.Text }
        return (allText || s.features.messageForward) && active && messages.isNotEmpty() && !s.locked && s.currentDevice != null && s.forward == null && s.edit == null &&
            (s.bulkRecall == null || selecting && s.selectionActionsReady) && !s.timelineBusy && !s.preparingFile &&
            s.access == null && s.devices == null && messages.all { row ->
                row.id !in s.recalling && s.admitsMessageAction(row, s.messageActionContext)
            } && forwardDestinations(s.timelines, s.timelineId, allowAgent = allText).isNotEmpty()
    }

    fun canForwardSelection(): Boolean {
        val s = state.value
        val rows = s.selectedMessages
        return rows.size == s.bulkRecall?.selectedIds?.size && canForwardSources(rows, selecting = true)
    }

    fun beginForward(message: FerryMessage, context: MessageActionContext = state.value.messageActionContext) {
        if (context != state.value.messageActionContext || !canForward(message)) return
        mutableState.update { it.copy(forward = MessageForward(listOf(message), it.timelineId, context = context)) }
        loadTimelines()
    }

    fun beginForwardSelection() {
        if (!canForwardSelection()) return
        val rows = state.value.selectedMessages
        mutableState.update { it.copy(forward = MessageForward(rows, it.timelineId, context = it.messageActionContext)) }
        loadTimelines()
    }

    fun chooseForwardTarget(id: String) = mutableState.update { s ->
        val panel = s.forward
        if (panel == null || panel.context != s.messageActionContext || panel.busy || panel.unknown || panel.complete ||
            panel.completedCount > 0 && panel.targetId != id ||
            forwardDestinations(s.timelines, panel.sourceTimeline, allowAgent = panel.allText).none { it.id == id }) s
        else s.copy(forward = panel.copy(targetId = id, message = null))
    }

    fun cancelForward() {
        if (state.value.forward?.busy == true) return
        forwardJob?.cancel(); forwardJob = null
        mutableState.update { it.copy(forward = null) }
    }

    fun stopForward() = mutableState.update { s ->
        s.copy(forward = s.forward?.let { if (it.busy) it.copy(stopping = true) else it })
    }

    private fun confirmForwarded(source: FerryMessage) = mutableState.update { s ->
        val panel = s.forward ?: return@update s
        if (panel.sources.getOrNull(panel.completedCount)?.id != source.id) return@update s
        val count = panel.completedCount + 1
        val selection = if (s.bulkRecall?.context != panel.context) s.bulkRecall else s.bulkRecall?.let {
            val remaining = it.selectedIds - source.id
            // Like a manual uncheck: a forwarded message leaves the selection and resets any stale Delete retry.
            if (remaining.isEmpty() && it.context?.surface == PreviewSurface.Timeline) null else it.copy(selectedIds = remaining, attemptSize = 0, failures = it.failures - source.id,
                favoriteAttempt = null, tagAttempt = null, notice = null)
        }
        s.copy(bulkRecall = selection, forward = panel.copy(completedCount = count, complete = count == panel.sources.size,
            submitted = false, receipt = null, unknown = false))
    }

    fun forwardMessage() {
        val s = state.value
        val panel = s.forward ?: return
        val server = endpoint ?: return
        val credential = token ?: return
        val target = forwardDestinations(s.timelines, panel.sourceTimeline, allowAgent = panel.allText).find { it.id == panel.targetId } ?: return
        if (!active || s.locked || panel.context != s.messageActionContext || panel.busy || panel.unknown || panel.complete || s.timelineId != panel.sourceTimeline) return
        val current = generation
        mutableState.update { it.copy(forward = panel.copy(busy = true, stopping = false, submitted = false, message = null, receipt = null, receiptTarget = target)) }
        forwardJob = scope.launch {
            fun live() = current == generation && state.value.forward?.id == panel.id &&
                state.value.forward?.targetId == target.id && state.value.timelineId == panel.sourceTimeline
            var submitted = false
            var receiptId: String? = null
            try {
                for (source in panel.sources.drop(panel.completedCount)) {
                    if (!live() || !active || state.value.locked || state.value.forward?.stopping == true || state.value.messageActionContext != panel.context) break
                    submitted = false
                    receiptId = null
                    val original = state.value.visibleActionMessages.find { it.id == source.id }
                    if (!forwardSourceMatches(source, original))
                        throw FerryProtocolException("The original changed or was deleted. Close and review the message before forwarding.")
                    // Every copy gets a fresh destination and connector admission check.
                    val catalog = service.timelines(server, credential)
                    if (!live()) return@launch
                    if (catalog.none { it.id == target.id && it.protected == target.protected })
                        throw FerryProtocolException("This destination is no longer active.")
                    mutableState.update { it.copy(timelines = catalog) }
                    val ai = if (target.protected) service.localAi(server, credential) else null
                    if (!live() || !active || state.value.locked) return@launch
                    if (state.value.forward?.stopping == true || state.value.messageActionContext != panel.context) break
                    if (target.protected && (ai == null || !ai.enabled || !ai.canOperate || !ai.online || ai.timelineId != target.id))
                        throw FerryProtocolException("The Agent is unavailable or this device cannot submit turns.")
                    val latest = state.value.visibleActionMessages.find { it.id == source.id }
                    if (!forwardSourceMatches(source, latest) || source.id in state.value.recalling)
                        throw FerryProtocolException("The original changed or was deleted. Review it before forwarding.")
                    val text = source as? FerryMessage.Text
                    val serverCopy = state.value.features.messageForward
                    if (text == null && (!serverCopy || target.protected))
                        throw FerryProtocolException("Forwarding files requires an updated server and a regular destination timeline.")
                    val requestId = if (ai != null) newRequestId() else null
                    receiptId = requestId
                    submitted = true
                    mutableState.update { it.copy(forward = it.forward?.copy(submitted = true, receipt = requestId)) }
                    if (ai != null && requestId != null) {
                        val receipt = service.submitInteraction(server, credential, target.id,
                            IntegrationJson.interactionBody(requestId, ai.revision, "prompt", checkNotNull(text).text, null, emptyList()), requestId)
                        if (receipt.id != requestId) throw FerryProtocolException("The Agent did not confirm this forward.")
                        if (!live()) return@launch
                        recentTurn = AgentWait(server.origin, target.id, target.name, receipt.id, -1L) to elapsedMillis()
                        if (noticePanel.value.prefs.agentReplies && !notices.store.agentPrompted) {
                            if (!notices.requestable() || promptForNotifications()) notices.store.agentPrompted = true
                        }
                    } else {
                        val sent = if (serverCopy) service.forwardMessage(server.scoped(target.id), credential, panel.sourceTimeline, source)
                            else service.sendText(server.scoped(target.id), credential, checkNotNull(text).text)
                        if (!forwardCopyMatches(source, sent)) throw FerryProtocolException("The destination did not confirm this forward.")
                        if (!live()) return@launch
                    }
                    confirmForwarded(source)
                    submitted = false
                    receiptId = null
                }
                if (live()) mutableState.update { state ->
                    val progress = state.forward ?: return@update state
                    state.copy(forward = progress.copy(busy = false, stopping = false,
                        message = "Forwarded ${progress.completedCount} of ${progress.sources.size} messages to ${target.name}." +
                            if (progress.complete) "" else " The remaining messages were not sent."))
                }
            } catch (_: CancellationException) { return@launch }
            catch (error: Exception) {
                if (!live()) return@launch
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                val rejected = error is FerryApiException && error.code != "http_error" && error.status in 400..499 && error.status != 408
                val unknown = submitted && !rejected
                mutableState.update { state ->
                    val progress = state.forward ?: return@update state
                    state.copy(forward = progress.copy(busy = false, stopping = false, unknown = unknown, submitted = submitted,
                        receipt = receiptId.takeIf { unknown }, message = "${progress.completedCount} of ${progress.sources.size} forwarded. " +
                            if (unknown) "Forward outcome unknown. ${if (receiptId != null) "Check the receipt" else "Check the destination timeline"} before sending again. Remaining messages were not sent."
                            else "Could not forward: ${readable(error)}"))
                }
            } finally {
                if (forwardJob === currentCoroutineContext()[Job]) forwardJob = null
            }
        }
    }

    fun checkForwardOutcome() {
        val s = state.value
        val panel = s.forward ?: return
        val id = panel.receipt ?: return
        val target = panel.receiptTarget ?: return
        val source = panel.sources.getOrNull(panel.completedCount) ?: return
        val server = endpoint ?: return
        val credential = token ?: return
        if (!active || s.locked || !panel.unknown || panel.busy) return
        val current = generation
        mutableState.update { it.copy(forward = panel.copy(busy = true, message = "Checking receipt…")) }
        forwardJob = scope.launch {
            try {
                val receipt = service.interactionReceipt(server, credential, target.id, id)
                if (receipt.id != id) throw FerryProtocolException("The Agent did not confirm this receipt.")
                if (current != generation || state.value.forward?.id != panel.id || state.value.forward?.receipt != id) return@launch
                confirmForwarded(source)
                mutableState.update { state ->
                    val progress = state.forward ?: return@update state
                    state.copy(forward = progress.copy(busy = false, stopping = false,
                        message = "Forwarded ${progress.completedCount} of ${progress.sources.size} to ${target.name} · ${AgentReceiptView.stateLabel(receipt.state)}" +
                            if (progress.complete) "" else ". Choose Forward to send the remaining messages."))
                }
            } catch (_: CancellationException) { return@launch }
            catch (error: Exception) {
                if (current != generation || state.value.forward?.id != panel.id || state.value.forward?.receipt != id) return@launch
                if (isUnauthorized(error)) handle(error, current, authenticated = true)
                else mutableState.update { it.copy(forward = it.forward?.copy(busy = false, stopping = false,
                    message = "Receipt not confirmed: ${readable(error)}. Nothing was resent.")) }
            } finally {
                if (forwardJob === currentCoroutineContext()[Job]) forwardJob = null
            }
        }
    }

    private fun suspendForward(clear: Boolean = false) {
        forwardJob?.cancel(); forwardJob = null
        mutableState.update { s -> s.copy(forward = if (clear) null else s.forward?.let { panel ->
            if (!panel.busy) panel else panel.copy(busy = false, stopping = false, unknown = panel.submitted,
                message = if (panel.submitted) "Forward interrupted. Check the destination before sending again." else "Forward interrupted. No further messages were sent.")
        }) }
    }

    fun beginEdit(id: String, context: MessageActionContext = state.value.messageActionContext) {
        if (context != state.value.messageActionContext || state.value.visibleActionMessages.none { it.id == id }) return
        discardVoice(); discardCamera()
        mutableState.update { state ->
        val message = state.visibleActionMessages.find { it.id == id } as? FerryMessage.Text
        if (!active || context != state.messageActionContext || state.locked || !state.editSupported || message == null || state.currentDevice == null ||
            state.serverChange != null || state.access != null || state.devices != null || state.isSending || state.preparingFile ||
            state.bulkRecall != null || state.edit != null || id in state.recalling) state
        else state.copy(edit = MessageEdit(id, message.editSequence, message.text, dismissedPreviews = message.dismissedPreviews, context = context))
    }
    }

    fun updateEditDraft(text: String) = mutableState.update { state ->
        val edit = state.edit
        if (!active || state.locked || edit == null || edit.saving) state else state.copy(edit = edit.copy(draft = text, error = null))
    }

    fun cancelEdit() {
        if (state.value.edit?.saving == true) return
        editHistoryRequest++; editHistoryJob?.cancel(); editHistoryJob = null
        mutableState.update { it.copy(edit = null, selectText = null) }
    }

    /** Restoring changes only the current draft; Save still compares the current message version. */
    fun restoreEditRevision(sequence: Long) = mutableState.update { s ->
        val edit = s.edit
        val revision = edit?.history?.rows?.find { it.sequence == sequence }
        if (!active || s.locked || edit == null || edit.saving || revision == null || s.editTarget == null) s
        else s.copy(edit = edit.copy(draft = revision.text, error = null))
    }

    fun loadEditHistory(more: Boolean = false) {
        val s = state.value
        val edit = s.edit ?: return
        val server = endpoint ?: return
        val credential = token ?: return
        if (!active || s.locked || !s.features.textHistory || edit.saving || edit.history.loading ||
            (more && (!edit.history.hasMore || edit.history.stale))) return
        val before = if (more) edit.history.nextBefore else 0L
        val current = generation
        val request = ++editHistoryRequest
        editHistoryJob?.cancel()
        mutableState.update { it.copy(edit = it.edit?.copy(history = edit.history.copy(loading = true, error = null))) }
        editHistoryJob = scope.launch {
            fun live() = current == generation && request == editHistoryRequest && state.value.edit?.id == edit.id
            try {
                val page = service.textHistory(server, credential, edit.id, before)
                if (!live()) return@launch
                mutableState.update { now ->
                    val editor = now.edit ?: return@update now
                    val old = editor.history
                    val history = if (more && old.version != page.currentSequence)
                        old.copy(loading = false, stale = true, error = "History changed. Refresh to read the latest revisions.")
                    else TextEditHistory(rows = (if (more) old.rows else emptyList()) + page.revisions,
                        version = page.currentSequence, loaded = true, hasMore = page.hasMore, nextBefore = page.nextBefore)
                    now.copy(edit = editor.copy(history = history))
                }
            } catch (_: CancellationException) { return@launch }
            catch (error: Exception) {
                if (!live()) return@launch
                if (isUnauthorized(error)) handle(error, current, authenticated = true)
                else mutableState.update { now -> now.copy(edit = now.edit?.let {
                    it.copy(history = it.history.copy(loading = false, error = "Could not load edit history: ${readable(error)}"))
                }) }
            } finally {
                if (editHistoryJob === currentCoroutineContext()[Job]) editHistoryJob = null
            }
        }
    }

    fun dismissEditPreview(url: String) = mutableState.update { s ->
        val edit = s.edit
        if (!active || s.locked || !s.features.previewDismissal || edit == null || edit.saving || s.editTarget == null ||
            messageLinks(edit.draft).none { it.url == url }) s
        else if (edit.dismissedPreviews.size >= 128) s.copy(edit = edit.copy(error = "This message has reached its preview removal limit."))
        else s.copy(edit = edit.copy(dismissedPreviews = edit.dismissedPreviews + url, error = null))
    }

    /** Review the exact server version shown in the dialog, without changing the draft or saving it. */
    fun reviewLatestEdit(shownSequence: Long) = mutableState.update { state ->
        val edit = state.edit
        if (!active || state.locked || edit == null || edit.saving || shownSequence <= edit.base || state.editTarget?.editSequence != shownSequence) state
        else state.copy(edit = edit.copy(base = shownSequence, dismissedPreviews = edit.dismissedPreviews + state.editTarget!!.dismissedPreviews, conflict = false, error = null))
    }

    fun saveEdit() {
        val state = mutableState.value
        val edit = state.edit?.let { it.copy(history = it.history.copy(loading = false)) } ?: return
        val latest = state.editTarget ?: return
        if (!active || state.locked || !state.editSupported) return
        if (edit.context != state.messageActionContext || state.visibleActionMessages.none { it.id == edit.id }) {
            mutableState.update { it.copy(edit = it.edit?.copy(error = "This message is no longer in these results. Copy your draft or close and review the original.")) }
            return
        }
        if (!edit.canSave(latest)) return
        val server = endpoint ?: return
        val credential = token ?: return
        val current = generation
        editHistoryRequest++; editHistoryJob?.cancel(); editHistoryJob = null
        val saving = edit.copy(saving = true, error = null)
        mutableState.update { it.copy(edit = saving) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (edit.context != mutableState.value.messageActionContext || mutableState.value.visibleActionMessages.none { it.id == edit.id }) {
                    mutableState.update { it.copy(edit = it.edit?.copy(saving = false, error = "Results changed before saving. Your draft has been kept.")) }
                    return@launch
                }
                val updated = if (state.features.previewDismissal)
                    service.editText(server, credential, edit.id, edit.draft, edit.base, edit.dismissedPreviews)
                    else service.editText(server, credential, edit.id, edit.draft, edit.base)
                if (current != generation || mutableState.value.edit !== saving) return@launch
                if (updated.id != edit.id || updated.sequence != latest.sequence || updated.editSequence <= edit.base || updated.text != edit.draft || !updated.dismissedPreviews.containsAll(edit.dismissedPreviews)) {
                    throw FerryProtocolException("The server did not confirm this edit. Compare the current version before retrying.")
                }
                append(updated)
                applyEdit(updated)
                mutableState.update {
                    if ((it.editTarget?.editSequence ?: 0L) > updated.editSequence) it.copy(edit = edit.copy(conflict = true,
                        error = "Your edit was saved, then changed again. Your draft has been kept.")) else it.copy(edit = null, selectText = null)
                }
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                if (current != generation || mutableState.value.edit !== saving) return@launch
                if (isUnauthorized(error)) handle(error, current, authenticated = true)
                else {
                    val conflict = error is FerryApiException && error.status == 409 && error.code == "edit_conflict"
                    val detail = when {
                        conflict -> "Another edit was saved. Your draft has been kept."
                        error is FerryApiException && error.status == 404 -> "The server could not edit this message. Your draft has been kept; the feed will confirm whether it was deleted."
                        else -> readable(error)
                    }
                    mutableState.update { it.copy(edit = edit.copy(conflict = conflict, error = detail)) }
                }
            } finally {
                if (editJob === currentCoroutineContext()[Job]) editJob = null
            }
        }
        editJob = job
        job.start()
    }

    private fun suspendEdit() {
        editHistoryRequest++; editHistoryJob?.cancel(); editHistoryJob = null
        mutableState.update { state -> state.copy(edit = state.edit?.let { edit ->
            if (edit.history.loading) edit.copy(history = edit.history.copy(loading = false, error = "History loading interrupted. Try again.")) else edit
        }) }
        editJob?.cancel(); editJob = null
        mutableState.update { state -> state.copy(edit = state.edit?.let {
            if (it.saving) it.copy(saving = false, error = "Edit interrupted. Compare the current version before retrying.") else it
        }) }
    }

    fun recall(message: FerryMessage, context: MessageActionContext = state.value.messageActionContext) {
        val parsed = endpoint ?: return
        val credential = token ?: return
        if (!active || !state.value.admitsMessageAction(message, context) || mutableState.value.locked || mutableState.value.edit != null || mutableState.value.serverChange != null || mutableState.value.bulkRecall != null || message.id in mutableState.value.recalling) return
        val current = generation
        mutableState.update { it.copy(recalling = it.recalling + message.id, sendError = null) }
        scope.launch {
            try {
                if (current != generation || !state.value.admitsMessageAction(message, context)) return@launch
                service.retract(parsed, credential, message.id)
                if (current == generation) removeMessage(message.id)
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                if (current == generation) {
                    if (isUnauthorized(error)) handle(error, current, authenticated = true)
                    else mutableState.update { it.copy(sendError = "Could not delete message: ${readable(error)}") }
                }
            } finally {
                if (current == generation) mutableState.update { it.copy(recalling = it.recalling - message.id) }
            }
        }
    }

    fun startRecallSelection() = selectMessages(emptyList(), state.value.messageActionContext)

    /** An explicit menu command, optionally starting with exactly the represented message/group members. */
    fun selectMessages(shown: List<FerryMessage>, context: MessageActionContext) {
        val s = state.value
        if (!active || !s.canStartMessageSelection || bulkRecallJob?.isActive == true ||
            context != s.messageActionContext || shown.any { !s.admitsMessageAction(it, context) }) return
        discardVoice(); discardCamera()
        mutableState.update {
            val next = it.retireMessageActions()
            next.copy(bulkRecall = BulkRecall(shown.mapTo(linkedSetOf()) { row -> row.id }, context = next.messageActionContext))
        }
    }

    fun toggleRecallSelection(id: String) = mutableState.update { state ->
        val batch = state.bulkRecall
        if (!state.canChangeSelection || batch == null || state.visibleActionMessages.none { it.id == id }) state
        else {
            val ids = if (id in batch.selectedIds) batch.selectedIds - id else batch.selectedIds + id
            state.copy(bulkRecall = batch.copy(selectedIds = ids, attemptSize = 0, failures = batch.failures - id, favoriteAttempt = null, tagAttempt = null, notice = null, skippedIds = emptySet()))
        }
    }

    fun selectedTextToCopy(): String? {
        val s = state.value
        return if (active && s.selectionActionsReady) s.selectedTexts?.joinToString("\n\n") { it.text } else null
    }

    fun selectionFavoriteRequest(retry: Boolean = false): SelectionFavoriteRequest? {
        val s = state.value
        val batch = s.bulkRecall ?: return null
        if (!active || !s.selectionActionsReady || !s.display.favorites || s.favorites.pollCursor == null ||
            batch.selectedIds.isEmpty() || s.selectedMessages.size != batch.selectedIds.size) return null
        val previous = batch.favoriteAttempt?.takeIf { retry && it.remaining.isNotEmpty() }
        if (retry && previous == null) return null
        val desired = previous?.request?.favorite ?: !s.selectedMessages.all { s.favorites.starred(it.id) }
        val targets = s.selectedMessages.filter { row ->
            if (previous != null) row.id in previous.remaining else s.favorites.starred(row.id) != desired
        }
        if (targets.isEmpty()) return null
        return SelectionFavoriteRequest(batch.selectedIds, targets.map { it.id }, desired,
            targets.associate { it.id to s.favorites.versions[it.id] }, s.timelineId, s.messageActionContext)
    }

    /** Sequential writes keep their explicit direction across partial failure and Stop. */
    fun setSelectedFavorites(request: SelectionFavoriteRequest) {
        val s = state.value
        val batch = s.bulkRecall ?: return
        val parsed = endpoint ?: return
        val credential = token ?: return
        if (!active || !s.selectionActionsReady || !s.display.favorites || s.favorites.pollCursor == null ||
            s.timelineId != request.timeline || request.context != s.messageActionContext || batch.context != request.context ||
            batch.selectedIds != request.selection || s.selectedMessages.size != batch.selectedIds.size ||
            request.ids.isEmpty() || !request.selection.containsAll(request.ids)) return
        if (!request.favorite && request.ids.any { s.favorites.versions[it] != request.versions[it] }) {
            mutableState.update { it.copy(bulkRecall = it.bulkRecall?.copy(notice = "Favorites changed. Review the selection before removing favorites.")) }
            return
        }
        val current = generation
        val attempt = SelectionFavoriteAttempt(request, request.ids.toSet())
        mutableState.update { it.copy(bulkRecall = batch.copy(phase = BulkRecallPhase.RUNNING, attemptSize = 0,
            failures = emptyMap(), favoriteAttempt = attempt, tagAttempt = null, notice = null)) }
        bulkRecallJob = scope.launch {
            fun live() = current == generation && state.value.messageActionContext == request.context &&
                state.value.bulkRecall?.favoriteAttempt?.id == attempt.id
            fun finished(id: String, error: String? = null, skipped: Boolean = false) {
                if (!live()) return
                mutableState.update { state ->
                    val selection = state.bulkRecall ?: return@update state
                    val progress = selection.favoriteAttempt ?: return@update state
                    state.copy(favorites = if (error == null) state.favorites.copy(errors = state.favorites.errors - id) else state.favorites,
                        bulkRecall = selection.copy(favoriteAttempt = progress.copy(
                        remaining = if (error == null) progress.remaining - id else progress.remaining,
                        failures = if (error == null) progress.failures - id else progress.failures + (id to error),
                        skipped = if (skipped) progress.skipped + id else if (error == null) progress.skipped - id else progress.skipped)))
                }
            }
            try {
                for (id in request.ids) {
                    if (!live() || !active || !state.value.display.favorites || state.value.bulkRecall?.phase != BulkRecallPhase.RUNNING) break
                    val shown = state.value
                    if (id !in shown.bulkRecall!!.selectedIds || shown.visibleActionMessages.none { it.id == id }) { finished(id, skipped = true); continue }
                    if (shown.favorites.starred(id) == request.favorite) { finished(id); continue }
                    if (!request.favorite && shown.favorites.versions[id] != request.versions[id]) {
                        val reason = "Favorite changed on another device. Review before removing it."
                        finished(id, reason)
                        mutableState.update { it.copy(favorites = it.favorites.copy(errors = it.favorites.errors + (id to reason))) }
                        break
                    }
                    mutableState.update { it.copy(favorites = it.favorites.copy(pending = it.favorites.pending + id, errors = it.favorites.errors - id)) }
                    try {
                        val change = service.setFavorite(parsed, credential, id, request.favorite)
                        if (current != generation) break
                        if (change.id != id || change.favorite != request.favorite)
                            throw FerryProtocolException("The server did not confirm this favorite change.")
                        finished(id)
                        applyStars(listOf(change))
                    } catch (error: CancellationException) { throw error }
                    catch (error: Exception) {
                        if (!live()) break
                        if (isUnauthorized(error)) { handle(error, current, authenticated = true); break }
                        val reason = "Favorite update not confirmed: ${readable(error)}. It may already be applied; Retry keeps the same action."
                        finished(id, reason)
                        mutableState.update { it.copy(favorites = it.favorites.copy(errors = it.favorites.errors + (id to reason))) }
                        break
                    } finally {
                        if (current == generation) mutableState.update { it.copy(favorites = it.favorites.copy(pending = it.favorites.pending - id)) }
                    }
                }
            } finally {
                if (live()) mutableState.update { state ->
                    val selection = state.bulkRecall ?: return@update state
                    state.copy(bulkRecall = selection.copy(phase = BulkRecallPhase.SELECTING))
                }
                if (bulkRecallJob === currentCoroutineContext()[Job]) bulkRecallJob = null
            }
        }
    }

    fun setSelectedTag(tagId: String, adding: Boolean, retry: Boolean = false) {
        val s = state.value
        val batch = s.bulkRecall ?: return
        val parsed = endpoint ?: return
        val credential = token ?: return
        val tag = s.tags.catalog?.get(tagId)
        if (!active || !s.selectionActionsReady || !s.display.tags || !s.tags.canSet) return
        if (tag == null || !tag.availableIn(s.timelineId)) {
            mutableState.update { it.copy(bulkRecall = it.bulkRecall?.copy(notice = "The tag is no longer available. Review the current tags.")) }
            return
        }
        val previous = batch.tagAttempt?.takeIf { retry && it.tagId == tagId && it.adding == adding }
        if (retry && previous == null) return
        val targets = s.selectedMessages.filter {
            if (previous != null) it.id in previous.remaining else (tagId in s.tags.ids(it)) != adding
        }
        if (targets.isEmpty()) return
        val current = generation
        val ids = targets.map { it.id }
        val attempt = SelectionTagAttempt(tagId, tag.name, adding, ids, ids.toSet())
        mutableState.update { it.copy(bulkRecall = batch.copy(phase = BulkRecallPhase.RUNNING, attemptSize = 0,
            failures = emptyMap(), favoriteAttempt = null, tagAttempt = attempt, notice = null),
            tags = it.tags.copy(errors = it.tags.errors - SELECTED_TAGS_KEY - ids.toSet())) }
        bulkRecallJob = scope.launch {
            fun live() = current == generation && state.value.messageActionContext == batch.context &&
                state.value.bulkRecall?.tagAttempt?.id == attempt.id
            fun finished(done: Collection<String>, failure: String? = null, skipped: Boolean = false) {
                if (!live()) return
                mutableState.update { state ->
                    val selection = state.bulkRecall ?: return@update state
                    val progress = selection.tagAttempt ?: return@update state
                    state.copy(bulkRecall = selection.copy(tagAttempt = progress.copy(
                        remaining = if (failure == null) progress.remaining - done.toSet() else progress.remaining,
                        failures = if (failure == null) progress.failures - done.toSet() else progress.failures + done.associateWith { failure },
                        skipped = if (skipped) progress.skipped + done else if (failure == null) progress.skipped - done.toSet() else progress.skipped)))
                }
            }
            try {
                for (chunk in ids.chunked(TagJson.MAX_MESSAGES)) {
                    if (!live() || !active || state.value.bulkRecall?.phase != BulkRecallPhase.RUNNING) break
                    val shown = state.value
                    val present = shown.visibleActionMessages.associateBy { it.id }
                    val outstanding = chunk.filter { id ->
                        val row = present[id]
                        row != null && id in shown.bulkRecall!!.selectedIds && (tagId in shown.tags.ids(row)) != adding
                    }
                    val unavailable = chunk.filter { it !in present || it !in shown.bulkRecall!!.selectedIds }
                    finished(unavailable, skipped = true)
                    finished(chunk - outstanding.toSet() - unavailable.toSet())
                    if (outstanding.isEmpty()) continue
                    if (!shown.display.tags || shown.tags.catalog?.get(tagId)?.availableIn(shown.timelineId) != true) {
                        val reason = "The tag is no longer available. Review the current tags."
                        finished(outstanding, reason)
                        mutableState.update { it.copy(bulkRecall = it.bulkRecall?.copy(notice = reason)) }
                        break
                    }
                    updateTags { it.copy(pending = it.pending + outstanding, errors = it.errors - outstanding.toSet() - SELECTED_TAGS_KEY) }
                    try {
                        val changes = service.setMessageTags(parsed, credential, outstanding,
                            if (adding) listOf(tagId) else emptyList(), if (adding) emptyList() else listOf(tagId))
                        if (current != generation) break
                        val confirmed = changes.filter { it.id in outstanding && (tagId in it.tags) == adding }.map { it.id }.toSet()
                        finished(confirmed)
                        applyTagChanges(changes)
                        if (!live()) break
                        val unconfirmed = outstanding.filterNot { it in confirmed }
                        if (unconfirmed.isNotEmpty()) {
                            val reason = "Some tag updates were not confirmed. They may already be applied; review the tags before retrying."
                            finished(unconfirmed, reason)
                            updateTags { it.copy(errors = it.errors + (SELECTED_TAGS_KEY to reason) + unconfirmed.associateWith { reason }) }
                            break
                        }
                    } catch (error: CancellationException) { throw error }
                    catch (error: Exception) {
                        if (!live()) break
                        if (isUnauthorized(error)) { handle(error, current, authenticated = true); break }
                        val reason = "Tags not confirmed: ${readable(error)}. They may already be applied; Retry keeps the same ${if (adding) "Apply" else "Remove"} action."
                        finished(outstanding, reason)
                        updateTags { it.copy(errors = it.errors + (SELECTED_TAGS_KEY to reason) + outstanding.associateWith { reason }) }
                        val code = (error as? FerryApiException)?.code
                        if (code == "tag_not_allowed" || code == "not_found") loadTagCatalog()
                        break
                    } finally {
                        if (current == generation) updateTags { it.copy(pending = it.pending - outstanding.toSet()) }
                    }
                }
            } finally {
                if (live()) mutableState.update { state ->
                    val selection = state.bulkRecall ?: return@update state
                    state.copy(bulkRecall = selection.copy(phase = BulkRecallPhase.SELECTING))
                }
                if (bulkRecallJob === currentCoroutineContext()[Job]) bulkRecallJob = null
            }
        }
    }

    fun retrySelectedTags() {
        val attempt = state.value.bulkRecall?.tagAttempt ?: return
        setSelectedTag(attempt.tagId, attempt.adding, retry = true)
    }

    fun requestBulkRecall() = mutableState.update { state ->
        val batch = state.bulkRecall
        if (!state.canChangeSelection || batch == null || batch.selectedIds.isEmpty() || state.selectedMessages.size != batch.selectedIds.size) state
        else state.copy(bulkRecall = batch.copy(phase = BulkRecallPhase.CONFIRMING, favoriteAttempt = null, tagAttempt = null, notice = null))
    }

    fun cancelBulkRecall() = mutableState.update { state ->
        val batch = state.bulkRecall ?: return@update state
        state.copy(messageActionRevision = state.messageActionRevision + if (batch.phase == BulkRecallPhase.SELECTING) 1 else 0,
            bulkRecall = when (batch.phase) {
            BulkRecallPhase.SELECTING -> null
            BulkRecallPhase.CONFIRMING -> batch.copy(phase = BulkRecallPhase.SELECTING)
            // A DELETE already sent may have committed. Let it resolve; never start the next one.
            BulkRecallPhase.RUNNING, BulkRecallPhase.STOPPING -> batch.copy(phase = BulkRecallPhase.STOPPING)
        })
    }

    fun confirmBulkRecall() {
        val s = state.value
        val batch = s.bulkRecall ?: return
        if (!active || s.locked || batch.context != s.messageActionContext || batch.phase != BulkRecallPhase.CONFIRMING ||
            batch.selectedIds.isEmpty() || s.selectedMessages.size != batch.selectedIds.size) return
        val parsed = endpoint ?: return
        val credential = token ?: return
        val current = generation
        val ids = s.selectedMessages.mapTo(linkedSetOf()) { it.id }
        mutableState.update { it.copy(bulkRecall = batch.copy(selectedIds = ids, phase = BulkRecallPhase.RUNNING,
            attemptSize = ids.size, failures = emptyMap(), favoriteAttempt = null, tagAttempt = null, skippedIds = emptySet())) }
        bulkRecallJob = scope.launch {
            try {
                for (id in ids) {
                    val remaining = mutableState.value.bulkRecall
                    if (current != generation || state.value.messageActionContext != batch.context || remaining == null || remaining.context != batch.context || remaining.phase != BulkRecallPhase.RUNNING) break
                    if (id !in remaining.selectedIds || state.value.visibleActionMessages.none { it.id == id }) continue // Already recalled by another device.
                    mutableState.update { it.copy(recalling = it.recalling + id) }
                    try {
                        service.retract(parsed, credential, id)
                        if (current != generation) break
                        removeMessage(id)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (current != generation) break
                        if (isUnauthorized(error)) {
                            handle(error, current, authenticated = true)
                            break
                        }
                        mutableState.update { state ->
                            val live = state.bulkRecall
                            if (live == null || live.context != batch.context || id !in live.selectedIds) state
                            else state.copy(bulkRecall = live.copy(failures = live.failures + (id to readable(error))))
                        }
                    } finally {
                        if (current == generation) mutableState.update { it.copy(recalling = it.recalling - id) }
                    }
                }
            } finally {
                if (current == generation) mutableState.update { state ->
                    val live = state.bulkRecall?.takeIf { it.context == batch.context } ?: return@update state
                    state.copy(bulkRecall = if (live.selectedIds.isEmpty() && live.context?.surface == PreviewSurface.Timeline) null
                        else live.copy(phase = BulkRecallPhase.SELECTING))
                }
                if (bulkRecallJob === currentCoroutineContext()[Job]) bulkRecallJob = null
            }
        }
    }

    private fun removeMessage(id: String) {
        val server = endpoint
        val credential = token
        if (server != null && credential != null) service.forgetImagePreview(server, credential, id)
        imageJobs.remove(id)?.cancel(); imageJobs.remove("full:$id")?.cancel()
        loadingImages.remove(id); loadingImages.remove("full:$id")
        metadata.forget(id); videoImages.forget(id)
        favoriteJobs.remove(id)?.cancel()
        retracted.add(id)
        pendingEdits.remove(id)
        if (mutableState.value.edit?.id == id) { editJob?.cancel(); editJob = null }
        mutableState.update { state ->
            val messages = state.messages.filterNot { it.id == id }
            val batch = state.bulkRecall?.withoutPendingActionTargets(setOf(id))?.let {
                val ids = it.selectedIds - id
                if (!it.busy && it.context?.surface == PreviewSurface.Timeline && (messages.isEmpty() || (id in it.selectedIds && ids.isEmpty()))) null
                else it.copy(selectedIds = ids, failures = it.failures - id, skippedIds = it.skippedIds - id,
                    phase = if (it.context?.surface != PreviewSurface.Timeline && id in it.selectedIds && it.phase == BulkRecallPhase.CONFIRMING) BulkRecallPhase.SELECTING else it.phase)
            }
            state.copy(messages = messages, favoriteRows = state.favoriteRows.filterNot { it.id == id }, search = state.search?.invalidate(id), images = state.images - id, fullImages = state.fullImages - id, bulkRecall = batch, favorites = state.favorites.remove(id), tags = state.tags.remove(id),
                // Keep a deleted message's draft readable for copying, as iOS and Web do.
                edit = state.edit?.let { if (it.id == id) it.copy(saving = false, conflict = false, error = null) else it })
        }
    }

    /** A composed row owns its decoded thumbnail until virtualization disposes that row. */
    internal fun retainImage(id: String): () -> Unit {
        val owner = generation
        var released = false
        shownImages[id] = (shownImages[id] ?: 0) + 1
        return {
            if (!released && owner == generation) {
                released = true
                val count = shownImages[id] ?: 0
                if (count <= 1) shownImages.remove(id) else shownImages[id] = count - 1
                trimImages()
            }
        }
    }

    /** Only the selected original is read. Neighbors remain lightweight thumbnails. */
    internal fun retainGalleryImages(ids: List<String>): () -> Unit {
        require(ids.isNotEmpty() && ids.size <= 3)
        if (!active || state.value.locked) return {}
        val lease = Any()
        releaseGalleryReads(keeping = ids)
        galleryImageLease = lease
        galleryImages = ids.distinct()
        mutableState.update { it.copy(fullImages = it.fullImages.filterKeys { id -> id == ids.first() }) }
        return {
            if (galleryImageLease === lease) {
                releaseGalleryReads(keeping = emptyList())
                galleryImageLease = null
                galleryImages = emptyList()
                mutableState.update { it.copy(fullImages = emptyMap()) }
            }
        }
    }

    private fun releaseGalleryReads(keeping: List<String>) {
        val obsolete = galleryImages.filter { it !in keeping && it !in shownImages } +
            imageJobs.keys.filter { it.startsWith("full:") && it != keeping.firstOrNull()?.let { id -> "full:$id" } }
        obsolete.forEach { key ->
            imageJobs.remove(key)?.cancel()
            loadingImages.remove(key)
        }
        // A gallery lease owns pending work, not the persistent cache or a still-rendered row.
    }

    private fun clearImageTracking(clearShown: Boolean = true) {
        if (clearShown) shownImages.clear()
        galleryImageLease = null
        galleryImages = emptyList()
    }

    private fun trimImages() = mutableState.update { state ->
        val images = LinkedHashMap(state.images)
        var bytes = images.values.sumOf { it?.allocationByteCount?.toLong() ?: 0L }
        for (id in images.keys.toList()) {
            if (bytes <= (32L shl 20) && images.size <= 64) break
            if (id in shownImages || id in galleryImages) continue
            bytes -= images.remove(id)?.allocationByteCount ?: 0
        }
        state.copy(images = images)
    }

    // A preview read never downloads the original. Tap-to-preview still authorizes only a thumbnail.
    fun loadImage(message: FerryMessage.File, explicitlyRequested: Boolean = false) =
        loadImageRepresentation(message, explicitlyRequested, full = false)

    internal fun loadFullImage(message: FerryMessage.File) =
        loadImageRepresentation(message, explicitlyRequested = true, full = true)

    private fun loadImageRepresentation(message: FerryMessage.File, explicitlyRequested: Boolean, full: Boolean) {
        if (!active || mutableState.value.locked || (!explicitlyRequested && !mutableState.value.display.automaticImages) || !message.file.canPreviewInline) return
        val parsed = endpoint ?: return
        val credential = token ?: return
        val key = if (full) "full:${message.id}" else message.id
        val known = if (full) mutableState.value.fullImages else mutableState.value.images
        if (known.containsKey(message.id) || !loadingImages.add(key)) return
        val current = generation
        val job = scope.launch(start = CoroutineStart.LAZY) {
            fun live() = current == generation && active && !mutableState.value.locked && message.id !in retracted &&
                (explicitlyRequested || mutableState.value.display.automaticImages) &&
                (!full || galleryImages.firstOrNull() == message.id)
            try {
                imageLane.read(priority = full) {
                    if (!live()) return@read
                    val decoded = try {
                        val bytes = if (full) service.attachment(parsed, credential, message.file)
                            else service.thumbnail(parsed, credential, message)
                        withContext(ioDispatcher) { decodeInlinePreview(bytes, maxPixel = if (full) 1600 else ImagePreviewDisk.MAX_EDGE) }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        null
                    } catch (_: OutOfMemoryError) {
                        null // Keep the original downloadable on devices with a smaller image budget.
                    }
                    currentCoroutineContext().ensureActive()
                    if (!live()) return@read
                    mutableState.update { state ->
                        if (full) state.copy(fullImages = mapOf(message.id to decoded))
                        else state.copy(images = LinkedHashMap(state.images).apply { put(message.id, decoded) })
                    }
                    if (!full) trimImages()
                }
            } finally {
                if (imageJobs[key] === currentCoroutineContext()[Job]) {
                    imageJobs.remove(key)
                    loadingImages.remove(key)
                }
            }
        }
        imageJobs[key] = job
        job.start()
    }

    private fun pauseImagePreviews() {
        imageReconciliation?.cancel()
        imageReconciliation = null
        nextImageReconciliation = 0L
        service.pauseImagePreviews()
    }

    /** Check all persisted timelines after foreground/reconnect, and periodically while connected.
     * Expiry is complementary; deletion is resolved against the server's authoritative live set. */
    private fun reconcileImagePreviewsIfDue(current: Long, parsed: ServerEndpoint, credential: String) {
        if (!state.value.features.imagePreviews || imageReconciliation != null || elapsedMillis() < nextImageReconciliation) return
        val ids = state.value.images.keys + state.value.fullImages.keys
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val removed = service.reconcileImagePreviews(parsed, credential, ids)
                currentCoroutineContext().ensureActive()
                if (current != generation || !active || state.value.locked) return@launch
                removed.forEach { id ->
                    imageJobs.remove(id)?.cancel(); imageJobs.remove("full:$id")?.cancel()
                    loadingImages.remove(id); loadingImages.remove("full:$id")
                }
                // Images that failed while validation was unavailable load again.
                val failed = if (imageValidationFailed) state.value.images.filterValues { it == null }.keys else emptySet()
                imageValidationFailed = false
                mutableState.update { state ->
                    val full = state.fullImages - removed
                    val unavailable = galleryImages.firstOrNull()?.takeIf { it in removed }
                    // Keep a resolved failure for the open page: no image remains and no request is pending.
                    state.copy(images = state.images - removed - failed,
                        fullImages = if (unavailable != null) full + (unavailable to null) else full)
                }
                nextImageReconciliation = elapsedMillis() + 60_000L
            } catch (error: Exception) {
                // Failed validation leaves disk bytes unadmitted. The feed stays live and can retry it.
                if (error !is CancellationException) imageValidationFailed = true
            } finally {
                if (imageReconciliation === currentCoroutineContext()[Job]) imageReconciliation = null
            }
        }
        imageReconciliation = job
        job.start()
    }

    internal val systemDownloads: Boolean get() = downloads?.available == true
    internal val downloadNoticesRequestable: Boolean get() = downloads?.requestable() == true

    private fun downloadRows(surface: PreviewSurface): List<FerryMessage> = when (surface) {
        PreviewSurface.Timeline -> state.value.messages
        PreviewSurface.Favorites -> state.value.favoriteRows
        PreviewSurface.Search -> state.value.search?.hits.orEmpty()
    }

    internal fun askDownload(kind: PickKind, selection: DownloadSelection?, group: GroupSave?, zip: ExportZip?) {
        val s = state.value
        if (!active || s.locked || s.currentDevice == null) return
        val surface = s.activePreviewSurface
        val ask = when (kind) {
            PickKind.Save -> {
                if (surface == null || selection == null) return
                val message = downloadRows(surface).find { it.id == selection.id } as? FerryMessage.File ?: return
                if (message.file != selection.file || message.id in s.recalling) return
                DownloadAsk.File(message, surface)
            }
            PickKind.GroupZip -> {
                if (group == null || surface == null) return
                val members = downloadRows(surface).filterIsInstance<FerryMessage.File>().filter { it.id in group.ids }
                if (members.size != group.ids.size || members.any { it.batchId != group.batch || it.id in s.recalling }) return
                DownloadAsk.Group(group, surface, members.sumOf { it.file.size })
            }
            PickKind.ExportZip -> {
                val panel = s.export ?: return
                if (zip == null || panel.prepared != zip || panel.busy || !panel.zip) return
                DownloadAsk.Export(zip, s.timeline.name)
            }
            else -> return
        }
        downloadAskGeneration = generation
        mutableState.update { it.copy(downloadAsk = ask) }
    }

    fun cancelDownloadAsk() = mutableState.update { it.copy(downloadAsk = null) }

    internal fun confirmDownload(): DownloadAsk? {
        val ask = state.value.downloadAsk ?: return null
        cancelDownloadAsk()
        val s = state.value
        if (!active || s.locked || generation != downloadAskGeneration) return null
        val valid = when (ask) {
            is DownloadAsk.File -> s.activePreviewSurface == ask.surface &&
                downloadRows(ask.surface).any { it.id == ask.message.id && it is FerryMessage.File && it.file == ask.message.file && it.id !in s.recalling }
            is DownloadAsk.Group -> s.activePreviewSurface == ask.surface && ask.request.ids.all { id ->
                downloadRows(ask.surface).any { it.id == id && it is FerryMessage.File && it.batchId == ask.request.batch && id !in s.recalling } }
            is DownloadAsk.Export -> s.export?.prepared == ask.request && s.export?.busy == false &&
                endpoint?.origin == ask.request.origin && s.currentDevice?.id == ask.request.deviceId
        }
        if (!valid) { mutableState.update { it.copy(sendError = "The view changed. Nothing was downloaded.") }; return null }
        return ask
    }

    fun saveToDownloads(message: FerryMessage.File): Boolean {
        val host = downloads?.takeIf { it.available } ?: return false
        return save(message, host, "Downloads/Ferry", photo = false) { host.create(message.file.name) }
    }

    /** False when nothing was started here: below Android 10 the system's save picker is the way. */
    fun saveToPhotos(message: FerryMessage.File): Boolean {
        val host = downloads?.takeIf { it.available } ?: return false
        if (state.value.admitsMessageAction(message, state.value.messageActionContext)) {
            save(message, QuietDownloads(host), "Pictures/Ferry", photo = true) { host.createPhoto(message.file.name, message.file.mediaType) }
        }
        return true
    }

    private fun save(message: FerryMessage.File, host: DownloadHost, folder: String, photo: Boolean, create: () -> String): Boolean {
        if (!active || state.value.locked || endpoint == null || token == null) return false
        if (downloadJob?.isActive == true) { mutableState.update { it.copy(sendError = "Wait for the current download to finish.") }; return false }
        val uri = try { create() } catch (error: Exception) {
            val problem = "Could not save ${message.file.name} to $folder: ${readable(error)}"
            mutableState.update { it.copy(sendError = problem, savedDownload = null, downloadError = problem, lastSave = MessageSave(message.id, photo)) }
            return false
        }
        download(message.file, message.id, uri, host, photo)
        return true
    }

    fun openDownload(saved: SavedDownload) {
        if (!active || state.value.locked) return
        try { downloads?.open(saved.name, saved.uri) } catch (error: Exception) {
            mutableState.update { it.copy(sendError = "Could not open ${saved.name}: ${readable(error)}") }
        }
    }

    fun openSavedDownload(key: String) {
        if (!active || state.value.locked) return
        // Resolve from the live session instead of retaining a URI in a stale row callback.
        state.value.savedDownloads[key]?.let(::openDownload)
    }

    fun dismissDownloadFeedback(expected: SavedDownload? = null) = mutableState.update {
        if (expected != null && it.savedDownload != expected) it else it.copy(savedDownload = null, downloadError = null)
    }

    fun cancelDownload(id: String) {
        if (state.value.downloadingMessageId != id) return
        downloadJob?.cancel()
        downloadJob = null
        downloadTicket++
        mutableState.update { it.copy(downloadingMessageId = null, downloadProgress = null,
            statusMessage = "Download cancelled. Nothing was saved.") }
    }

    fun download(file: FerryFile, messageId: String, destinationUri: String, system: DownloadHost? = null, photo: Boolean = false) {
        val parsed = endpoint
        val credential = token
        if (!active || mutableState.value.locked || parsed == null || credential == null) {
            val removed = contentStore.delete(destinationUri)
            mutableState.update { it.copy(sendError = if (removed) "Reconnect to Ferry, then try saving the file again."
                else "Reconnect to Ferry and remove the empty destination file before trying again.") }
            return
        }
        if (downloadJob?.isActive == true) {
            val removed = contentStore.delete(destinationUri)
            mutableState.update { it.copy(sendError = if (removed) "Wait for the current download to finish."
                else "Wait for the current download and remove the empty destination file.") }
            return
        }
        val current = generation
        val ticket = ++downloadTicket
        val key = "download:$messageId:$ticket"
        mutableState.update { it.copy(downloadingMessageId = messageId, downloadProgress = DownloadProgress(messageId, file.name, 0, file.size),
            savedDownload = null, downloadError = null, sendError = null, lastSave = MessageSave(messageId, photo)) }
        // Enter the cleanup boundary before a lock or disconnect can cancel this newly created pending entry.
        downloadJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                publishDownload(system, contentStore, key, file.name, destinationUri, file.size, progress = { written ->
                    if (current == generation && ticket == downloadTicket) mutableState.update { it.copy(
                        downloadProgress = DownloadProgress(messageId, file.name, written, file.size)) }
                }) { progress -> service.download(parsed, credential, file, destinationUri, progress) }
                if (current == generation && ticket == downloadTicket) mutableState.update {
                    it.copy(statusMessage = if (system == null) "Saved ${file.name}" else null,
                        savedDownload = if (system != null) SavedDownload(file.name, destinationUri, photo) else null,
                        savedDownloads = it.savedDownloads + (messageId to SavedDownload(file.name, destinationUri, photo))) }
            } catch (_: CancellationException) { return@launch }
            catch (error: Exception) {
                if (current == generation && ticket == downloadTicket) {
                    if (isUnauthorized(error)) handle(error, current, authenticated = true)
                    else mutableState.update { it.copy(sendError = readable(error), downloadError = readable(error)) }
                }
            } finally {
                if (current == generation && ticket == downloadTicket) mutableState.update {
                    it.copy(downloadingMessageId = null, downloadProgress = null) }
            }
        }
    }

    fun updateDisplay(requested: DisplayOptions) {
        val value = requested.copy(linkCards = mutableState.value.display.linkCards, // The server owns this one.
            deviceTimeZone = if (requested.customTimeZone && requested.deviceTimeZone.isEmpty())
                FerryTimeZones.deviceDefault() else requested.deviceTimeZone)
        if (!active || mutableState.value.locked || mutableState.value.access == null) return
        try {
            require(validProfileName(value.alias)) { "Use at most 64 UTF-8 bytes without control characters." }
            require(value.deviceTimeZone.isEmpty() && !value.customTimeZone || FerryTimeZones.supported(value.deviceTimeZone) ||
                value.deviceTimeZone == state.value.display.deviceTimeZone && FerryTimeZones.validId(value.deviceTimeZone)) {
                "Choose a time zone available on this device."
            }
            val old = mutableState.value.display
            settings.display = value
            if (!value.inlineMedia || !value.playBar) { playbackJob?.cancel(); playbackJob = null }
            if (old.automaticYouTubeThumbnails != value.automaticYouTubeThumbnails) { metadata.clear(); videoImages.clear() }
            if (old.automaticImages && !value.automaticImages) {
                loadingImages.toList().forEach { imageJobs.remove(it)?.cancel() }
                loadingImages.clear(); clearImageTracking(clearShown = false)
            }
            mutableState.update { it.copy(display = value, settingsMessage = null,
                images = if (old.automaticImages && !value.automaticImages) emptyMap() else it.images) }
            if (!value.showStorageIndicator) stopStorageRead(clear = true)
            if (!value.tags) { closeTags(); pruneTagFilter() }
            if (!value.favorites && old.favorites) closeFavorites()
            if (old.alias != value.alias || old.photo != value.photo || old.aliasConfigured != value.aliasConfigured || old.photoConfigured != value.photoConfigured) shareProfile()
        } catch (error: Exception) {
            mutableState.update { it.copy(settingsMessage = readable(error)) }
        }
    }

    fun beginHeaderPhotoPick(): String? {
        if (!active || mutableState.value.locked || mutableState.value.access == null) return null
        return java.util.UUID.randomUUID().toString().also { photoTicket = it }
    }

    fun finishHeaderPhotoPick(ticket: String?, uri: String?) {
        if (ticket == null || ticket != photoTicket) return
        photoTicket = null
        if (!active || mutableState.value.locked || uri == null || mutableState.value.access == null) return
        val current = generation
        val request = ++photoRevision
        photoJob?.cancel()
        mutableState.update { it.copy(photoBusy = true, photoDraft = null, settingsMessage = null) }
        photoJob = scope.launch {
            try {
                val photo = withContext(ioDispatcher) {
                    contentStore.open(uri).use(::headerPhotoSource)
                }
                if (current == generation && request == photoRevision && mutableState.value.access != null) {
                    mutableState.update { it.copy(photoDraft = PhotoDraft(photo)) }
                }
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                if (current == generation && request == photoRevision) mutableState.update { it.copy(settingsMessage = readable(error)) }
            } finally {
                if (current == generation && request == photoRevision) mutableState.update { it.copy(photoBusy = false) }
            }
        }
    }

    /** Only Save commits the framed photo; all cancellation paths keep the previous profile. */
    internal fun savePhotoDraft(frame: PhotoFrame) {
        val state = mutableState.value
        val draft = state.photoDraft ?: return
        if (!active || state.locked || state.photoBusy || state.access == null) return
        val current = generation
        val request = ++photoRevision
        mutableState.update { it.copy(photoBusy = true) }
        photoJob = scope.launch {
            try {
                val photo = withContext(ioDispatcher) { framedHeaderPhoto(draft.image, frame) }
                if (current != generation || request != photoRevision || mutableState.value.access == null) return@launch
                val display = mutableState.value.display.copy(photo = photo, photoConfigured = true)
                settings.display = display
                mutableState.update { it.copy(display = display, photoDraft = null, settingsMessage = null) }
                shareProfile()
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                if (current == generation && request == photoRevision) mutableState.update {
                    it.copy(photoDraft = draft.copy(error = "Photo not saved. ${readable(error)}"))
                }
            } finally {
                if (current == generation && request == photoRevision) mutableState.update { it.copy(photoBusy = false) }
            }
        }
    }

    fun discardPhotoDraft() {
        photoRevision++
        photoJob?.cancel(); photoJob = null
        mutableState.update { it.copy(photoDraft = null, photoBusy = false) }
    }

    fun removeHeaderPhoto() {
        if (!active || mutableState.value.locked) return
        photoRevision++
        photoJob?.cancel(); photoTicket = null
        mutableState.update { it.copy(photoBusy = false, photoDraft = null) }
        updateDisplay(mutableState.value.display.copy(photo = null, photoConfigured = true))
    }

    fun retryProfile() = shareProfile()

    private fun shareProfile() {
        val snapshot = mutableState.value
        if (!active || snapshot.locked || !snapshot.display.profileConfigured || (!snapshot.features.senderNames && !snapshot.features.senderPhotos)) return
        val server = endpoint ?: return
        val credential = token ?: return
        val device = snapshot.currentDevice?.id ?: return
        profileRevision++
        if (profileJob?.isActive == true) return
        val current = sessionGeneration
        val job = scope.launch(start = CoroutineStart.LAZY) {
            mutableState.update { it.copy(profileBusy = true, profileError = null) }
            try {
                var applied = -1L
                while (current == sessionGeneration && active && !mutableState.value.locked && applied != profileRevision) {
                    val version = profileRevision
                    val display = mutableState.value.display
                    try {
                        // Read before writing: a prior attempt may have committed before its reply was lost.
                        var remote = service.deviceProfile(server, credential, device)
                        if (current != sessionGeneration || !active || mutableState.value.locked) return@launch
                        if (snapshot.features.senderNames && display.aliasConfigured && remote.displayName.orEmpty() != display.alias) {
                            val name = if (display.alias.isEmpty()) { service.removeDisplayName(server, credential, device); null }
                                else service.setDisplayName(server, credential, device, display.alias)
                            remote = remote.copy(displayName = name)
                        }
                        if (current != sessionGeneration || !active || mutableState.value.locked) return@launch
                        if (snapshot.features.senderPhotos && display.photoConfigured) {
                            val local = display.photo?.let { java.util.Base64.getDecoder().decode(it) }
                            val photo = try { service.devicePhoto(server, credential, device) }
                                catch (error: FerryApiException) { if (error.status == 404) null else throw error }
                            if (current != sessionGeneration || !active || mutableState.value.locked) return@launch
                            val revision = when {
                                local == null && photo == null -> null
                                local == null -> { service.removeDevicePhoto(server, credential, device); null }
                                photo != null && local.contentEquals(photo.bytes) -> photo.revision
                                else -> service.setDevicePhoto(server, credential, device, local)
                            }
                            remote = remote.copy(photo = revision)
                        }
                        if (current != sessionGeneration || !active || mutableState.value.locked) return@launch
                        mutableState.update { it.copy(currentDevice = remote, profileError = null) }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (current != sessionGeneration || !active || mutableState.value.locked) return@launch
                        if (isUnauthorized(error)) { handle(error, generation, authenticated = true); return@launch }
                        mutableState.update { it.copy(profileError = "Saved on this device, but the shared profile was not confirmed: ${readable(error)}") }
                        if (version == profileRevision) break
                    }
                    applied = version
                }
            } finally {
                if (current == sessionGeneration) mutableState.update { it.copy(profileBusy = false) }
                if (profileJob === currentCoroutineContext()[Job]) profileJob = null
            }
        }
        profileJob = job
        job.start()
    }

    fun requestSenderPhoto(device: String, revision: String) {
        val key = "$device:$revision"
        val snapshot = mutableState.value
        if (!active || snapshot.locked || !snapshot.features.senderPhotos || snapshot.senderPhotos.containsKey(key) || !loadingSenderPhotos.add(key)) return
        val server = endpoint ?: return
        val credential = token ?: return
        val current = generation
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                imageLane.read {
                    if (current != generation) return@read
                    val bitmap = try {
                        val photo = service.devicePhoto(server, credential, device)
                        // An older row asks with the revision it was sent under; the device's current photo is the one to show.
                        withContext(ioDispatcher) {
                            val source = headerPhotoSource(photo.bytes.inputStream())
                            try { decodeHeaderPhoto(centeredHeaderPhoto(source)) } finally { source.recycle() }
                        }
                    } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
                    if (current == generation) mutableState.update { state ->
                        val photos = LinkedHashMap(state.senderPhotos).apply { put(key, bitmap) }
                        while (photos.size > 64) photos.remove(photos.keys.first())
                        state.copy(senderPhotos = photos)
                    }
                }
            } finally {
                if (imageJobs[key] === currentCoroutineContext()[Job]) {
                    imageJobs.remove(key)
                    loadingSenderPhotos.remove(key)
                }
            }
        }
        imageJobs[key] = job
        job.start()
    }

    // ---- Message expiry and timeline auto-cleanup -------------------------------------------------
    // The composer's expiry choice follows the local default until the user picks another value, and
    // returns to it after a confirmed send and on every timeline or server switch. Auto-cleanup reads,
    // previews and writes the open timeline's server-wide setting. [cleanupRequest] names the dialog's
    // one request; a close, a newer request or the generation gate drops a reply that outlives it.

    private var cleanupJob: Job? = null
    private var cleanupRequest = 0L

    fun chooseExpiry(seconds: Long) {
        val s = state.value
        if (!active || s.locked || s.isSending || s.timelineProtected || !s.display.expiringMessages || !(seconds == 0L || Durations.valid(seconds))) return
        mutableState.update { it.copy(expiryOverride = seconds) }
    }

    /** Stored with the display preferences of this installation. */
    fun setDefaultExpiry(seconds: Long) {
        val s = state.value
        if (!active || s.locked || !(seconds == 0L || Durations.valid(seconds))) return
        val display = s.display.copy(defaultExpiry = seconds)
        try {
            settings.display = display.copy(linkCards = false)
            mutableState.update { it.copy(display = display) }
        } catch (error: Exception) {
            mutableState.update { it.copy(sendError = "Could not save the default expiry: ${readable(error)}") }
        }
    }

    private fun resetExpiryChoice() = mutableState.update { if (it.expiryOverride == null) it else it.copy(expiryOverride = null) }

    /** A server that predates expiring messages may store one without it. Say so; never resend. */
    private fun expiryIgnored() = mutableState.update { it.copy(sendError =
        "This Ferry server did not apply the expiry, so the last message was sent without one. Update the server to send expiring messages.") }

    /** A timeline or server switch: the next send follows the default again, and the dialog belongs to the old timeline. */
    private fun resetTimelineSettings() {
        dropAutoCleanup()
        resetExpiryChoice()
    }

    private fun dropAutoCleanup() {
        cleanupRequest++
        cleanupJob?.cancel(); cleanupJob = null
        mutableState.update { if (it.autoCleanup == null) it else it.copy(autoCleanup = null) }
    }

    private fun updateCleanup(change: (AutoCleanupPanel) -> AutoCleanupPanel) =
        mutableState.update { s -> s.autoCleanup?.let { s.copy(autoCleanup = change(it)) } ?: s }

    fun openAutoCleanup() {
        val s = state.value
        if (!active || s.locked || !s.display.autoCleanup || s.legacyFeed || s.currentDevice == null || s.autoCleanup != null || s.phase != ConnectionPhase.CONNECTED) return
        mutableState.update { it.copy(autoCleanup = AutoCleanupPanel(s.timelineId, s.timeline.name)) }
        readRetention()
    }

    /** A sent change must report its outcome first. */
    fun closeAutoCleanup() {
        if (state.value.autoCleanup?.saving != true) dropAutoCleanup()
    }

    /** Cancel on the confirmation step returns to the choices. Nothing was sent. */
    fun reviewAutoCleanupChoices() = updateCleanup { if (it.busy || it.confirm == null) it else it.copy(confirm = null, error = null) }

    /** Off, or longer than the reviewed value, saves at once. Turning on or shortening previews and asks first. */
    fun saveAutoCleanup(seconds: Long) {
        val panel = state.value.autoCleanup ?: return
        val expected = panel.expected ?: return
        if (panel.busy || panel.confirm != null || !(seconds == 0L || Durations.valid(seconds))) return
        when {
            seconds == expected -> dropAutoCleanup()
            seconds == 0L || (expected != 0L && seconds > expected) -> writeRetention(seconds, expected)
            else -> previewRetention(seconds, expected)
        }
    }

    fun confirmAutoCleanup() {
        val panel = state.value.autoCleanup ?: return
        val review = panel.confirm ?: return
        val expected = panel.expected ?: return
        if (!panel.busy) writeRetention(review.seconds, expected)
    }

    /** Starts the dialog's one request. The gate closes once the session, timeline, opening or dialog moves on. */
    private fun beginCleanup(start: (AutoCleanupPanel) -> AutoCleanupPanel): (() -> Boolean)? {
        val panel = state.value.autoCleanup ?: return null
        if (endpoint == null || token == null || !active || state.value.locked) return null
        cleanupJob?.cancel(); cleanupJob = null
        val request = ++cleanupRequest
        val current = generation
        updateCleanup(start)
        return { current == generation && request == cleanupRequest && state.value.timelineId == panel.timelineId &&
            state.value.autoCleanup?.timelineId == panel.timelineId }
    }

    private fun launchCleanup(live: () -> Boolean, work: suspend (ServerEndpoint, String, String) -> Unit, failure: (Exception) -> Unit) {
        val server = checkNotNull(endpoint)
        val credential = checkNotNull(token)
        val id = checkNotNull(state.value.autoCleanup).timelineId
        cleanupJob = scope.launch {
            try {
                work(server, credential, id)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (!live()) return@launch
                if (isUnauthorized(error)) handle(error, generation, authenticated = true) else failure(error)
            }
        }
    }

    /** Reads the current value; [notice] explains why it is being read again. */
    private fun readRetention(notice: String? = null) {
        val live = beginCleanup { it.copy(expected = null, confirm = null, busy = true, saving = false, error = notice) } ?: return
        launchCleanup(live, { server, credential, id ->
            val now = service.timelineRetention(server, credential, id)
            if (live()) {
                noteRetention(id, now.seconds)
                updateCleanup { it.copy(expected = now.seconds, busy = false) }
            }
        }) { error ->
            val problem = if (error is FerryApiException && error.status == 404 && error.code != "timeline_not_found")
                "Auto-cleanup is not available on this server. Check for a Ferry server update." else "Could not read auto-cleanup: ${readable(error)}"
            updateCleanup { it.copy(busy = false, error = listOfNotNull(notice, problem).joinToString(" ")) }
        }
    }

    private fun previewRetention(seconds: Long, expected: Long) {
        val live = beginCleanup { it.copy(busy = true, error = null) } ?: return
        launchCleanup(live, { server, credential, id ->
            val preview = service.timelineRetention(server, credential, id, seconds)
            if (!live()) return@launchCleanup
            noteRetention(id, preview.seconds)
            if (preview.seconds != expected) updateCleanup { it.copy(expected = preview.seconds, busy = false, error = CLEANUP_CHANGED) }
            else updateCleanup { it.copy(busy = false, confirm = RetentionReview(seconds, checkNotNull(preview.affected))) }
        }) { error -> updateCleanup { it.copy(busy = false, error = "Could not check this timeline: ${readable(error)}") } }
    }

    /** One PUT bound to the reviewed value. A failure may follow a committed write, so it is reported and never retried. */
    private fun writeRetention(seconds: Long, expected: Long) {
        val live = beginCleanup { it.copy(busy = true, saving = true, error = null) } ?: return
        launchCleanup(live, { server, credential, id ->
            val stored = service.setTimelineRetention(server, credential, id, seconds, expected)
            if (!live()) return@launchCleanup
            noteRetention(id, stored)
            cleanupRequest++; cleanupJob = null
            mutableState.update { it.copy(autoCleanup = null) }
            // A catalog read already in flight predates this write; read it again.
            timelineJob?.cancel(); timelineJob = null
            loadTimelines()
        }) { error ->
            if (error is FerryApiException && error.status == 409 && error.code == "timeline_changed") readRetention(CLEANUP_CHANGED)
            else updateCleanup { it.copy(busy = false, saving = false, confirm = null,
                error = "Not confirmed: ${readable(error)} Review the current setting before trying again.") }
        }
    }

    /** Keep the header and menu in step with the value the server just reported. */
    private fun noteRetention(id: String, seconds: Long) = mutableState.update { s ->
        fun TimelineInfo.with() = if (this.id == id) copy(retentionSeconds = seconds.takeIf { it > 0 }) else this
        s.copy(timeline = s.timeline.with(), timelines = s.timelines.map { it.with() })
    }


    fun loadTimelines() {
        val server = endpoint ?: return
        val credential = token ?: return
        if (!active || state.value.locked) return
        val current = generation
        timelineJob?.cancel()
        timelineJob = scope.launch {
            try {
                val rows = service.timelines(server, credential)
                if (current != generation) return@launch
                mutableState.update { it.copy(timelines = rows, timelinesMissing = false, timeline = rows.find { row -> row.id == it.timelineId } ?: it.timeline,
                    timelineError = if (rows.none { row -> row.id == it.timelineId }) "This timeline no longer exists. Choose another timeline." else null) }
                publishShareDestination()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation) return@launch
                if (isUnauthorized(error)) handle(error, current, authenticated = true)
                else if (error is FerryApiException && error.status == 404 && state.value.timeline.isDefault)
                    mutableState.update { it.copy(timelines = emptyList(), timelinesMissing = true, timelineError = null) }
                else mutableState.update { it.copy(timelineError = readable(error)) }
            }
        }
    }

    fun requestTimeline(next: TimelineInfo) {
        val s = state.value
        if (!active || s.locked || s.currentDevice == null || next.id == s.timelineId || s.timelines.none { it.id == next.id }) return
        if (s.timelineBusy) { mutableState.update { it.copy(timelineError = "Wait for the current change or transfer to finish.") }; return }
        if (!persistComposerDraft()) return
        if (s.hasTransientWork) mutableState.update { it.copy(pendingTimeline = next) } else openTimeline(next)
    }
    fun cancelTimelineSwitch() { mutableState.update { it.copy(pendingTimeline = null) } }
    fun confirmTimelineSwitch() {
        val next = state.value.pendingTimeline ?: return
        if (state.value.timelineBusy || state.value.timelines.none { it.id == next.id } || !persistComposerDraft()) return
        openTimeline(next)
    }
    private fun openTimeline(next: TimelineInfo) {
        val server = endpoint ?: return
        val credential = token ?: return
        val device = state.value.currentDevice ?: return
        val catalog = state.value.timelines
        invalidateSession()
        endpoint = server.scoped(next.id); token = credential
        mutableState.update { it.copy(currentDevice = device, timeline = next, timelines = catalog, messages = emptyList(),
            draft = "", pendingTimeline = null, timelineEditor = null, clearHistory = null, timelineError = null,
            phase = ConnectionPhase.CONNECTED, statusMessage = null, sendError = null) }
        rememberTimeline(server.origin, device.id, next.id)
        // The next share follows at once: the server's confirmation can take a while, or never come.
        if (!next.protected) ShareDestination.of(shareOwner(server.origin, credential), settings.shareDestination)
            ?.let { settings.shareDestination = it.copy(timeline = next).encode() }
        restoreComposerDraft()
        readSessionInfo(generation)
        startPolling()
    }

    private fun rememberTimeline(origin: String, device: String, timeline: String) {
        runCatching { settings.rememberTimeline(origin, device, timeline) }.exceptionOrNull()?.let { error ->
            mutableState.update { it.copy(timelineError = readable(error)) }
        }
    }

    /** Resolve startup before admitting a draft, feed or Send to the selected room. */
    private suspend fun restoreLastTimeline(server: ServerEndpoint, credential: String, device: String, current: Long) {
        val saved = runCatching { settings.lastTimeline(server.origin, device) }.getOrNull()
        if (saved == null || saved == ServerEndpoint.DEFAULT_TIMELINE || draftDirty || noticeTarget != null) return
        val rows = try { service.timelines(server, credential) }
            catch (error: FerryApiException) { if (error.status == 404) emptyList() else throw error }
        if (current != generation || !active || state.value.locked) throw CancellationException()
        // Typing or a notification received while the catalog was loading owns
        // the next destination; do not move that newer work to a remembered room.
        if (draftDirty || noticeTarget != null) return
        val selected = rows.firstOrNull { it.id == saved }
            ?: rows.firstOrNull { it.isDefault } ?: TimelineInfo(ServerEndpoint.DEFAULT_TIMELINE, "Default")
        endpoint = server.scoped(selected.id)
        mutableState.update { it.copy(timeline = selected, timelines = rows) }
    }

    fun openClearHistory() {
        val server = endpoint ?: return; val credential = token ?: return
        val s = state.value
        if (!active || s.locked || s.timelineBusy || s.hasUnsentWork) return
        val current = generation; val id = s.timelineId
        mutableState.update { it.copy(clearHistory = ClearHistoryPanel()) }
        editorJob = scope.launch {
            try {
                val detail = service.timelineDetail(server, credential, id)
                if (current == generation && state.value.clearHistory != null) mutableState.update { it.copy(clearHistory = ClearHistoryPanel(detail, false)) }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { if (current == generation) mutableState.update { it.copy(clearHistory = ClearHistoryPanel(busy = false, error = readable(error))) } }
        }
    }
    fun closeClearHistory() {
        if (state.value.clearHistory?.detail != null && state.value.clearHistory?.busy == true) return
        editorJob?.cancel(); editorJob = null
        mutableState.update { it.copy(clearHistory = null) }
    }
    fun confirmClearHistory(phrase: String) {
        val server = endpoint ?: return; val credential = token ?: return
        val panel = state.value.clearHistory ?: return; val detail = panel.detail ?: return
        if (!active || state.value.locked || state.value.timelineBusy || state.value.hasUnsentWork || panel.busy ||
            phrase != TimelineJson.CLEAR_PHRASE || detail.id != state.value.timelineId) return
        val current = generation
        mutableState.update { it.copy(clearHistory = panel.copy(busy = true, error = null)) }
        editorJob = scope.launch {
            try {
                service.clearTimeline(server, credential, detail.id, detail.revision)
                if (current != generation) return@launch
                mutableState.update { it.copy(clearHistory = null, statusMessage = "History cleared.") }
                // Keep the live cursor: the server's retraction stream removes the cleared content.
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { if (current == generation) mutableState.update { it.copy(clearHistory = ClearHistoryPanel(busy = false,
                error = "Not confirmed. Close and review the latest history before retrying: " + readable(error))) } }
        }
    }

    private val FerryUiState.editableTimeline: Boolean get() = !timeline.isDefault && !timeline.protected && timelines.any { it.id == timelineId }

    fun openTimelineEditor(mode: TimelineEdit) {
        val s = state.value
        if (!active || s.locked || s.currentDevice == null || s.timelines.isEmpty() || s.timelineEditor != null) return
        if (mode != TimelineEdit.Add && !s.editableTimeline) return
        if (mode == TimelineEdit.Remove && (s.timelineBusy || s.hasUnsentWork)) {
            mutableState.update { it.copy(timelineEditor = TimelineEditor(mode, error = if (s.timelineBusy)
                "Wait for the current change or transfer to finish, then try again." else
                "Send or discard your draft, edits and queued files before permanently removing this timeline.")) }
            return
        }
        mutableState.update { it.copy(timelineEditor = TimelineEditor(mode, busy = mode == TimelineEdit.Remove)) }
        if (mode == TimelineEdit.Remove) reviewRemoval()
    }

    fun closeTimelineEditor() {
        val editor = state.value.timelineEditor ?: return
        // Only a review still loading may be abandoned; a sent rename or removal must report its outcome.
        if (editor.busy && !(editor.mode == TimelineEdit.Remove && editor.detail == null)) return
        editorJob?.cancel(); editorJob = null
        mutableState.update { it.copy(timelineEditor = null) }
    }

    private fun reviewRemoval() {
        val server = endpoint ?: return
        val credential = token ?: return
        val id = state.value.timelineId
        val current = generation
        editorJob = scope.launch {
            try {
                val detail = service.timelineDetail(server, credential, id)
                if (current != generation || state.value.timelineEditor?.mode != TimelineEdit.Remove) return@launch
                if (detail.protected) throw FerryProtocolException("This timeline cannot be removed.")
                mutableState.update { it.copy(timelineEditor = TimelineEditor(TimelineEdit.Remove, detail = detail)) }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation || state.value.timelineEditor?.mode != TimelineEdit.Remove) return@launch
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                mutableState.update { it.copy(timelineEditor = TimelineEditor(TimelineEdit.Remove, error = "Could not review this timeline: ${readable(error)}")) }
            }
        }
    }

    /** Add opens the new timeline (asking first about unsent work); Rename keeps the ID, history and draft. */
    fun saveTimelineName(input: String) {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        val editor = s.timelineEditor ?: return
        if (!active || s.locked || editor.busy || editor.mode == TimelineEdit.Remove) return
        val name = input.trim()
        TimelineJson.nameProblem(name)?.let { problem -> mutableState.update { it.copy(timelineEditor = editor.copy(error = problem)) }; return }
        val rename = editor.mode == TimelineEdit.Rename
        if (rename && !s.editableTimeline) return
        val expected = s.timeline.name
        val id = s.timelineId
        val current = generation
        mutableState.update { it.copy(timelineEditor = editor.copy(busy = true, error = null,
            message = if (rename) "Renaming timeline…" else "Adding timeline…")) }
        editorJob = scope.launch {
            try {
                val room = if (rename) service.renameTimeline(server, credential, id, name, expected) else service.createTimeline(server, credential, name)
                if (current != generation) return@launch
                if (rename) mutableState.update { st ->
                    // A rename never changes auto-cleanup; keep the catalog's value whatever the reply carries.
                    fun TimelineInfo.renamed() = room.copy(retentionSeconds = retentionSeconds)
                    st.copy(timelines = st.timelines.map { if (it.id == room.id) it.renamed() else it },
                        timeline = if (st.timelineId == room.id) st.timeline.renamed() else st.timeline, timelineEditor = null,
                        statusMessage = "Renamed timeline to “${room.name}”.")
                } else mutableState.update { st -> st.copy(timelines = st.timelines + room, timelineEditor = null) }
                publishShareDestination()
                if (!rename) requestTimeline(room)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation) return@launch
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                mutableState.update { it.copy(timelineEditor = editor.copy(busy = false, message = null,
                    error = "Could not confirm the ${if (rename) "rename" else "new timeline"}: ${readable(error)}")) }
                if (error is FerryApiException && error.status == 409) loadTimelines()
            }
        }
    }

    /** [phrase] must be the exact, untranslated `Delete timeline`. Neither Default nor the managed timeline qualifies. */
    fun confirmRemoveTimeline(phrase: String) {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        val editor = s.timelineEditor ?: return
        val detail = editor.detail ?: return
        if (!active || s.locked || editor.busy || phrase != TimelineJson.REMOVE_PHRASE || detail.id != s.timelineId || !s.editableTimeline ||
            s.timelineBusy || s.hasUnsentWork) return
        val current = generation
        mutableState.update { it.copy(timelineEditor = editor.copy(busy = true, error = null, message = "Removing timeline…")) }
        editorJob = scope.launch {
            try {
                service.removeTimeline(server, credential, detail.id, detail.revision)
                if (current != generation) return@launch
                mutableState.update { st -> st.copy(timelines = st.timelines.filterNot { it.id == detail.id }, timelineEditor = null) }
                publishShareDestination()
                openTimeline(state.value.timelines.firstOrNull { it.isDefault } ?: TimelineInfo(ServerEndpoint.DEFAULT_TIMELINE, "Default"))
                mutableState.update { it.copy(statusMessage = "Removed “${detail.name}”.") }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation) return@launch
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                mutableState.update { it.copy(timelineEditor = TimelineEditor(TimelineEdit.Remove, error =
                    "Not confirmed: ${readable(error)} Close and review the latest timeline before trying again.")) }
            }
        }
    }

    private fun updateDevices(change: (DevicesPanel) -> DevicesPanel) =
        mutableState.update { s -> s.devices?.let { s.copy(devices = change(it)) } ?: s }

    fun openDevices() {
        val server = endpoint ?: return
        val s = state.value
        if (!active || s.locked || token == null || s.currentDevice == null || s.devices != null || s.access != null ||
            s.viewingFavorites || s.bulkRecall != null) return
        discardCamera(); discardVoice()
        closeSettings(); stopStorageRead(clear = false)
        mutableState.update { it.copy(devices = DevicesPanel(address = server.origin)) }
        refreshDevices()
    }

    fun closeDevices() {
        devicesRevision++
        devicesJob?.cancel(); devicesJob = null
        mutableState.update { if (it.devices == null) it else it.copy(devices = null) }
    }

    /** Read the list again (on open and on every return to the screen). A live operation already
     * ends with the current list; one left behind by a lock or timeline change is replaced. */
    fun refreshDevices(quiet: Boolean = false) {
        val server = endpoint ?: return
        val credential = token ?: return
        if (!active || state.value.locked || state.value.devices == null) return
        if (devicesJob?.isActive == true && devicesGeneration == generation) return
        // The periodic read while the screen is shown keeps the list, its buttons and a revoke's error as they are;
        // its own failure is reported separately and cleared by the next list.
        val start: (DevicesPanel) -> DevicesPanel = if (quiet) { it -> it } else { it -> it.copy(loading = true, revoking = null, error = null) }
        launchDevices(start, failure = { "Could not load devices: ${readable(it)}" },
            interrupted = { "Device list interrupted. Refresh to check." }) { live ->
            val list = try { service.devices(server, credential) } catch (error: CancellationException) { throw error }
                catch (error: Exception) {
                    if (!quiet || isUnauthorized(error)) throw error
                    if (live()) updateDevices { it.copy(refreshError = "Could not refresh devices: ${readable(error)}") }
                    return@launchDevices
                }
            if (live()) updateDevices { panel -> panel.copy(devices = list, listedAt = elapsedMillis(), refreshError = null,
                confirm = panel.confirm?.takeIf { c -> list.any { it.id == c.id } }) }
        }
    }

    /** Ask first. The current device is never offered: the server refuses it, and it would end this session. */
    fun requestRevokeDevice(device: FerryDevice) {
        val s = state.value
        val panel = s.devices ?: return
        if (!active || s.locked || panel.busy || device.id == s.currentDevice?.id || panel.devices?.any { it.id == device.id } != true) return
        updateDevices { it.copy(confirm = device, error = null) }
    }

    fun cancelRevokeDevice() = updateDevices { it.copy(confirm = null) }

    /** One DELETE, then the server's list again, as the Web page does. A dropped reply may follow a
     * committed revoke, so a failure is reported and never retried. */
    fun confirmRevokeDevice() {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        val panel = s.devices ?: return
        val target = panel.confirm ?: return
        if (!active || s.locked || panel.busy) return
        if (target.id == s.currentDevice?.id) { cancelRevokeDevice(); return }
        var revoked = false // After this, a failure or interruption concerns only the list read.
        launchDevices({ it.copy(confirm = null, revoking = target.id, error = null) }, failure = { error ->
            if (revoked) "Could not load devices: ${readable(error)}"
            else if (error is FerryApiException && error.code == "cannot_revoke_device")
                "Ferry can’t revoke “${target.name}”: it is this device or the last joined device."
            else "Revoke of “${target.name}” not confirmed: ${readable(error)} Refresh the list to check."
        }, interrupted = { if (revoked) "Device list interrupted. Refresh to check." else "Revoke of “${target.name}” not confirmed. Refresh the list to check." }) { live ->
            val note = try {
                service.revokeDevice(server, credential, target.id); null
            } catch (error: FerryApiException) {
                if (error.status != 404) throw error
                "“${target.name}” is no longer connected."
            }
            revoked = true
            if (!live()) return@launchDevices
            // 204 and 404 both mean it is no longer joined. Show that at once, then read the server's list.
            updateDevices { it.copy(devices = it.devices?.filterNot { d -> d.id == target.id }, revoking = null, loading = true, error = note) }
            val list = service.devices(server, credential)
            if (live()) updateDevices { it.copy(devices = list, listedAt = elapsedMillis(), refreshError = null) }
        }
    }

    private fun launchDevices(start: (DevicesPanel) -> DevicesPanel, failure: (Exception) -> String, interrupted: () -> String,
                              work: suspend (live: () -> Boolean) -> Unit) {
        devicesJob?.cancel()
        val request = ++devicesRevision
        val current = generation
        devicesGeneration = current
        updateDevices(start)
        devicesJob = scope.launch {
            fun live() = current == generation && request == devicesRevision && state.value.devices != null
            try {
                work(::live)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (current == generation && isUnauthorized(error)) handle(error, current, authenticated = true)
                else if (live()) updateDevices { it.copy(error = failure(error)) }
            } finally {
                // Never leave the screen busy: a request outlived by a lock or timeline change says so.
                if (request == devicesRevision) {
                    devicesJob = null
                    updateDevices { it.copy(loading = false, revoking = null, error = if (current != generation) interrupted() else it.error) }
                }
            }
        }
    }


    fun openSettings() {
        discardVoice(); discardCamera()
        val state = mutableState.value
        if (!active || state.locked || state.edit != null || state.serverChange != null || state.access != null || state.phase == ConnectionPhase.CONNECTING) return
        closeDevices()
        stopStorageRead(clear = false)
        mutableState.update { it.copy(access = AccessPanel(busy = accessWriting), fileLimit = FileLimitPanel(busy = fileLimitWriting),
            imageLimit = FileLimitPanel(busy = imageLimitWriting),
            linkPreviewPanel = LinkPreviewPanel(busy = linkPreviewWriting)) }
        if (!accessWriting) requestAccess()
        if (!fileLimitWriting) requestFileLimit()
        if (!imageLimitWriting) requestImageLimit()
        if (!linkPreviewWriting) linkPreviews()
    }

    fun closeSettings() {
        aiJob?.cancel(); aiJob = null
        updateIntegrations { it.copy(aiBusy = false) }
        closeTokens()
        lockRevision++; lockJob?.cancel(); lockJob = null
        mutableState.update { it.copy(lockBusy = false, lockError = null, lockNotice = null) }
        photoRevision++
        photoJob?.cancel(); photoJob = null; photoTicket = null
        mutableState.update { it.copy(photoBusy = false, photoDraft = null) }
        // A submitted write belongs to the session; closing the screen does not undo it.
        if (!accessWriting) { accessJob?.cancel(); accessJob = null }
        if (!fileLimitWriting) { fileLimitJob?.cancel(); fileLimitJob = null }
        if (!imageLimitWriting) { imageLimitJob?.cancel(); imageLimitJob = null }
        pauseLinkPreviewRead()
        mutableState.update { it.copy(access = null, fileLimit = FileLimitPanel(busy = fileLimitWriting), imageLimit = FileLimitPanel(busy = imageLimitWriting)) }
    }

    // ---- Agent turns -----------------------------------------------------------------------------

    private fun updateAgent(change: (AgentPanel) -> AgentPanel) = mutableState.update { it.copy(agent = change(it.agent)) }
    private fun newRequestId() = java.util.UUID.randomUUID().toString().replace("-", "")

    /** Read the binding while the managed timeline is open. Online and revision come only from here. */
    private fun refreshAgentIfDue(force: Boolean = false) {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        if (!active || s.locked || !s.timelineProtected || s.currentDevice == null || agentStatusJob?.isActive == true) return
        if (!force && elapsedMillis() < nextAgentRead) return
        nextAgentRead = elapsedMillis() + 5_000L
        val current = generation
        val timeline = s.timelineId
        agentStatusJob = scope.launch {
            try {
                val status = service.localAi(server, credential)
                if (current != generation || state.value.timelineId != timeline) return@launch
                val error = if (status.timelineId != timeline) "This timeline is no longer connected to an AI connector." else null
                updateAgent { it.copy(status = status, statusError = error) }
                noteMenus(state.value.messages)
                syncProgress()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation || state.value.timelineId != timeline) return@launch
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                updateAgent { it.copy(status = null, statusError = if (error is FerryApiException && error.status == 404)
                    "AI compatibility is not available on this server." else "Status not confirmed. Refresh to check.") }
                syncProgress()
            }
        }
    }

    fun refreshAgent() = refreshAgentIfDue(force = true)

    // ---- Live connector progress (the Web's agent-progress.js) -------------------------------------

    private fun stopProgress() {
        progressJob?.cancel(); progressJob = null; progressTimeline = null
        if (state.value.agent.progress.working.isNotEmpty()) updateAgent { it.copy(progress = it.progress.unknown()) }
    }

    private fun stopActivityExpiry() { activityExpiry?.cancel(); activityExpiry = null }

    /** Settle kept Activities at the earliest deadline of one whose reply the chat has not shown. */
    private fun scheduleActivityExpiry() {
        stopActivityExpiry()
        val deadline = state.value.agent.progress.waiting.values.minOrNull() ?: return
        val current = generation
        val timeline = state.value.timelineId
        activityExpiry = scope.launch {
            delay(maxOf(0L, deadline - elapsedMillis()) + 1)
            if (current != generation || state.value.timelineId != timeline) return@launch
            activityExpiry = null
            val shown = state.value.messages.mapTo(HashSet()) { it.id }
            updateAgent { it.copy(progress = it.progress.settle(elapsedMillis()) { id -> id in shown }) }
            scheduleActivityExpiry()
        }
    }

    /** Watch while an operator has the managed timeline open; leaving it, locking or disconnecting stops. */
    private fun syncProgress() {
        val s = state.value
        val status = s.agentStatus
        val wanted = active && !s.locked && s.currentDevice != null && status != null && status.enabled && status.canOperate &&
            endpoint != null && token != null
        if (progressJob != null && (!wanted || progressTimeline != s.timelineId)) stopProgress()
        if (!wanted || progressJob != null || progressHalted == s.timelineId) return
        val server = checkNotNull(endpoint)
        val credential = checkNotNull(token)
        val timeline = s.timelineId
        val current = generation
        progressTimeline = timeline
        progressJob = scope.launch {
            fun live() = current == generation && state.value.timelineId == timeline
            var cursor: ProgressView? = null
            var backoff = 0L
            while (live()) {
                val started = elapsedMillis()
                try {
                    val view = service.aiProgress(server, credential, timeline, cursor?.epoch, cursor?.revision)
                    if (!live()) return@launch
                    cursor = view; backoff = 0L
                    val shown = state.value.messages.mapTo(HashSet()) { it.id }
                    val update = state.value.agent.progress.apply(view, elapsedMillis()) { it in shown }
                    updateAgent { it.copy(progress = update.progress) }
                    scheduleActivityExpiry()
                    // Fetch the reply now rather than on the next poll tick (the Web's replyArrived).
                    if (update.arrived) pollWake.trySend(Unit)
                    // At most about four reads per second, even when every answer is immediate.
                    delay(maxOf(0L, 250L - (elapsedMillis() - started)))
                } catch (error: CancellationException) { throw error }
                catch (error: Exception) {
                    if (!live()) return@launch
                    if (isUnauthorized(error)) { progressJob = null; progressTimeline = null; handle(error, current, authenticated = true); return@launch }
                    if (error is FerryApiException && (error.status == 403 || error.status == 404)) {
                        progressHalted = timeline; progressJob = null; progressTimeline = null
                        updateAgent { it.copy(progress = it.progress.unknown()) }
                        return@launch
                    }
                    // Never leave a stale "Working…" on screen while the state is unknown.
                    updateAgent { it.copy(progress = it.progress.unknown()) }
                    cursor = null
                    backoff = progressBackoff(backoff)
                    delay(backoff)
                }
            }
        }
    }

    /** Remember the binding revision each reply menu was first shown under; a new version resets it. */
    private fun noteMenus(rows: Collection<FerryMessage>) {
        val revision = state.value.agentStatus?.revision ?: return
        val changed = rows.filter { it.agent && it.replyMarkup != null && state.value.agent.menus[it.id]?.version != it.version }
        if (changed.isEmpty()) return
        updateAgent { a -> a.copy(menus = a.menus + changed.associate { it.id to ShownMenu(it.version, revision) },
            used = a.used - changed.map { it.id }.toSet()) }
    }


    fun chooseCommand(command: AiCommand) {
        val s = state.value
        if (!s.agentReady || s.agent.pending != null || AgentCommands.matches(s.agentStatus, s.draft).none { it == command }) return
        updateDraft(command.command) // Fills the draft only. Send decides.
    }

    /** One-shot reply choice. All siblings refer to this choice, so the whole menu is fenced at once. */
    fun chooseReply(message: FerryMessage, choice: ReplyChoice) {
        val s = state.value
        val current = s.messages.find { it.id == message.id } ?: return
        if (!s.agentChoiceReady || current != message || message.id in s.agent.used || !s.menuLive(message) ||
            message.replyMarkup?.flatten()?.contains(choice) != true) return
        updateAgent { it.copy(used = it.used + message.id) }
        submitAgent("action", null, choice.callbackData, emptyList(), draft = null, menu = message.id)
    }

    private fun agentNotice(message: String) = updateAgent { it.copy(feedback = message) }

    private fun sendAgent() {
        val s = state.value
        val status = s.agentStatus ?: return
        if (!s.agentReady || s.agent.pending != null) return
        if (s.files.isEmpty() && s.agent.media == null) {
            val text = s.draft
            if (text.isBlank()) return
            if (exceedsMessageLimit(text)) { agentNotice("Text exceeds 64 KiB. Shorten the message."); return }
            // The server derives the connector's reference text from reply_to; a reply is never a command.
            val reply = s.reply
            if (reply != null && s.replyProblem != null) return
            submitAgent(if (reply == null && AgentCommands.isCommand(status, text)) "command" else "prompt", text, null, emptyList(), text, null,
                reply = reply)
        } else sendAgentMedia(status)
    }

    private fun submitAgent(kind: String, text: String?, callback: String?, files: List<String>, draft: String?, menu: String?,
                            media: Boolean = false, reply: PendingReply? = null, sentRevision: Long = draftRevision) {
        val status = state.value.agentStatus ?: return
        val id = newRequestId()
        val pending = AgentSubmission(id, draft = draft, draftRevision = sentRevision, menu = menu, media = media, reply = reply)
        updateAgent { it.copy(pending = pending, feedback = "Submitting…") }
        agentExchange(pending, IntegrationJson.interactionBody(id, status.revision, kind, text, callback, files, reply?.id,
            replyGroup = (reply?.group ?: 0) > 0))
    }

    /** POST a new turn, or (with no body) reconcile an uncertain one by its receipt. Never resend. */
    private fun agentExchange(p: AgentSubmission, body: ByteArray?) {
        val server = endpoint ?: return
        val credential = token ?: return
        val timeline = state.value.timelineId
        val current = generation
        fun live() = current == generation && state.value.agent.pending?.id == p.id && state.value.timelineId == timeline
        agentJob = scope.launch {
            try {
                val receipt = if (body != null) service.submitInteraction(server, credential, timeline, body, p.id)
                    else service.interactionReceipt(server, credential, timeline, p.id)
                if (!live()) return@launch
                // From here the receipt, not an admission banner, reports the outcome.
                if (p.draft != null && p.draftRevision == draftRevision && state.value.draft == p.draft) updateDraft("")
                if (p.reply != null) mutableState.update { if (it.reply == p.reply) it.copy(reply = null) else it }
                updateAgent { a ->
                    val number = (a.receipts.firstOrNull()?.number ?: 0) + 1
                    a.copy(pending = null, feedback = null, media = if (p.media) null else a.media,
                        receipts = (listOf(AgentReceiptView(receipt.id, number, receipt.state)) + a.receipts).take(4), selected = receipt.id)
                }
                watchReceipt()
                agentTurnRecorded()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (!live()) return@launch
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                // Only a server-owned rejection is definite. A timeout, proxy error or malformed ACK is not proof no turn ran.
                val definite = body != null && error is FerryApiException && error.code != "http_error" && error.status in 400..499 && error.status != 408
                if (definite) {
                    val code = (error as FerryApiException).code
                    val release = error.status == 429 || code == "ai_offline" || code == "ai_session_busy"
                    updateAgent { a -> a.copy(pending = null, feedback = "Not submitted: ${readable(error)}",
                        used = if (release && p.menu != null) a.used - p.menu else a.used) }
                    refreshAgentIfDue(force = true)
                } else updateAgent { it.copy(pending = p.copy(busy = false, unknown = true),
                    feedback = "Outcome unknown: ${readable(error)} Check the receipt before starting another turn.") }
            }
        }
    }

    fun checkAgentOutcome() {
        if (!active || state.value.locked || !state.value.timelineProtected) return
        val p = state.value.agent.pending ?: return
        if (!p.unknown || p.busy || p.id.isEmpty()) return
        val checking = p.copy(busy = true)
        updateAgent { it.copy(pending = checking, feedback = "Checking receipt…") }
        agentExchange(checking, null)
    }

    /** Leave an uncertain turn or a file draft without resending anything. The UI confirms first. */
    fun abandonAgentTurn() {
        val s = state.value
        val p = s.agent.pending
        if (p?.busy == true || (p?.unknown != true && s.agent.media == null)) return
        val media = s.agent.media != null
        if ((p?.draftRevision ?: s.agent.media?.captionRevision) == draftRevision) updateDraft("")
        if (media) discardSelection()
        updateAgent { it.copy(pending = null, media = null, feedback = if (media) "File draft discarded. Nothing was resent."
            else "Previous outcome unknown. Nothing was resent.") }
    }

    private fun sendAgentMedia(status: LocalAiStatus) {
        val s = state.value
        if (status.mediaVersion != 1) { agentNotice("This connector does not support file turns. Files are not sent to the connector or uploaded to Ferry."); return }
        val existing = s.agent.media
        if (existing?.uploadUnknown == true) return
        if (existing != null && existing.revision != status.revision) {
            agentNotice("The connector binding changed. This file draft cannot be submitted."); return
        }
        val queue = s.files
        val total = (existing?.ids?.size ?: 0) + queue.size
        val sizes = queue.map { it.file.size }
        if (total !in 1..16 || sizes.any { it == null || it < 0 || it > minOf(s.maxFileBytes, 50L shl 20) } || (existing?.bytes ?: 0L) + sizes.sumOf { it ?: 0L } > 64L shl 20) {
            agentNotice("Choose 1–16 files, up to 50 MiB each and 64 MiB together. Nothing was submitted."); return
        }
        val caption = s.draft
        if (caption.isNotEmpty() && caption.isBlank()) { agentNotice("Enter a caption or leave it empty."); return }
        if (exceedsMessageLimit(caption)) { agentNotice("Caption exceeds 64 KiB. Shorten it before sending."); return }
        val parsed = endpoint ?: return
        val credential = token ?: return
        val media = (existing ?: AgentMedia(total = total, batch = if (total > 1) newRequestId() else null, revision = status.revision)).copy(total = total, captionRevision = draftRevision)
        val current = generation
        val ticket = ++agentUploadTicket
        val timeline = s.timelineId
        val uploading = AgentSubmission("", draft = caption, draftRevision = draftRevision, media = true)
        updateAgent { it.copy(pending = uploading, media = media) }
        mutableState.update { it.copy(isSending = true, sendError = null, stoppingUploads = false,
            photoFallbackIds = if (existing != null) it.photoFallbackIds else emptySet()) }
        agentJob = scope.launch {
            var ids = media.ids
            var bytes = media.bytes
            var inFlight: QueuedFile? = null
            try {
                for (entry in queue) {
                    if (current != generation || ticket != agentUploadTicket || state.value.timelineId != timeline) return@launch
                    if (state.value.stoppingUploads) {
                        updateAgent { it.copy(pending = null, feedback = "Uploads stopped. Confirmed files stay shared; no turn submitted.") }
                        return@launch
                    }
                    updateAgent { it.copy(feedback = "Uploading ${ids.size + 1} of ${media.total}: ${entry.file.name}…") }
                    inFlight = entry
                    updateAgent { it.copy(media = it.media?.copy(inFlight = entry.file.name)) }
                    mutableState.update { it.copy(upload = UploadProgress(ticket, ids.size + 1, total, entry.file.name, bytes, 0,
                        entry.file.size, media.bytes + sizes.sumOf { size -> size ?: 0L })) }
                    val progress: (Long) -> Unit = { written -> mutableState.update { state ->
                        val bar = state.upload
                        if (current == generation && ticket == agentUploadTicket && bar?.ticket == ticket)
                            state.copy(upload = bar.copy(written = maxOf(bar.written, written))) else state
                    } }
                    val message = service.sendGroupedFile(parsed, credential, entry.file, minOf(s.maxFileBytes, 50L shl 20), media.batch, progress)
                    if (current != generation || ticket != agentUploadTicket) return@launch
                    if (message.id in ids || message !is FerryMessage.File) throw FerryProtocolException("Inconsistent upload receipt.")
                    append(ownReceipt(message))
                    ids = ids + message.id
                    bytes += entry.file.size ?: 0L // Keep acknowledged originals across a definite refusal.
                    inFlight = null
                    confirmUploadedFile(entry, message)
                    entry.file.droppedFile?.close()
                    updateAgent { it.copy(media = it.media?.copy(ids = ids, bytes = bytes, inFlight = null)) }
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation || ticket != agentUploadTicket) return@launch
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                val rejected = error is FerryApiException && error.code != "http_error" && error.status in 400..499 && error.status != 408
                val unknown = inFlight != null && !rejected
                updateAgent { it.copy(pending = null, media = it.media?.copy(ids = ids, bytes = bytes, uploadUnknown = unknown, inFlight = null),
                    feedback = "${ids.size} of ${media.total} uploads confirmed. No turn submitted. ${readable(error)}" +
                        if (unknown) " Upload outcome unknown for “${inFlight?.file?.name}”. Check the timeline; this set cannot be resent." else "") }
                return@launch
            } finally {
                if (current == generation && ticket == agentUploadTicket) mutableState.update { it.copy(isSending = false, upload = null, stoppingUploads = false) }
            }
            val now = state.value
            if (current != generation || ticket != agentUploadTicket || now.timelineId != timeline || now.agentStatus?.revision != media.revision || !now.agentReady) {
                updateAgent { it.copy(pending = null, feedback = "${ids.size} of ${media.total} uploads confirmed. No turn submitted. " +
                    "Send interrupted. Review the draft before sending.") }
                return@launch
            }
            updateAgent { it.copy(pending = null) }
            submitAgent("prompt", caption, null, ids, caption, null, media = true, sentRevision = uploading.draftRevision)
        }
    }

    /** Follow the newest receipt for a short while; a failed read says nothing about the outcome. */
    private fun watchReceipt(manual: Boolean = false) {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        val selected = s.agent.receipts.find { it.id == s.agent.selected } ?: return
        val timeline = s.timelineId
        val current = generation
        receiptJob?.cancel()
        receiptJob = scope.launch {
            var entry = selected
            while (true) {
                val running = entry.state == "queued" || entry.state == "claimed"
                if (!manual && (!running || entry.unavailable || entry.remaining == 0)) return@launch
                if (!manual) delay(3_000)
                if (current != generation || state.value.timelineId != timeline || !active) return@launch
                fun put(view: AgentReceiptView) = updateAgent { a -> a.copy(receipts = a.receipts.map { if (it.id == view.id) view else it }) }
                entry = entry.copy(checking = true, remaining = if (manual) entry.remaining else entry.remaining - 1); put(entry)
                entry = try {
                    val receipt = service.interactionReceipt(server, credential, timeline, entry.id)
                    entry.copy(state = receipt.state, unavailable = false, checking = false)
                } catch (error: CancellationException) { throw error }
                catch (error: Exception) {
                    if (current == generation && isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                    entry.copy(unavailable = true, checking = false)
                }
                if (current != generation) return@launch
                put(entry)
                if (manual) return@launch
            }
        }
    }

    fun checkReceipt(id: String? = null) {
        if (!active || state.value.locked || !state.value.timelineProtected || state.value.agent.pending != null) return
        if (id != null) updateAgent { if (it.receipts.any { r -> r.id == id }) it.copy(selected = id) else it }
        if (state.value.agent.receipts.none { it.id == state.value.agent.selected && !it.checking }) return
        watchReceipt(manual = true)
    }

    private var progressJob: Job? = null
    private var activityExpiry: Job? = null
    private val pollWake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var progressTimeline: String? = null
    private var progressHalted: String? = null
    private var agentUploadTicket = 0L

    private fun interruptAgent() {
        stopProgress(); stopActivityExpiry()
        agentUploadTicket++
        agentJob?.cancel(); agentJob = null
        agentStatusJob?.cancel(); agentStatusJob = null
        receiptJob?.cancel(); receiptJob = null; nextAgentRead = 0L
        val upload = state.value.agent.pending?.let { it.busy && it.id.isEmpty() } == true
        if (upload) mutableState.update { it.copy(isSending = false, upload = null, stoppingUploads = false) }
        updateAgent { a -> a.copy(status = null,
            pending = if (upload) null else a.pending?.let { if (it.busy) it.copy(busy = false, unknown = true) else it },
            media = if (upload) a.media?.copy(uploadUnknown = a.media.uploadUnknown || a.media.inFlight != null, inFlight = null) else a.media,
            feedback = if (upload) "Upload interrupted. No turn submitted. Check the timeline; an unconfirmed file set cannot be resent."
                else if (a.pending?.busy == true) "Outcome unknown: interrupted. Check the receipt before starting another turn." else a.feedback,
            receipts = a.receipts.map { it.copy(checking = false) }) }
    }

    private fun resetAgent() { interruptAgent(); progressHalted = null; pollWake.tryReceive(); updateAgent { AgentPanel() } }

    private fun updateIntegrations(change: (IntegrationsPanel) -> IntegrationsPanel) =
        mutableState.update { it.copy(integrations = change(it.integrations)) }

    /** Read the AI binding, then whether this server has its token. Enabling never issues a token or sends a prompt. */
    fun refreshAi(enabled: Boolean? = null) {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        if (!active || s.locked || s.access == null || s.currentDevice == null || s.integrations.aiBusy) return
        if (s.legacyFeed) { updateIntegrations { it.copy(ai = null, aiSupported = false, aiError = null) }; return } // Known without asking.
        val write = enabled != null
        val revision = s.integrations.ai?.revision
        if (write && (revision == null || s.integrations.ai?.canOperate != true || s.integrations.ai.enabled == enabled)) return
        val current = generation
        updateIntegrations { it.copy(aiBusy = true, aiError = null, notice = null) }
        aiJob = scope.launch {
            try {
                val status = service.localAi(server, credential, enabled, revision)
                if (current != generation || state.value.access == null) return@launch
                if (write && status.enabled != enabled) throw FerryProtocolException("Unexpected switch confirmation.")
                updateIntegrations { it.copy(ai = status, aiSupported = true, aiBusy = false, aiTokenExists = null) }
                // The catalog lists the managed timeline only while it is enabled.
                if (write) loadTimelines()
                if (status.timelineId.isNotEmpty()) {
                    val owned = try {
                        service.integrations(server, credential).any { it.scope == TokenScope.Ai && it.timelineId == status.timelineId }
                    } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
                    if (current == generation) updateIntegrations { if (it.ai?.timelineId == status.timelineId) it.copy(aiTokenExists = owned) else it }
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation) return@launch
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                val missing = error is FerryApiException && error.status == 404
                updateIntegrations { it.copy(ai = if (write) null else it.ai, aiBusy = false, aiSupported = !missing,
                    aiError = if (missing) null else "Status not confirmed. Refresh to check.") }
            }
        }
    }

    /** Open Agent: the managed timeline, by its bound ID and only while the catalog lists it. */
    fun openAgent() {
        val s = state.value
        val ai = s.integrations.ai ?: return
        val entry = s.timelines.find { it.id == ai.timelineId } ?: return
        if (!ai.enabled) return
        closeSettings()
        requestTimeline(entry.copy(protected = true))
    }

    fun openTokens(aiTimeline: String? = null) {
        val s = state.value
        if (!active || s.locked || s.access == null || s.currentDevice == null || s.integrations.manager != null || s.lockBusy) return
        if (aiTimeline != null && s.integrations.ai?.timelineId != aiTimeline) return
        updateIntegrations { it.copy(manager = TokenManager(aiTimeline), notice = null) }
        loadTokens(generate = aiTimeline != null)
    }

    fun loadTokens(generate: Boolean = false) {
        val server = endpoint ?: return
        val credential = token ?: return
        val manager = state.value.integrations.manager ?: return
        if (manager.busy) return
        val current = generation
        val loading = manager.copy(rows = null, loading = true, action = null, target = null, issued = null, status = "Loading tokens…", sent = false)
        updateIntegrations { it.copy(manager = loading) }
        tokenJob = scope.launch {
            try {
                val all = service.integrations(server, credential)
                if (current != generation || state.value.integrations.manager !== loading) return@launch
                val rows = all.filter { if (manager.aiTimeline != null) it.scope == TokenScope.Ai && it.timelineId == manager.aiTimeline else it.scope != TokenScope.Ai }
                val listed = loading.copy(rows = rows, loading = false,
                    status = if (rows.isEmpty()) (if (manager.aiTimeline != null) "No AI token on this server." else "No API tokens yet.") else null)
                updateIntegrations { it.copy(manager = listed, aiTokenExists = if (manager.aiTimeline != null) rows.isNotEmpty() else it.aiTokenExists) }
                if (generate && rows.isEmpty() && canIssueAi(manager.aiTimeline)) reviewToken(TokenAction.Create)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation || state.value.integrations.manager !== loading) return@launch
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                updateIntegrations { it.copy(manager = loading.copy(loading = false, status = if (error is FerryApiException && error.status == 404)
                    "Token management is not available on this server. Check for a Ferry server update." else
                    "Could not load tokens. Check the connection and refresh the list.")) }
            }
        }
    }

    private fun canIssueAi(timeline: String?): Boolean {
        val ai = state.value.integrations.ai
        return timeline == null || (ai != null && ai.enabled && ai.canOperate && ai.timelineId == timeline)
    }

    fun reviewToken(action: TokenAction, target: IntegrationToken? = null) {
        val manager = state.value.integrations.manager ?: return
        val rows = manager.rows ?: return
        if (manager.busy || manager.issued != null || (target != null && target !in rows) || (action != TokenAction.Create && target == null)) return
        if (action == TokenAction.Regenerate && target?.deviceId != state.value.currentDevice?.id) return
        if (manager.aiTimeline != null && action != TokenAction.Revoke && (!canIssueAi(manager.aiTimeline) || (action == TokenAction.Create && rows.isNotEmpty()))) return
        updateIntegrations { it.copy(manager = manager.copy(action = action, target = target, status = null, sent = false)) }
    }

    fun cancelTokenReview() {
        val manager = state.value.integrations.manager ?: return
        if (manager.busy || manager.sent) return
        updateIntegrations { it.copy(manager = manager.copy(action = null, target = null, status = null)) }
    }

    /** Check a fresh local password first when a lock is set; it is never sent to Ferry. Then send the one write.
     * A dropped reply may follow a committed write, so a failure never retries it. */
    fun applyToken(name: String, scope: TokenScope, password: String) {
        val server = endpoint ?: return
        val credential = token ?: return
        val manager = state.value.integrations.manager ?: return
        val action = manager.action ?: return
        if (!active || state.value.locked || manager.busy || manager.rows == null) return
        if (action == TokenAction.Regenerate && manager.target?.deviceId != state.value.currentDevice?.id) return
        val ai = manager.aiTimeline
        val expectedName = if (action != TokenAction.Create) manager.target!!.name else if (ai != null) "AI connector" else name.trim()
        val expectedScope = if (action != TokenAction.Create) manager.target!!.scope else if (ai != null) TokenScope.Ai else scope
        if (expectedName.isEmpty() || expectedName.length > 64 || IntegrationJson.redact(expectedName) != expectedName ||
            (expectedScope == TokenScope.Ai) != (ai != null) || expectedName.any(Char::isISOControl)) {
            updateIntegrations { it.copy(manager = manager.copy(status = "Choose a name that does not contain a token, and a valid access scope.")) }
            return
        }
        if (action != TokenAction.Revoke && !canIssueAi(ai)) {
            updateIntegrations { it.copy(manager = manager.copy(status = "AI settings changed. Cancel and review the current settings.")) }
            return
        }
        val current = generation
        val checking = manager.copy(busy = true, status = "Checking the local password…")
        updateIntegrations { it.copy(manager = checking) }
        tokenJob = this.scope.launch {
            val verifier = try { settings.read() } catch (_: Exception) { "unreadable" }
            if (verifier != null) {
                val verified = try { withContext(ioDispatcher) { OpeningPassword.verify(verifier, password) } } catch (error: CancellationException) { throw error } catch (_: Exception) { false }
                if (current != generation || state.value.integrations.manager !== checking) return@launch
                if (!verified) {
                    updateIntegrations { it.copy(manager = manager.copy(status = "Could not verify the local password. Nothing was sent.")) }
                    return@launch
                }
            }
            val sending = checking.copy(sent = true, status = when (action) {
                TokenAction.Create -> "Generating token…"; TokenAction.Regenerate -> "Regenerating token…"; TokenAction.Revoke -> "Revoking token…" })
            updateIntegrations { it.copy(manager = sending) }
            try {
                when (action) {
                    TokenAction.Revoke -> {
                        service.revokeIntegration(server, credential, manager.target!!.id)
                        if (current != generation || state.value.integrations.manager !== sending) return@launch
                        val rows = manager.rows.filterNot { it.id == manager.target.id }
                        updateIntegrations { it.copy(manager = TokenManager(ai, rows, loading = false, status = "Token revoked."),
                            aiTokenExists = if (ai != null) rows.isNotEmpty() else it.aiTokenExists) }
                    }
                    else -> {
                        val issued = if (action == TokenAction.Create) service.createIntegration(server, credential, expectedName, expectedScope, ai)
                            else service.regenerateIntegration(server, credential, manager.target!!.id)
                        if (current != generation || state.value.integrations.manager !== sending) return@launch
                        val row = issued.token.copy(deviceId = state.value.currentDevice?.id)
                        if ((action == TokenAction.Create && manager.rows.any { it.id == row.id }) || (action == TokenAction.Regenerate && row.id != manager.target!!.id) ||
                            row.name != expectedName || row.scope != expectedScope || (ai != null && row.timelineId != ai)) throw FerryProtocolException("Unexpected token")
                        val rows = manager.rows.filterNot { it.id == row.id } + row
                        updateIntegrations { it.copy(manager = TokenManager(ai, rows, loading = false, issued = issued),
                            aiTokenExists = if (ai != null) true else it.aiTokenExists) }
                    }
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation || state.value.integrations.manager !== sending) return@launch
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                val code = (error as? FerryApiException)?.code
                val known = when {
                    code == "ai_bridge_exists" -> "An AI token already exists. Refresh the list."
                    code == "integration_limit" -> "The token limit for this device has been reached."
                    ai != null && (error as? FerryApiException)?.status == 403 -> "Use an authorized device to manage this AI token."
                    else -> null
                }
                val failure = known ?: ((if (action != TokenAction.Create && (error as? FerryApiException)?.status == 404) "This token is no longer available."
                    else "Change not confirmed.") + " Refresh the list before making another change. If you missed a new token, regenerate it.")
                updateIntegrations { it.copy(manager = TokenManager(ai, rows = null, loading = false, status = failure)) }
            }
        }
    }

    /** Leave the reveal step. The secret is dropped from memory and cannot be shown again. */
    fun finishTokenReveal() {
        val manager = state.value.integrations.manager ?: return
        if (manager.issued == null) return
        updateIntegrations { it.copy(manager = manager.copy(issued = null, status = null)) }
    }

    fun closeTokens() {
        val manager = state.value.integrations.manager ?: return
        tokenJob?.cancel(); tokenJob = null
        updateIntegrations { it.copy(manager = null, notice = if (manager.sent && manager.issued == null && manager.busy)
            "A change was submitted. Check the token list before making another change." else null) }
    }
    fun requestAccess() = performAccess(null)

    fun setSharedPassword(password: String) {
        if (password.isNotBlank()) performAccess(password)
    }

    fun requestSharedPasswordRemoval() {
        mutableState.update { state ->
            val panel = state.access
            if (!active || state.locked || panel?.required != true || panel.busy) state
            else state.copy(access = panel.copy(confirmingRemoval = true))
        }
    }

    fun cancelSharedPasswordRemoval() {
        mutableState.update { state ->
            val panel = state.access
            if (panel?.confirmingRemoval == true) state.copy(access = panel.copy(confirmingRemoval = false)) else state
        }
    }

    fun removeSharedPassword() {
        if (mutableState.value.access?.confirmingRemoval == true) performAccess("")
    }

    private fun performAccess(newPassword: String?) {
        val parsed = endpoint ?: return
        val credential = token ?: return
        val panel = mutableState.value.access ?: return
        if (!active || mutableState.value.locked || mutableState.value.currentDevice == null || accessWriting || panel.busy ||
            (newPassword != null && panel.required == null)) return
        val current = generation
        val owner = sessionGeneration
        val writing = newPassword != null
        accessWriting = writing
        val pending = AccessPanel(required = panel.required, busy = true)
        mutableState.update { it.copy(access = pending) }
        accessJob = scope.launch {
            try {
                val required = service.access(parsed, credential, newPassword)
                if (if (writing) owner != sessionGeneration else current != generation) return@launch
                if (writing) accessWriting = false
                if (mutableState.value.access === pending) {
                    mutableState.update { it.copy(access = AccessPanel(required = required)) }
                } else if (writing && mutableState.value.access != null) {
                    // The screen reopened while this PUT was pending. Its GET must follow the write.
                    mutableState.update { it.copy(access = AccessPanel()) }
                    requestAccess()
                }
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                if ((if (writing) owner != sessionGeneration else current != generation) || (!writing && mutableState.value.access !== pending)) return@launch
                if (isUnauthorized(error)) handle(error, if (writing) generation else current, authenticated = true)
                // A failed write may have reached the server. Read again before offering another change.
                else if (mutableState.value.access != null) mutableState.update { it.copy(access = AccessPanel(error = readable(error))) }
            } finally {
                if (writing && owner == sessionGeneration) accessWriting = false
            }
        }
    }

    /** Read before writing. A submitted change belongs to the session even when Settings closes. */
    fun linkPreviews(enabled: Boolean? = null) {
        val parsed = endpoint ?: return
        val credential = token ?: return
        val state = mutableState.value
        val panel = state.linkPreviewPanel
        if (!active || state.locked || state.currentDevice == null || state.access == null || linkPreviewWriting || panel.busy ||
            (enabled != null && !panel.loaded)) return
        val current = generation
        val owner = sessionGeneration
        val writing = enabled != null
        linkPreviewWriting = writing
        linkPreviewRevision++
        val pending = LinkPreviewPanel(loaded = panel.loaded, busy = true)
        mutableState.update { it.copy(linkPreviewPanel = pending) }
        linkPreviewJob = scope.launch {
            fun live(): Boolean = if (writing) owner == sessionGeneration else
                current == generation && active && !mutableState.value.locked &&
                    mutableState.value.access != null && mutableState.value.linkPreviewPanel === pending
            try {
                val stored = service.linkPreviews(parsed, credential, enabled)
                if (!live()) return@launch
                if (writing && stored != enabled) throw FerryProtocolException("The server returned a different link preview setting.")
                // A session-info request started during this operation must not overwrite its result.
                linkPreviewRevision++
                if (writing) linkPreviewWriting = false
                applyLinkPreviews(stored)
                val visible = active && !mutableState.value.locked && mutableState.value.access != null
                val reopened = visible && mutableState.value.linkPreviewPanel !== pending
                mutableState.update { it.copy(linkPreviewPanel = LinkPreviewPanel(loaded = visible && !reopened)) }
                if (reopened) linkPreviews()
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                if (!live()) return@launch
                linkPreviewRevision++
                if (isUnauthorized(error)) handle(error, if (writing) generation else current, authenticated = true)
                else {
                    // The PUT may have reached the server. Do not promise rollback or automatically repeat it.
                    applyLinkPreviews(false)
                    val reason = if (!writing && (error as? FerryApiException)?.status == 404)
                        "This server does not support link preview settings." else readable(error)
                    val message = if (writing) "Change not confirmed. Read the server status before changing it again. $reason"
                        else "Could not read link preview status. $reason"
                    mutableState.update { it.copy(linkPreviewPanel = LinkPreviewPanel(error = message)) }
                }
            } finally {
                if (writing && owner == sessionGeneration) linkPreviewWriting = false
                if (linkPreviewJob === currentCoroutineContext()[Job]) linkPreviewJob = null
            }
        }
    }

    /** Reads belong to this opening; writes settle before a reopened panel can issue another read. */
    private fun pauseLinkPreviewRead() {
        if (!linkPreviewWriting) {
            linkPreviewRevision++
            linkPreviewJob?.cancel(); linkPreviewJob = null
        }
        mutableState.update { it.copy(linkPreviewPanel = LinkPreviewPanel(busy = linkPreviewWriting, error = it.linkPreviewPanel.error)) }
    }

    private fun applySessionLinkPreviews(enabled: Boolean, revision: Long) {
        if (revision == linkPreviewRevision && !linkPreviewWriting && linkPreviewJob?.isActive != true &&
            mutableState.value.linkPreviewPanel.error == null) applyLinkPreviews(enabled)
    }

    private fun applyLinkPreviews(enabled: Boolean) {
        if (mutableState.value.display.linkCards == enabled) return
        metadata.clear(); videoImages.clear()
        mutableState.update { it.copy(display = it.display.copy(linkCards = enabled)) }
    }

    fun requestFileLimit() = performFileLimit(null)

    fun saveFileLimit(value: Long) {
        if (value in 1..FerryFileLimit.MAX_BYTES && value != mutableState.value.maxFileBytes) performFileLimit(value)
    }

    private fun performFileLimit(value: Long?) {
        val parsed = endpoint ?: return
        val credential = token ?: return
        val state = mutableState.value
        val panel = state.fileLimit
        if (!active || state.locked || state.currentDevice == null || state.access == null || fileLimitWriting || panel.busy ||
            (value != null && !panel.loaded)) return
        val current = generation
        val owner = sessionGeneration
        val writing = value != null
        val expected = state.maxFileBytes
        fileLimitWriting = writing
        fileLimitRevision++
        val pending = FileLimitPanel(loaded = panel.loaded, busy = true)
        mutableState.update { it.copy(fileLimit = pending) }
        fileLimitJob = scope.launch {
            var notice: String? = null
            try {
                val stored = if (value == null) service.fileLimit(parsed, credential) else try {
                    service.setFileLimit(parsed, credential, value, expected)
                } catch (error: FerryApiException) {
                    if (error.status != 409 || error.code != "file_limit_changed") throw error
                    notice = "The maximum file size changed on another device. Review it and save again."
                    service.fileLimit(parsed, credential)
                }
                if ((if (writing) owner != sessionGeneration else current != generation) || (!writing && mutableState.value.fileLimit !== pending)) return@launch
                if (writing) { fileLimitWriting = false; fileLimitRevision++ }
                val reopened = mutableState.value.access != null && mutableState.value.fileLimit !== pending
                mutableState.update { it.copy(maxFileBytes = stored,
                    fileLimit = if (it.access == null || reopened) FileLimitPanel() else FileLimitPanel(loaded = true, notice = notice)) }
                publishShareDestination()
                if (reopened) requestFileLimit()
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                if ((if (writing) owner != sessionGeneration else current != generation) || (!writing && mutableState.value.fileLimit !== pending)) return@launch
                if (isUnauthorized(error)) handle(error, if (writing) generation else current, authenticated = true)
                else if (mutableState.value.access != null) {
                    val reason = if ((error as? FerryApiException)?.status == 404)
                        "This server does not support changing the maximum file size." else readable(error)
                    mutableState.update { it.copy(fileLimit = FileLimitPanel(error = listOfNotNull(notice, reason).joinToString(" "))) }
                }
            } finally {
                if (writing && owner == sessionGeneration) fileLimitWriting = false
            }
        }
    }

    fun requestImageLimit() = performImageLimit(null)

    fun saveImageLimit(value: Long) {
        if (FerryImageLimit.valid(value) && value != mutableState.value.maxImageBytes) performImageLimit(value)
    }

    private fun performImageLimit(value: Long?) {
        val parsed = endpoint ?: return
        val credential = token ?: return
        val state = mutableState.value
        val panel = state.imageLimit
        if (!active || state.locked || !state.features.imageLimit || state.currentDevice == null || state.access == null || imageLimitWriting || panel.busy ||
            (value != null && !panel.loaded)) return
        val current = generation
        val owner = sessionGeneration
        val writing = value != null
        val expected = state.maxImageBytes
        imageLimitWriting = writing
        imageLimitRevision++
        val pending = FileLimitPanel(loaded = panel.loaded, busy = true)
        mutableState.update { it.copy(imageLimit = pending) }
        imageLimitJob = scope.launch {
            var notice: String? = null
            try {
                val stored = if (value == null) service.imageLimit(parsed, credential) else try {
                    service.setImageLimit(parsed, credential, value, expected)
                } catch (error: FerryApiException) {
                    if (error.status != 409 || error.code != "image_limit_changed") throw error
                    notice = "The maximum image size changed on another device. Review it and save again."
                    service.imageLimit(parsed, credential)
                }
                if ((if (writing) owner != sessionGeneration else current != generation) || (!writing && mutableState.value.imageLimit !== pending)) return@launch
                if (writing) { imageLimitWriting = false; imageLimitRevision++ }
                val reopened = mutableState.value.access != null && mutableState.value.imageLimit !== pending
                mutableState.update { it.copy(maxImageBytes = stored,
                    imageLimit = if (it.access == null || reopened) FileLimitPanel() else FileLimitPanel(loaded = true, notice = notice)) }
                if (reopened) requestImageLimit()
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                if ((if (writing) owner != sessionGeneration else current != generation) || (!writing && mutableState.value.imageLimit !== pending)) return@launch
                if (isUnauthorized(error)) handle(error, if (writing) generation else current, authenticated = true)
                else if (mutableState.value.access != null) {
                    val reason = if ((error as? FerryApiException)?.status == 404)
                        "This server does not support changing the maximum image size." else readable(error)
                    mutableState.update { it.copy(imageLimit = FileLimitPanel(error = listOfNotNull(notice, reason).joinToString(" "))) }
                }
            } finally {
                if (writing && owner == sessionGeneration) imageLimitWriting = false
            }
        }
    }

    /** Coming back to the app reads again: another device may have changed the server's limits or link previews. */
    private fun readSessionInfo(current: Long, again: Boolean = false) {
        val loaded = mutableState.value.sessionInfoLoaded
        if (!active || mutableState.value.locked || loaded && !again || sessionInfoJob?.isActive == true) return
        val parsed = endpoint ?: return
        val credential = token ?: return
        val revision = fileLimitRevision
        val imageRevision = imageLimitRevision
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                while (current == generation && active) {
                    try {
                        val previewRevision = linkPreviewRevision
                        val session = service.sessionInfo(parsed, credential)
                        if (current != generation) return@launch
                        mutableState.update { it.copy(sessionInfoLoaded = true, features = session.features,
                            maxFileBytes = if (revision == fileLimitRevision) session.maxFileBytes else it.maxFileBytes,
                            maxImageBytes = if (imageRevision == imageLimitRevision) session.maxImageBytes else it.maxImageBytes) }
                        if (state.value.access != null && !state.value.imageLimit.loaded) requestImageLimit()
                        applySessionLinkPreviews(session.linkPreviews, previewRevision)
                        loadTimelines() // Also tells shares where to go.
                        if (!loaded) shareProfile()
                        return@launch
                    } catch (_: CancellationException) {
                        return@launch
                    } catch (error: Exception) {
                        if (current != generation) return@launch
                        if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                        if (loaded) return@launch // The last reading stands until the next return.
                        // The join is already confirmed. Retry only this read; keep the legacy file limit until then.
                        delay(2_000)
                    }
                }
            } finally {
                if (sessionInfoJob === currentCoroutineContext()[Job]) sessionInfoJob = null
            }
        }
        sessionInfoJob = job
        job.start()
    }

    fun lockNow() {
        if (mutableState.value.lockConfigured) sealOpening()
    }

    /** Keep the draft, queue, scroll position and picker request in RAM, behind a new opening. */
    private fun sealOpening() {
        // A manual lock suspends the authenticated preview session just like leaving the app.
        pauseImagePreviews()
        persistComposerDraft()
        interruptAgent()
        mutableState.update { it.copy(reply = null) }
        stopTagWork(); closeTags()
        updateTags { it.copy(pending = emptySet()) }
        dropAutoCleanup()
        closeTokens(); cancelTimelineSwitch(); closeTimelineEditor(); closeClearHistory()
        discardVoice()
        playbackJob?.cancel(); playbackJob = null
        metadata.clear(); videoImages.clear()
        stopExport()
        mutableState.update { it.copy(export = null) }
        cancelHistoryPages()
        closeFavorites()
        closeSearch()
        mutableState.update { it.copy(reveal = null) }
        groupJob?.cancel(); groupJob = null
        mutableState.update { it.copy(group = null) }
        cancelFavoriteWrites()
        mutableState.update { it.copy(viewingFavorites = false, favorites = it.favorites.copy(pending = emptySet())) }
        generation++
        cancelServerChange()
        suspendForward(clear = true)
        suspendEdit()
        mutableState.update { it.copy(edit = null, selectText = null) }
        stopStorageRead(clear = true)
        closeDevices()
        lockRevision++
        lockJob?.cancel(); lockJob = null
        sessionJob?.cancel(); sessionJob = null
        restoreJob?.cancel(); restoreJob = null
        pollJob?.cancel(); pollJob = null
        sendJob?.cancel(); sendJob = null
        downloadJob?.cancel(); downloadJob = null
        stopImageCopy()
        bulkRecallJob?.cancel(); bulkRecallJob = null
        sessionInfoJob?.cancel(); sessionInfoJob = null; mutableState.update { it.copy(sessionInfoLoaded = false) }
        imageJobs.values.toList().forEach { it.cancel() }; imageJobs.clear()
        imageLane = ImageReadLane(); loadingImages.clear(); clearImageTracking(); loadingSenderPhotos.clear()
        // Submitted Settings writes remain session-owned; reopening waits before issuing a fresh read.
        if (!accessWriting) { accessJob?.cancel(); accessJob = null }
        if (!fileLimitWriting) { fileLimitJob?.cancel(); fileLimitJob = null }
        if (!imageLimitWriting) { imageLimitJob?.cancel(); imageLimitJob = null }
        pauseLinkPreviewRead()
        photoRevision++; photoJob?.cancel(); photoJob = null
        if (mutableState.value.preparingFile) cancelPreparation()
        mutableState.update { state -> state.copy(locked = true, password = "", lockError = null, lockBusy = false,
            pasteOffer = null, bulkRecall = null, recalling = emptySet(), images = emptyMap(), fullImages = emptyMap(), senderPhotos = emptyMap(),
            access = state.access?.let { AccessPanel(busy = accessWriting) }, fileLimit = FileLimitPanel(busy = fileLimitWriting),
            imageLimit = FileLimitPanel(busy = imageLimitWriting),
            photoBusy = false, photoDraft = null, isSending = false, stoppingUploads = false, upload = null, downloadingMessageId = null, downloadProgress = null, savedDownload = null, savedDownloads = emptyMap(), downloadError = null, downloadAsk = null,
            phase = if (state.currentDevice == null && token == null) ConnectionPhase.SETUP else state.phase,
            sendError = if (state.isSending) "Send interrupted. Check the timeline before retrying." else state.sendError) }
    }

    fun unlock(password: String) = passwordOperation(password, null, unlock = true)
    fun changeLock(current: String, replacement: String?) = passwordOperation(current, replacement, unlock = false)

    private fun passwordOperation(current: String, replacement: String?, unlock: Boolean) {
        val snapshot = mutableState.value
        if (!active || snapshot.lockBusy || unlock != snapshot.locked || (!unlock && snapshot.access == null)) return
        val operation = ++lockRevision
        mutableState.update { it.copy(lockBusy = true, lockError = null, lockNotice = null) }
        lockJob = scope.launch {
            try {
                val stored = settings.read()
                val next = withContext(ioDispatcher) {
                    if (snapshot.lockConfigured || stored != null) {
                        check(stored != null && OpeningPassword.verify(stored, current)) { "Incorrect local password or unreadable lock." }
                    }
                    if (unlock) stored else replacement?.let(OpeningPassword::create)
                }
                if (!active || operation != lockRevision) return@launch
                check(settings.read() == stored) { "The local lock changed. Try again." }
                if (!unlock) {
                    settings.replace(next)
                    runCatching { downloads?.privacyChanged() } // Withdraw previews posted before a local lock was configured.
                    runCatching { notices.privacyChanged() }
                }
                mutableState.update { it.copy(locked = false, lockConfigured = next != null, lockBusy = false,
                    lockNotice = if (!unlock) "Local app lock updated." else null) }
                if (unlock) { if (endpoint == null || token == null) start(); setActive(true) }
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                if (operation == lockRevision) mutableState.update { it.copy(lockBusy = false, lockError = readable(error)) }
            }
        }
    }

    internal fun startPicker(kind: PickKind, download: DownloadSelection?, group: GroupSave? = null, zip: ExportZip? = null): Boolean {
        val state = mutableState.value
        if (!active || state.locked || pendingPick != null || state.currentDevice == null) return false
        if (kind == PickKind.Save && download == null) return false
        if (kind == PickKind.ExportZip && (zip == null || state.export?.prepared != zip)) return false
        if (kind == PickKind.GroupZip && group == null) return false
        val ticket = when (kind) {
            PickKind.Photos, PickKind.Files -> { if (!state.canAddFiles) return false; beginFilePick() }
            PickKind.HeaderPhoto -> beginHeaderPhotoPick() ?: return false
            PickKind.Folder -> beginExportPick() ?: return false
            PickKind.Save, PickKind.GroupZip -> null
            PickKind.ExportZip -> beginExportPick() ?: return false
        }
        pendingPick = PickRequest(kind, ticket, download, group, zip)
        return true
    }

    internal fun pickerResult(kind: PickKind, uris: List<String?>) {
        if (pendingPick?.kind != kind) {
            if (kind == PickKind.Save || kind == PickKind.GroupZip || kind == PickKind.ExportZip) uris.firstOrNull()?.let(contentStore::delete)
            return
        }
        pendingPickUris = uris
        finishPickerIfReady()
    }

    internal fun pickerFailed(message: String) {
        val exportPick = pendingPick?.kind in setOf(PickKind.Folder, PickKind.ExportZip)
        pendingPick = null; pendingPickUris = null
        mutableState.update { it.copy(sendError = message, export = if (exportPick) it.export?.copy(picker = null, prepared = null, message = message) else it.export) }
    }

    private fun finishPickerIfReady() {
        if (!active || mutableState.value.locked) return
        val request = pendingPick ?: return
        val uris = pendingPickUris ?: return
        pendingPick = null; pendingPickUris = null
        when (request.kind) {
            PickKind.Photos, PickKind.Files -> finishFilePick(request.ticket, uris)
            PickKind.HeaderPhoto -> finishHeaderPhotoPick(request.ticket, uris.firstOrNull())
            PickKind.Folder -> finishExportPick(request.ticket, uris.firstOrNull())
            PickKind.ExportZip -> request.zip?.let { zip ->
                mutableState.update { s -> if (s.export != null && s.export.picker == request.ticket) s.copy(export = s.export.copy(picker = null)) else s }
                if (uris.firstOrNull() != null) saveExportZip(zip, uris.first()!!)
                else mutableState.update { it.copy(export = it.export?.copy(prepared = null)) }
            }
            PickKind.GroupZip -> request.group?.let { group -> uris.firstOrNull()?.let { saveGroup(group, it) } }
            PickKind.Save -> request.download?.let { selection -> uris.firstOrNull()?.let { download(selection.file, selection.id, it) } }
        }
    }

    internal var readingPosition: ReadingPosition? = null
        private set

    internal fun rememberReadingPosition(device: String?, origin: String, position: ReadingPosition) {
        if (device != null && device == mutableState.value.currentDevice?.id && origin == endpoint?.origin) readingPosition = position
    }

    /** Keep the current session and its unsent work until a new server acknowledges the replacement. */
    // ---- Tags ------------------------------------------------------------------------------------
    // The catalog is server-wide and read with the session endpoint. Assignments are content requests of
    // the open timeline, versioned like favorites. Every response passes the generation gate, so none
    // outlives a timeline switch, a lock or the session.

    private var tagCatalogJob: Job? = null
    private var tagReload = false // something asked for a read while one was in flight
    private var tagWantedRevision: String? = null // a page revision the read in flight may predate
    private var tagAskedRevision: String? = null // the last page revision that asked for a read
    private val tagAsked = mutableSetOf<String>() // tag IDs a started read already covers
    private val tagJobs = mutableMapOf<String, Job>() // assignment writes by row key
    private var tagsJob: Job? = null
    private var tagsRequest = 0L

    private fun updateTags(change: (Tags) -> Tags) = mutableState.update { it.copy(tags = change(it.tags)) }
    private fun updateTagsPanel(change: (TagsPanel) -> TagsPanel) =
        mutableState.update { s -> s.tagsPanel?.let { s.copy(tagsPanel = change(it)) } ?: s }

    private fun stopTagWork() {
        tagCatalogJob?.cancel(); tagCatalogJob = null
        tagJobs.values.toList().forEach { it.cancel() }; tagJobs.clear()
        tagReload = false; tagWantedRevision = null; tagAskedRevision = null; tagAsked.clear()
    }

    private fun FerryUiState.referencedTags(): Set<String> = buildSet {
        tags.states.values.forEach { addAll(it.tags) }
        for (row in messages + favoriteRows + search?.hits.orEmpty()) addAll(tags.ids(row))
    }

    /** Read the catalog. A request while a read is in flight reads once more afterwards, never in a loop. */
    private fun loadTagCatalog() {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        if (!active || s.locked || s.currentDevice == null || s.legacyFeed) return
        if (tagCatalogJob != null) { tagReload = true; return }
        tagReload = false; tagWantedRevision = null
        tagAsked += s.referencedTags() // One read per unknown ID, whatever its outcome.
        val current = generation
        updateTags { it.copy(loading = true) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            fun live() = current == generation && tagCatalogJob === owner
            try {
                val catalog = service.tags(server, credential)
                if (live()) { updateTags { it.copy(supported = true, catalog = catalog, error = null) }; pruneTagFilter() }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (!live()) return@launch
                if (isUnauthorized(error)) handle(error, current, authenticated = true)
                else if (error is FerryApiException && error.status == 404) updateTags { it.copy(supported = false, catalog = null, error = null) }
                else updateTags { it.copy(error = "Could not load tags: ${readable(error)}") }
            } finally {
                if (tagCatalogJob === owner) {
                    tagCatalogJob = null
                    updateTags { it.copy(loading = false) }
                    if (current == generation) {
                        val revision = state.value.tags.catalog?.revision
                        if (tagReload || (tagWantedRevision != null && tagWantedRevision != revision)) loadTagCatalog() else noteUnknownTags()
                    }
                }
            }
        }
        tagCatalogJob = job
        job.start()
    }

    /** A feed or history page names the catalog revision it saw. A different one asks for one read. */
    private fun noteTagRevision(revision: String?) {
        val tags = state.value.tags
        if (revision == null || tags.supported == false || revision == tags.catalog?.revision || revision == tagAskedRevision) return
        tagAskedRevision = revision
        if (tagCatalogJob != null) tagWantedRevision = revision else loadTagCatalog()
    }

    /** A tag ID no started read covers asks for one read. Until the catalog lists it, it is not rendered. */
    private fun noteUnknownTags() {
        val s = state.value
        val catalog = s.tags.catalog ?: return // The first read, or its failure, already speaks for these.
        if (s.referencedTags().any { catalog[it] == null && it !in tagAsked }) loadTagCatalog()
    }

    /** Recalled IDs never return. Results by tag drop a hit that lost the tag and say when another message gained
     * it; the server owns every other match. */
    private fun applyTagChanges(changes: List<TagChange>) {
        val live = changes.filter { it.id !in retracted }
        if (live.isEmpty()) return
        mutableState.update { s ->
            val tags = s.tags.apply(live)
            val filtered = s.search?.query?.tags.orEmpty()
            val applied = live.filter { tags.states[it.id] == it && s.tags.states[it.id] != it }
            val search = if (filtered.isEmpty()) s.search else applied.fold(s.search) { panel: ChatSearch?, change ->
                when {
                    panel == null -> null
                    filtered.none { it in change.tags } -> panel.invalidate(change.id)
                    panel.searched && panel.hits.none { it.id == change.id } -> panel.copy(changed = true)
                    else -> panel
                }
            }
            s.copy(tags = tags, search = search).reconcileMessageSelection()
        }
        noteUnknownTags()
    }

    /**
     * One atomic write per tap, on exactly the represented [members] still shown in [surface]. A tag every
     * member has is removed from all of them; otherwise it is added to the members lacking it. [key] names
     * the row reporting a failure: a message ID, or a group's key.
     */
    fun toggleTag(members: List<FerryMessage>, tagId: String, surface: PreviewSurface, key: String,
        context: MessageActionContext = state.value.messageActionContext) {
        val parsed = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        val tag = s.tags.catalog?.get(tagId) ?: return
        if (!active || s.locked || context != s.messageActionContext || s.activePreviewSurface != surface || !s.display.tags || !s.tags.canSet || s.bulkRecall != null || !tag.availableIn(s.timelineId) || key in tagJobs) return
        val shown = members.distinctBy { it.id }
        if (shown.isEmpty() || shown.any { !s.admitsMessageAction(it, context) || it.id in s.recalling || it.id in s.tags.pending }) return
        val lacking = shown.filter { tagId !in s.tags.ids(it) }
        val add = lacking.isNotEmpty()
        val ids = (if (add) lacking else shown).map { it.id }
        if (ids.size > TagJson.MAX_MESSAGES) {
            updateTags { it.copy(errors = it.errors + (key to "A tag change can include at most ${TagJson.MAX_MESSAGES} messages.")) }
            return
        }
        val current = generation
        updateTags { it.copy(pending = it.pending + ids, errors = it.errors - key) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            fun live() = current == generation && tagJobs[key] === owner
            try {
                if (!live() || !state.value.display.tags || context != state.value.messageActionContext ||
                    shown.any { !state.value.admitsMessageAction(it, context) }) return@launch
                val changes = service.setMessageTags(parsed, credential, ids, if (add) listOf(tagId) else emptyList(),
                    if (add) emptyList() else listOf(tagId))
                if (live()) applyTagChanges(changes)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (!live()) return@launch
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                val code = (error as? FerryApiException)?.code
                val reason = when (code) {
                    "tag_not_allowed" -> "“${tag.name}” is no longer available in this timeline."
                    "not_found" -> "The tag or a message is no longer available."
                    else -> readable(error)
                }
                // A dropped reply may follow a committed atomic write; the tag stream settles it.
                updateTags { it.copy(errors = it.errors + (key to "Tags not confirmed: $reason. Check the tags before retrying.")) }
                if (code == "tag_not_allowed" || code == "not_found") loadTagCatalog()
            } finally {
                if (live()) {
                    tagJobs.remove(key)
                    updateTags { it.copy(pending = it.pending - ids.toSet()) }
                }
            }
        }
        tagJobs[key] = job
        job.start()
    }

    fun openTags() {
        val s = state.value
        if (!active || s.locked || !s.display.tags || s.legacyFeed || endpoint == null || token == null || s.currentDevice == null || s.tagsPanel != null ||
            s.access != null || s.bulkRecall != null) return
        discardCamera(); discardVoice()
        mutableState.update { it.copy(tagsPanel = TagsPanel()) }
        loadTimelines() // the Copy tags… targets
        loadTagCatalog() // current counts
    }

    fun closeTags() {
        tagsRequest++
        tagsJob?.cancel(); tagsJob = null
        mutableState.update { if (it.tagsPanel == null) it else it.copy(tagsPanel = null) }
    }

    /** The screen belongs to the open timeline: a switch drops its forms and any reply still in flight. */
    private fun resetTagsPanel() {
        tagsRequest++
        tagsJob?.cancel(); tagsJob = null
        mutableState.update { s -> s.tagsPanel?.let { s.copy(tagsPanel = TagsPanel()) } ?: s }
    }

    fun refreshTags() {
        if (state.value.tagsPanel != null) loadTagCatalog()
    }

    private fun FerryUiState.tagsIdle(panel: TagsPanel) = active && !locked && !panel.busy && panel.editor == null &&
        panel.confirm == null && panel.copying == null

    /** Add when [target] is null. Edit binds to the catalog revision shown now. */
    fun openTagEditor(target: TagInfo?) {
        val s = state.value
        val panel = s.tagsPanel ?: return
        val catalog = s.tags.catalog ?: return
        if (!s.tagsIdle(panel) || (target != null && (catalog[target.id] != target || !target.availableIn(s.timelineId)))) return
        updateTagsPanel { it.copy(editor = TagEditor(target, catalog.revision, target?.let(TagDraft::of) ?: TagDraft()), error = null, notice = null) }
    }

    fun updateTagDraft(draft: TagDraft) = updateTagsPanel { panel ->
        val editor = panel.editor
        if (editor == null || panel.busy || panel.confirm != null) panel else panel.copy(editor = editor.copy(draft = draft, error = null))
    }

    fun closeTagEditor() = updateTagsPanel { if (it.busy) it else it.copy(editor = null, confirm = null) }

    /** Save the form. Turning sharing off asks first, with the exact number of messages elsewhere that lose the tag. */
    fun saveTag() {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        val panel = s.tagsPanel ?: return
        val editor = panel.editor ?: return
        val catalog = s.tags.catalog ?: return
        if (!active || s.locked || panel.busy || panel.confirm != null) return
        val timeline = s.timeline
        val draft = editor.draft
        val target = editor.target
        val problem = TagJson.nameProblem(draft.name)
            ?: catalog.nameConflict(draft, timeline.id, target?.id)?.let { taken ->
                if (taken.availableIn(timeline.id)) "A tag named “${taken.name}” already exists."
                else "A tag named “${taken.name}” already exists in another timeline."
            }
            ?: if (target == null && catalog.tags.size >= TagJson.MAX_TAGS) "Ferry supports at most ${TagJson.MAX_TAGS} tags. Delete one first." else null
        if (problem != null) { updateTagsPanel { it.copy(editor = editor.copy(error = problem)) }; return }
        if (target == null) {
            launchTags { live ->
                val created = service.createTag(server, credential, draft, timeline.id)
                if (live()) finishTagWrite("Added “${created.name}”.")
            }
            return
        }
        if (!draft.changes(target)) { updateTagsPanel { it.copy(editor = null) }; return }
        val revision = editor.revision ?: return
        launchTags { live ->
            if (draft.unshares(target)) {
                val count = service.tagUsage(server, credential, target.id).outside(timeline.id)
                if (live()) updateTagsPanel { it.copy(confirm = TagConfirm.KeepHere(target, revision, count, draft, timeline)) }
                return@launchTags
            }
            val result = service.updateTag(server, credential, target, draft, timeline.id, revision)
            if (live()) finishTagWrite(savedNotice(result))
        }
    }

    /** Ask with the exact number of messages that would lose the tag. */
    fun requestDeleteTag(tag: TagInfo) {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        val panel = s.tagsPanel ?: return
        val catalog = s.tags.catalog ?: return
        if (!s.tagsIdle(panel) || catalog[tag.id] != tag || !tag.availableIn(s.timelineId)) return
        val revision = catalog.revision
        launchTags { live ->
            val usage = service.tagUsage(server, credential, tag.id)
            if (live()) updateTagsPanel { it.copy(confirm = TagConfirm.Delete(tag, revision, usage.total)) }
        }
    }

    /** Cancel keeps the form open after `Keep only here`, so nothing typed is lost. */
    fun cancelTagConfirm() = updateTagsPanel { if (it.busy) it else it.copy(confirm = null) }

    fun confirmTagChange() {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        val panel = s.tagsPanel ?: return
        val confirm = panel.confirm ?: return
        if (!active || s.locked || panel.busy) return
        launchTags { live ->
            when (confirm) {
                is TagConfirm.KeepHere -> {
                    val result = service.updateTag(server, credential, confirm.tag, confirm.draft, confirm.timeline.id, confirm.revision)
                    if (live()) finishTagWrite(savedNotice(result))
                }
                is TagConfirm.Delete -> {
                    val removed = service.deleteTag(server, credential, confirm.tag.id, confirm.revision)
                    if (!live()) return@launchTags
                    tagAsked += confirm.tag.id // Gone: rows still naming it wait for their stream change, not a reread.
                    finishTagWrite("Deleted “${confirm.tag.name}”." + if (removed > 0) " Removed from ${tagMessageCount(removed)}." else "")
                }
            }
        }
    }

    /** `Copy tags…`: this timeline's own tags, all checked, into another catalog timeline. */
    fun openTagCopy() {
        val s = state.value
        val panel = s.tagsPanel ?: return
        val catalog = s.tags.catalog ?: return
        val own = catalog.localTo(s.timelineId)
        if (!s.tagsIdle(panel) || own.isEmpty()) return
        updateTagsPanel { it.copy(copying = TagCopy(s.timelineId, catalog.revision, selected = own.map(TagInfo::id).toSet()), error = null, notice = null) }
        loadTimelines()
    }

    fun updateTagCopy(target: String?, selected: Set<String>) = updateTagsPanel { panel ->
        val copy = panel.copying
        if (copy == null || panel.busy) panel else panel.copy(copying = copy.copy(target = target, selected = selected, error = null))
    }

    fun closeTagCopy() = updateTagsPanel { if (it.busy) it else it.copy(copying = null) }

    fun copyTags() {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        val panel = s.tagsPanel ?: return
        val copy = panel.copying ?: return
        val catalog = s.tags.catalog ?: return
        if (!active || s.locked || panel.busy || copy.from != s.timelineId) return
        val target = s.timelines.find { it.id == copy.target && it.id != copy.from } ?: return
        val ids = catalog.localTo(copy.from).map(TagInfo::id).filter { it in copy.selected }
        if (ids.isEmpty()) return
        launchTags { live ->
            val result = service.copyTags(server, credential, copy.from, target.id, ids, copy.revision)
            if (!live()) return@launchTags
            val count = result.created.size
            finishTagWrite("Copied ${if (count == 1) "1 tag" else "$count tags"} to “${target.name}”." +
                if (result.skipped.isNotEmpty()) " Skipped ${result.skipped.size} already there." else "")
        }
    }

    private fun savedNotice(result: TagUpdate) =
        "Saved “${result.tag.name}”." + if (result.removed > 0) " Removed from ${tagMessageCount(result.removed)}." else ""

    private fun finishTagWrite(notice: String) {
        updateTagsPanel { it.copy(editor = null, confirm = null, copying = null, notice = notice) }
        loadTagCatalog()
    }

    /** A dropped reply may follow a committed write: report it, reread the catalog, and never retry. */
    private fun tagFailure(error: Exception) {
        val api = error as? FerryApiException
        val message = when (api?.code) {
            "tag_name_taken" -> "A tag with this name already exists here or in another timeline."
            "tag_limit" -> "Ferry supports at most ${TagJson.MAX_TAGS} tags. Delete one first."
            "timeline_not_found" -> { loadTimelines(); "That timeline no longer exists. Review the list." }
            "tags_changed", "tag_not_allowed" -> "Tags were changed on another device. Review the current tags and try again."
            else -> if (api?.status == 404) "This tag no longer exists." else "Not confirmed: ${readable(error)} Review the list before trying again."
        }
        val closes = api?.code == "tags_changed" || api?.code == "tag_not_allowed" || (api?.status == 404 && api.code != "timeline_not_found")
        updateTagsPanel { panel ->
            val editor = panel.editor
            val copy = panel.copying
            when {
                closes -> panel.copy(editor = null, confirm = null, copying = null, error = message)
                editor != null -> panel.copy(confirm = null, editor = editor.copy(error = message))
                copy != null -> panel.copy(copying = copy.copy(error = message))
                else -> panel.copy(confirm = null, error = message)
            }
        }
        loadTagCatalog()
    }

    private fun launchTags(work: suspend (live: () -> Boolean) -> Unit) {
        val shown = state.value
        if (!active || shown.locked || !shown.display.tags || shown.tagsPanel == null) return
        tagsJob?.cancel()
        val request = ++tagsRequest
        val current = generation
        updateTagsPanel { it.copy(busy = true, error = null, notice = null) }
        tagsJob = scope.launch {
            fun live() = current == generation && request == tagsRequest && state.value.tagsPanel != null && state.value.display.tags
            try {
                if (!live()) return@launch
                work(::live)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (current == generation && isUnauthorized(error)) handle(error, current, authenticated = true)
                else if (live()) tagFailure(error)
            } finally {
                // Never leave the screen busy: a request outlived by a lock says so.
                if (request == tagsRequest) {
                    tagsJob = null
                    updateTagsPanel { it.copy(busy = false, editor = it.editor.takeIf { current == generation }, confirm = it.confirm.takeIf { current == generation },
                        copying = it.copying.takeIf { current == generation },
                        error = if (current != generation) "Interrupted. Review the list before trying again." else it.error) }
                }
            }
        }
    }

    private fun tagMessageCount(count: Long) = if (count == 1L) "1 message" else "$count messages"
    fun beginServerChange() {
        discardVoice(); discardCamera()
        val state = mutableState.value
        if (!active || !state.canChangeServer || state.serverChange != null || pendingPick != null) return
        persistComposerDraft()
        closeSettings(); closeDevices(); stopStorageRead(clear = false)
        mutableState.update { it.copy(serverChange = ServerChangePanel(it.serverAddress, it.deviceName)) }
    }

    /** The existing discard confirmation covers drafts hidden in other timelines too. */
    fun serverChangeNeedsConfirmation(): Boolean {
        val current = state.value
        if (current.draft.isNotEmpty() || current.files.isNotEmpty()) return true
        val server = endpoint ?: return false
        return try {
            draftStore.hasDrafts(server.origin, draftScope?.device ?: current.currentDevice?.id, token?.let(::composerCredentialFingerprint))
        } catch (_: Exception) {
            true // Unknown local contents must never bypass the existing discard confirmation.
        }
    }

    fun updateChangeServerAddress(value: String) = updateServerChange { it.copy(address = value, password = "", error = null) }
    fun updateChangeDeviceName(value: String) = updateServerChange { it.copy(deviceName = value, error = null) }
    fun updateChangePassword(value: String) = updateServerChange { it.copy(password = value, error = null) }

    private fun updateServerChange(change: (ServerChangePanel) -> ServerChangePanel) {
        mutableState.update { state ->
            val panel = state.serverChange
            if (!active || state.locked || panel == null || panel.connecting) state else state.copy(serverChange = change(panel))
        }
    }

    private fun pauseServerChange() {
        serverChangeRevision++
        serverChangeJob?.cancel(); serverChangeJob = null
        mutableState.update { it.copy(serverChange = it.serverChange?.copy(password = "", connecting = false)) }
    }

    fun cancelServerChange() {
        pauseServerChange()
        mutableState.update { it.copy(serverChange = null) }
    }

    fun confirmServerChange() {
        val state = mutableState.value
        val panel = state.serverChange ?: return
        if (!active || state.locked || panel.connecting) return
        persistComposerDraft()
        val parsed: ServerEndpoint
        val name: String
        try {
            parsed = ServerEndpoint.parse(panel.address)
            name = normalizedDeviceName(panel.deviceName)
        } catch (error: Exception) {
            mutableState.update { it.copy(serverChange = panel.copy(error = readable(error))) }
            return
        }
        val previous = endpoint?.origin ?: return
        val current = generation
        val request = ++serverChangeRevision
        mutableState.update { it.copy(serverChange = panel.copy(connecting = true, error = null)) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val claim = service.join(parsed, name, panel.password)
                if (!active || current != generation || request != serverChangeRevision || mutableState.value.locked || mutableState.value.serverChange == null) return@launch
                // Retire this task before resetting, so reset does not cancel the successful handoff itself.
                serverChangeJob = null
                val oldDraftScope = draftScope
                val oldCredentialFingerprint = token?.let(::composerCredentialFingerprint)
                val next = resetSession(parsed, claim.token)
                settings.origin = parsed.origin
                settings.shareDestination = ShareDestination(shareOwner(parsed.origin, claim.token)).encode()
                settings.deviceName = name
                val saved = runCatching { credentials.save(parsed.origin, claim.token) }
                val left = if (saved.isSuccess && previous != parsed.origin) runCatching { credentials.remove(previous) }.exceptionOrNull() else null
                val warning = listOfNotNull(saved.exceptionOrNull()?.let(::readable),
                    left?.let { "The previous server’s saved credential could not be removed: ${readable(it)}" }).joinToString(" ").ifEmpty { null }
                mutableState.update { it.copy(serverAddress = parsed.origin, deviceName = name, password = "",
                    phase = ConnectionPhase.CONNECTED, currentDevice = claim.device, credentialWarning = warning, statusMessage = null) }
                if (oldDraftScope == null || oldDraftScope.origin != parsed.origin || oldDraftScope.device != claim.device.id) {
                    retireComposerDrafts(previous, oldDraftScope?.device, oldCredentialFingerprint)?.let { error ->
                        mutableState.update { it.copy(credentialWarning = listOfNotNull(it.credentialWarning, error).joinToString(" ")) }
                    }
                }
                restoreComposerDraft()
                // The join is already confirmed. Only the read of session capabilities can be retried.
                readSessionInfo(next)
                startPolling()
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                if (current == generation && request == serverChangeRevision) mutableState.update {
                    it.copy(serverChange = it.serverChange?.copy(connecting = false, error = readable(error)))
                }
            } finally {
                if (serverChangeJob === currentCoroutineContext()[Job]) serverChangeJob = null
            }
        }
        serverChangeJob = job
        job.start()
    }

    private fun retireImagePreviews() =
        endpoint?.let { server -> token?.let { credential ->
            stopImageCopy(); copiedImages?.clear()
            service.retireImagePreviews(server, credential)
        } }

    private fun reportPreviewRetirement(removal: Deferred<Exception?>?, disconnected: Boolean = false) {
        if (removal == null) return
        val session = sessionGeneration
        scope.launch {
            val error = removal.await() ?: return@launch
            if (session != sessionGeneration) return@launch
            val warning = "This connection's cached previews could not be removed: ${readable(error)}"
            mutableState.update {
                if (disconnected) it.copy(statusMessage = listOfNotNull(it.statusMessage, warning).joinToString(" "))
                else it.copy(credentialWarning = listOfNotNull(it.credentialWarning, warning).joinToString(" "))
            }
        }
    }

    /** Agent takes no shares: they stay with the ordinary timeline open before it. What a removed one would get goes to Default. */
    private fun publishShareDestination() {
        val s = state.value
        val server = endpoint ?: return
        val credential = token ?: return
        if (!s.sessionInfoLoaded || s.timelines.isEmpty()) return
        val owner = shareOwner(server.origin, credential)
        val last = if (!s.timeline.protected) s.timelineId
            else ShareDestination.decode(settings.shareDestination)?.takeIf { it.owner == owner }?.timeline?.id
        val next = ShareDestination(owner, limit = s.maxFileBytes)
        val room = s.timelines.firstOrNull { it.id == last && !it.protected }
        settings.shareDestination = (if (room == null) next else next.copy(timeline = room)).encode()
    }

    private val mutableShares = MutableStateFlow<List<OutboxItem>>(emptyList())
    /** Shares that failed, or arrived with something to say, after their screen closed. */
    internal val shareOutcomes: StateFlow<List<OutboxItem>> = mutableShares.asStateFlow()

    /** On every return to the app, whether or not a notification was allowed. Also restarts what Android stopped. */
    internal fun refreshShares() {
        val box = outbox ?: return
        if (state.value.locked) { mutableShares.value = emptyList(); return }
        val session = sessionGeneration
        scope.launch {
            val items = try {
                withContext(ioDispatcher) {
                    box.sweep(System.currentTimeMillis())
                    val waiting = box.items() // Read before the sign-in: a newer share must not meet an older one.
                    val owner = settings.origin?.let { origin -> credentials.token(origin)?.let { shareOwner(origin, it) } }
                        ?.takeIf { ShareDestination.of(it, settings.shareDestination) != null }
                    // A share for another server or an earlier sign-in can no longer be sent.
                    waiting.groupBy { it.owner == owner }.also { box.remove(it[false].orEmpty()) }[true].orEmpty()
                }
            } catch (error: CancellationException) { throw error } catch (_: Exception) { return@launch }
            if (state.value.locked || session != sessionGeneration) return@launch
            mutableShares.value = items.filter { it.outcome != null }
            if (items.any { it.outcome == null }) sendShares()
        }
    }

    /** Outcomes put off with Not now come back with the next return to the app. */
    internal fun postponeShares() { mutableShares.value = emptyList() }

    internal fun removeShares() = settleShares { box, items -> box.remove(items) }

    internal fun retryShares() = settleShares { box, items ->
        val (failed, told) = items.partition { it.outcome?.failed == true }
        box.remove(told)
        val deadline = System.currentTimeMillis() + OutboxItem.PATIENCE_MS
        failed.forEach { box.update(it.copy(outcome = null, deadline = deadline)) }
        sendShares()
    }

    private fun settleShares(action: (ShareOutbox, List<OutboxItem>) -> Unit) {
        val box = outbox ?: return
        val items = mutableShares.value
        mutableShares.value = emptyList()
        scope.launch {
            try { withContext(ioDispatcher) { action(box, items) } }
            catch (error: java.io.IOException) { mutableState.update { it.copy(statusMessage = readable(error)) } }
        }
    }

    fun disconnect() {
        val previewRemoval = retireImagePreviews()
        notificationsDisconnected()
        val oldOrigin = endpoint?.origin
        val oldDevice = draftScope?.device
        val oldCredentialFingerprint = token?.let(::composerCredentialFingerprint)
        val removalError = endpoint?.let {
            runCatching { credentials.remove(it.origin) }.exceptionOrNull()
        }
        settings.shareDestination = ShareDestination.NONE
        invalidateSession()
        val draftRemovalError = retireComposerDrafts(oldOrigin, oldDevice, oldCredentialFingerprint)
        mutableState.update {
            FerryUiState(
                serverAddress = it.serverAddress,
                deviceName = it.deviceName,
                display = it.display, messageActionRevision = it.messageActionRevision,
                locked = it.locked, lockConfigured = it.lockConfigured,
                statusMessage = listOfNotNull(removalError?.let {
                    "Disconnected for now, but the saved credential could not be removed: ${readable(it)}"
                }, draftRemovalError).joinToString(" ").ifEmpty { null },
            )
        }
        reportPreviewRetirement(previewRemoval, disconnected = true)
    }

    fun setActive(value: Boolean) {
        if (!value) {
            pauseImagePreviews()
            imageJobs.values.toList().forEach { it.cancel() }
            imageJobs.clear(); loadingImages.clear()
            mutableState.update { it.copy(fullImages = emptyMap()) }
        }
        if (!value) { persistComposerDraft(); leaveImageCopy() }
        if (!value) { stopTagWork(); closeTags(); updateTags { it.copy(pending = emptySet()) }; closeAutoCleanup(); cancelRevokeDevice(); closeTokens(); cancelTimelineSwitch(); closeTimelineEditor(); closeClearHistory() }
        active = value
        if (!value) { stopNotificationWatch(); interruptAgent() }
        if (value) {
            if (state.value.timelineProtected) { refreshAgentIfDue(); if (state.value.agent.pending == null) watchReceipt() }
            if (!mutableState.value.lockConfigured && hasOpeningLock()) {
                runCatching { downloads?.privacyChanged() }
                runCatching { notices.privacyChanged() }
                mutableState.update { it.copy(lockConfigured = true) }
                sealOpening()
            }
            pickerLeftAt?.let { left ->
                pickerLeftAt = null
                // Someone may have left the phone from inside the picker: a long absence locks after all.
                if (elapsedMillis() - left > PICKER_LOCK_GRACE_MS) sealOpening()
            }
            if (mutableState.value.locked) return
            finishPickerIfReady()
            finishCameraIfReady()
            if (mutableState.value.devices != null) refreshDevices()
            if (mutableState.value.access != null) { requestAccess(); requestFileLimit(); requestImageLimit(); linkPreviews() }
            if (token != null && mutableState.value.currentDevice != null) readSessionInfo(generation, again = true)
            if (token != null && mutableState.value.currentDevice == null) startRestoring()
            else if (mutableState.value.phase in setOf(ConnectionPhase.CONNECTED, ConnectionPhase.OFFLINE)) startPolling()
        } else {
            cancelHistoryPages()
            searchRevision++; searchJob?.cancel(); searchJob = null
            mutableState.update { it.copy(search = it.search?.copy(loading = false, locating = null)) }
            discardVoice()
            stopExport()
            playbackJob?.cancel(); playbackJob = null
            // Leaving to copy a new address keeps the change screen; its join and password do not survive.
            if (mutableState.value.lockConfigured) cancelServerChange() else pauseServerChange()
            suspendForward()
            suspendEdit()
            stopStorageRead(clear = true)
            sessionInfoJob?.cancel(); sessionInfoJob = null // Returning reads again.
            devicesRevision++; devicesJob?.cancel(); devicesJob = null
            mutableState.update { it.copy(devices = it.devices?.copy(loading = false, revoking = null, confirm = null)) }
            lockRevision++; lockJob?.cancel(); lockJob = null
            mutableState.update { it.copy(lockBusy = false, lockError = null, lockNotice = null) }
            // Ferry's own picker covers it the way an iOS sheet does: returning with the choice does not lock.
            if (mutableState.value.lockConfigured) {
                if (pendingPick != null && state.value.cameraTicket == null) { if (pickerLeftAt == null) pickerLeftAt = elapsedMillis() } else sealOpening()
            }
            finishPaste(false)
            cancelSharedPasswordRemoval()
            pauseLinkPreviewRead()
            // Settings can remain underneath the system photo picker; secret fields clear on pause.
            // Ferry does not transfer in the background: the queue stops after the upload in flight.
            stopUploads()
            if (mutableState.value.bulkRecall?.busy == true) cancelBulkRecall()
            restoreJob?.cancel(); restoreJob = null
            pollJob?.cancel(); pollJob = null
        }
    }

    private fun resetSession(newEndpoint: ServerEndpoint, newToken: String?): Long {
        val changed = endpoint?.origin != newEndpoint.origin || token != newToken
        val previewRemoval = if (changed) retireImagePreviews() else null
        if (changed) notificationsDisconnected()
        invalidateSession()
        endpoint = newEndpoint
        token = newToken
        mutableState.update {
            it.copy(
                currentDevice = null,
                timeline = TimelineInfo(ServerEndpoint.DEFAULT_TIMELINE, "Default"), timelines = emptyList(), timelinesMissing = false, timelineError = null,
                maxFileBytes = FerryJson.LEGACY_MAX_FILE_BYTES,
                maxImageBytes = FerryImageLimit.DEFAULT_BYTES, imageLimit = FileLimitPanel(),
                features = ServerFeatures(),
                display = it.display.copy(linkCards = false),
                messages = emptyList(),
                files = emptyList(), photoFallbackIds = emptySet(),
                draft = "", draftError = null,
                isSending = false,
                downloadingMessageId = null, downloadProgress = null, savedDownload = null, savedDownloads = emptyMap(), downloadError = null, downloadAsk = null,
                sendError = null,
                credentialWarning = null,
            )
        }
        draftRevision++
        fileRevision++
        reportPreviewRetirement(previewRemoval)
        return generation
    }

    private fun invalidateSession() {
        mutableState.update { it.retireMessageActions() }
        pauseImagePreviews()
        persistComposerDraft()
        draftScope = null
        draftDirty = false
        resetAgent()
        stopNotificationWatch()
        mutableState.update { it.copy(reply = null) }
        stopTagWork(); closeTags()
        mutableState.update { it.copy(tags = Tags()) }
        resetTimelineSettings()
        timelineJob?.cancel(); timelineJob = null; editorJob?.cancel(); editorJob = null
        mutableState.update { it.copy(pendingTimeline = null, timelineEditor = null, clearHistory = null) }
        closeTokens()
        discardVoice(); discardCamera()
        playbackJob?.cancel(); playbackJob = null
        metadata.clear(); videoImages.clear()
        stopExport()
        mutableState.update { it.copy(export = null) }
        cancelHistoryPages()
        mutableState.update { it.copy(timelinePage = PagePosition(), favoritePage = PagePosition(), favoriteRows = emptyList(), legacyFeed = false) }
        favoriteHeadDirty = false
        closeSearch()
        mutableState.update { it.copy(reveal = null) }
        groupJob?.cancel(); groupJob = null
        mutableState.update { it.copy(group = null) }
        cancelFavoriteWrites()
        mutableState.update { it.copy(favorites = Favorites(), viewingFavorites = false) }
        generation++
        sessionGeneration++
        suspendForward(clear = true)
        suspendEdit()
        pendingEdits.clear(); editCursor = 0
        mutableState.update { it.copy(edit = null, selectText = null, editSupported = false) }
        cancelServerChange()
        stopStorageRead(clear = true)
        nextStorageRead = 0L
        closeDevices()
        readingPosition = null
        pendingPick?.takeIf { it.kind == PickKind.Save || it.kind == PickKind.GroupZip || it.kind == PickKind.ExportZip }?.let { pendingPickUris?.firstOrNull()?.let(contentStore::delete) }
        pendingPick = null; pendingPickUris = null
        mutableState.update { it.copy(pasteOffer = null) }
        imageJobs.values.toList().forEach { it.cancel() }
        imageJobs.clear()
        // A non-cooperative old provider must not hold the next session's preview queue.
        imageLane = ImageReadLane()
        profileRevision++
        profileJob?.cancel(); profileJob = null
        loadingSenderPhotos.clear()
        mutableState.update { it.copy(senderPhotos = emptyMap(), profileBusy = false, profileError = null) }
        accessWriting = false
        fileLimitWriting = false
        fileLimitRevision++
        imageLimitWriting = false
        imageLimitRevision++
        linkPreviewWriting = false
        linkPreviewRevision++
        linkPreviewJob?.cancel(); linkPreviewJob = null
        mutableState.update { it.copy(linkPreviewPanel = LinkPreviewPanel()) }
        sessionInfoJob?.cancel(); sessionInfoJob = null
        mutableState.update { it.copy(sessionInfoLoaded = false) }
        closeSettings()
        pickerTicket = null
        sessionJob?.cancel(); sessionJob = null
        restoreJob?.cancel(); restoreJob = null
        pollJob?.cancel(); pollJob = null
        sendJob?.cancel(); sendJob = null
        downloadJob?.cancel(); downloadJob = null
        stopImageCopy()
        bulkRecallJob?.cancel(); bulkRecallJob = null
        discardSelection()
        endpoint = null
        token = null
        cursor = 0
        retractionCursor = 0
        retracted.clear()
        loadingImages.clear(); clearImageTracking()
        mutableState.update { it.copy(images = emptyMap(), fullImages = emptyMap(), recalling = emptySet(), bulkRecall = null, isSending = false, stoppingUploads = false, upload = null,
            downloadingMessageId = null, downloadProgress = null, savedDownload = null, savedDownloads = emptyMap(), downloadError = null, downloadAsk = null) }
    }

    internal fun setStorageHeaderVisible(visible: Boolean) {
        storageHeaderVisible = visible
        // A read that is due starts now and replaces the old reading, or drops it on failure, within its deadline.
        if (visible) readStorageIfDue() else stopStorageRead(clear = false)
    }

    private fun stopStorageRead(clear: Boolean) {
        val job = storageJob
        storageJob = null
        job?.cancel()
        if (clear) mutableState.update { it.copy(serverStorage = null, storageMissing = false) }
    }

    /** One optional read per minute, including failed/canceled attempts, driven by foreground feed wakeups. */
    private fun readStorageIfDue() {
        fun allowed() = active && storageHeaderVisible && mutableState.value.canReadStorage
        if (!allowed() || storageJob != null) return
        if (elapsedMillis() < nextStorageRead) {
            // Nothing is being read, so the menu must not say that it is.
            mutableState.update { it.copy(storageMissing = it.serverStorage == null) }
            return
        }
        val server = endpoint ?: return
        val credential = token ?: return
        val current = generation
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            fun live() = storageJob === owner && current == generation && allowed()
            try {
                if (!live()) return@launch
                nextStorageRead = elapsedMillis() + 60_000L
                val sample = try { withTimeoutOrNull(10_000) { service.serverStorage(server, credential) } }
                    catch (error: CancellationException) { throw error }
                    catch (_: Exception) { null }
                // Missing, invalid or failed measurements stay unknown and never change conversation status.
                if (live()) mutableState.update { it.copy(serverStorage = sample, storageMissing = sample == null) }
            } finally {
                if (storageJob === owner) storageJob = null
            }
        }
        storageJob = job
        job.start()
    }

    private fun startPolling() {
        reconcileNotifications()
        if (!active || mutableState.value.locked || pollJob != null || endpoint == null || token == null) return
        val current = generation
        pollJob = scope.launch {
            while (current == generation) {
                refreshAgentIfDue()
                readStorageIfDue()
                pollWake.tryReceive()
                if (refresh(current)) yield() else kotlinx.coroutines.withTimeoutOrNull(2_000) { pollWake.receive() }
            }
        }
    }

    private fun startRestoring() {
        if (!active || mutableState.value.locked || restoreJob != null || endpoint == null || token == null) return
        val current = generation
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                while (current == generation && active) {
                    val parsed = endpoint ?: return@launch
                    val credential = token ?: return@launch
                    try {
                        val previewRevision = linkPreviewRevision
                        val session = service.sessionInfo(parsed, credential)
                        if (current != generation) return@launch
                        restoreLastTimeline(parsed, credential, session.device.id, current)
                        if (current != generation) return@launch
                        rememberTimeline(parsed.origin, session.device.id, state.value.timelineId)
                        mutableState.update { it.copy(phase = ConnectionPhase.CONNECTED, currentDevice = session.device,
                            sessionInfoLoaded = true, maxFileBytes = session.maxFileBytes, maxImageBytes = session.maxImageBytes,
                            features = session.features, statusMessage = null) }
                        restoreComposerDraft()
                        applySessionLinkPreviews(session.linkPreviews, previewRevision)
                        if (state.value.timelines.isEmpty()) loadTimelines() // The menu's Auto-cleanup needs it.
                        else publishShareDestination()
                        shareProfile()
                        refresh(current)
                        startPolling()
                        return@launch
                    } catch (_: CancellationException) {
                        return@launch
                    } catch (error: Exception) {
                        handle(error, current, authenticated = true)
                        if (current != generation || isUnauthorized(error)) return@launch
                        delay(2_000)
                    }
                }
            } finally {
                if (restoreJob === currentCoroutineContext()[Job]) restoreJob = null
            }
        }
        restoreJob = job
        job.start()
    }

    private suspend fun refresh(current: Long): Boolean {
        val parsed = endpoint ?: return false
        val credential = token ?: return false
        if (current != generation || !active || state.value.locked) return false
        reconcileImagePreviewsIfDue(current, parsed, credential)
        try {
            if (!state.value.legacyFeed && state.value.timelinePage.before == null) {
                val snapshot = try { service.history(parsed, credential, History.TIMELINE) }
                    catch (error: PagingUnavailable) {
                        if (!error.plainFeed || current != generation) throw error
                        mutableState.update { it.copy(legacyFeed = true, favorites = Favorites(), viewingFavorites = false, search = null, tags = Tags(supported = false)) }
                        return true
                    }
                if (current != generation) return false
                updateTags { it.seed(snapshot.rows.messages.filterNot { row -> row.id in retracted }, snapshot.nextTagCursor ?: 0L).copy(pollCursor = snapshot.nextTagCursor, supported = snapshot.nextTagCursor != null) }
                noteTagRevision(snapshot.tagsRevision)
                snapshot.rows.messages.forEach(::append)
                applyStars(snapshot.rows.favoriteChanges)
                cursor = snapshot.nextCursor; retractionCursor = snapshot.nextRetractionCursor; editCursor = snapshot.nextEditCursor
                noteOpenTimeline(cursor, emptyList(), snapshot = true)
                mutableState.update { it.copy(timelinePage = PagePosition(snapshot.rows.nextBefore), editSupported = true,
                    favorites = it.favorites.copy(pollCursor = snapshot.nextFavoriteCursor), phase = ConnectionPhase.CONNECTED, statusMessage = null) }
            }
            if (favoriteHeadDirty && state.value.viewingFavorites && !state.value.favoritePage.loading) loadFavorites(refresh = true)
            val tagMark = state.value.tags.pollCursor
            val page = if (state.value.legacyFeed) service.plainFeed(parsed, credential, cursor, retractionCursor)
                else service.taggedMessages(parsed, credential, cursor, retractionCursor, editCursor, state.value.favorites.pollCursor ?: 0L, tagMark)
            if (current != generation) return false
            if (tagMark != null && (page.nextTagCursor == null || page.nextTagCursor < tagMark)) throw FerryProtocolException("Invalid tag cursor.")
            val previousCursor = cursor
            val previousRetractionCursor = retractionCursor
            val previousEditCursor = editCursor
            val previousFavoriteCursor = state.value.favorites.pollCursor ?: 0L
            page.retractedIds.forEach(::removeMessage)
            applyTagChanges(page.tagChanges)
            if (page.nextTagCursor != null) updateTags { it.seed((page.messages + page.editedMessages).filterNot { row -> row.id in retracted }, page.nextTagCursor).copy(pollCursor = page.nextTagCursor, supported = true) }
            noteTagRevision(page.tagsRevision)
            page.messages.forEach(::append)
            page.editedMessages.forEach(::applyEdit)
            applyStars(page.favoriteChanges)
            mutableState.update { it.copy(favorites = it.favorites.copy(pollCursor = page.nextFavoriteCursor)) }
            followSenderProfiles(page.messages + page.editedMessages)
            cursor = maxOf(cursor, page.nextCursor)
            noteOpenTimeline(cursor, page.messages, snapshot = false)
            retractionCursor = maxOf(retractionCursor, page.nextRetractionCursor)
            editCursor = maxOf(editCursor, page.nextEditCursor ?: 0L)

            mutableState.update { it.copy(phase = ConnectionPhase.CONNECTED, statusMessage = null, editSupported = page.nextEditCursor != null) }
            return (page.messages.size == FerryJson.MESSAGE_PAGE_LIMIT && cursor > previousCursor) ||
                (page.retractedIds.size == FerryJson.MESSAGE_PAGE_LIMIT && retractionCursor > previousRetractionCursor) ||
                (page.editedMessages.size == FerryJson.MESSAGE_PAGE_LIMIT && editCursor > previousEditCursor) ||
                (page.favoriteChanges.size == FerryJson.MESSAGE_PAGE_LIMIT && (page.nextFavoriteCursor ?: 0L) > previousFavoriteCursor) ||
                (page.tagChanges.size == FerryJson.MESSAGE_PAGE_LIMIT && (page.nextTagCursor ?: 0L) > (tagMark ?: 0L))
        } catch (_: CancellationException) {
            return false
        } catch (error: Exception) {
            if (current != generation || !active || state.value.locked || !currentCoroutineContext().isActive) return false
            pauseImagePreviews()
            handle(error, current, authenticated = true)
            return false
        }
    }

    // The server resolves a sender's name and photo when it reads a row, and each row is read once. The latest
    // read is current, so earlier rows follow it instead of showing one person under two names. This device's
    // own rows keep ownReceipt's rule.
    private fun followSenderProfiles(rows: List<FerryMessage>) {
        val own = mutableState.value.currentDevice?.id
        val latest = rows.mapNotNull { it.profile }.filter { it.id != own }.associateBy { it.id }
        if (latest.isEmpty()) return
        mutableState.update { state ->
            fun refresh(rows: List<FerryMessage>) = rows.map { row ->
                val source = row.profile?.let { latest[it.id] }
                if (source == null || source == row.profile) row else row.withProfile(source)
            }
            state.copy(messages = refresh(state.messages), favoriteRows = refresh(state.favoriteRows),
                search = state.search?.let { it.copy(hits = refresh(it.hits)) })
        }
    }

    // Legacy POST receipts omit profile metadata; keep the authenticated device's known profile
    // until the modern feed supplies the server's current name/photo for this message.
    private fun ownReceipt(message: FerryMessage): FerryMessage {
        val state = mutableState.value
        val device = state.currentDevice ?: return message
        val alreadyRead = state.messages.firstOrNull { it.id == message.id }?.profile
        return message.withProfile(message.profile ?: alreadyRead ?: SenderProfile(device.id, device.photo, device.displayName))
    }

    private fun FerryMessage.withProfile(profile: SenderProfile?): FerryMessage = when (this) {
        is FerryMessage.Text -> copy(profile = profile)
        is FerryMessage.File -> copy(profile = profile)
    }

    private fun append(message: FerryMessage) {
        if (message.id in retracted) return
        val pending = pendingEdits[message.id]
        val preferred = if (pending != null && pending.sequence == message.sequence && pending.version > message.version) pending else message
        mutableState.update { state ->
            val old = state.messages.find { it.id == preferred.id }
            when {
                old == null -> state.copy(messages = (state.messages + preferred).sortedBy { it.sequence })
                old.sequence != preferred.sequence -> state
                else -> {
                    val newest = if (preferred.version > old.version) preferred else old
                    // Names/photos can change without a text edit. A legacy receipt has no profile
                    // and must not erase one already read from the modern feed.
                    val updated = newest.withProfile(preferred.profile ?: old.profile)
                    if (updated == old) state else state.copy(messages = state.messages.map { if (it.id == updated.id) updated else it })
                }
            }
        }
        state.value.messages.find { it.id == message.id }?.let { noteMenus(listOf(it)) }
        if (message.id in state.value.agent.progress.waiting) {
            val shown = state.value.messages.mapTo(HashSet()) { it.id }
            updateAgent { it.copy(progress = it.progress.settle(elapsedMillis()) { id -> id in shown }) }
            scheduleActivityExpiry()
        }
    }

    private fun applyEdit(message: FerryMessage) {
        mutableState.update { it.copy(favoriteRows = it.favoriteRows.map { row -> if (row.id == message.id && row.version < message.version) message else row }) }
        mutableState.update { s ->
            val hit = s.search?.hits?.find { it.id == message.id }
            if (hit != null && hit.version < message.version) s.copy(search = s.search?.invalidate(message.id)).reconcileMessageSelection() else s
        }
        if (message.id in retracted) return
        if (message.version > (pendingEdits[message.id]?.version ?: 0L)) pendingEdits[message.id] = message
        if (mutableState.value.messages.any { it.id == message.id }) append(message)
    }

    private fun handle(error: Exception, current: Long, authenticated: Boolean) {
        if (current != generation || error is CancellationException) return
        stopStorageRead(clear = true)
        if (authenticated && isUnauthorized(error)) {
            val previewRemoval = retireImagePreviews()
            notificationsDisconnected()
            val oldEndpoint = endpoint
            val oldDevice = draftScope?.device
            val oldCredentialFingerprint = token?.let(::composerCredentialFingerprint)
            val queueWarning = if (mutableState.value.files.isNotEmpty() || mutableState.value.preparingFile)
                " The unsent file queue was cleared." else ""
            settings.shareDestination = ShareDestination.NONE
            invalidateSession()
            val removalError = oldEndpoint?.let {
                runCatching { credentials.remove(it.origin) }.exceptionOrNull()
            }
            val draftRemovalError = retireComposerDrafts(oldEndpoint?.origin, oldDevice, oldCredentialFingerprint)
            val destinationWarning = if ((error as FerryApiException).cleanupFailed)
                " The incomplete destination file could not be removed." else ""
            mutableState.update {
                it.copy(
                    phase = ConnectionPhase.SETUP,
                    currentDevice = null,
                    messages = emptyList(), draft = "", draftError = null,
                    statusMessage = "This device is no longer connected." + destinationWarning + queueWarning +
                        (removalError?.let { " Its saved credential could not be removed: ${readable(it)}" } ?: "") +
                        (draftRemovalError?.let { " $it" } ?: ""),
                )
            }
            reportPreviewRetirement(previewRemoval, disconnected = true)
            return
        }
        mutableState.update {
            it.copy(
                phase = if (authenticated) ConnectionPhase.OFFLINE else ConnectionPhase.SETUP,
                statusMessage = readable(error),
            )
        }
    }

    private fun isUnauthorized(error: Exception): Boolean = error is FerryApiException && error.status == 401
    private fun readable(error: Throwable): String = error.message?.takeIf { it.isNotBlank() } ?: "Ferry request failed."

    fun setFavorite(id: String, favorite: Boolean, context: MessageActionContext = state.value.messageActionContext) {
        val parsed = endpoint ?: return
        val credential = token ?: return
        val state = mutableState.value
        val stars = state.favorites
        if (!active || state.locked || state.bulkRecall != null || context != state.messageActionContext ||
            !stars.canSet(id) || favorite == stars.starred(id) || id in state.recalling ||
            state.visibleActionMessages.none { it.id == id }) return
        val current = generation
        val base = stars.versions[id]?.sequence
        mutableState.update { it.copy(favorites = stars.copy(pending = stars.pending + id, errors = stars.errors - id)) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            fun live() = current == generation && favoriteJobs[id] === owner && id !in retracted
            try {
                if (context != mutableState.value.messageActionContext || mutableState.value.visibleActionMessages.none { it.id == id }) return@launch
                val change = service.setFavorite(parsed, credential, id, favorite)
                if (live()) applyStars(listOf(change))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!live()) return@launch
                if (isUnauthorized(error)) handle(error, current, authenticated = true)
                else mutableState.update { s ->
                    val f = s.favorites
                    if (f.versions[id]?.sequence != base) s else s.copy(favorites = f.copy(
                        errors = f.errors + (id to "Couldn't update favorite: ${readable(error)}")))
                }
            } finally {
                if (live()) {
                    favoriteJobs.remove(id)
                    mutableState.update { it.copy(favorites = it.favorites.copy(pending = it.favorites.pending - id)) }
                }
            }
        }
        favoriteJobs[id] = job
        job.start()
    }

    /** A confirmed unstar applies only to the star version the user was asked about, still shown
     * in the view where they were asked. Anything else changed meanwhile: do nothing. */
    fun removeFavorite(id: String, asked: FavoriteChange, context: MessageActionContext = state.value.messageActionContext) {
        val s = state.value
        if (context != s.messageActionContext || asked.id != id || !asked.favorite || s.favorites.versions[id] != asked ||
            s.visibleActionMessages.none { it.id == id }) return
        setFavorite(id, false, context)
    }

    fun openFavorites() {
        discardVoice(); discardCamera()
        val s = state.value
        if (s.locked || s.bulkRecall != null || s.legacyFeed || !s.display.favorites || s.favorites.pollCursor == null) return
        mutableState.update { it.retireMessageActions().copy(viewingFavorites = true) }
        loadFavorites()
    }
    fun closeFavorites() {
        pageJobs.remove(History.FAVORITES)?.cancel()
        mutableState.update { (if (it.viewingFavorites) it.retireMessageActions() else it).copy(viewingFavorites = false, favoriteRows = emptyList(), favoritePage = PagePosition()) }
    }
    private fun cancelFavoriteWrites() {
        favoriteJobs.values.toList().forEach { it.cancel() }; favoriteJobs.clear()
    }
    private fun applyStars(changes: List<FavoriteChange>) {
        mutableState.update { s ->
            val newer = changes.filter { it.id !in retracted && it.sequence > (s.favorites.versions[it.id]?.sequence ?: 0L) }
                .groupBy { it.id }.mapValues { (_, versions) -> versions.maxBy { it.sequence } }
            val stars = s.favorites.copy(versions = s.favorites.versions + newer, errors = s.favorites.errors - newer.keys)
            val known = s.actionMessages.associateBy { it.id }
            if (s.viewingFavorites && newer.values.any { it.favorite && it.id !in known }) favoriteHeadDirty = true
            val added = if (!s.viewingFavorites) emptyList() else newer.values.filter { it.favorite }.mapNotNull { known[it.id] }
            s.copy(favorites = stars, favoriteRows = (s.favoriteRows + added).filter { stars.starred(it.id) }.distinctBy { it.id }.sortedByDescending { it.sequence }).reconcileMessageSelection()
        }
    }

    fun messageTextToCopy(message: FerryMessage.Text, context: MessageActionContext): String? {
        val s = state.value
        return message.text.takeIf { active && !s.locked && s.bulkRecall == null && s.admitsMessageAction(message, context) }
    }

    /** One clip with every image, as other apps copy a selection of photos. All are read before the clipboard changes. */
    fun copyImages(images: List<FerryMessage.File>, key: String, context: MessageActionContext) {
        val s = state.value
        val clipboard = copiedImages ?: return
        val server = endpoint ?: return; val credential = token ?: return
        if (!active || s.locked || s.bulkRecall != null || images.isEmpty() || images.any { !s.admitsMessageAction(it, context) }) return
        stopImageCopy()
        val what = imageScope(images.size)
        fun note(text: String, busy: Boolean = false, failed: Boolean = false) =
            mutableState.update { it.copy(imageCopy = ImageCopyNote(key, text, busy, failed)) }
        note("Copying $what…", busy = true)
        val current = generation
        imageCopyJob = scope.launch {
            val draft = clipboard.Draft()
            var copied = false
            try {
                for (image in images) {
                    val bytes = service.attachment(server, credential, image.file)
                    withContext(ioDispatcher) { draft.add(bytes) }
                }
                check(images.none { it.id in retracted }) { "An image was deleted." }
                val stopped = when {
                    !windowFocused -> LEFT_DURING_IMAGE_COPY // Split screen: another app may be copying.
                    draft.superseded -> "Something else was copied meanwhile. Copy again."
                    else -> null
                }
                if (stopped == null) { draft.commit(); copied = true }
                note(stopped ?: "Copied", failed = stopped != null)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                currentCoroutineContext().ensureActive() // A stopped read may end with an ordinary IO error.
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                note("Could not copy the $what. Try again, or save instead.", failed = true)
            } catch (_: OutOfMemoryError) {
                currentCoroutineContext().ensureActive()
                note("Not enough memory to copy the $what. Save instead.", failed = true)
            } finally { if (!copied) draft.discard() }
            delay(if (copied) 1_600 else 6_000)
            mutableState.update { it.copy(imageCopy = null) }
        }
    }

    /** A copy finishing later could replace what another app has put on the clipboard since. */
    private fun leaveImageCopy() {
        val note = state.value.imageCopy?.takeIf { it.busy } ?: return
        stopImageCopy()
        mutableState.update { it.copy(imageCopy = ImageCopyNote(note.key, LEFT_DURING_IMAGE_COPY, failed = true)) }
    }

    private fun stopImageCopy() {
        imageCopyJob?.cancel(); imageCopyJob = null
        mutableState.update { it.copy(imageCopy = null) }
    }

    fun beginSelectText(id: String, context: MessageActionContext = state.value.messageActionContext) {
        val row = state.value.visibleActionMessages.firstOrNull { it.id == id } ?: return
        if (!active || context != state.value.messageActionContext || !state.value.offersSelectText(row)) return
        mutableState.update { it.copy(selectText = id) }
    }
    fun closeSelectText() { mutableState.update { it.copy(selectText = null) } }

    fun startGroupAction(mode: GroupMode, shown: List<FerryMessage.File>, context: MessageActionContext = state.value.messageActionContext) {
        val s = state.value
        if (!active || s.locked || context != s.messageActionContext || s.bulkRecall != null || s.group?.busy == true || shown.isEmpty()) return
        val members = shown.distinctBy { it.id }.filter { row -> s.admitsMessageAction(row, context) }
        if (members.size != shown.size || members.map { it.batchId }.distinct().size != 1 || members.first().batchId == null) return
        val action = GroupAction(mode, members, versions = members.associate { it.id to s.favorites.versions[it.id] },
            confirming = mode != GroupMode.Favorite, context = context)
        mutableState.update { it.copy(group = action) }
        if (!action.confirming) confirmGroupAction()
    }
    fun dismissGroup() {
        if (state.value.group?.busy != true) mutableState.update { it.copy(group = null) }
    }
    fun confirmGroupAction() {
        val action = state.value.group ?: return
        if (!active || state.value.locked || action.context != state.value.messageActionContext || action.busy) return
        val server = endpoint ?: return; val credential = token ?: return; val current = generation
        val targets = action.members.filter { action.failures.isEmpty() || it.id in action.failures }
        mutableState.update { it.copy(group = action.copy(confirming = false, busy = true, failures = emptyMap(), message = null)) }
        groupJob = scope.launch {
            var completed = 0; var skipped = 0
            val failures = mutableMapOf<String, String>()
            for (row in targets) {
                if (current != generation || state.value.group?.context != action.context || state.value.messageActionContext != action.context) return@launch
                if (row.id in retracted || !state.value.admitsMessageAction(row, checkNotNull(action.context))) { skipped++; continue }
                if (action.mode == GroupMode.Unfavorite && state.value.favorites.versions[row.id] != action.versions[row.id]) { skipped++; continue }
                try {
                    if (action.mode == GroupMode.Delete) { service.retract(server, credential, row.id); if (current == generation) removeMessage(row.id) }
                    else {
                        val desired = action.mode == GroupMode.Favorite
                        val change = service.setFavorite(server, credential, row.id, desired)
                        if (current == generation) applyStars(listOf(change))
                    }
                    completed++
                } catch (error: CancellationException) { throw error }
                catch (error: Exception) {
                    if (isUnauthorized(error)) { handle(error, current, true); return@launch }
                    failures[row.id] = readable(error)
                }
            }
            if (current == generation && state.value.messageActionContext == action.context) mutableState.update { it.copy(group = action.copy(confirming = false, failures = failures,
                message = "$completed completed. $skipped changed or deleted. ${failures.size} failed.")) }
        }
    }
    fun groupSaveRequest(shown: List<FerryMessage.File>, context: MessageActionContext = state.value.messageActionContext): GroupSave? {
        val live = state.value
        if (!active || live.locked || context != live.messageActionContext || live.bulkRecall != null || live.downloadingMessageId != null || shown.isEmpty() || shown.size > 200) return null
        val batch = shown.first().batchId ?: return null
        if (shown.any { it.batchId != batch || !live.admitsMessageAction(it, context) }) return null
        return GroupSave(shown.map { it.id }, batch, shown.sumOf { it.file.size } + shown.size * 2048L + 65536L)
    }
    fun saveGroupToDownloads(request: GroupSave): Boolean {
        val host = downloads?.takeIf { it.available } ?: return false
        if (!active || state.value.locked || endpoint == null || token == null) return false
        if (downloadJob?.isActive == true) { mutableState.update { it.copy(sendError = "Wait for the current download to finish.") }; return false }
        val name = "Ferry-group-${request.batch.take(8)}.zip"
        val uri = try { host.create(name) } catch (error: Exception) {
            mutableState.update { it.copy(sendError = "Could not save group: ${readable(error)}") }; return false
        }
        saveGroup(request, uri, host)
        return true
    }

    fun saveGroup(request: GroupSave, destination: String, system: DownloadHost? = null) {
        val server = endpoint
        val credential = token
        val s = state.value
        if (!active || s.locked || server == null || credential == null || s.downloadingMessageId != null) {
            contentStore.delete(destination); return
        }
        val current = generation
        val ticket = ++downloadTicket
        val id = groupDownloadKey(request.batch)
        val name = "Ferry-group-${request.batch.take(8)}.zip"
        mutableState.update { it.copy(downloadingMessageId = id, downloadProgress = DownloadProgress(id, name, 0, null),
            savedDownload = null, downloadError = null, lastSave = null) }
        downloadJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                publishDownload(system, contentStore, "download:$id:$ticket", name, destination, null, progress = { written ->
                    if (current == generation && ticket == downloadTicket) mutableState.update { it.copy(
                        downloadProgress = DownloadProgress(id, name, written, null)) }
                }) { progress -> service.saveGroup(server, credential, request.ids, request.batch, destination, request.limit, progress) }
                if (current == generation && ticket == downloadTicket) mutableState.update {
                    it.copy(statusMessage = if (system == null) "Group ZIP saved." else null,
                        savedDownload = if (system != null) SavedDownload(name, destination) else null,
                        savedDownloads = it.savedDownloads + (id to SavedDownload(name, destination))) }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current == generation && ticket == downloadTicket) {
                    if (isUnauthorized(error)) handle(error, current, authenticated = true)
                    else mutableState.update { it.copy(sendError = "Group ZIP failed: ${readable(error)}", downloadError = readable(error)) }
                }
            } finally { if (current == generation && ticket == downloadTicket) mutableState.update {
                it.copy(downloadingMessageId = null, downloadProgress = null) } }
        }
    }

    fun openSearch() {
        discardVoice(); discardCamera()
        val s = state.value
        if (!active || s.locked || (s.legacyFeed || (s.timelinePage.before == null && !s.features.search)) || s.bulkRecall != null || s.edit != null) return
        closeFavorites()
        mutableState.update { it.retireMessageActions().copy(search = ChatSearch()) }
    }
    fun closeSearch() {
        searchRevision++; searchJob?.cancel(); searchJob = null
        mutableState.update { (if (it.search != null) it.retireMessageActions() else it).copy(search = null) }
    }
    fun updateSearch(query: SearchQuery) {
        if (state.value.locked || state.value.search?.query == query) return
        searchRevision++; searchJob?.cancel(); searchJob = null
        mutableState.update { it.retireMessageActions().copy(search = it.search?.copy(query = query, hits = emptyList(), searched = false, loading = false, error = null, nextBefore = 0)) }
    }
    fun search(more: Boolean = false) {
        val panel = state.value.search ?: return
        val server = endpoint ?: return; val credential = token ?: return
        if (!active || state.value.locked || panel.busy || panel.query.validation != null || (more && panel.nextBefore == 0L)) return
        val current = generation; val request = ++searchRevision; val before = if (more) panel.nextBefore else 0L
        mutableState.update { (if (!more) it.retireMessageActions() else it).copy(search = panel.copy(loading = true, error = null)) }
        searchJob = scope.launch {
            try {
                val page = service.search(server, credential, panel.query, before)
                if (current != generation || request != searchRevision) return@launch
                val incoming = page.messages.filter { row -> observeRow(row)?.let { live ->
                    live.id == row.id && (live as? FerryMessage.Text)?.editSequence == (row as? FerryMessage.Text)?.editSequence &&
                        (panel.query.tags.isEmpty() || panel.query.tags.any { it in state.value.tags.ids(row) })
                } == true }
                applyStars(page.favoriteChanges)
                mutableState.update { s ->
                    val live = s.search ?: panel
                    s.copy(search = live.copy(hits = ((if (more) live.hits else emptyList()) + incoming).distinctBy { it.id },
                        nextBefore = page.nextBefore, searched = true, loading = false,
                        changed = live.changed || incoming.size != page.messages.size)).reconcileMessageSelection()
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation || request != searchRevision) return@launch
                if (isUnauthorized(error)) handle(error, current, true)
                else mutableState.update { it.copy(search = it.search?.copy(loading = false, error = readable(error))) }
            }
        }
    }
    fun goToSearchHit(message: FerryMessage) {
        val panel = state.value.search ?: return
        val server = endpoint ?: return; val credential = token ?: return
        if (!active || state.value.locked || state.value.bulkRecall != null || panel.busy || panel.hits.none { it.id == message.id }) return
        val current = generation; val request = ++searchRevision
        mutableState.update { it.copy(search = panel.copy(locating = message.id, error = null)) }
        searchJob = scope.launch {
            try {
                val live = service.liveMessage(server, credential, message.id, message.sequence)
                    ?: throw FerryProtocolException("That message is no longer available.")
                if (current != generation || request != searchRevision) return@launch
                append(live)
                mutableState.update { it.retireMessageActions().copy(search = null, viewingFavorites = false, reveal = SearchJump(live.id, request)) }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation || request != searchRevision) return@launch
                if (isUnauthorized(error)) handle(error, current, true)
                else mutableState.update { it.copy(search = it.search?.copy(locating = null, error = readable(error))) }
            }
        }
    }
    fun revealed(request: Long) { mutableState.update { if (it.reveal?.request == request) it.copy(reveal = null) else it } }

    private fun cancelHistoryPages() {
        pageJobs.values.toList().forEach { it.cancel() }; pageJobs.clear()
        mutableState.update { it.copy(timelinePage = it.timelinePage.copy(loading = false), favoritePage = it.favoritePage.copy(loading = false)) }
    }
    fun loadMoreHistory() = loadHistoryPage(History.TIMELINE)
    fun loadMoreFavorites() = loadHistoryPage(History.FAVORITES)
    private fun loadFavorites(refresh: Boolean = false) = loadHistoryPage(History.FAVORITES, first = true, refresh = refresh)
    private fun loadHistoryPage(kind: History, first: Boolean = false, refresh: Boolean = false) {
        val s = state.value
        val position = if (kind == History.TIMELINE) s.timelinePage else s.favoritePage
        if (!active || s.locked || s.legacyFeed || position.loading || (kind == History.FAVORITES && !s.viewingFavorites)) return
        val before = if (first) 0 else position.before ?: return
        if (!first && before == 0L) return
        val server = endpoint ?: return; val credential = token ?: return; val current = generation
        mutableState.update { if (kind == History.TIMELINE) it.copy(timelinePage = position.copy(loading = true, error = null))
            else it.copy(favoritePage = position.copy(loading = true, error = null)) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val page = service.history(server, credential, kind, before)
                if (current != generation || pageJobs[kind] !== currentCoroutineContext()[Job]) return@launch
                updateTags { it.seed(page.rows.messages.filterNot { row -> row.id in retracted }, page.nextTagCursor ?: 0L) }
                noteTagRevision(page.tagsRevision)
                applyStars(page.rows.favoriteChanges)
                if (kind == History.TIMELINE) {
                    page.rows.messages.forEach(::append)
                    mutableState.update { it.copy(timelinePage = PagePosition(page.rows.nextBefore)) }
                } else {
                    val incoming = page.rows.messages.mapNotNull(::observeRow)
                    mutableState.update { state -> state.copy(favoriteRows = ((if (first && !refresh) emptyList() else state.favoriteRows) + incoming)
                        .filter { state.favorites.starred(it.id) }.associateBy { it.id }.values.sortedByDescending { it.sequence },
                        favoritePage = PagePosition(if (refresh && position.before != null) position.before else page.rows.nextBefore)).reconcileMessageSelection() }
                    favoriteHeadDirty = false
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation || pageJobs[kind] !== currentCoroutineContext()[Job]) return@launch
                if (isUnauthorized(error)) handle(error, current, true)
                else mutableState.update { if (kind == History.TIMELINE) it.copy(timelinePage = position.copy(error = readable(error)))
                    else it.copy(favoritePage = position.copy(error = readable(error))) }
            } finally { if (pageJobs[kind] === currentCoroutineContext()[Job]) pageJobs.remove(kind) }
        }
        pageJobs[kind] = job; job.start()
    }

    /** A delayed history or search snapshot cannot replace an edit already observed elsewhere. */
    private fun observeRow(row: FerryMessage): FerryMessage? {
        if (row.id in retracted) return null
        val known = (state.value.actionMessages.filter { it.id == row.id } +
            listOfNotNull(pendingEdits[row.id])).maxByOrNull { it.version }
        val latest = if (known != null && known.version > row.version) known else row
        if (latest.version > (pendingEdits[row.id]?.version ?: 0L)) pendingEdits[row.id] = latest
        if (state.value.messages.any { it.id == latest.id }) append(latest)
        mutableState.update { s -> s.copy(favoriteRows = s.favoriteRows.map {
            if (it.id == latest.id && it.version < latest.version) latest else it
        }) }
        return latest
    }


    // ---- Timeline filter -------------------------------------------------------------------------

    /** Server result filter of the whole timeline. Never touches the draft or the queue. Both filters propose a
     * query: any chosen type AND any chosen tag. Empty lists restore the chat. A new query cancels the previous
     * read, so a stale response never renders. */
    fun changeFilter(kinds: List<SearchKind>, tags: List<String>) {
        val s = state.value
        val current = s.search?.takeIf { it.filter }?.query
        if (kinds.isEmpty() && tags.isEmpty()) { if (current != null) closeSearch(); return }
        if (!active || s.timelinePage.before == null || s.locked || s.legacyFeed || s.currentDevice == null || s.viewingFavorites ||
            (s.search != null && s.search.filter != true) || s.edit != null || s.bulkRecall?.busy == true || s.export != null || s.forward?.busy == true) return
        if (kinds.any { it !in SearchKind.filters } || kinds.distinct() != kinds || tags.distinct() != tags) return
        // The tag filter offers only the tags available in this timeline; the server returns nothing for any other.
        if (tags.any { s.tags.catalog?.get(it)?.availableIn(s.timelineId) != true } || tags.isNotEmpty() && !s.display.tags) return
        val query = SearchQuery("", kinds, tags)
        if (current != null && current.kinds.toSet() == kinds.toSet() && current.tags.toSet() == tags.toSet()) return
        discardCamera(); discardVoice()
        cancelFilterRead()
        mutableState.update { it.retireMessageActions().copy(search = ChatSearch(query, filter = true)) }
        search()
    }

    private val filterQuery: SearchQuery get() = state.value.search?.takeIf { it.filter }?.query ?: SearchQuery()

    fun toggleTypeFilter(kind: SearchKind) =
        changeFilter(toggledFilter(filterQuery.kinds, kind, SearchKind.filters), filterQuery.tags)

    fun toggleTagFilter(id: String) = state.value.let { s ->
        changeFilter(filterQuery.kinds, toggledFilter(filterQuery.tags, id, s.tags.catalog?.availableIn(s.timelineId).orEmpty().map(TagInfo::id)))
    }

    fun clearTypeFilter() = changeFilter(emptyList(), filterQuery.tags)
    fun clearTagFilter() = changeFilter(filterQuery.kinds, emptyList())
    /** Reset filters: clears both at once and restores the chat. */
    fun resetFilters() = changeFilter(emptyList(), emptyList())

    /** The catalog changed. A chosen tag that was deleted or left this timeline cannot be read again: it drops out of
     * the filter, and the rest stays applied. Tags turned off on this device drop every tag; a type filter stays. */
    private fun pruneTagFilter() {
        val s = state.value
        val panel = s.search ?: return
        val query = panel.query
        if (!panel.filter) {
            val id = query.tag ?: return
            if (!s.display.tags || s.tags.catalog?.get(id)?.availableIn(s.timelineId) != true) updateSearch(query.withTag(null))
            return
        }
        val kept = if (!s.display.tags) emptyList() else {
            val catalog = s.tags.catalog ?: return
            query.tags.filter { catalog[it]?.availableIn(s.timelineId) == true }
        }
        if (kept.size == query.tags.size) return
        if (query.kinds.isEmpty() && kept.isEmpty()) { closeSearch(); return }
        cancelFilterRead()
        mutableState.update { it.retireMessageActions().copy(search = ChatSearch(query.copy(tags = kept), filter = true)) }
        search()
    }

    private fun cancelFilterRead() {
        searchRevision++; searchJob?.cancel(); searchJob = null
    }
    fun filterType(kind: SearchKind) = changeFilter(if (kind == SearchKind.ALL) emptyList() else listOf(kind), filterQuery.tags)


    fun openExport() {
        discardVoice(); discardCamera()
        val origin = endpoint?.origin ?: return
        if (!active || token == null || mutableState.value.export != null || mutableState.value.legacyFeed) return
        mutableState.update { it.copy(export = ExportPanel(tree = exportDestination?.selected(origin))) }
    }

    fun closeExport() = mutableState.update { if (it.export?.busy == true) it else it.copy(export = null) }

    fun beginExportPick(): String? {
        val panel = mutableState.value.export ?: return null
        if (!active || panel.busy || panel.picker != null) return null
        val ticket = java.util.UUID.randomUUID().toString()
        mutableState.update { it.copy(export = panel.copy(picker = ticket)) }
        return ticket
    }

    fun finishExportPick(ticket: String?, tree: String?) {
        val panel = mutableState.value.export ?: return
        val origin = endpoint?.origin ?: return
        if (ticket == null || ticket != panel.picker) return
        val next = try {
            if (tree == null) panel else {
                checkNotNull(exportDestination).select(origin, tree)
                ExportPanel(tree = tree)
            }
        } catch (error: Exception) {
            panel.copy(message = "Could not use this folder. Select a writable local folder. ${readable(error)}")
        }
        mutableState.update { it.copy(export = next.copy(picker = null)) }
    }

    fun exportChat() {
        if (state.value.export?.zip == true) { prepareExportZip(); return }
        val destination = exportDestination ?: return
        val parsed = endpoint ?: return
        val credential = token ?: return
        val panel = mutableState.value.export ?: return
        val tree = panel.tree ?: return
        if (!active || state.value.locked || panel.busy || panel.picker != null || exportJob?.isCompleted == false) return
        val current = generation
        val run = java.util.UUID.randomUUID().toString()
        mutableState.update { it.copy(export = panel.copy(run = run, message = "Reading export manifest…")) }
        exportJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var message = "Export interrupted. Retry to keep confirmed files and refresh the transcript."
            try {
                message = withContext(ioDispatcher) {
                    destination.export(tree, parsed, credential) { progress -> mutableState.update {
                        if (it.export?.run == run && !it.export.stopping) it.copy(export = it.export.copy(message = progress)) else it
                    } }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (current == generation && isUnauthorized(error)) handle(error, current, authenticated = true)
                message = when {
                    error is SecurityException -> "Folder access was denied. Select the folder again."
                    error is FerryApiException && error.status == 409 -> "The timeline changed. Retry to export its current revision."
                    else -> listOfNotNull(mutableState.value.export?.message, "Export not completed. ${readable(error)}").joinToString("\n")
                }
            } finally {
                mutableState.update { if (it.export?.run != run) it else it.copy(export = it.export.copy(run = null, stopping = false, message = message)) }
            }
        }
    }

    fun stopExport() {
        mutableState.update { if (it.export?.busy != true) it else it.copy(export = it.export.copy(stopping = true, message = "Stopping export…")) }
        exportJob?.cancel()
    }


    fun chooseExportZip(zip: Boolean) = mutableState.update { s ->
        val panel = s.export
        if (panel == null || panel.busy || panel.picker != null) s
        else s.copy(export = panel.copy(zip = zip, prepared = null, message = null))
    }

    private fun prepareExportZip() {
        val parsed = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        val panel = s.export ?: return
        if (!active || s.locked || !panel.zip || panel.busy || panel.picker != null || exportJob?.isCompleted == false) return
        val current = generation
        val run = java.util.UUID.randomUUID().toString()
        mutableState.update { it.copy(export = panel.copy(run = run, message = "Preparing ZIP…")) }
        exportJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var message: String? = "ZIP export cancelled. Nothing was saved."
            var prepared: ExportZip? = null
            try {
                val name = service.exportZipName(parsed, credential)
                if (current != generation || state.value.export?.run != run) return@launch
                prepared = ExportZip(name, parsed.origin, s.currentDevice!!.id, run)
                message = null
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current == generation && isUnauthorized(error)) handle(error, current, authenticated = true)
                message = "Could not prepare the ZIP. ${readable(error)}"
            } finally {
                mutableState.update { if (it.export?.run != run) it else it.copy(export =
                    it.export.copy(run = null, stopping = false, message = message, prepared = prepared)) }
            }
        }
    }

    fun saveExportZipToDownloads(request: ExportZip): Boolean {
        val host = downloads?.takeIf { it.available } ?: return false
        val s = state.value
        val panel = s.export ?: return false
        if (!active || s.locked || panel.prepared != request || panel.busy || !panel.zip ||
            endpoint?.origin != request.origin || s.currentDevice?.id != request.deviceId || token == null) return false
        val uri = try { host.create(request.name) } catch (error: Exception) {
            mutableState.update { it.copy(export = it.export?.copy(message = "Could not save to Downloads/Ferry: ${readable(error)}")) }
            return false
        }
        saveExportZip(request, uri, host)
        return true
    }

    private fun saveExportZip(request: ExportZip, destinationUri: String, system: DownloadHost? = null) {
        val parsed = endpoint
        val credential = token
        val s = state.value
        val panel = s.export
        if (!active || s.locked || panel?.prepared != request || !panel.zip || panel.busy ||
            parsed?.origin != request.origin || s.currentDevice?.id != request.deviceId || credential == null) {
            val removed = contentStore.delete(destinationUri)
            mutableState.update { it.copy(export = it.export?.copy(prepared = null, message =
                if (removed) "The export changed. Nothing was downloaded." else "Remove the empty ${request.name}.")) }
            return
        }
        val current = generation
        val run = java.util.UUID.randomUUID().toString()
        mutableState.update { it.copy(export = panel.copy(run = run, prepared = null, saved = null, message = "Downloading ${request.name}…")) }
        exportJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var message = "ZIP export cancelled. Nothing was saved."
            var saved: SavedDownload? = null
            try {
                publishDownload(system, contentStore, "download:export:$run", request.name, destinationUri, null) { progress ->
                    service.exportZip(parsed, credential, destinationUri) { written ->
                        progress(written)
                        mutableState.update { if (current != generation || it.export?.run != run || it.export.stopping) it else
                            it.copy(export = it.export.copy(message = "Downloading ${request.name}… $written bytes")) }
                    }
                }
                saved = if (system != null) SavedDownload(request.name, destinationUri) else null
                message = if (system != null) "Saved ${request.name} to Downloads/Ferry." else "Saved ${request.name}."
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current == generation && isUnauthorized(error)) handle(error, current, authenticated = true)
                message = "ZIP export failed. ${readable(error)}"
            } finally {
                mutableState.update { if (it.export?.run != run) it else it.copy(export =
                    it.export.copy(run = null, stopping = false, message = message, saved = saved)) }
            }
        }
    }

    private fun FerryUiState.owns(surface: PreviewSurface, message: FerryMessage): Boolean = activePreviewSurface == surface && when (surface) {
        PreviewSurface.Timeline -> message in messages
        PreviewSurface.Favorites -> message in favoriteRows
        PreviewSurface.Search -> message in search?.hits.orEmpty() // Search already invalidates recalled and superseded versions.
    }

    private suspend fun <T> loadLinkPart(memory: PreviewMemory<T>, message: FerryMessage.Text, url: String,
        surface: PreviewSurface, visible: () -> Boolean, fetch: suspend (MessageLink, () -> Boolean) -> T): T? {
        val current = generation
        val link = messageLinks(message.text).firstOrNull { it.url == url } ?: throw CancellationException("Link changed")
        fun live() = active && current == generation && visible() && state.value.let {
            !previewIsDismissed(link, message.dismissedPreviews) && link.enabled(it.display) && message.id !in it.recalling && it.owns(surface, message)
        }
        return memory.load(message, url, ::live) { fetch(link, ::live) }
    }

    internal fun cachedEditPreview(message: FerryMessage.Text, url: String): LinkPreview? = metadata.peek(message, url)

    internal suspend fun loadLinkPreview(message: FerryMessage.Text, url: String, surface: PreviewSurface = PreviewSurface.Timeline,
        visible: () -> Boolean = { true }): LinkPreview? {
        val current = generation
        if (state.value.legacyFeed) return null // An older server reads no link metadata; the address stays a link.
        return loadLinkPart(metadata, message, url, surface, visible) { _, live ->
            try { service.linkPreview(checkNotNull(endpoint), checkNotNull(token), message.id, url) }
            catch (error: FerryApiException) {
                currentCoroutineContext().ensureActive()
                if (live() && isUnauthorized(error)) handle(error, current, authenticated = true)
                throw error
            }
        }
    }

    internal suspend fun loadVideoThumbnail(message: FerryMessage.Text, url: String, surface: PreviewSurface,
        visible: () -> Boolean, load: suspend (YouTubeVideo) -> Bitmap): Bitmap? =
        loadLinkPart(videoImages, message, url, surface, visible) { link, _ -> load(checkNotNull(link.video)) }


    /** Only a tap on a row of the shown [surface] enters this scope. The play bar then carries it across screens
     * and scrolling: only the foreground, session, timeline, lock or the message's recall dispose both the ticket
     * POST and native player. Neither the URL nor the player belongs in saved UI state. */
    internal suspend fun playAttachment(message: FerryMessage.File, surface: PreviewSurface, visible: () -> Boolean,
                                        play: suspend (String) -> Unit): Unit = coroutineScope {
        val current = generation
        fun allowed(s: FerryUiState) = active && generation == current && !s.locked && message.id !in retracted && message.id !in s.recalling
        val tapped = state.value.let { it.bulkRecall == null && it.owns(surface, message) }
        if (!visible() || !tapped || !allowed(state.value) || message.file.playbackKind == null) return@coroutineScope
        val server = endpoint ?: return@coroutineScope
        val credential = token ?: return@coroutineScope
        val owner = checkNotNull(coroutineContext[Job])
        playbackJob?.cancel()
        playbackJob = owner
        val guard = launch(start = CoroutineStart.UNDISPATCHED) { state.first { !allowed(it) }; owner.cancel() }
        try {
            val url = service.playbackUrl(server, credential, message)
            currentCoroutineContext().ensureActive()
            if (playbackJob === owner && visible() && allowed(state.value)) play(url)
        } catch (error: FerryApiException) {
            currentCoroutineContext().ensureActive()
            if (playbackJob === owner && allowed(state.value) && isUnauthorized(error)) handle(error, current, authenticated = true)
            throw error
        } finally {
            guard.cancel()
            if (playbackJob === owner) playbackJob = null
        }
    }


    private var revealRequest = 0L

    /** Validate the exact original before leaving a result view; a recall always wins. */
    suspend fun revealMessage(message: FerryMessage): Boolean = revealOriginal(message.id, message.sequence)

    private suspend fun revealOriginal(id: String, sequence: Long, group: Boolean = false, context: MessageActionContext? = null): Boolean {
        val server = endpoint ?: return false
        val credential = token ?: return false
        fun allowed() = active && !state.value.locked && state.value.currentDevice != null &&
            state.value.bulkRecall == null && id !in retracted &&
            (context == null || context == state.value.messageActionContext && state.value.visibleActionMessages.any { it.id == id })
        if (!allowed()) return false
        if (state.value.export?.busy == true) throw FerryProtocolException("Stop the export before opening its message.")
        val current = generation
        try {
            val live = service.liveMessage(server, credential, id, sequence)
                ?: throw FerryProtocolException("That message is no longer available.")
            currentCoroutineContext().ensureActive()
            if (current != generation || !allowed()) return false
            append(live)
        } catch (error: FerryApiException) {
            if (current == generation && isUnauthorized(error)) handle(error, current, authenticated = true)
            throw error
        }
        if (current != generation || !allowed()) return false
        if (state.value.access != null) closeSettings()
        if (state.value.devices != null) closeDevices()
        cancelServerChange()
        closeFavorites(); closeSearch(); closeExport()
        mutableState.update { it.copy(reveal = SearchJump(id, ++revealRequest, group)) }
        return true
    }


    internal val awaitingCameraTicket get() = camera?.ticket

    internal fun startCamera(open: () -> CameraShot): CameraShot? {
        val s = state.value
        if (!active || !s.captureEligible || s.capturing || pendingPick != null) return null
        return try {
            val shot = open()
            playbackJob?.cancel()
            camera = shot
            mutableState.update { it.copy(pendingCamera = PendingCamera(shot.ticket), sendError = null) }
            shot
        } catch (_: Exception) {
            rejectDrop("Could not create private camera output. Check available space and try again.")
            null
        }
    }

    internal fun cameraLaunched(ticket: String) {
        // A camera can open in another window without pausing Ferry. Seal this external
        // opening too; don't depend on an onStop or destroy the pending output to lock it.
        if (camera?.ticket == ticket && state.value.lockConfigured && !state.value.locked) sealOpening()
    }

    internal fun cameraResult(ticket: String, ok: Boolean, error: String? = null) {
        val shot = camera?.takeIf { it.ticket == ticket } ?: return
        if (!ok) { discardCamera(error); return }
        val input = try { shot.detach() } catch (_: Exception) {
            discardCamera("Could not read the private camera output. Nothing was queued."); return
        }
        camera = null
        mutableState.update { if (it.cameraTicket == ticket) it.copy(pendingCamera = it.pendingCamera?.copy(preparing = true)) else it }
        val limit = state.value.maxFileBytes
        cameraJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var staged: SelectedContent? = null
            try {
                input.use { withContext(ioDispatcher) { staged = shot.snapshot(input, limit) } }
                if (state.value.cameraTicket != ticket) return@launch
                cameraReady = staged; staged = null
                finishCameraIfReady()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (state.value.cameraTicket == ticket) discardCamera("Capture not queued: ${readable(e)}")
            } finally { staged?.droppedFile?.close() }
        }
    }

    private fun finishCameraIfReady() {
        val ready = cameraReady ?: return
        val s = state.value
        if (!active || s.locked) return // RAM only. Unlocking doesn't launch the camera or send.
        if (!s.captureEligible) { discardCamera("Capture no longer belongs to the composer."); return }
        cameraReady = null; cameraJob = null
        val entry = QueuedFile(++nextFileId, ready)
        mutableState.update { it.copy(files = it.files + entry, pendingCamera = null) }
    }

    internal fun discardCamera(error: String? = null) {
        if (state.value.cameraTicket == null) return
        cameraJob?.cancel(); cameraJob = null
        cameraReady?.droppedFile?.close(); cameraReady = null
        val notice = try { camera?.close(); error } catch (_: Exception) { "Could not clean up camera output." }
        camera = null
        mutableState.update { it.copy(pendingCamera = null, sendError = notice ?: it.sendError) }
    }

    internal fun requestVoice() {
        val s = state.value
        if (!active || !s.captureEligible || s.capturing || pendingPick != null) return
        playbackJob?.cancel()
        val take = VoiceTake(++nextVoiceTicket)
        mutableState.update { it.copy(voice = take, sendError = null) }
    }

    // Permission, recorder callbacks, timer and dialog actions carry the original take's ticket.
    // All capture operations and lifecycle transitions run on the main looper.
    internal fun voicePermission(ticket: Long, granted: Boolean, open: (onError: () -> Unit) -> VoiceCapture) {
        val s = state.value
        val take = s.voice ?: return
        if (take.ticket != ticket || take.recording) return
        if (!active || !s.captureEligible) { discardVoice(ticket); return }
        if (!granted) {
            discardVoice(ticket, "Microphone permission is needed to record. You can allow it in Android app settings.")
            return
        }
        try {
            val opened = open { interruptVoice(ticket) }
            if (state.value.voice != take) { opened.close(); return }
            capture = opened
            mutableState.update { it.copy(voice = take.copy(recording = true)) }
            voiceLimit = scope.launch { delay(VOICE_LIMIT_MS); finishVoice(ticket) }
        } catch (_: Exception) {
            discardVoice(ticket, "Could not start recording. Check microphone access and try again.")
        }
    }

    internal fun finishVoice(ticket: Long) {
        val s = state.value
        if (s.voice?.ticket != ticket || !s.voice.recording) return
        if (!active || !s.captureEligible) { discardVoice(ticket); return }
        val file = try { checkNotNull(capture).finish() } catch (_: Exception) {
            discardVoice(ticket, "No usable audio was captured. Try recording again."); return
        }
        try { checkUploadSize(file.size, s.maxFileBytes, file.name) } catch (error: FerryApiException) {
            file.droppedFile?.close(); discardVoice(ticket, readable(error)); return
        }
        mutableState.update { it.copy(files = it.files + QueuedFile(++nextFileId, file)) }
        discardVoice(ticket)
    }

    internal fun interruptVoice(ticket: Long) = discardVoice(ticket, "Recording interrupted. No voice message was queued.")

    internal fun discardVoice(ticket: Long? = state.value.voice?.ticket, error: String? = null) {
        if (ticket == null || state.value.voice?.ticket != ticket) return
        mutableState.update { it.copy(voice = null, sendError = error ?: it.sendError) }
        voiceLimit?.cancel(); voiceLimit = null
        val released = capture
        capture = null
        try { released?.close() } catch (_: Exception) {
            mutableState.update { it.copy(sendError = "Could not release the audio recorder cleanly.") }
        }
    }


    private fun normalizedDeviceName(value: String): String {
        val name = value.trim()
        if (name.isEmpty() || name.toByteArray(Charsets.UTF_8).size > 64 || name.any(Char::isISOControl)) {
            throw IllegalArgumentException("Device name must be 1–64 UTF-8 bytes without control characters.")
        }
        return name
    }

    // ---- Notifications ---------------------------------------------------------------------------
    // Local, per installation. [notices] posts, prompts, follows a background Agent turn and schedules the
    // background job; without a platform host (tests) nothing is posted. The open timeline alerts from its own
    // feed, only while it isn't viewed; the other watched timelines are read every 15 s while the app is open.
    // Stored cursors are IDs and creation sequences only, shared with the background wait and the job.

    private var notices: NotificationHost = NotificationHost.off()
    private val noticePanel = MutableStateFlow(NotificationPanel())
    val notificationPanel: StateFlow<NotificationPanel> = noticePanel.asStateFlow()
    /** Shows the system permission prompt. Set by the activity that owns the launcher. */
    internal var notificationPrompt: (() -> Unit)? = null
    private var noticeJob: Job? = null
    private var noticeOpen: Job? = null
    private var noticeTarget: String? = null
    private var noticeCatalogRead = false
    private var recentTurn: Pair<AgentWait, Long>? = null
    private var windowFocused = false

    internal fun attachNotifications(host: NotificationHost) {
        notices = host
        noticePanel.value = noticePanelFor(host.store.prefs)
    }

    private fun noticePanelFor(prefs: NotificationPrefs) = NotificationPanel(prefs,
        blocked = prefs.anyOn && !notices.allowed() && (notices.store.permissionAsked || !notices.requestable()))

    /** From Settings. Turning an option on is the explicit action that may show the system prompt. */
    fun updateNotifications(next: NotificationPrefs) {
        val s = state.value
        if (s.locked || !active || s.access == null) return
        val before = noticePanel.value.prefs
        try { notices.store.prefs = next } catch (error: Exception) { mutableState.update { it.copy(settingsMessage = readable(error)) }; return }
        noticePanel.value = noticePanelFor(next)
        notices.dismiss(null) // Remove notices prepared under the previous preference selection.
        if ((next.agentReplies && !before.agentReplies) || (next.newMessages && !before.newMessages)) promptForNotifications()
        reconcileNotifications()
    }

    /** Header action, scoped to the currently displayed timeline and this installation. */
    fun toggleTimelineNotifications() {
        val s = state.value
        val before = noticePanel.value.prefs
        if (!active || s.locked || s.currentDevice == null || !before.newMessages) return
        val origin = endpoint?.origin ?: return
        val next = before.toggleTimeline(s.timeline, origin)
        try { notices.store.prefs = next }
        catch (error: Exception) { mutableState.update { it.copy(sendError = "Could not save notification settings: ${readable(error)}") }; return }
        noticePanel.value = noticePanelFor(next)
        notices.dismiss(s.timelineId)
        notices.store.retain(origin, s.timelines.ifEmpty { listOf(s.timeline) }
            .filter { next.watches(it, origin) }.mapTo(mutableSetOf()) { it.id })
        if (!next.watches(s.timeline, origin) && s.timelineProtected) notices.stopAgentWait()
        reconcileNotifications()
    }

    /** Only over the focused app: a prompt launched from the background would never be seen. */
    private fun promptForNotifications(): Boolean {
        val prompt = notificationPrompt ?: return false
        if (!active || !windowFocused || !notices.requestable()) return false
        prompt()
        return true
    }

    /** The prompt was answered. A refusal shows the blocked note; nothing asks again on its own. */
    fun notificationPermissionResult() {
        notices.store.permissionAsked = true
        noticePanel.update { noticePanelFor(it.prefs) }
        reconcileNotifications()
    }

    /** A receipt was recorded. The first Agent turn submitted while Agent replies is on offers the prompt, once
     * per installation. The turn is remembered so leaving the app after switching timeline still follows it. */
    private fun agentTurnRecorded() {
        val s = state.value
        val server = endpoint
        val receipt = s.agent.selected
        if (server != null && receipt != null && s.timelineProtected) recentTurn = AgentWait(server.origin, s.timelineId, s.timeline.name, receipt, -1) to elapsedMillis()
        if (!noticePanel.value.prefs.agentReplies || notices.store.agentPrompted) return
        if (!notices.requestable() || promptForNotifications()) notices.store.agentPrompted = true
    }

    /** Match the foreground check and the background job to the options, the permission and the session. */
    private fun reconcileNotifications() {
        val prefs = noticePanel.value.prefs
        val allowed = notices.allowed()
        // Agent replies too: a turn started on another device (or this device's turn once the 30-minute wait is
        // over or was refused) is only seen by the background job while the app is closed.
        if (!prefs.anyOn || !allowed) notices.scheduleChecks(false)
        else if (token != null && state.value.currentDevice != null) notices.scheduleChecks(true)
        if (prefs.anyOn && allowed) startNotificationWatch() else stopNotificationWatch()
        // A tap waiting for the session: try once the caller (often a timeline switch) has finished.
        if (noticeTarget != null) scope.launch { yield(); openNoticeTarget() }
    }

    /** Every 15 s while open and unlocked: the watched timelines other than the open one. */
    private fun startNotificationWatch() {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        if (noticeJob != null || !active || s.locked || s.currentDevice == null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            fun session() = noticeJob === owner && endpoint === server && token == credential
            fun live() = session() && active && !state.value.locked && noticePanel.value.prefs.anyOn && notices.allowed()
            try {
                while (live()) {
                    try {
                        val prefs = noticePanel.value.prefs
                        // A server from before paged history has only Default, the open timeline: no catalog to ask for.
                        val watched = (if (state.value.legacyFeed) listOf(state.value.timeline) else notificationCatalog(service, server, credential))
                            .filter { prefs.watches(it, server.origin) }
                        if (!live()) break
                        notices.store.retain(server.origin, watched.mapTo(mutableSetOf()) { it.id })
                        val open = state.value.timelineId // Its own feed alerts for it.
                        checkTimelines(service, notices.store, server, credential, watched.filter { it.id != open }, pages = 8,
                            delivery = { if (live()) NotificationDelivery(notices.store.prefs, hasOpeningLock(), server.origin) else null }
                        ) { if (session()) notices.post(server.origin, credential, it) }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: FerryApiException) {
                        if (error.status == 401) break // The chat feed ends the session.
                    } catch (_: Exception) {
                        // Offline: the chat shows it, and the next round reads from the same cursors.
                    }
                    delay(NOTIFY_FOREGROUND_MS)
                }
            } finally {
                if (noticeJob === owner) { noticeJob = null; FerryProcess.watching = false }
            }
        }
        noticeJob = job
        FerryProcess.watching = true
        job.start()
    }

    private fun stopNotificationWatch() {
        noticeJob?.cancel(); noticeJob = null
        FerryProcess.watching = false
    }

    /** The open timeline's own feed. A history snapshot is on screen; a forward page alerts only while unseen. */
    private fun noteOpenTimeline(head: Long, rows: List<FerryMessage>, snapshot: Boolean) {
        val origin = endpoint?.origin ?: return
        val credential = token ?: return
        val s = state.value
        val prefs = notices.store.prefs
        if (snapshot) notices.dismiss(s.timelineId)
        if (!prefs.watches(s.timeline, origin)) return
        val previous = notices.store.claim(origin, s.timelineId, head)
        if (previous == null) { notices.store.seed(origin, s.timelineId, head); return }
        if (snapshot || !notices.allowed()) return
        val viewing = windowFocused && active && !s.locked && s.access == null && s.devices == null && !s.viewingFavorites && s.search == null
        val alerts = rows.filter { it.sequence > previous }.mapNotNull { alertFor(it, s.timeline, prefs, viewing, hidePreview = s.lockConfigured, origin = origin) }
        if (alerts.isNotEmpty()) notices.post(origin, credential, summarize(alerts))
    }

    /** onStart: the open app reads the feeds itself, so a background Agent wait ends. */
    fun enteredForeground() {
        FerryProcess.visible = true
        notices.stopAgentWait()
        if (state.value.currentDevice != null) notices.dismiss(state.value.timelineId) // Back on screen.
        noticePanel.update { noticePanelFor(it.prefs) } // The permission may have changed in system settings.
        reconcileNotifications()
    }

    /** onStop: the periodic platform job takes over from the open app. */
    fun enteredBackground() {
        FerryProcess.visible = false
        stopNotificationWatch()
        val server = endpoint ?: return
        val s = state.value
        if (token == null || !noticePanel.value.prefs.agentReplies || !notices.allowed()) return
        val wait = if (s.timelineProtected) s.waitingTurn()?.let { receipt ->
            AgentWait(server.origin, s.timelineId, s.timeline.name, receipt, if (s.timelinePage.before != null) cursor else -1L)
        } else recentTurn?.takeIf { (turn, at) -> turn.origin == server.origin && elapsedMillis() - at < AGENT_WAIT_LIMIT_MS }?.first
        wait ?: return
        if (noticePanel.value.prefs.isMuted(wait.timeline, server.origin)) return
        notices.startAgentWait(wait.copy(after = notices.store.cursor(server.origin, wait.timeline) ?: wait.after))
    }

    /** Focus of the activity (top resumed on Android 10+); a focused, open timeline is being viewed. */
    internal fun setWindowFocused(value: Boolean) { windowFocused = value }

    /** A tapped notification. Switches through [requestTimeline]: busy work must finish, unsent work asks first. */
    fun openFromNotification(origin: String, timeline: String) {
        if (origin != (endpoint?.origin ?: settings.origin)) return // From a server this app has left.
        noticeTarget = timeline
        noticeCatalogRead = false
        noticeOpen?.cancel()
        // Wait for the resumed session, an unlock and the catalog. A newer tap or a disconnect replaces this.
        noticeOpen = scope.launch { state.collect { openNoticeTarget() } }
    }

    private fun openNoticeTarget() {
        val timeline = noticeTarget ?: return
        val s = state.value
        if (!active || s.locked || s.currentDevice == null || s.timelineBusy) return
        val target = s.timelines.find { it.id == timeline } ?: s.timeline.takeIf { it.id == timeline }
        if (target == null) {
            if (!noticeCatalogRead) { noticeCatalogRead = true; loadTimelines() }
            return
        }
        noticeTarget = null
        noticeOpen?.cancel(); noticeOpen = null
        if (s.devices?.busy == false) closeDevices()
        if (s.access != null && !s.lockBusy) closeSettings()
        if (target.id != s.timelineId) requestTimeline(target)
    }

    private fun notificationsDisconnected() {
        recentTurn = null
        notices.stopAgentWait()
        noticeOpen?.cancel(); noticeOpen = null; noticeTarget = null
        stopNotificationWatch()
        notices.scheduleChecks(false)
        notices.store.clearCursors()
        notices.dismiss(null) // They would open a server this app has left.
    }
}

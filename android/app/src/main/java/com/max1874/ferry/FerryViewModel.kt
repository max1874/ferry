package com.max1874.ferry

import android.graphics.Bitmap
import java.io.Closeable
import java.io.File
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

enum class ConnectionPhase { SETUP, CONNECTING, CONNECTED, OFFLINE }

enum class BulkRecallPhase { SELECTING, CONFIRMING, RUNNING, STOPPING }

data class BulkRecall(
    val selectedIds: Set<String> = emptySet(),
    val phase: BulkRecallPhase = BulkRecallPhase.SELECTING,
    val attemptSize: Int = 0,
    val failures: Map<String, String> = emptyMap(),
) {
    val busy: Boolean get() = phase == BulkRecallPhase.RUNNING || phase == BulkRecallPhase.STOPPING
}

/** Clear history review: fresh detail first, then the exact phrase. A failure requires a fresh review. */
data class ClearReview(val detail: TimelineDetail? = null, val clearing: Boolean = false, val error: String? = null) {
    val busy: Boolean get() = clearing
}

enum class GroupMode { Save, Favorite, Unfavorite, Delete }
enum class GroupPhase { Confirming, Running, Done }
data class GroupTarget(val id: String, val name: String, val sequence: Long)

/** One group action, frozen to the exact file IDs shown in the originating view. */
data class GroupAction(
    val mode: GroupMode,
    val surface: PreviewSurface,
    val targets: List<GroupTarget>,
    val phase: GroupPhase,
    val confirmed: Int = 0,
    val skipped: Int = 0,
    val failures: Map<String, String> = emptyMap(),
    val message: String? = null,
    /** A ZIP saved to Downloads while the system shows no notification: the panel offers to open it. */
    val saved: SavedDownload? = null,
) {
    val busy: Boolean get() = phase == GroupPhase.Running
    val scope: String get() = if (targets.size == 1) "1 file" else "${targets.size} files"
}

/** A file published to Downloads, reported in the app when notifications are not shown. */
data class SavedDownload(val name: String, val uri: String)

data class GroupSave(val ids: List<String>, val batch: String, val surface: PreviewSurface) {
    val zipName: String get() = "Ferry-group-${batch.take(8)}.zip"
}

const val MAX_QUEUED_FILES = 16

data class QueuedFile(val id: Long, val file: SelectedContent, val error: String? = null,
                      val assigned: Boolean = false, val batchId: String? = null,
                      /** Frozen with [batchId], so a retried suffix keeps the expiry of the send it belongs to. */
                      val expiresIn: Long? = null)

data class FerryUiState(
    val serverAddress: String = "",
    val deviceName: String,
    val password: String = "",
    val display: DisplayOptions = DisplayOptions(),
    val lockConfigured: Boolean = false, val locked: Boolean = false, val lockBusy: Boolean = false,
    val lockError: String? = null, val access: AccessPanel? = null, val settingsMessage: String? = null,
    val pasteOffer: String? = null,
    val draft: String = "",
    val phase: ConnectionPhase = ConnectionPhase.SETUP,
    val currentDevice: FerryDevice? = null,
    val serverStorage: ServerStorage? = null,
    val messages: List<FerryMessage> = emptyList(),
    val timelinePage: PagePosition = PagePosition(),
    val favoritePage: PagePosition = PagePosition(),
    val favoriteRows: List<FerryMessage> = emptyList(), // independent of the chat window, newest first
    val incompatible: Boolean = false,
    val files: List<QueuedFile> = emptyList(),
    val stoppingUploads: Boolean = false,
    val preparingFile: Boolean = false,
    val voice: VoiceTake? = null,
    val cameraTicket: String? = null,
    val isSending: Boolean = false,
    /** The upload bar while queued files are sent; null for text and between sends. */
    val upload: UploadProgress? = null,
    val recalling: Set<String> = emptySet(),
    val edit: MessageEdit? = null,
    val bulkRecall: BulkRecall? = null,
    val search: ChatSearch? = null,
    /** The play bar's Go to message, for the chat to reveal once it is shown. */
    val reveal: SearchJump? = null,
    val favorites: Favorites = Favorites(),
    val viewingFavorites: Boolean = false,
    val export: ExportPanel? = null,
    /** Saves in flight, saved this session and the banner's last result; the single owner of download feedback. */
    val downloads: Downloads = Downloads(),
    val statusMessage: String? = null,
    val sendError: String? = null,
    val credentialWarning: String? = null,
    // Decoded attachments by message id. A present-but-null value means the
    // fetch or decode failed and the row keeps its file card rather than
    // retrying on every recomposition.
    val images: Map<String, Bitmap?> = emptyMap(),
    // The open timeline. Default unless the user picked another one from the catalog. Its protected
    // marker is kept from the moment it was opened, even if a disabled binding later hides it.
    val timeline: TimelineInfo = TimelineInfo(ServerEndpoint.DEFAULT_TIMELINE, "Default"),
    // Empty until the server lists its timelines (or when it predates named timelines).
    val timelines: List<TimelineInfo> = emptyList(),
    val timelineError: String? = null,
    // A switch waiting for the user to discard the draft, queue or edit. Nothing moves meanwhile.
    val pendingTimeline: TimelineInfo? = null,
    val clear: ClearReview? = null,
    val group: GroupAction? = null,
    val integrations: IntegrationsPanel = IntegrationsPanel(),
    val agent: AgentPanel = AgentPanel(),
    /** The join form is open over a session that Cancel can return to. Nothing is left until Connect succeeds. */
    val changingServer: Boolean = false,
    val timelineEditor: TimelineEditor? = null,
    val devices: DevicesPanel? = null, // the Devices screen while non-null
    /** The composer's expiry choice when it differs from following the local default ([expiryChoice]). */
    val expiryOverride: Long? = null,
    val autoCleanup: AutoCleanupPanel? = null, // the Auto-cleanup dialog while non-null
    val tags: Tags = Tags(),
    val tagsPanel: TagsPanel? = null, // the Tags screen while non-null
    /** Optional server capabilities read with the session. */
    val features: ServerFeatures = ServerFeatures(),
    /** Reply with a quote: the original chosen with Reply, until sent, cancelled or the chat changes. */
    val reply: PendingReply? = null,
    /** Sender runs: each device's newest read photo revision and display name, and decoded photos by "device:revision" (null = failed). */
    val senders: Map<String, SenderSeen> = emptyMap(),
    val senderPhotos: Map<String, Bitmap?> = emptyMap(),
) {
    val timelineId: String get() = timeline.id
    /** The single-file Save in flight (one at a time); a group ZIP is tracked under its own key. */
    val downloadingMessageId: String? get() = downloads.active.keys.firstOrNull { !it.startsWith(GROUP_DOWNLOAD) }
    val currentTimeline: TimelineInfo get() = timeline
    // The managed AI timeline accepts deliberate turns, never ordinary content, and its links stay
    // address-only: the server must not fetch previews there.
    val timelineProtected: Boolean get() = currentTimeline.protected
    /** The binding for the open managed timeline, never another timeline's. */
    val agentStatus: LocalAiStatus? get() = agent.status?.takeIf { timelineProtected && it.timelineId == timelineId }
    val agentReady: Boolean get() = agentStatus?.let { it.enabled && it.canOperate && it.online } == true &&
        bulkRecall == null && edit == null && !capturing && phase == ConnectionPhase.CONNECTED
    /** A reply choice needs a ready connector, nothing pending and an empty composer. */
    val agentChoiceReady: Boolean get() = agentReady && agent.pending == null && agent.media == null && draft.isEmpty() && files.isEmpty()
    val agentFiles: Boolean get() = agentStatus?.mediaVersion == 1
    internal val contentDisplay: DisplayOptions get() =
        if (timelineProtected) display.copy(linkCards = false, automaticYouTubeThumbnails = false) else display
    /** Unsent work that a timeline switch would discard. */
    val hasUnsentWork: Boolean get() = draft.isNotBlank() || files.isNotEmpty() || edit != null || voice != null || cameraTicket != null ||
        agent.media != null || agent.pending?.unknown == true // A switch would drop an unresolved turn.
    /** Work that must finish (or be stopped) before leaving the timeline. */
    val timelineBusy: Boolean get() = isSending || preparingFile || export?.busy == true || bulkRecall?.busy == true ||
        edit?.saving == true || downloadingMessageId != null || group?.busy == true || clear?.busy == true || recalling.isNotEmpty() ||
        agent.pending?.busy == true || timelineEditor?.busy == true
    val editTarget: FerryMessage.Text? get() = edit?.let { editor -> messages.find { it.id == editor.id } as? FerryMessage.Text }
    internal val canReadStorage: Boolean get() = display.showStorageIndicator && phase == ConnectionPhase.CONNECTED &&
        activePreviewSurface == PreviewSurface.Timeline && bulkRecall == null && !capturing
    internal val capturing: Boolean get() = voice != null || cameraTicket != null
    internal val captureEligible: Boolean get() = reply == null && activePreviewSurface == PreviewSurface.Timeline && bulkRecall == null &&
        (!timelineProtected || (agentFiles && agent.pending == null && agent.media?.uploadUnknown != true)) &&
        timelinePage.before != null && !incompatible && !isSending && !preparingFile && files.size < MAX_QUEUED_FILES
    val canAddFiles: Boolean get() = reply == null && !capturing && !isSending && !preparingFile && files.size < MAX_QUEUED_FILES &&
        (!timelineProtected || (agentFiles && agent.pending == null && agent.media?.uploadUnknown != true))
    /** Why the pending reply cannot be sent, if it cannot; the preview says so and Send stays off. */
    val replyProblem: String? get() = reply?.let { pendingReplyProblem(it, messages) }
    val canSend: Boolean
        get() = replyProblem == null && !capturing && !isSending && !preparingFile && timelinePage.before != null && !incompatible && phase != ConnectionPhase.SETUP &&
            if (timelineProtected) agentReady && agent.pending == null && agent.media?.uploadUnknown != true &&
                (if (files.isEmpty() && agent.media == null) draft.any { !it.isWhitespace() } else agentFiles)
            else files.isNotEmpty() || draft.any { !it.isWhitespace() }
}

class FerryViewModel(
    private val service: FerryService,
    private val credentials: CredentialStore,
    private val settings: SettingsStore,
    private val contentStore: ContentStore,
    defaultDeviceName: String,
    private val externalScope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val exportDestination: ExportDestination? = null,
    private val elapsedMillis: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val downloads: DownloadHost? = null,
) : ViewModel() {
    private fun hasOpeningLock() = try { settings.read() != null } catch (_: Exception) { true }
    private val initiallyLocked = hasOpeningLock()
    private val mutableState = MutableStateFlow(
        FerryUiState(
            lockConfigured = initiallyLocked, locked = initiallyLocked, display = settings.display,
            serverAddress = settings.origin.orEmpty(),
            deviceName = settings.deviceName?.takeIf { it.isNotBlank() } ?: defaultDeviceName,
        ),
    )
    val state: StateFlow<FerryUiState> = mutableState.asStateFlow()

    private val scope: CoroutineScope get() = externalScope ?: viewModelScope
    private var endpoint: ServerEndpoint? = null
    // Content requests address the open timeline. Capture this once per request so a
    // timeline switch can never redirect an operation that already started.
    private val content: ServerEndpoint? get() = endpoint?.scoped(mutableState.value.timelineId)
    private var token: String? = null
    private var cursor = 0L
    private var retractionCursor = 0L
    private var editCursor = 0L
    private val metadata = PreviewMemory<LinkPreview> { it.image?.allocationByteCount ?: 0 }
    private val videoImages = PreviewMemory<Bitmap> { it.allocationByteCount }
    private var editJob: Job? = null
    private var searchJob: Job? = null
    private var favoriteLookup: Job? = null
    private var searchRevision = 0L
    private val pageJobs = mutableMapOf<History, Job>()
    // A forward edit to an unloaded ID must beat an older in-flight snapshot without
    // inserting the edited message into chat. Forget these along with session cursors.
    private val latestEdits = mutableMapOf<String, FerryMessage>()
    private val retracted = mutableSetOf<String>()
    private var generation = 0L
    private var draftRevision = 0L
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
    private var sessionJob: Job? = null
    private var restoreJob: Job? = null
    private var pollJob: Job? = null
    private var pollRevision = 0L
    private var storageHeaderVisible = false
    private var storageJob: Job? = null
    private var nextStorageRead = 0L
    private val favoriteJobs = mutableMapOf<String, Job>()
    private var sendJob: Job? = null
    private var exportJob: Job? = null
    private var downloadJob: Job? = null
    /** Tells each Save apart from an older one with the same key (see [Downloads]). */
    private var downloadToken = 0L
    /** The current file send; [cancelUploads] moves it on so the cancelled send cannot touch the state again. */
    private var sendTicket = 0L
    private var playbackJob: Job? = null // owned by the tapped row, not viewModelScope
    private var bulkRecallJob: Job? = null
    private var timelineJob: Job? = null
    private var clearJob: Job? = null
    private var groupJob: Job? = null
    private var aiJob: Job? = null
    private var agentJob: Job? = null
    private var agentStatusJob: Job? = null
    private var receiptJob: Job? = null
    private var editorJob: Job? = null
    private var nextAgentRead = 0L
    private var tokenJob: Job? = null
    private var lockJob: Job? = null
    private var accessJob: Job? = null
    private var photoJob: Job? = null
    private var shareJob: Job? = null
    private var progressJob: Job? = null
    /** Drops a kept Activity whose reply never arrived ([AgentProgress.PENDING_MS]). */
    private var activityExpiry: Job? = null
    /** Ends the forward feed's 2 s wait early: a completed Agent turn's reply is read now, through the same gates. */
    private val pollWake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var progressTimeline: String? = null
    /** A 403 or 404 stops watching progress until this timeline is left. */
    private var progressHalted: String? = null
    private val senderPhotoJobs = mutableMapOf<String, Job>()
    private val auxiliary = mutableSetOf<Job>() // individual recalls
    private var pick: PickRequest? = null
    private var pickUris: List<String?>? = null
    private var active = true
    private var started = false

    fun start() {
        if (started || !active || state.value.locked) return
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
        resetSession(parsed, storedToken)
        mutableState.update { it.copy(phase = ConnectionPhase.CONNECTING, statusMessage = null) }
        startRestoring()
    }

    fun updateServerAddress(value: String) {
        if (value == mutableState.value.serverAddress) return
        val connecting = mutableState.value.phase == ConnectionPhase.CONNECTING
        if (connecting) invalidateSession()
        // Editing the form over a live session must not end it; Cancel still returns there.
        mutableState.update { it.copy(serverAddress = value, statusMessage = null,
            phase = if (it.changingServer && !connecting && it.currentDevice != null) it.phase else ConnectionPhase.SETUP) }
    }

    fun updateDeviceName(value: String) = mutableState.update { it.copy(deviceName = value, statusMessage = null) }
    fun updatePassword(value: String) = mutableState.update { it.copy(password = value, statusMessage = null) }
    fun updateDraft(value: String) {
        draftRevision++
        mutableState.update { it.copy(draft = value, sendError = null) }
    }

    fun connect() {
        if (!active || state.value.locked) return
        val snapshot = mutableState.value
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
        // The saved server stays saved until the new join succeeds, so a failed attempt can be cancelled.
        val previous = settings.origin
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
                settings.deviceName = name
                val warning = runCatching { credentials.save(parsed.origin, claim.token) }.exceptionOrNull()?.let(::readable)
                // Leaving a server forgets its credential, as Change server always did.
                val left = previous?.takeIf { it != parsed.origin }?.let { old ->
                    runCatching { credentials.remove(old) }.exceptionOrNull()?.let { "The previous server’s saved credential could not be removed: ${readable(it)}" }
                }
                mutableState.update {
                    it.copy(
                        password = "",
                        changingServer = false,
                        credentialWarning = listOfNotNull(warning, left).joinToString(" ").ifEmpty { null },
                        phase = ConnectionPhase.CONNECTED,
                        currentDevice = claim.device,
                    )
                }
                startPolling()
                loadTimelines()
                loadTagCatalog()
                readFeatures(current)
            } catch (error: Exception) {
                handle(error, current, authenticated = false)
            }
        }
    }

    // A picker can return after rotation, process death or a server change. Only this session
    // may consume its result; canceling the picker leaves all previously queued files intact.
    fun beginFilePick(): String = java.util.UUID.randomUUID().toString().also { pickerTicket = it }

    fun finishFilePick(ticket: String?, uris: List<String?>) {
        if (ticket == null || ticket != pickerTicket) return
        pickerTicket = null
        if (uris.isNotEmpty() && canPrepare(uris.size)) prepare(uris) { contentStore.describe(it) }
    }

    fun pasteContent(uri: String, declaredType: String? = null) {
        // Keep at most one in-memory clipboard snapshot. Picker/drop additions stream from URI or disk.
        if (mutableState.value.files.isNotEmpty() || !canPrepare(1)) return
        prepare(listOf(uri)) {
            val file = contentStore.snapshot(it)
            if (declaredType != null && !file.mediaType.startsWith("image/")) file.copy(mediaType = declaredType) else file
        }
    }

    /** Called only by a user Paste command, not by observing the length of edits. */
    fun longPaste(text: String): Boolean {
        if (state.value.locked || !active) return true
        if (!state.value.display.offerTextFile || !exceedsMessageLimit(text)) return false
        if (!canPrepare(1)) return true
        if (state.value.display.paste == PasteChoice.Queue) queueText(text)
        else mutableState.update { it.copy(pasteOffer = text) }
        return true
    }

    fun finishPaste(queue: Boolean) {
        val text = state.value.pasteOffer ?: return
        mutableState.update { it.copy(pasteOffer = null) }
        if (queue && canPrepare(1)) queueText(text)
    }

    private fun queueText(text: String) {
        val bytes = try { text.toByteArray() } catch (_: OutOfMemoryError) {
            rejectDrop("Not enough memory for this paste. Attach a file instead."); return
        }
        if (bytes.size > FerryJson.MAX_FILE_BYTES) {
            rejectDrop("Text exceeds the ${FerryFileLimit.MAX_MIB} MiB file limit. Nothing queued."); return
        }
        val file = SelectedContent("", "Pasted text.txt", "text/plain", bytes.size.toLong(), bytes)
        mutableState.update { it.copy(files = it.files + QueuedFile(++nextFileId, file), sendError = null) }
    }

    internal val awaitingCameraTicket get() = camera?.ticket

    internal fun startCamera(open: () -> CameraShot): CameraShot? {
        val s = state.value
        if (!active || !s.captureEligible || s.capturing || pick != null) return null
        return try {
            val shot = open()
            playbackJob?.cancel()
            camera = shot
            mutableState.update { it.copy(cameraTicket = shot.ticket, sendError = null) }
            shot
        } catch (_: Exception) {
            rejectDrop("Could not create private camera output. Check available space and try again.")
            null
        }
    }

    internal fun cameraLaunched(ticket: String) {
        // A camera can open in another window without pausing Ferry. Seal this external
        // opening too; don't depend on an onStop or destroy the pending output to lock it.
        if (camera?.ticket == ticket && state.value.lockConfigured && !state.value.locked) sealOpening(keepOpening = false)
    }

    internal fun cameraResult(ticket: String, ok: Boolean, error: String? = null) {
        val shot = camera?.takeIf { it.ticket == ticket } ?: return
        if (!ok) { discardCamera(error); return }
        val input = try { shot.detach() } catch (_: Exception) {
            discardCamera("Could not read the private camera output. Nothing was queued."); return
        }
        camera = null
        cameraJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var staged: SelectedContent? = null
            try {
                input.use { withContext(ioDispatcher) { staged = shot.snapshot(input) } }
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
        mutableState.update { it.copy(files = it.files + entry, cameraTicket = null) }
    }

    internal fun discardCamera(error: String? = null) {
        if (state.value.cameraTicket == null) return
        cameraJob?.cancel(); cameraJob = null
        cameraReady?.droppedFile?.close(); cameraReady = null
        val notice = try { camera?.close(); error } catch (_: Exception) { "Could not clean up camera output." }
        camera = null
        mutableState.update { it.copy(cameraTicket = null, sendError = notice ?: it.sendError) }
    }

    internal fun requestVoice() {
        val s = state.value
        if (!active || !s.captureEligible || s.capturing || pick != null) return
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
        try {
            val file = checkNotNull(capture).finish()
            val entry = QueuedFile(++nextFileId, file)
            mutableState.update { it.copy(files = it.files + entry) }
            discardVoice(ticket)
        } catch (_: Exception) {
            discardVoice(ticket, "No usable audio was captured. Try recording again.")
        }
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

    fun rejectDrop(reason: String): Boolean {
        mutableState.update { it.copy(sendError = reason) }
        return false
    }

    private fun canPrepare(count: Int): Boolean {
        val state = mutableState.value
        if (!active || state.locked || state.access != null || state.currentDevice == null || state.viewingFavorites || state.bulkRecall != null || state.edit != null) return false
        if (state.timelineProtected && !state.agentFiles) return rejectDrop("This connector does not support file turns. Files are not sent to the connector or uploaded to Ferry.")
        if (state.timelineProtected && (state.agent.pending != null || state.agent.media?.uploadUnknown == true)) return rejectDrop("Wait for the current turn to settle. No files added.")
        if (state.capturing || state.isSending || state.preparingFile) return rejectDrop("Wait for the current operation to finish. No files added.")
        if (count > MAX_QUEUED_FILES - state.files.size) return rejectDrop("Queue up to $MAX_QUEUED_FILES files. No files added.")
        return count > 0
    }

    fun dropContent(uris: List<String?>, cacheDir: File, acquireGrant: () -> Closeable?): Boolean {
        if (!active || !canPrepare(uris.size)) return false
        if (uris.all { it == null }) return rejectDrop("Drop files, not text, links or folders.")
        val grant = try { acquireGrant() } catch (_: SecurityException) { null }
            ?: return rejectDrop("Ferry did not receive permission to read the dropped files.")
        prepare(uris, grant) { contentStore.stageDrop(it, cacheDir) }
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
                        checkUploadSize(file.size)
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

    fun cancelPendingDrop() {
        if (dragGrant == null) return
        cancelPreparation()
        rejectDrop("Drop interrupted. Already queued files were kept; drop any remaining files again.")
    }

    fun removeFile(id: Long) {
        val state = mutableState.value
        if (state.cameraTicket != null || state.isSending || state.preparingFile) return
        val entry = state.files.find { it.id == id } ?: return
        mutableState.update { it.copy(files = it.files.filterNot { file -> file.id == id }, sendError = null) }
        entry.file.droppedFile?.close()
    }

    fun clearFiles() {
        if (state.value.cameraTicket != null || state.value.isSending) return
        discardSelection()
        mutableState.update { it.copy(sendError = null) }
    }

    private fun discardSelection() {
        cancelPreparation()
        mutableState.value.files.forEach { it.file.droppedFile?.close() }
        mutableState.update { it.copy(files = emptyList()) }
    }

    /** Leaving the app: finish the file in flight, keep the rest queued. */
    fun stopUploads() {
        mutableState.update { if (it.isSending && it.files.isNotEmpty()) it.copy(stoppingUploads = true) else it }
    }

    /** The upload bar's Cancel: stops the file in flight now. Confirmed files stay sent; the rest, the
     * interrupted one included, stay queued for another Send. */
    fun cancelUploads() {
        val s = state.value
        val upload = s.upload ?: return
        if (!s.isSending || s.timelineProtected) return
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

    override fun onCleared() {
        invalidateSession()
        super.onCleared()
    }

    fun send() {
        val parsed = content ?: return
        val credential = token ?: return
        val snapshot = mutableState.value
        if (!active || snapshot.locked || !snapshot.canSend) return
        if (snapshot.timelineProtected) { sendAgent(); return }
        // A reply carries no files; a reply without a valid target is never sent as a plain message.
        val reply = snapshot.reply
        if (reply != null && (snapshot.files.isNotEmpty() || snapshot.replyProblem != null)) return
        if (snapshot.files.isEmpty() && exceedsMessageLimit(snapshot.draft)) {
            rejectDrop("Text exceeds 64 KiB. Shorten it or attach a .txt file. Your draft was kept."); return
        }
        // Assign only new entries: retrying a suffix after adding files cannot merge two sends.
        val newBatch = if (snapshot.files.count { !it.assigned } >= 2) java.util.UUID.randomUUID().toString().replace("-", "") else null
        val expiry = snapshot.expiryChoice.takeIf { it > 0 }
        val queue = snapshot.files.map { if (it.assigned) it else it.copy(assigned = true, batchId = newBatch, expiresIn = expiry) }
        val current = generation
        val sentDraftRevision = draftRevision
        val ticket = ++sendTicket
        val first = queue.firstOrNull()
        val upload = first?.let { UploadProgress(ticket, 1, queue.size, it.file.name, 0, 0, it.file.size,
            if (queue.any { entry -> entry.file.size == null }) null else queue.sumOf { entry -> entry.file.size!! }) }
        mutableState.update { it.copy(files = queue, isSending = true, stoppingUploads = false, sendError = null, upload = upload) }
        sendJob?.cancel()
        sendJob = scope.launch {
            try {
                if (snapshot.files.isEmpty()) {
                    val message = if (reply == null) service.sendText(parsed, credential, snapshot.draft, expiry)
                        else if (reply.group > 0) service.sendText(parsed, credential, snapshot.draft, expiry, reply.id, true)
                        else service.sendText(parsed, credential, snapshot.draft, expiry, reply.id)
                    if (current != generation) return@launch
                    mergeMessage(message)
                    if (reply != null) mutableState.update { if (it.reply == reply) it.copy(reply = null) else it }
                    if (sentDraftRevision == draftRevision) updateDraft("")
                    if (expiry != null && message.expiresAt == null) { expiryIgnored(); return@launch }
                } else {
                    for ((index, entry) in queue.withIndex()) {
                        if (current != generation) return@launch
                        if (mutableState.value.stoppingUploads) {
                            mutableState.update { it.copy(sendError = "Stopped. ${it.files.size} file(s) still queued.") }
                            break
                        }
                        if (index > 0) mutableState.update { s ->
                            s.copy(upload = s.upload?.takeIf { it.ticket == ticket }?.next(entry.file.name, entry.file.size) ?: s.upload) }
                        // From the transfer thread: redraw only when the visible value changes or the body is complete.
                        var shown = -1L
                        val progress: (Long) -> Unit = { written ->
                            val bar = mutableState.value.upload
                            val step = bar?.copy(written = written)?.let { it.percent?.toLong() ?: (written shr 20) } ?: -1L
                            if (step != shown || written == entry.file.size) {
                                shown = step
                                mutableState.update { s -> s.copy(upload = s.upload?.takeIf { it.ticket == ticket }?.copy(written = written) ?: s.upload) }
                            }
                        }
                        val message = service.sendFile(parsed, credential, entry.file, entry.batchId, entry.expiresIn, progress)
                        if (current != generation) return@launch
                        mergeMessage(message)
                        mutableState.update { it.copy(files = it.files.filterNot { file -> file.id == entry.id }) }
                        entry.file.droppedFile?.close()
                        if (entry.expiresIn != null && message.expiresAt == null) { expiryIgnored(); return@launch }
                    }
                }
                // Only a confirmed send of the text, or of the whole queue, returns the choice to the default.
                if (mutableState.value.files.isEmpty()) resetExpiryChoice()
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                if (current == generation) {
                    if (isUnauthorized(error)) handle(error, current, authenticated = true)
                    else mutableState.update { state ->
                        val head = state.files.firstOrNull()
                        if (head == null) state.copy(sendError = readable(error))
                        else state.copy(files = listOf(head.copy(error = readable(error))) + state.files.drop(1),
                            sendError = "${snapshot.files.size - state.files.size} of ${snapshot.files.size} sent. " +
                                "${head.file.name} was not confirmed. Check the timeline before retrying.")
                    }
                }
            } finally {
                // A cancelled send's late teardown must not end the send that replaced it.
                if (current == generation && ticket == sendTicket) mutableState.update { it.copy(isSending = false, stoppingUploads = false, upload = null) }
            }
        }
    }

    // ---- Reply with a quote ----------------------------------------------------------------------

    /** Reply is offered on a server-confirmed chat row, on a server with replies, with no files queued (a reply carries none). */
    fun canReply(message: FerryMessage): Boolean {
        val s = state.value
        if (!s.features.replies || s.locked || s.currentDevice == null || s.bulkRecall != null || s.edit != null || s.files.isNotEmpty() ||
            s.capturing || s.activePreviewSurface != PreviewSurface.Timeline || message.id in s.recalling || message.id in retracted) return false
        if (s.messages.none { it == message }) return false
        return if (s.timelineProtected) s.agentReady && s.agent.pending == null && s.agent.media == null else true
    }

    fun beginReply(message: FerryMessage) {
        if (!canReply(message)) return
        mutableState.update { it.copy(reply = PendingReply(message.id, message, agent = it.timelineProtected, timeline = it.timelineId)) }
    }

    /** A group's Reply: its first file stands for the whole send, on a server that accepts reply_to_group. */
    fun canReplyGroup(members: List<FerryMessage.File>): Boolean {
        val target = groupReplyTarget(members) ?: return false
        return state.value.features.replyGroups && canReply(target)
    }

    fun beginGroupReply(members: List<FerryMessage.File>) {
        if (!canReplyGroup(members)) return
        val target = groupReplyTarget(members) ?: return
        mutableState.update { it.copy(reply = PendingReply(target.id, target, agent = it.timelineProtected, timeline = it.timelineId, group = members.size)) }
    }

    fun cancelReply() = mutableState.update { if (it.reply == null || it.agent.pending?.busy == true) it else it.copy(reply = null) }

    /** A quote's tap: jump to the original, even when older than the loaded chat (the play bar's Go to message). */
    suspend fun openQuoted(ref: ReplyRef): Boolean {
        if (!ref.live) return false
        return revealOriginal(ref.id, checkNotNull(ref.sequence), group = ref.group)
    }

    fun beginEdit(id: String) = mutableState.update { state ->
        val message = state.messages.find { it.id == id } as? FerryMessage.Text
        if (message == null || state.currentDevice == null || state.capturing || state.bulkRecall != null || state.edit != null || id in state.recalling) state
        else state.copy(edit = MessageEdit(id, message.editSequence, message.text))
    }

    fun updateEditDraft(text: String) = mutableState.update { state ->
        val edit = state.edit
        if (edit == null || edit.saving) state else state.copy(edit = edit.copy(draft = text, error = null))
    }

    fun cancelEdit() = mutableState.update { if (it.edit?.saving == true) it else it.copy(edit = null) }

    // Bind to the exact version shown in the dialog, not a newer poll arriving between render and tap.
    fun reviewLatestEdit(shownSequence: Long) = mutableState.update { state ->
        val edit = state.edit
        if (edit == null || edit.saving || shownSequence <= edit.base || state.editTarget?.editSequence != shownSequence) state
        else state.copy(edit = edit.copy(base = shownSequence, conflict = false, error = null))
    }

    fun saveEdit() {
        val state = mutableState.value
        val edit = state.edit ?: return
        val latest = state.editTarget ?: return
        if (state.locked || !active || !edit.canSave(latest)) return
        val parsed = content ?: return
        val credential = token ?: return
        val current = generation
        val saving = edit.copy(saving = true, error = null)
        mutableState.update { it.copy(edit = saving) }
        editJob = scope.launch {
            try {
                val updated = service.editText(parsed, credential, edit.id, edit.draft, edit.base)
                if (current != generation || mutableState.value.edit !== saving) return@launch
                if (updated.id != edit.id || updated.editSequence <= edit.base || updated.text != edit.draft) {
                    throw FerryProtocolException("The server did not confirm the edit. Compare the timeline before retrying.")
                }
                mergeMessage(updated)
                mutableState.update {
                    if ((it.editTarget?.editSequence ?: 0L) > updated.editSequence) it.copy(edit = edit.copy(conflict = true,
                        error = "Your edit was saved, then changed again.")) else it.copy(edit = null)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (current != generation || mutableState.value.edit !== saving) return@launch
                if (isUnauthorized(error)) handle(error, current, authenticated = true)
                else {
                    val conflict = error is FerryApiException && error.status == 409 && error.code == "edit_conflict"
                    val detail = if (conflict) "Another edit was saved. Your draft has been kept." else readable(error)
                    mutableState.update { it.copy(edit = edit.copy(conflict = conflict, error = detail)) }
                }
            }
        }
    }

    fun recall(message: FerryMessage) {
        val parsed = content ?: return
        val credential = token ?: return
        if (!active || state.value.locked || mutableState.value.edit != null || mutableState.value.bulkRecall != null || message.id in mutableState.value.recalling) return
        val current = generation
        mutableState.update { it.copy(recalling = it.recalling + message.id, sendError = null) }
        auxiliaryLaunch {
            try {
                service.retract(parsed, credential, message.id)
                if (current == generation) removeMessage(message.id)
            } catch (_: CancellationException) {
                return@auxiliaryLaunch
            } catch (error: Exception) {
                if (current == generation) {
                    if (isUnauthorized(error)) handle(error, current, authenticated = true)
                    else mutableState.update { it.copy(sendError = "Could not recall message: ${readable(error)}") }
                }
            } finally {
                if (current == generation) mutableState.update { it.copy(recalling = it.recalling - message.id) }
            }
        }
    }

    fun startRecallSelection() = mutableState.update {
        if (it.capturing || it.messages.isEmpty() || it.recalling.isNotEmpty() || it.edit != null || it.bulkRecall != null || it.isSending || it.preparingFile) it
        else it.copy(bulkRecall = BulkRecall())
    }

    fun toggleRecallSelection(id: String) = mutableState.update { state ->
        val batch = state.bulkRecall
        if (batch?.phase != BulkRecallPhase.SELECTING || state.messages.none { it.id == id }) state
        else {
            val ids = if (id in batch.selectedIds) batch.selectedIds - id else batch.selectedIds + id
            state.copy(bulkRecall = batch.copy(selectedIds = ids, attemptSize = 0, failures = batch.failures - id))
        }
    }

    fun requestBulkRecall() = mutableState.update { state ->
        val batch = state.bulkRecall
        if (batch?.phase != BulkRecallPhase.SELECTING || batch.selectedIds.isEmpty()) state
        else state.copy(bulkRecall = batch.copy(phase = BulkRecallPhase.CONFIRMING))
    }

    fun cancelBulkRecall() = mutableState.update { state ->
        val batch = state.bulkRecall ?: return@update state
        state.copy(bulkRecall = when (batch.phase) {
            BulkRecallPhase.SELECTING -> null
            BulkRecallPhase.CONFIRMING -> batch.copy(phase = BulkRecallPhase.SELECTING)
            // A DELETE already sent may have committed. Let it resolve; never start the next one.
            BulkRecallPhase.RUNNING, BulkRecallPhase.STOPPING -> batch.copy(phase = BulkRecallPhase.STOPPING)
        })
    }

    fun confirmBulkRecall() {
        val batch = mutableState.value.bulkRecall ?: return
        if (!active || state.value.locked || batch.phase != BulkRecallPhase.CONFIRMING || batch.selectedIds.isEmpty()) return
        val parsed = content ?: return
        val credential = token ?: return
        val current = generation
        val ids = batch.selectedIds
        mutableState.update { it.copy(bulkRecall = BulkRecall(ids, phase = BulkRecallPhase.RUNNING, attemptSize = ids.size)) }
        bulkRecallJob = scope.launch {
            try {
                for (id in ids) {
                    val remaining = mutableState.value.bulkRecall
                    if (current != generation || remaining?.phase != BulkRecallPhase.RUNNING) break
                    if (id !in remaining.selectedIds) continue // Already recalled by another device.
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
                            if (live == null || id !in live.selectedIds) state
                            else state.copy(bulkRecall = live.copy(failures = live.failures + (id to readable(error))))
                        }
                    }
                }
            } finally {
                if (current == generation) mutableState.update { state ->
                    val live = state.bulkRecall?.takeIf { it.selectedIds.isNotEmpty() }
                    state.copy(bulkRecall = live?.copy(phase = BulkRecallPhase.SELECTING))
                }
            }
        }
    }

    private fun removeMessage(id: String) {
        retracted.add(id)
        latestEdits.remove(id)
        metadata.forget(id); videoImages.forget(id)
        favoriteJobs.remove(id)?.cancel()
        if (mutableState.value.edit?.id == id) { editJob?.cancel(); editJob = null }
        mutableState.update { state ->
            val messages = state.messages.filterNot { it.id == id }
            val batch = state.bulkRecall?.let {
                val ids = it.selectedIds - id
                if (!it.busy && (messages.isEmpty() || (id in it.selectedIds && ids.isEmpty()))) null
                else it.copy(selectedIds = ids, failures = it.failures - id)
            }
            val search = state.search?.invalidate(id)?.let {
                if (it.jump?.id == id) it.copy(jump = null, error = "That message is no longer available.") else it
            }
            state.copy(messages = messages, images = state.images - id, favoriteRows = state.favoriteRows.filterNot { it.id == id }, favorites = state.favorites.remove(id), search = search, bulkRecall = batch, edit = state.edit?.takeUnless { it.id == id })
        }
        updateTags { it.remove(id) } // A recall wins over any tag change.
    }

    private fun FerryUiState.owns(surface: PreviewSurface, message: FerryMessage): Boolean = activePreviewSurface == surface && when (surface) {
        PreviewSurface.Timeline -> message in messages
        PreviewSurface.Favorites -> message in favoriteRows
        PreviewSurface.Search -> message in search?.hits.orEmpty() // Search already invalidates recalled and superseded versions.
    }

    /** Only a tap on a row of the shown [surface] enters this scope. The play bar then carries it across screens
     * and scrolling: only the foreground, session, timeline, lock or the message's recall dispose both the ticket
     * POST and native player. Neither the URL nor the player belongs in saved UI state. */
    internal suspend fun playAttachment(message: FerryMessage.File, surface: PreviewSurface, visible: () -> Boolean,
                                        play: suspend (String) -> Unit): Unit = coroutineScope {
        val current = generation
        fun allowed(s: FerryUiState) = active && generation == current && !s.locked && message.id !in retracted && message.id !in s.recalling
        val tapped = state.value.let { it.bulkRecall == null && it.owns(surface, message) }
        if (!visible() || !tapped || !allowed(state.value) || message.file.playbackKind == null) return@coroutineScope
        val server = content ?: return@coroutineScope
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

    private suspend fun <T> loadLinkPart(memory: PreviewMemory<T>, message: FerryMessage.Text, url: String,
        surface: PreviewSurface, visible: () -> Boolean, fetch: suspend (MessageLink, () -> Boolean) -> T): T? {
        val current = generation
        val link = messageLinks(message.text).firstOrNull { it.url == url } ?: throw CancellationException("Link changed")
        fun live() = active && current == generation && visible() && state.value.let {
            link.enabled(it.contentDisplay) && message.id !in it.recalling && it.owns(surface, message)
        }
        return memory.load(message, url, ::live) { fetch(link, ::live) }
    }

    internal suspend fun loadLinkPreview(message: FerryMessage.Text, url: String, surface: PreviewSurface = PreviewSurface.Timeline,
        visible: () -> Boolean = { true }): LinkPreview? {
        val current = generation
        return loadLinkPart(metadata, message, url, surface, visible) { _, live ->
            try { service.linkPreview(checkNotNull(content), checkNotNull(token), message.id, url) }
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

    // Fetches one image attachment. A message that already resolved -- decoded
    // or failed -- is never fetched again, and a response that outlives its
    // session is dropped instead of entering the timeline that replaced it.
    internal suspend fun loadImage(message: FerryMessage.File, surface: PreviewSurface = PreviewSurface.Timeline) {
        val current = generation
        fun live() = active && current == generation && state.value.owns(surface, message)
        if (!live() || !message.file.canPreviewInline) return
        val parsed = content ?: return
        val credential = token ?: return
        if (mutableState.value.images.containsKey(message.id)) return
        // The visible row owns this coroutine. Leaving it cancels the body read, not just its spinner.
        val decoded = try {
            val bytes = service.attachment(parsed, credential, message.file)
            withContext(ioDispatcher) { decodeInlinePreview(bytes) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        if (live()) mutableState.update { it.copy(images = it.images + (message.id to decoded)) }
    }

    /** Save goes into public Downloads with the system's download notifications instead of a location picker. */
    internal val systemDownloads: Boolean get() = downloads?.available == true

    fun saveToDownloads(message: FerryMessage.File) {
        val host = downloads?.takeIf { it.available } ?: return
        if (!active || state.value.locked || content == null || token == null) {
            mutableState.update { it.copy(sendError = "Reconnect to Ferry, then try saving the file again.") }
            return
        }
        if (downloadJob?.isActive == true) {
            mutableState.update { it.copy(sendError = "Wait for the current download to finish.") }
            return
        }
        val uri = try { host.create(message.file.name) } catch (error: Exception) {
            mutableState.update { it.copy(sendError = "Could not save ${message.file.name} to Downloads: ${readable(error)}") }
            return
        }
        promptForDownloadNotices(host)
        download(message.file, message.id, uri, host)
    }

    /** Save is the explicit action the system's download notifications need: without the permission (Android 13+)
     * nothing is posted, so ask over the focused app. The system itself stops showing the prompt after refusals. */
    private fun promptForDownloadNotices(host: DownloadHost) {
        val prompt = notificationPrompt ?: return
        if (active && windowFocused && host.requestable()) prompt()
    }

    /** The in-app "Open" for a saved file: the same intent as the "Download complete" notification. */
    fun openDownload(saved: SavedDownload) {
        val host = downloads ?: return
        mutableState.update { s -> (s.downloads.outcome as? DownloadOutcome.Done)?.takeIf { it.saved == saved }
            ?.let { s.copy(downloads = s.downloads.dismiss(it.token)) } ?: s }
        try { host.open(saved.name, saved.uri) } catch (error: Exception) {
            mutableState.update { it.copy(sendError = "Could not open ${saved.name}: ${readable(error)}") }
        }
    }

    /** A row's "Saved" mark: opens what this session saved for [key] (a message ID, or [GROUP_DOWNLOAD] + batch). */
    fun openSaved(key: String) { state.value.downloads.saved[key]?.let(::openDownload) }

    /** Hides the banner's result; [token] keeps a late timer from hiding a newer result. */
    fun dismissDownload(token: Long) = mutableState.update { it.copy(downloads = it.downloads.dismiss(token)) }

    /** Stops the single-file Save in flight. A partial file is removed by the transfer; the row is not marked. */
    fun cancelDownload(messageId: String) {
        val transfer = state.value.downloads.active[messageId] ?: return
        downloadJob?.cancel(); downloadJob = null
        mutableState.update { it.copy(downloads = it.downloads.drop(messageId, transfer.token)) }
    }

    fun download(file: FerryFile, messageId: String, destinationUri: String, system: DownloadHost? = null) {
        val parsed = content
        val credential = token
        if (!active || state.value.locked || parsed == null || credential == null) {
            val removed = contentStore.delete(destinationUri)
            mutableState.update {
                it.copy(
                    sendError = if (removed) "Reconnect to Ferry, then try saving the file again."
                    else "Reconnect to Ferry and remove the empty destination file before trying again.",
                )
            }
            return
        }
        if (downloadJob?.isActive == true) {
            val removed = contentStore.delete(destinationUri)
            mutableState.update {
                it.copy(
                    sendError = if (removed) "Wait for the current download to finish."
                    else "Wait for the current download and remove the empty destination file.",
                )
            }
            return
        }
        val current = generation
        val ticket = ++downloadToken
        mutableState.update { it.copy(sendError = null, downloads = it.downloads.start(messageId, file.name, file.size, ticket)) }
        val key = "download:$messageId"
        var shown = -1L
        // From the transfer thread; the token gate drops a callback from a run that was cancelled or replaced.
        val progress: (Long) -> Unit = { written ->
            val step = downloadStep(written, file.size)
            if (step != shown) {
                shown = step
                system?.progress(key, file.name, written, file.size)
                mutableState.update { it.copy(downloads = it.downloads.progress(messageId, ticket, written)) }
            }
        }
        downloadJob = scope.launch {
            try {
                if (system != null) { shown = downloadStep(0, file.size); system.progress(key, file.name, 0, file.size) }
                service.download(parsed, credential, file, destinationUri, progress)
                // A failed or canceled transfer already removed the pending entry; a finished one becomes visible.
                // No suspension point between the end of the transfer and this: a cancellation cannot strand it.
                if (system != null) try { system.publish(destinationUri) } catch (error: Exception) { contentStore.delete(destinationUri); throw error }
                if (system?.notifies() == true) system.finished(key, file.name, destinationUri) else system?.dismiss(key)
                // The banner reports it in the app either way; the row keeps its "Saved" mark for the session.
                if (current == generation) mutableState.update {
                    it.copy(downloads = it.downloads.finish(messageId, ticket, SavedDownload(file.name, destinationUri), file.size))
                }
            } catch (_: CancellationException) {
                system?.dismiss(key)
                return@launch
            } catch (error: Exception) {
                system?.failed(key, file.name, readable(error))
                if (current == generation) {
                    if (isUnauthorized(error)) handle(error, current, authenticated = true)
                    else mutableState.update { it.copy(downloads = it.downloads.fail(messageId, ticket, readable(error))) }
                }
            } finally {
                if (current == generation) mutableState.update { it.copy(downloads = it.downloads.drop(messageId, ticket)) }
            }
        }
    }

    fun openFavorites() {
        val s = state.value
        if (!active || s.currentDevice == null || s.timelinePage.before == null || s.incompatible || s.viewingFavorites ||
            s.search != null || s.edit != null || s.bulkRecall != null || s.export != null) return
        discardCamera(); discardVoice()
        mutableState.update { it.copy(viewingFavorites = true) }
        loadPage(History.FAVORITES)
    }

    fun closeFavorites() {
        favoriteLookup?.cancel(); favoriteLookup = null
        cancelPage(History.FAVORITES)
        mutableState.update { s ->
            val chatIds = s.messages.mapTo(mutableSetOf()) { it.id }
            s.copy(viewingFavorites = false, favoriteRows = emptyList(), favoritePage = PagePosition(),
                images = s.images.filterKeys { it in chatIds })
        }
    }

    suspend fun revealFavorite(member: FerryMessage): Boolean = coroutineScope {
        val server = content ?: return@coroutineScope false
        val credential = token ?: return@coroutineScope false
        if (!active || state.value.locked || !state.value.viewingFavorites || member !in state.value.favoriteRows ||
            member.id in retracted || favoriteLookup != null) return@coroutineScope false
        val current = generation
        val owner = currentCoroutineContext()[Job]
        favoriteLookup = owner
        try {
            val target = service.liveMessage(server, credential, member.id, member.sequence, retractionCursor)
            currentCoroutineContext().ensureActive()
            if (current != generation || favoriteLookup !== owner || !state.value.viewingFavorites) return@coroutineScope false
            if (!state.value.favorites.starred(member.id)) throw FerryProtocolException("That favorite is no longer available.")
            mergeOriginal(member, target)
            true
        } catch (error: FerryApiException) {
            currentCoroutineContext().ensureActive()
            if (current == generation && favoriteLookup === owner && isUnauthorized(error)) handle(error, current, authenticated = true)
            throw error
        } finally { if (favoriteLookup === owner) favoriteLookup = null }
    }

    private fun mergeOriginal(member: FerryMessage, target: FerryMessage?) = mergeOriginal(member.id, member.sequence, target)

    private fun mergeOriginal(id: String, sequence: Long, target: FerryMessage?) {
        if (target == null || target.id != id || target.sequence != sequence || id in retracted) {
            removeMessage(id)
            throw FerryProtocolException("That message is no longer available.")
        }
        mergeMessage(target)
    }

    private fun cancelPage(kind: History) {
        pageJobs.remove(kind)?.cancel()
    }

    private fun FerryUiState.position(kind: History) = if (kind == History.TIMELINE) timelinePage else favoritePage
    private fun FerryUiState.position(kind: History, page: PagePosition) =
        if (kind == History.TIMELINE) copy(timelinePage = page) else copy(favoritePage = page)

    fun loadEarlier() = loadPage(History.TIMELINE)
    fun loadMoreFavorites() = loadPage(History.FAVORITES)

    private fun loadPage(kind: History, refresh: Boolean = false) {
        val parsed = content ?: return
        val credential = token ?: return
        val s = state.value
        if (!active || s.locked || s.incompatible || s.timelinePage.before == null ||
            (kind == History.FAVORITES && !s.viewingFavorites)) return
        val position = s.position(kind)
        if (!refresh && (position.loading || position.before == 0L)) return
        cancelPage(kind)
        val before = if (refresh) 0L else position.before ?: 0L
        val current = generation
        mutableState.update { it.position(kind, position.copy(loading = true, error = null, before = if (refresh) null else position.before)) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            fun live() = current == generation && pageJobs[kind] === owner
            try {
                val page = service.history(parsed, credential, kind, before)
                if (!live()) return@launch
                // Only the initial TIMELINE request seeds the forward cursors, never a browse page.
                val rows = applyRows(page.rows.messages, addToChat = kind == History.TIMELINE, tagVersion = page.nextTagCursor ?: 0L)
                applyStars(page.rows.favoriteChanges)
                noteTagRevision(page.tagsRevision)
                mutableState.update { state ->
                    val next = state.position(kind, PagePosition(page.rows.nextBefore))
                    if (kind == History.TIMELINE) next else {
                        // A known chat row could have been starred while this snapshot was in flight.
                        val added = next.messages.filter { row -> row.sequence >= page.rows.nextBefore &&
                            (next.favorites.versions[row.id]?.sequence ?: 0) > page.nextFavoriteCursor }
                        next.copy(favoriteRows = (next.favoriteRows + rows + added).filter { next.favorites.starred(it.id) }
                            .distinctBy { it.id }.sortedByDescending { it.sequence })
                    }
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (live()) {
                    if (isUnauthorized(error)) handle(error, current, authenticated = true)
                    else mutableState.update { it.position(kind, position.copy(loading = false, error = readable(error),
                        before = if (refresh) null else position.before)) }
                }
            } finally {
                if (live()) pageJobs.remove(kind)
                trimOverlappingEdits()
            }
        }
        pageJobs[kind] = job
        job.start()
    }

    fun setFavorite(id: String, favorite: Boolean) {
        val parsed = content ?: return
        val credential = token ?: return
        val state = mutableState.value
        val stars = state.favorites
        if (!active || state.locked || !stars.canSet(id) || favorite == stars.starred(id) || id in state.recalling ||
            (state.messages + state.favoriteRows + state.search?.hits.orEmpty()).none { it.id == id }) return
        val current = generation
        val base = stars.versions[id]?.sequence
        mutableState.update { it.copy(favorites = stars.copy(pending = stars.pending + id, errors = stars.errors - id)) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            fun live() = current == generation && favoriteJobs[id] === owner && id !in retracted
            try {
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
    fun removeFavorite(id: String, surface: PreviewSurface, asked: FavoriteChange) {
        val s = state.value
        if (asked.id != id || !asked.favorite || s.favorites.versions[id] != asked || !s.shows(surface, id)) return
        setFavorite(id, false)
    }

    fun openSearch() {
        val state = mutableState.value
        if (!active || state.timelinePage.before == null || state.incompatible || state.currentDevice == null || state.viewingFavorites ||
            (state.search != null && !state.search.filter) || state.edit != null || state.bulkRecall != null || state.export != null) return
        discardCamera(); discardVoice()
        cancelSearchRequest()
        mutableState.update { it.withSearch(ChatSearch()) }
    }

    private fun cancelSearchRequest() {
        searchRevision++
        searchJob?.cancel()
        searchJob = null
    }

    fun closeSearch() {
        cancelSearchRequest()
        mutableState.update { it.withSearch(null) }
    }

    // Off-timeline preview images belong to the submitted result set, not the timeline cache.
    private fun FerryUiState.withSearch(panel: ChatSearch?): FerryUiState {
        val removed = search?.hits.orEmpty().mapTo(mutableSetOf()) { it.id }
        if (removed.isEmpty()) return copy(search = panel)
        messages.forEach { removed.remove(it.id) }
        return copy(search = panel, images = images - removed)
    }

    fun updateSearch(query: SearchQuery) {
        val panel = mutableState.value.search ?: return
        if (panel.query == query) return
        cancelSearchRequest()
        mutableState.update { it.withSearch(ChatSearch(query, filter = panel.filter)) }
    }

    private fun <T> searchRequest(panel: ChatSearch, fetch: suspend (ServerEndpoint, String) -> T,
                                  apply: (T, ChatSearch, Long) -> Unit) {
        val parsed = content ?: return
        val credential = token ?: return
        if (!active || state.value.locked) return
        cancelSearchRequest()
        val current = generation
        val request = searchRevision
        mutableState.update { if (panel.hits.isEmpty()) it.withSearch(panel) else it.copy(search = panel) }
        searchJob = scope.launch {
            try {
                val result = fetch(parsed, credential)
                if (current != generation || request != searchRevision) return@launch
                apply(result, mutableState.value.search ?: return@launch, request)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (current != generation || request != searchRevision) return@launch
                if (isUnauthorized(error)) handle(error, current, authenticated = true)
                else mutableState.update { it.copy(search = it.search?.copy(
                    loading = false, locating = null, error = readable(error))) }
            } finally { trimOverlappingEdits() }
        }
    }

    fun search(more: Boolean = false) {
        val panel = mutableState.value.search ?: return
        if (panel.busy || panel.query.validation != null || (more && panel.nextBefore == 0L)) return
        val before = if (more) panel.nextBefore else 0L
        val start = if (more) panel else ChatSearch(panel.query, filter = panel.filter)
        searchRequest(start.copy(loading = true, error = null), { server, credential ->
            service.search(server, credential, panel.query, before)
        }) { page, live, _ ->
            val current = applyRows(page.messages, addToChat = false).associateBy { it.id }
            applyStars(page.favoriteChanges)
            val hits = page.messages.filter { current[it.id] == it }
            mutableState.update { state ->
                val panelState = state.search ?: live
                state.copy(search = panelState.copy(hits = (panelState.hits + hits).distinctBy { it.id },
                    nextBefore = page.nextBefore, loading = false, searched = true, changed = panelState.changed || hits.size < page.messages.size))
            }
        }
    }

    fun goToSearchHit(hit: FerryMessage) {
        val panel = mutableState.value.search ?: return
        if (panel.busy || hit !in panel.hits) return
        searchRequest(panel.copy(locating = hit.id, error = null), { server, credential ->
            service.liveMessage(server, credential, hit.id, hit.sequence, retractionCursor)
        }) { target, _, request ->
            mergeOriginal(hit, target)
            mutableState.update { it.copy(search = it.search?.copy(locating = null, jump = SearchJump(hit.id, request))) }
        }
    }

    fun finishSearchJump(jump: SearchJump) {
        if (mutableState.value.search?.jump == jump) closeSearch()
    }

    private var revealRequest = 0L

    /** The play bar's Go to message: leave Settings, Devices, Favorites, Search or Export for the chat and reveal the
     * playing message there, as Search's Go to message does. One the chat hasn't loaded (played from Search or
     * Favorites) is first read at its exact position. False when the session, lock or a selection refuses it. */
    suspend fun revealMessage(message: FerryMessage): Boolean = revealOriginal(message.id, message.sequence)

    /** [group]: a quoted send, so the chat highlights the original's group rather than the file. */
    private suspend fun revealOriginal(id: String, sequence: Long, group: Boolean = false): Boolean {
        val server = content ?: return false
        val credential = token ?: return false
        fun allowed() = active && !state.value.locked && state.value.currentDevice != null && state.value.bulkRecall == null &&
            id !in retracted
        if (!allowed()) return false
        val current = generation
        if (state.value.messages.none { it.id == id }) try {
            val target = service.liveMessage(server, credential, id, sequence, retractionCursor)
            currentCoroutineContext().ensureActive()
            if (current != generation || !allowed()) return false
            mergeOriginal(id, sequence, target)
        } catch (error: FerryApiException) {
            currentCoroutineContext().ensureActive()
            if (current == generation && isUnauthorized(error)) handle(error, current, authenticated = true)
            throw error
        }
        if (current != generation || !allowed()) return false
        if (state.value.access != null) closeSettings()
        if (state.value.devices != null) closeDevices()
        if (state.value.viewingFavorites) closeFavorites()
        if (state.value.search != null) closeSearch()
        if (state.value.export != null) closeExport() // A running export keeps its panel.
        mutableState.update { it.copy(reveal = SearchJump(id, ++revealRequest, group)) }
        return true
    }

    fun finishReveal(jump: SearchJump) = mutableState.update { if (it.reveal == jump) it.copy(reveal = null) else it }

    fun openExport() {
        val origin = endpoint?.origin ?: return
        if (!active || token == null || mutableState.value.export != null) return
        discardCamera(); discardVoice()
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
        val destination = exportDestination ?: return
        val parsed = content ?: return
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

    // ---- Timelines -------------------------------------------------------------------------------

    /** Read the shared catalog. A server without named timelines leaves the app on Default only. */
    fun loadTimelines() {
        val server = endpoint ?: return
        val credential = token ?: return
        if (!active || state.value.locked || state.value.currentDevice == null || timelineJob?.isActive == true) return
        val current = generation
        timelineJob = scope.launch {
            try {
                val list = service.timelines(server, credential)
                if (current != generation) return@launch
                mutableState.update { s ->
                    val listed = list.find { it.id == s.timelineId }
                    s.copy(timelines = list, timeline = listed?.let { it.copy(protected = it.protected || s.timeline.protected) } ?: s.timeline,
                        timelineError = if (listed == null && !s.timeline.isDefault) "“${s.timeline.name}” is no longer listed on this server." else null)
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation) return@launch
                if (isUnauthorized(error)) handle(error, current, authenticated = true)
                else if (error is FerryApiException && error.status == 404) mutableState.update { it.copy(timelines = emptyList(), timelineError = null) }
                else mutableState.update { it.copy(timelineError = "Could not load timelines: ${readable(error)}") }
            }
        }
    }

    /** Switching never carries the draft, queue or an edit along. Busy work must finish first;
     * unsent work needs an explicit discard. */
    fun requestTimeline(target: TimelineInfo) {
        val s = state.value
        if (!active || s.locked || s.currentDevice == null || target.id == s.timelineId || s.timelines.none { it.id == target.id }) return
        if (s.timelineBusy) {
            mutableState.update { it.copy(timelineError = "Wait for the current transfer or change to finish, or cancel it first.") }
            return
        }
        if (s.hasUnsentWork) mutableState.update { it.copy(pendingTimeline = target, timelineError = null) }
        else openTimeline(target)
    }

    fun cancelTimelineSwitch() = mutableState.update { it.copy(pendingTimeline = null) }

    fun confirmTimelineSwitch() {
        val s = state.value
        val target = s.pendingTimeline ?: return
        if (!active || s.locked) return
        if (s.timelineBusy) {
            mutableState.update { it.copy(pendingTimeline = null, timelineError = "Wait for the current transfer or change to finish, or cancel it first.") }
            return
        }
        openTimeline(target)
    }

    /** Leave every timeline-bound request behind the generation gate, then start a fresh feed.
     * The session, server-wide settings and display preferences stay. */
    private fun openTimeline(target: TimelineInfo) {
        discardCamera(); discardVoice()
        playbackJob?.cancel()
        generation++; pollRevision++
        metadata.clear(); videoImages.clear()
        auxiliary.toList().forEach { it.cancel() }; auxiliary.clear()
        cancelFavoriteWrites()
        favoriteLookup?.cancel(); favoriteLookup = null
        for (kind in pageJobs.keys.toList()) cancelPage(kind)
        latestEdits.clear()
        cancelSearchRequest()
        pickerTicket = null
        if (pick?.kind != PickKind.HeaderPhoto) { pick = null; pickUris = null }
        pollJob?.cancel(); pollJob = null
        sendJob?.cancel(); sendJob = null
        downloadJob?.cancel(); downloadJob = null
        exportJob?.cancel(); exportJob = null
        bulkRecallJob?.cancel(); bulkRecallJob = null
        editJob?.cancel(); editJob = null
        clearJob?.cancel(); clearJob = null
        groupJob?.cancel(); groupJob = null
        discardSelection()
        cursor = 0; retractionCursor = 0; editCursor = 0
        retracted.clear()
        draftRevision++; fileRevision++
        mutableState.update {
            it.copy(timeline = target, pendingTimeline = null, timelineError = null, messages = emptyList(), timelinePage = PagePosition(),
                favorites = Favorites(), viewingFavorites = false, favoriteRows = emptyList(), favoritePage = PagePosition(),
                incompatible = false, search = null, images = emptyMap(), recalling = emptySet(), edit = null, bulkRecall = null,
                export = null, downloads = Downloads(), draft = "", files = emptyList(), pasteOffer = null, sendError = null,
                statusMessage = null, isSending = false, stoppingUploads = false, upload = null, clear = null, group = null, agent = AgentPanel(), reply = null)
        }
        dropSenders()
        stopTagWork() // The server-wide catalog stays; per-message state belongs to the timeline left.
        updateTags { it.forTimeline().copy(loading = false) }
        resetTagsPanel()
        agentJob?.cancel(); agentJob = null; receiptJob?.cancel(); receiptJob = null
        agentStatusJob?.cancel(); agentStatusJob = null; nextAgentRead = 0L
        stopProgress(); progressHalted = null; stopActivityExpiry()
        resetTimelineSettings()
        startPolling()
        refreshAgentIfDue()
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
                            media: Boolean = false, reply: PendingReply? = null) {
        val status = state.value.agentStatus ?: return
        val id = newRequestId()
        val pending = AgentSubmission(id, draft = draft, draftRevision = draftRevision, menu = menu, media = media, reply = reply)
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
                if (p.draft != null && p.draftRevision == draftRevision) updateDraft("")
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
        if (p?.draft != null && p.draftRevision == draftRevision) updateDraft("")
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
        if (total !in 1..16 || sizes.any { it == null || it > 50L shl 20 } || sizes.sumOf { it ?: 0L } > 64L shl 20) {
            agentNotice("Choose 1–16 files, up to 50 MiB each and 64 MiB together. Nothing was submitted."); return
        }
        val caption = s.draft
        if (caption.isNotEmpty() && caption.isBlank()) { agentNotice("Enter a caption or leave it empty."); return }
        if (exceedsMessageLimit(caption)) { agentNotice("Caption exceeds 64 KiB. Shorten it before sending."); return }
        val parsed = content ?: return
        val credential = token ?: return
        val media = existing ?: AgentMedia(total = total, batch = if (total > 1) newRequestId() else null, revision = status.revision)
        val current = generation
        val timeline = s.timelineId
        val uploading = AgentSubmission("", draft = caption, draftRevision = draftRevision, media = true)
        updateAgent { it.copy(pending = uploading, media = media) }
        mutableState.update { it.copy(isSending = true, sendError = null) }
        agentJob = scope.launch {
            var ids = media.ids
            var inFlight: QueuedFile? = null
            try {
                for (entry in queue) {
                    if (current != generation || state.value.timelineId != timeline) return@launch
                    updateAgent { it.copy(feedback = "Uploading ${ids.size + 1} of ${media.total}: ${entry.file.name}…") }
                    inFlight = entry
                    val message = service.sendFile(parsed, credential, entry.file, media.batch)
                    if (current != generation) return@launch
                    if (message.id in ids || message !is FerryMessage.File) throw FerryProtocolException("Inconsistent upload receipt.")
                    mergeMessage(message)
                    ids = ids + message.id // Keep even if the view changes while awaiting this ACK.
                    inFlight = null
                    mutableState.update { it.copy(files = it.files.filterNot { file -> file.id == entry.id }) }
                    entry.file.droppedFile?.close()
                    updateAgent { it.copy(media = it.media?.copy(ids = ids)) }
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation) return@launch
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                val rejected = error is FerryApiException && error.code != "http_error" && error.status in 400..499 && error.status != 408
                val unknown = inFlight != null && !rejected
                updateAgent { it.copy(pending = null, media = it.media?.copy(ids = ids, uploadUnknown = unknown),
                    feedback = "${ids.size} of ${media.total} uploads confirmed. No turn submitted. ${readable(error)}" +
                        if (unknown) " Upload outcome unknown for “${inFlight?.file?.name}”. Check the timeline; this set cannot be resent." else "") }
                return@launch
            } finally {
                if (current == generation) mutableState.update { it.copy(isSending = false) }
            }
            val now = state.value
            if (current != generation || now.timelineId != timeline || now.agentStatus?.revision != media.revision || !now.agentReady) {
                updateAgent { it.copy(pending = null, feedback = "${ids.size} of ${media.total} uploads confirmed. No turn submitted. " +
                    "Send interrupted. Review the draft before sending.") }
                return@launch
            }
            updateAgent { it.copy(pending = null) }
            submitAgent("prompt", caption, null, ids, caption, null, media = true)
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
        if (id != null) updateAgent { if (it.receipts.any { r -> r.id == id }) it.copy(selected = id) else it }
        if (state.value.agent.receipts.none { it.id == state.value.agent.selected && !it.checking }) return
        watchReceipt(manual = true)
    }

    // ---- Manage timelines ------------------------------------------------------------------------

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
                } else {
                    mutableState.update { st -> st.copy(timelines = st.timelines + room, timelineEditor = null) }
                    requestTimeline(room)
                }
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

    // ---- Clear history ---------------------------------------------------------------------------

    fun openClearHistory() {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        if (!active || s.locked || s.currentDevice == null || s.clear != null || s.search != null || s.viewingFavorites ||
            s.bulkRecall != null || s.incompatible) return
        val id = s.timelineId
        val current = generation
        val review = ClearReview()
        mutableState.update { it.copy(clear = review) }
        clearJob = scope.launch {
            try {
                val detail = service.timelineDetail(server, credential, id)
                if (current == generation && state.value.clear === review) mutableState.update { it.copy(clear = ClearReview(detail)) }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation || state.value.clear !== review) return@launch
                if (isUnauthorized(error)) handle(error, current, authenticated = true)
                else mutableState.update { it.copy(clear = ClearReview(error = "Could not review this timeline: ${readable(error)}")) }
            }
        }
    }

    fun closeClearHistory() {
        if (state.value.clear?.clearing == true) return
        clearJob?.cancel(); clearJob = null
        mutableState.update { it.copy(clear = null) }
    }

    /** [phrase] must be the exact, untranslated confirmation. The reviewed revision binds it. */
    fun confirmClearHistory(phrase: String) {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        val review = s.clear ?: return
        val detail = review.detail ?: return
        if (!active || s.locked || review.clearing || phrase != TimelineJson.CLEAR_PHRASE || detail.id != s.timelineId || s.timelineBusy) return
        val current = generation
        val clearing = review.copy(clearing = true, error = null)
        mutableState.update { it.copy(clear = clearing) }
        clearJob = scope.launch {
            try {
                val cleared = service.clearTimeline(server, credential, detail.id, detail.revision)
                if (current != generation) return@launch
                // Recalls arrive through the live feed from the existing cursors; nothing is reset here.
                mutableState.update { it.copy(clear = null, statusMessage = "Cleared ${messageCount(cleared)} from “${detail.name}”.") }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation) return@launch
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                val changed = error is FerryApiException && error.status == 409
                mutableState.update { it.copy(clear = ClearReview(error = if (changed) "The timeline changed. Close and review it again before clearing."
                    else "Not confirmed: ${readable(error)} Close and review the latest timeline before trying again.")) }
            }
        }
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
        if (!active || s.locked || s.isSending || s.timelineProtected || !(seconds == 0L || Durations.valid(seconds))) return
        mutableState.update { it.copy(expiryOverride = seconds) }
    }

    /** Stored with the display preferences of this installation. */
    fun setDefaultExpiry(seconds: Long) {
        val s = state.value
        if (!active || s.locked || !(seconds == 0L || Durations.valid(seconds))) return
        val display = s.display.copy(defaultExpiry = seconds)
        try {
            settings.display = display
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
        if (!active || s.locked || s.currentDevice == null || s.autoCleanup != null || s.phase != ConnectionPhase.CONNECTED) return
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

    // ---- Group actions ---------------------------------------------------------------------------

    private fun FerryUiState.rows(surface: PreviewSurface): List<FerryMessage> = when (surface) {
        PreviewSurface.Timeline -> messages
        PreviewSurface.Favorites -> favoriteRows
        PreviewSurface.Search -> search?.hits.orEmpty()
    }

    private fun FerryUiState.shows(surface: PreviewSurface, id: String) =
        activePreviewSurface == surface && id !in retracted && rows(surface).any { it.id == id }

    /** Freeze the represented members. Favorite runs at once; unfavorite and delete wait for a confirmed count. */
    internal fun startGroupAction(mode: GroupMode, members: List<FerryMessage.File>, surface: PreviewSurface) {
        val s = state.value
        if (!active || s.locked || mode == GroupMode.Save || s.group?.busy == true || s.bulkRecall != null || s.edit != null ||
            s.currentDevice == null || (mode != GroupMode.Delete && s.favorites.pollCursor == null)) return
        val targets = members.filter { s.shows(surface, it.id) && it.id !in s.recalling &&
            (mode == GroupMode.Delete || s.favorites.starred(it.id) != (mode == GroupMode.Favorite)) }
            .map { GroupTarget(it.id, it.file.name, it.sequence) }
        val action = GroupAction(mode, surface, targets, if (mode == GroupMode.Favorite) GroupPhase.Running else GroupPhase.Confirming)
        if (targets.isEmpty()) {
            mutableState.update { it.copy(group = action.copy(phase = GroupPhase.Done, message = "No remaining files need this change.")) }
            return
        }
        mutableState.update { it.copy(group = action) }
        if (mode == GroupMode.Favorite) runGroup(action)
    }

    fun confirmGroupAction() {
        val s = state.value
        val action = s.group ?: return
        if (!active || s.locked || action.phase != GroupPhase.Confirming) return
        // The confirmed count must still describe exactly the same files.
        val same = action.targets.all { s.shows(action.surface, it.id) && it.id !in s.recalling &&
            (action.mode == GroupMode.Delete || s.favorites.starred(it.id)) }
        if (!same) {
            mutableState.update { it.copy(group = action.copy(phase = GroupPhase.Done,
                message = "The group changed. Review the remaining files before trying again.")) }
            return
        }
        val running = action.copy(phase = GroupPhase.Running)
        mutableState.update { it.copy(group = running) }
        runGroup(running)
    }

    fun dismissGroup() = mutableState.update { if (it.group?.busy == true) it else it.copy(group = null) }

    /** Retry only failures still shown in the originating view. Destructive retries ask again. */
    fun retryGroupFailures() {
        val s = state.value
        val action = s.group ?: return
        if (action.phase != GroupPhase.Done || action.failures.isEmpty() || action.mode == GroupMode.Save) return
        val members = action.targets.filter { it.id in action.failures && s.shows(action.surface, it.id) }
        val rows = s.rows(action.surface).filterIsInstance<FerryMessage.File>().filter { row -> members.any { it.id == row.id } }
        mutableState.update { it.copy(group = null) }
        startGroupAction(action.mode, rows, action.surface)
    }

    private fun runGroup(action: GroupAction) {
        val parsed = content ?: return
        val credential = token ?: return
        val current = generation
        groupJob = scope.launch {
            var confirmed = 0; var skipped = 0
            val failures = linkedMapOf<String, String>()
            try {
                for (target in action.targets) {
                    if (current != generation || state.value.group?.phase != GroupPhase.Running) return@launch
                    if (!state.value.shows(action.surface, target.id)) { skipped++; continue }
                    try {
                        if (action.mode == GroupMode.Delete) {
                            mutableState.update { it.copy(recalling = it.recalling + target.id) }
                            try {
                                service.retract(parsed, credential, target.id)
                                if (current == generation) removeMessage(target.id)
                            } finally { if (current == generation) mutableState.update { it.copy(recalling = it.recalling - target.id) } }
                        } else {
                            val favorite = action.mode == GroupMode.Favorite
                            val change = service.setFavorite(parsed, credential, target.id, favorite)
                            if (current != generation) return@launch
                            applyStars(listOf(change))
                            if (target.id in retracted) { skipped++; continue }
                            if (state.value.favorites.starred(target.id) != favorite) throw FerryProtocolException("The favorite changed again.")
                        }
                        confirmed++
                    } catch (error: CancellationException) { throw error }
                    catch (error: Exception) {
                        if (current != generation) return@launch
                        if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                        // A peer recall after a lost reply is definitive, not a failure to retry.
                        if (target.id in retracted) skipped++ else failures[target.id] = readable(error)
                    }
                }
            } finally {
                if (current == generation) mutableState.update { s ->
                    val verb = if (action.mode == GroupMode.Delete) "Recalled" else "Updated"
                    val note = "$verb $confirmed of ${action.scope}." + (if (skipped > 0) " $skipped no longer in this view." else "") +
                        (if (failures.isNotEmpty()) " ${failures.size} not confirmed." else "")
                    s.copy(group = action.copy(phase = GroupPhase.Done, confirmed = confirmed, skipped = skipped, failures = failures, message = note))
                }
            }
        }
    }

    /** Opens the system save dialog first, so the server's short ZIP admission window starts after the user chose. */
    internal fun groupSaveRequest(members: List<FerryMessage.File>, surface: PreviewSurface): GroupSave? {
        val s = state.value
        val batch = members.firstOrNull()?.batchId ?: return null
        if (!active || s.locked || s.group?.busy == true || s.bulkRecall != null || members.any { it.batchId != batch }) return null
        val ids = members.filter { s.shows(surface, it.id) }.map { it.id }
        if (ids.size != members.size || ids.isEmpty()) {
            mutableState.update { it.copy(group = GroupAction(GroupMode.Save, surface, emptyList(), GroupPhase.Done,
                message = "The group changed. Open its actions again.")) }
            return null
        }
        if (ids.size > TimelineJson.MAX_GROUP_FILES) {
            mutableState.update { it.copy(group = GroupAction(GroupMode.Save, surface, emptyList(), GroupPhase.Done,
                message = "A group ZIP supports up to ${TimelineJson.MAX_GROUP_FILES} files. Nothing was downloaded.")) }
            return null
        }
        return GroupSave(ids, batch, surface)
    }

    fun saveGroupToDownloads(request: GroupSave) {
        val host = downloads?.takeIf { it.available } ?: return
        if (!active || state.value.locked || state.value.group?.busy == true) return
        val uri = try { host.create(request.zipName) } catch (error: Exception) {
            mutableState.update { it.copy(group = GroupAction(GroupMode.Save, request.surface, emptyList(), GroupPhase.Done,
                message = "Could not save group: ${readable(error)}")) }
            return
        }
        promptForDownloadNotices(host)
        saveGroup(request, uri, host)
    }

    private fun saveGroup(request: GroupSave, destinationUri: String, system: DownloadHost? = null) {
        val parsed = content
        val credential = token
        val s = state.value
        val members = s.rows(request.surface).filterIsInstance<FerryMessage.File>().filter { it.id in request.ids }
        if (!active || s.locked || parsed == null || credential == null || members.size != request.ids.size ||
            request.ids.any { !s.shows(request.surface, it) } || s.group?.busy == true) {
            contentStore.delete(destinationUri)
            mutableState.update { it.copy(group = GroupAction(GroupMode.Save, request.surface, emptyList(), GroupPhase.Done,
                message = "The view changed. Save the group again.")) }
            return
        }
        val targets = members.map { GroupTarget(it.id, it.file.name, it.sequence) }
        val action = GroupAction(GroupMode.Save, request.surface, targets, GroupPhase.Running, message = "Saving group ZIP…")
        // Stored ZIP: local header, data descriptor and central entry per file, plus the end records.
        val limit = members.sumOf { it.file.size + 512L + 3L * it.file.name.toByteArray().size + 3L * 33 } + 4096L
        val current = generation
        mutableState.update { it.copy(group = action) }
        val key = "download:group:${request.batch}"
        val row = GROUP_DOWNLOAD + request.batch
        val name = request.zipName
        val ticket = ++downloadToken
        mutableState.update { it.copy(downloads = it.downloads.start(row, name, null, ticket)) }
        var shown = 0L
        val progress: (Long) -> Unit = { written ->
            val step = downloadStep(written, null)
            if (step != shown) {
                shown = step
                system?.progress(key, name, written, null)
                mutableState.update { it.copy(downloads = it.downloads.progress(row, ticket, written)) }
            }
        }
        groupJob = scope.launch {
            var note = "Could not save group."
            var saved: SavedDownload? = null
            try {
                system?.progress(key, name, 0, null)
                service.saveGroup(parsed, credential, request.ids, request.batch, destinationUri, limit, progress)
                if (system != null) try { system.publish(destinationUri) } catch (error: Exception) { contentStore.delete(destinationUri); throw error }
                if (system?.notifies() == true) system.finished(key, name, destinationUri)
                else if (system != null) { system.dismiss(key); saved = SavedDownload(name, destinationUri) }
                note = if (system != null) "Saved ${action.scope} to Downloads as $name." else "Saved ${action.scope} as one ZIP."
                if (current == generation) mutableState.update {
                    it.copy(downloads = it.downloads.finish(row, ticket, SavedDownload(name, destinationUri)))
                }
            } catch (error: CancellationException) { system?.dismiss(key); throw error }
            catch (error: Exception) {
                system?.failed(key, name, readable(error))
                if (current == generation && isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                note = "Could not save group: ${readable(error)}"
                if (current == generation) mutableState.update { it.copy(downloads = it.downloads.fail(row, ticket, readable(error))) }
            } finally {
                if (current == generation) mutableState.update { it.copy(downloads = it.downloads.drop(row, ticket),
                    group = action.copy(phase = GroupPhase.Done, message = note, saved = saved)) }
            }
        }
    }

    // ---- Timeline filter -------------------------------------------------------------------------

    /** Read-only server filter of the whole timeline. Never touches the draft or the queue. Both filters propose a
     * query: any chosen type AND any chosen tag. Empty lists restore the chat. A new query cancels the previous
     * read, so a stale response never renders. */
    fun changeFilter(kinds: List<SearchKind>, tags: List<String>) {
        val s = state.value
        val current = s.search?.takeIf { it.filter }?.query
        if (kinds.isEmpty() && tags.isEmpty()) { if (current != null) closeSearch(); return }
        if (!active || s.timelinePage.before == null || s.incompatible || s.currentDevice == null || s.viewingFavorites ||
            (s.search != null && s.search.filter != true) || s.edit != null || s.bulkRecall != null || s.export != null) return
        if (kinds.any { it !in SearchKind.filters } || kinds.distinct() != kinds || tags.distinct() != tags) return
        // The tag filter offers only the tags available in this timeline; the server returns nothing for any other.
        if (tags.any { s.tags.catalog?.get(it)?.availableIn(s.timelineId) != true }) return
        val query = SearchQuery("", kinds, tags)
        if (current != null && current.kinds.toSet() == kinds.toSet() && current.tags.toSet() == tags.toSet()) return
        discardCamera(); discardVoice()
        cancelSearchRequest()
        mutableState.update { it.withSearch(ChatSearch(query, filter = true)) }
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
     * the filter, and the rest stays applied. */
    private fun pruneTagFilter() {
        val s = state.value
        val query = s.search?.takeIf { it.filter }?.query ?: return
        val catalog = s.tags.catalog ?: return
        val kept = query.tags.filter { catalog[it]?.availableIn(s.timelineId) == true }
        if (kept.size == query.tags.size) return
        if (query.kinds.isEmpty() && kept.isEmpty()) { closeSearch(); return }
        cancelSearchRequest()
        mutableState.update { it.withSearch(ChatSearch(query.copy(tags = kept), filter = true)) }
        search()
    }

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
        if (!active || s.locked || s.currentDevice == null) return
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
            s.copy(tags = tags, search = search)
        }
        noteUnknownTags()
    }

    /**
     * One atomic write per tap, on exactly the represented [members] still shown in [surface]. A tag every
     * member has is removed from all of them; otherwise it is added to the members lacking it. [key] names
     * the row reporting a failure: a message ID, or a group's key.
     */
    fun toggleTag(members: List<FerryMessage>, tagId: String, surface: PreviewSurface, key: String) {
        val parsed = content ?: return
        val credential = token ?: return
        val s = state.value
        val tag = s.tags.catalog?.get(tagId) ?: return
        if (!active || s.locked || !s.tags.canSet || s.bulkRecall != null || !tag.availableIn(s.timelineId) || key in tagJobs) return
        val shown = members.filter { s.shows(surface, it.id) && it.id !in s.recalling }.distinctBy { it.id }
        if (shown.isEmpty() || shown.any { it.id in s.tags.pending }) return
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
                // Nothing changed: the write is atomic. A dropped reply is settled by the tag stream.
                updateTags { it.copy(errors = it.errors + (key to "Couldn't update tags: $reason")) }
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
        if (!active || s.locked || endpoint == null || token == null || s.currentDevice == null || s.tagsPanel != null ||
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
        val timeline = s.currentTimeline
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
                    finishTagWrite("Deleted “${confirm.tag.name}”." + if (removed > 0) " Removed from ${messageCount(removed)}." else "")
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
        "Saved “${result.tag.name}”." + if (result.removed > 0) " Removed from ${messageCount(result.removed)}." else ""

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
        tagsJob?.cancel()
        val request = ++tagsRequest
        val current = generation
        updateTagsPanel { it.copy(busy = true, error = null, notice = null) }
        tagsJob = scope.launch {
            fun live() = current == generation && request == tagsRequest && state.value.tagsPanel != null
            try {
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

    // ---- Change server ---------------------------------------------------------------------------

    /** Show the join form over the current chat. The session, draft and queue stay until a new join succeeds. */
    fun beginServerChange() {
        val s = state.value
        if (!active || s.locked || s.changingServer || s.phase == ConnectionPhase.SETUP || s.phase == ConnectionPhase.CONNECTING) return
        discardCamera(); discardVoice()
        mutableState.update { it.copy(changingServer = true, password = "", statusMessage = null) }
    }

    /** Return to the server in use. After a failed or abandoned join, reopen the saved session instead. */
    fun cancelServerChange() {
        val s = state.value
        if (!s.changingServer || !active || s.locked) return
        val live = endpoint
        if (live != null && token != null && s.currentDevice != null && s.phase != ConnectionPhase.CONNECTING) {
            mutableState.update { it.copy(changingServer = false, serverAddress = live.origin, password = "", statusMessage = null,
                deviceName = settings.deviceName ?: it.deviceName) }
            return
        }
        invalidateSession() // Abandon an in-flight join; its late reply is dropped by the generation gate.
        mutableState.update { it.copy(changingServer = false, phase = ConnectionPhase.SETUP, password = "", statusMessage = null,
            serverAddress = settings.origin.orEmpty(), deviceName = settings.deviceName ?: it.deviceName) }
        started = false
        start()
    }

    fun disconnect() {
        val removalError = endpoint?.let {
            runCatching { credentials.remove(it.origin) }.exceptionOrNull()
        }
        notificationsDisconnected()
        invalidateSession()
        mutableState.update {
            FerryUiState(display = it.display, locked = it.locked, lockConfigured = it.lockConfigured,
                serverAddress = it.serverAddress,
                deviceName = it.deviceName,
                statusMessage = removalError?.let {
                    "Disconnected for now, but the saved credential could not be removed: ${readable(it)}"
                },
            )
        }
    }

    fun setActive(value: Boolean, keepOpening: Boolean = false) {
        active = value
        if (!value) { stopStorageRead(clear = true); discardVoice(); playbackJob?.cancel() }
        if (value) {
            if (!state.value.lockConfigured && hasOpeningLock()) {
                mutableState.update { it.copy(lockConfigured = true) }; sealOpening(keepOpening = false)
            }
            if (state.value.locked) return
            finishCameraIfReady()
            finishPickerIfReady()
            if (token != null && mutableState.value.currentDevice == null) startRestoring()
            else if (mutableState.value.phase in setOf(ConnectionPhase.CONNECTED, ConnectionPhase.OFFLINE) && !state.value.incompatible) startPolling()
        } else {
            if (mutableState.value.search?.busy == true) {
                cancelSearchRequest()
                mutableState.update { it.copy(search = it.search?.copy(loading = false, locating = null, error = "Search interrupted. Try again.")) }
            }
            favoriteLookup?.cancel(); favoriteLookup = null
            for (kind in pageJobs.keys.toList()) {
                cancelPage(kind)
                mutableState.update { s -> s.position(kind, s.position(kind).copy(loading = false, error = "Loading interrupted. Try again.")) }
            }
            stopExport()
            stopUploads()
            if (state.value.clear?.clearing != true) { clearJob?.cancel(); mutableState.update { it.copy(clear = null) } }
            if (state.value.autoCleanup?.saving != true) dropAutoCleanup()
            closeTokens() // A shown secret never survives leaving the app.
            mutableState.update { s -> s.copy(pendingTimeline = null, group = s.group?.takeUnless { it.phase == GroupPhase.Confirming }) }
            lockJob?.cancel(); lockJob = null
            mutableState.update { it.copy(lockBusy = false, lockError = null) }
            if (state.value.lockConfigured) sealOpening(keepOpening)
            if (mutableState.value.bulkRecall?.busy == true) cancelBulkRecall()
            pollRevision++
            restoreJob?.cancel(); restoreJob = null
            pollJob?.cancel(); pollJob = null
        }
    }

    private fun auxiliaryLaunch(block: suspend () -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) { try { block() } finally { auxiliary.remove(currentCoroutineContext()[Job]) } }
        auxiliary += job; job.start()
    }

    /** Keep the draft, queue and picker ticket in RAM. No stale response can start more work behind the gate. */
    private fun sealOpening(keepOpening: Boolean) {
        discardVoice()
        generation++; pollRevision++
        stopStorageRead(clear = true)
        metadata.clear(); videoImages.clear()
        sessionJob?.cancel(); restoreJob?.cancel(); pollJob?.cancel(); sendJob?.cancel(); editJob?.cancel(); downloadJob?.cancel()
        bulkRecallJob?.cancel(); accessJob?.cancel(); photoJob?.cancel(); cancelFavoriteWrites(); cancelSearchRequest()
        clearJob?.cancel(); groupJob?.cancel(); timelineJob?.cancel(); editorJob?.cancel(); dropAutoCleanup()
        agentStatusJob?.cancel(); agentStatusJob = null; receiptJob?.cancel(); receiptJob = null
        stopProgress(); progressHalted = null; stopActivityExpiry()
        // A submitted turn may still run on the server. Never let its outcome look settled.
        agentJob?.cancel(); agentJob = null
        auxiliary.toList().forEach { it.cancel() }; auxiliary.clear()
        shareJob?.cancel(); shareJob = null; dropSenders()
        if (state.value.preparingFile) cancelPreparation()
        stopTagWork(); updateTags { it.copy(pending = emptySet(), loading = false) }
        mutableState.update { s -> s.copy(locked = s.locked || !keepOpening, password = "", lockError = null, lockBusy = false,
            pasteOffer = null, edit = null, bulkRecall = null, recalling = emptySet(), search = null, reply = null,
            clear = null, pendingTimeline = null, group = s.group?.takeUnless { it.busy || it.phase == GroupPhase.Confirming },
            timelineEditor = null, agent = s.agent.copy(status = null, progress = AgentProgress(), pending = s.agent.pending?.let { p -> if (p.busy) p.copy(busy = false, unknown = true) else p },
                feedback = if (s.agent.pending?.busy == true) "Outcome unknown: interrupted. Check the receipt before starting another turn." else s.agent.feedback,
                receipts = s.agent.receipts.map { it.copy(checking = false) }),
            favorites = s.favorites.copy(pending = emptySet()), access = s.access?.copy(busy = false, required = null),
            settingsMessage = null, isSending = false, stoppingUploads = false, upload = null, downloads = Downloads(),
            phase = if (s.currentDevice == null && token == null) ConnectionPhase.SETUP else s.phase,
            sendError = if (s.isSending) "Send interrupted. Check the timeline before retrying." else s.sendError) }
    }

    fun unlock(password: String) = passwordOperation(password, null, unlock = true)
    fun changeLock(current: String, replacement: String?) = passwordOperation(current, replacement, unlock = false)

    private fun passwordOperation(current: String, replacement: String?, unlock: Boolean) {
        val snapshot = state.value
        if (!active || snapshot.lockBusy || unlock != snapshot.locked || (!unlock && snapshot.access == null)) return
        mutableState.update { it.copy(lockBusy = true, lockError = null) }
        lockJob = scope.launch {
            try {
                val stored = settings.read()
                val next = withContext(ioDispatcher) {
                    if (snapshot.lockConfigured || stored != null) {
                        check(stored != null && OpeningPassword.verify(stored, current)) { "Incorrect local password or unreadable lock." }
                    }
                    if (unlock) stored else replacement?.let(OpeningPassword::create)
                }
                if (!active) return@launch
                check(settings.read() == stored) { "The local lock changed. Try again." }
                if (!unlock) settings.replace(next)
                mutableState.update { it.copy(locked = false, lockConfigured = next != null, lockBusy = false,
                    settingsMessage = if (!unlock) "Local opening password updated." else null) }
                if (unlock) { start(); setActive(true); if (state.value.access != null) requestAccess() }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { mutableState.update { it.copy(lockBusy = false, lockError = readable(error)) } }
        }
    }

    fun settingsNotice(message: String) = mutableState.update { it.copy(settingsMessage = message) }

    fun updateDisplay(value: DisplayOptions) {
        if (state.value.locked || !active || state.value.access == null) return
        try {
            val old = state.value.display
            settings.display = value
            if (!value.showStorageIndicator) stopStorageRead(clear = true)
            mutableState.update { it.copy(display = value, settingsMessage = null) }
            if (old.alias != value.alias || old.photo != value.photo) shareProfile()
        } catch (error: Exception) { settingsNotice(readable(error)) }
    }

    // ---- Sender photos and the shared profile ------------------------------------------------------

    /** Fetch one sender photo with the device bearer, once per device and revision. Lock, disconnect and another
     * timeline cancel it; a failure leaves the initial, never a spinner. */
    internal fun requestSenderPhoto(device: String, revision: String) {
        val key = "$device:$revision"
        if (!active || state.value.locked || state.value.senderPhotos.containsKey(key) || senderPhotoJobs[key]?.isActive == true) return
        val server = endpoint ?: return
        val credential = token ?: return
        val current = generation
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val decoded = try {
                    val photo = service.devicePhoto(server, credential, device)
                    withContext(ioDispatcher) { decodeInlinePreview(photo.bytes) }
                } catch (error: CancellationException) { throw error } catch (error: Exception) { null }
                currentCoroutineContext().ensureActive()
                if (active && current == generation) mutableState.update { it.copy(senderPhotos = it.senderPhotos + (key to decoded)) }
            } finally { if (senderPhotoJobs[key] === job) senderPhotoJobs.remove(key) }
        }
        senderPhotoJobs[key] = job
        job.start()
    }

    private fun dropSenders() {
        senderPhotoJobs.values.toList().forEach { it.cancel() }; senderPhotoJobs.clear()
        mutableState.update { it.copy(senders = emptyMap(), senderPhotos = emptyMap()) }
    }

    private fun rememberSender(device: String, change: (SenderSeen) -> SenderSeen) =
        mutableState.update { it.copy(senders = it.senders + (device to change(it.senders[device] ?: SenderSeen()))) }

    /** Make the server's copy of this installation's profile photo and name match the local ones (the Web's share()):
     * at session start and after a change, only where the server announces the capability, writing only what differs.
     * Runs go one at a time; each reads the local values when it starts, so the last change wins. */
    private fun shareProfile() {
        val s = state.value
        if (!active || s.locked || (!s.features.senderPhotos && !s.features.senderNames)) return
        val server = endpoint ?: return
        val credential = token ?: return
        val device = s.currentDevice?.id ?: return
        val features = s.features
        val current = generation
        val prior = shareJob
        shareJob = scope.launch {
            prior?.cancelAndJoin()
            if (current != generation) return@launch
            val display = state.value.display
            var failure: Exception? = null
            if (features.senderPhotos) try {
                val local = display.photo?.let { runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull() }
                val remote = try { service.devicePhoto(server, credential, device) }
                    catch (error: FerryApiException) { if (error.status == 404) null else throw error }
                if (current != generation) return@launch
                when (photoSync(local, remote?.bytes)) {
                    ProfileSync.Keep -> rememberSender(device) { it.copy(photo = remote?.revision) }
                    ProfileSync.Set -> service.setDevicePhoto(server, credential, device, checkNotNull(local)).let { revision ->
                        if (current == generation) rememberSender(device) { it.copy(photo = revision) }
                    }
                    ProfileSync.Remove -> { service.removeDevicePhoto(server, credential, device)
                        if (current == generation) rememberSender(device) { it.copy(photo = null) } }
                }
            } catch (error: CancellationException) { throw error } catch (error: Exception) { failure = error }
            if (features.senderNames && current == generation) try {
                val local = display.alias.trim()
                val remote = service.devices(server, credential).firstOrNull { it.id == device }?.displayName
                if (current != generation) return@launch
                when (nameSync(local, remote)) {
                    ProfileSync.Keep -> Unit
                    ProfileSync.Set -> service.setDisplayName(server, credential, device, local)
                    ProfileSync.Remove -> service.removeDisplayName(server, credential, device)
                }
                if (current == generation) rememberSender(device) { it.copy(name = local.ifEmpty { null }) }
            } catch (error: CancellationException) { throw error } catch (error: Exception) { failure = failure ?: error }
            val error = failure ?: return@launch
            if (current != generation) return@launch
            if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
            val notice = "Saved on this device, but the profile was not updated on the server: ${readable(error)}"
            if (state.value.access != null) settingsNotice(notice) else mutableState.update { it.copy(statusMessage = notice) }
        }
    }

    fun removeHeaderPhoto() {
        // A replacement picked just before Remove may still be decoding on IO.
        photoJob?.cancel()
        updateDisplay(state.value.display.copy(photo = null))
    }

    fun openSettings() {
        if (state.value.locked || !active) return
        discardCamera(); discardVoice()
        mutableState.update { it.copy(access = AccessPanel(), settingsMessage = null, lockError = null) }
        requestAccess()
        refreshAi()
    }
    fun closeSettings() {
        accessJob?.cancel(); photoJob?.cancel(); lockJob?.cancel()
        closeTokens(); aiJob?.cancel(); aiJob = null
        mutableState.update { it.copy(access = null, settingsMessage = null, lockBusy = false, lockError = null,
            integrations = IntegrationsPanel()) }
    }

    // ---- Integrations ----------------------------------------------------------------------------

    private fun updateIntegrations(change: (IntegrationsPanel) -> IntegrationsPanel) =
        mutableState.update { it.copy(integrations = change(it.integrations)) }

    /** Read the AI binding, then whether this device owns its token. Enabling never issues a token or sends a prompt. */
    fun refreshAi(enabled: Boolean? = null) {
        val server = endpoint ?: return
        val credential = token ?: return
        val s = state.value
        if (!active || s.locked || s.access == null || s.currentDevice == null || s.integrations.aiBusy) return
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
                updateIntegrations { it.copy(ai = status, aiSupported = true, aiBusy = false, aiTokenOwned = null) }
                // The catalog lists the managed timeline only while it is enabled.
                if (write) loadTimelines()
                if (status.timelineId.isNotEmpty()) {
                    val owned = try {
                        service.integrations(server, credential).any { it.scope == TokenScope.Ai && it.timelineId == status.timelineId }
                    } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
                    if (current == generation) updateIntegrations { if (it.ai?.timelineId == status.timelineId) it.copy(aiTokenOwned = owned) else it }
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
                    status = if (rows.isEmpty()) (if (manager.aiTimeline != null) "No AI token on this device." else "No API tokens yet.") else null)
                updateIntegrations { it.copy(manager = listed, aiTokenOwned = if (manager.aiTimeline != null) rows.isNotEmpty() else it.aiTokenOwned) }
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
                            aiTokenOwned = if (ai != null) rows.isNotEmpty() else it.aiTokenOwned) }
                    }
                    else -> {
                        val issued = if (action == TokenAction.Create) service.createIntegration(server, credential, expectedName, expectedScope, ai)
                            else service.regenerateIntegration(server, credential, manager.target!!.id)
                        if (current != generation || state.value.integrations.manager !== sending) return@launch
                        val row = issued.token
                        if ((action == TokenAction.Create && manager.rows.any { it.id == row.id }) || (action == TokenAction.Regenerate && row.id != manager.target!!.id) ||
                            row.name != expectedName || row.scope != expectedScope || (ai != null && row.timelineId != ai)) throw FerryProtocolException("Unexpected token")
                        val rows = manager.rows.filterNot { it.id == row.id } + row
                        updateIntegrations { it.copy(manager = TokenManager(ai, rows, loading = false, issued = issued),
                            aiTokenOwned = if (ai != null) true else it.aiTokenOwned) }
                    }
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (current != generation || state.value.integrations.manager !== sending) return@launch
                if (isUnauthorized(error)) { handle(error, current, authenticated = true); return@launch }
                val code = (error as? FerryApiException)?.code
                val known = when {
                    code == "ai_bridge_exists" -> "An AI token already exists. Refresh the list. If it isn’t listed, manage it on the device that generated it."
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

    fun setSharedPassword(value: String) {
        if (value.isNotBlank()) performAccess(value)
    }

    fun removeSharedPassword() {
        if (state.value.access?.required == true) performAccess("")
    }

    private fun performAccess(newPassword: String?) {
        val parsed = endpoint ?: return; val credential = token ?: return
        val panel = state.value.access ?: return
        if (!active || state.value.locked || panel.busy || state.value.currentDevice == null || (newPassword != null && panel.required == null)) return
        val pending = AccessPanel(busy = true)
        val current = generation
        mutableState.update { it.copy(access = pending) }
        accessJob = scope.launch {
            try {
                val required = service.access(parsed, credential, newPassword)
                if (state.value.access === pending) mutableState.update { it.copy(access = AccessPanel(required)) }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (state.value.access !== pending) return@launch
                if (isUnauthorized(error)) handle(error, current, true)
                else mutableState.update { it.copy(access = AccessPanel(error = readable(error))) }
            }
        }
    }

    internal fun startPicker(kind: PickKind, message: FerryMessage.File?, group: GroupSave? = null): Boolean {
        if (!active || state.value.locked || state.value.capturing || pick != null) return false
        if (kind == PickKind.GroupZip && group == null) return false
        val ticket = when (kind) {
            PickKind.Photos, PickKind.Files -> beginFilePick()
            PickKind.Folder -> beginExportPick() ?: return false
            else -> null
        }
        pick = PickRequest(kind, ticket, message, group); return true
    }
    internal fun pickerResult(kind: PickKind, uris: List<String?>) {
        if (pick?.kind != kind) return
        pickUris = uris; finishPickerIfReady()
    }
    private fun finishPickerIfReady() {
        val request = pick ?: return; val uris = pickUris ?: return
        if (state.value.locked || !active) return
        pick = null; pickUris = null
        val uri = uris.firstOrNull()
        when (request.kind) {
            PickKind.Photos, PickKind.Files -> finishFilePick(request.ticket, uris)
            PickKind.Folder -> finishExportPick(request.ticket, uri)
            PickKind.Save -> request.message?.let { if (uri != null) download(it.file, it.id, uri) }
            PickKind.GroupZip -> request.group?.let { if (uri != null) saveGroup(it, uri) }
            PickKind.HeaderPhoto -> if (uri != null && state.value.access != null) {
                photoJob?.cancel()
                photoJob = scope.launch {
                    try {
                        val photo = withContext(ioDispatcher) { contentStore.open(uri).use(::headerPhoto) }
                        updateDisplay(state.value.display.copy(photo = photo))
                    } catch (error: CancellationException) { throw error }
                    catch (error: Exception) { currentCoroutineContext().ensureActive(); settingsNotice(readable(error)) }
                }
            }
        }
    }

    private fun resetSession(newEndpoint: ServerEndpoint, newToken: String?): Long {
        invalidateSession()
        endpoint = newEndpoint
        token = newToken
        mutableState.update {
            it.copy(
                currentDevice = null, features = ServerFeatures(), reply = null,
                messages = emptyList(),
                files = emptyList(),
                draft = "",
                isSending = false,
                downloads = Downloads(),
                sendError = null,
                credentialWarning = null,
            )
        }
        draftRevision++
        fileRevision++
        return generation
    }

    private fun invalidateSession() {
        stopStorageRead(clear = true)
        nextStorageRead = 0L
        discardCamera(); discardVoice()
        playbackJob?.cancel()
        generation++
        metadata.clear(); videoImages.clear()
        pick = null; pickUris = null
        auxiliary.toList().forEach { it.cancel() }; auxiliary.clear()
        closeSettings()
        closeDevices()
        closeTags()
        stopTagWork(); mutableState.update { it.copy(tags = Tags()) }
        mutableState.update { it.copy(pasteOffer = null) }
        cancelFavoriteWrites()
        favoriteLookup?.cancel(); favoriteLookup = null
        for (kind in pageJobs.keys.toList()) cancelPage(kind)
        latestEdits.clear()
        timelineJob?.cancel(); timelineJob = null
        clearJob?.cancel(); clearJob = null
        groupJob?.cancel(); groupJob = null
        mutableState.update { it.copy(favorites = Favorites(), viewingFavorites = false, timelinePage = PagePosition(),
            favoriteRows = emptyList(), favoritePage = PagePosition(), incompatible = false,
            timeline = TimelineInfo(ServerEndpoint.DEFAULT_TIMELINE, "Default"), timelines = emptyList(), timelineError = null,
            pendingTimeline = null, clear = null, group = null, agent = AgentPanel(), timelineEditor = null) }
        agentJob?.cancel(); agentJob = null; receiptJob?.cancel(); receiptJob = null
        agentStatusJob?.cancel(); agentStatusJob = null; editorJob?.cancel(); editorJob = null; nextAgentRead = 0L
        stopProgress(); progressHalted = null; stopActivityExpiry()
        resetTimelineSettings()
        closeSearch()
        pickerTicket = null
        sessionJob?.cancel(); sessionJob = null
        restoreJob?.cancel(); restoreJob = null
        pollJob?.cancel(); pollJob = null
        sendJob?.cancel(); sendJob = null
        downloadJob?.cancel(); downloadJob = null
        exportJob?.cancel(); exportJob = null
        mutableState.update { it.copy(export = null) }
        bulkRecallJob?.cancel(); bulkRecallJob = null
        discardSelection()
        endpoint = null
        token = null
        cursor = 0
        retractionCursor = 0
        editCursor = 0
        editJob?.cancel(); editJob = null
        retracted.clear()
        mutableState.update { it.copy(images = emptyMap(), recalling = emptySet(), edit = null, bulkRecall = null, isSending = false, stoppingUploads = false, upload = null,
            downloads = Downloads()) }
        shareJob?.cancel(); shareJob = null; dropSenders()
    }

    private fun cancelFavoriteWrites() {
        favoriteJobs.values.toList().forEach { it.cancel() }
        favoriteJobs.clear()
    }

    // Visibility belongs to the resumed chat header; navigation/rotation isn't a new read budget.
    internal fun setStorageHeaderVisible(visible: Boolean) {
        storageHeaderVisible = visible
        if (visible) {
            if (state.value.serverStorage != null && elapsedMillis() >= nextStorageRead) mutableState.update { it.copy(serverStorage = null) }
            readStorageIfDue()
        } else stopStorageRead(clear = false)
    }

    private fun stopStorageRead(clear: Boolean) {
        val job = storageJob
        storageJob = null
        job?.cancel()
        if (clear && state.value.serverStorage != null) mutableState.update { it.copy(serverStorage = null) }
    }

    // Piggyback on foreground feed wakeups, not its cursor, request or failure handling.
    // Remember attempts (including failures and cancellations) across brief visibility changes.
    private fun readStorageIfDue() {
        fun allowed() = active && storageHeaderVisible && state.value.canReadStorage
        if (!allowed() || storageJob != null) return
        val server = endpoint ?: return
        val credential = token ?: return
        if (elapsedMillis() < nextStorageRead) return
        val current = generation
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            fun live() = storageJob === owner && current == generation && allowed()
            try {
                if (!live()) return@launch
                nextStorageRead = elapsedMillis() + 60_000L
                val sample = try { service.serverStorage(server, credential) }
                    catch (error: CancellationException) { throw error }
                    catch (_: Exception) { null } // Optional endpoint. Never change chat status or invent capacity.
                if (live()) mutableState.update { it.copy(serverStorage = sample) }
            } finally { if (storageJob === owner) storageJob = null }
        }
        storageJob = job
        job.start()
    }

    private fun startPolling() {
        reconcileNotifications()
        if (!active || state.value.locked || pollJob != null || endpoint == null || token == null) return
        val current = generation
        pollJob = scope.launch {
            while (current == generation) {
                pollWake.tryReceive() // This read answers any wake asked for before it.
                val more = refresh(current)
                if (state.value.incompatible) return@launch
                readStorageIfDue()
                refreshAgentIfDue()
                if (more) yield() else kotlinx.coroutines.withTimeoutOrNull(2_000) { pollWake.receive() }
            }
        }
    }

    /** After a join: read the session's capability headers once. A failure leaves the optional features off. */
    private fun readFeatures(current: Long) {
        val server = endpoint ?: return
        val credential = token ?: return
        auxiliaryLaunch {
            try {
                val session = service.sessionInfo(server, credential)
                if (current == generation) { mutableState.update { it.copy(features = session.features) }; shareProfile() }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { if (current == generation && isUnauthorized(error)) handle(error, current, authenticated = true) }
        }
    }

    private fun startRestoring() {
        if (!active || state.value.locked || restoreJob != null || endpoint == null || token == null) return
        val current = generation
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                while (current == generation && active) {
                    val parsed = endpoint ?: return@launch
                    val credential = token ?: return@launch
                    try {
                        val session = service.sessionInfo(parsed, credential)
                        val device = session.device
                        if (current != generation) return@launch
                        mutableState.update { it.copy(phase = ConnectionPhase.CONNECTED, currentDevice = device, statusMessage = null,
                            features = session.features, reply = it.reply?.takeIf { r -> session.features.replies && (r.group == 0 || session.features.replyGroups) }) }
                        shareProfile()
                        startPolling()
                        loadTimelines()
                        loadTagCatalog()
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
        if (!active || state.value.locked || current != generation) return false
        val parsed = content ?: return false
        val credential = token ?: return false
        val request = ++pollRevision
        val afterFavorite = mutableState.value.favorites.pollCursor
        val afterTag = mutableState.value.tags.pollCursor
        try {
            if (state.value.timelinePage.before == null) {
                val snapshot = service.history(parsed, credential, History.TIMELINE)
                if (current != generation || request != pollRevision) return false
                cursor = snapshot.nextCursor
                retractionCursor = snapshot.nextRetractionCursor
                editCursor = snapshot.nextEditCursor
                applyRows(snapshot.rows.messages, addToChat = true, tagVersion = snapshot.nextTagCursor ?: 0L)
                applyStars(snapshot.rows.favoriteChanges)
                mutableState.update { it.copy(timelinePage = PagePosition(snapshot.rows.nextBefore), phase = ConnectionPhase.CONNECTED,
                    favorites = it.favorites.copy(pollCursor = snapshot.nextFavoriteCursor), statusMessage = null) }
                noteOpenTimeline(snapshot.nextCursor, emptyList(), snapshot = true)
                // A server before tags has no tag cursor: the forward feed then never asks for the stream.
                updateTags { it.copy(pollCursor = snapshot.nextTagCursor) }
                noteTagRevision(snapshot.tagsRevision)
                return true
            }
            val page = service.messages(parsed, credential, cursor, retractionCursor, editCursor, afterFavorite, afterTag)
            if (current != generation || request != pollRevision) return false
            val previousCursor = cursor
            val previousRetractionCursor = retractionCursor
            val previousEditCursor = editCursor
            val next = page.nextFavoriteCursor ?: throw PagingUnavailable()
            val nextTag = if (afterTag == null) null else page.nextTagCursor ?: throw FerryProtocolException("Incomplete tag stream")
            page.retractedIds.forEach(::removeMessage)
            // Rows are at least as new as the tag cursor this page continues; its own changes follow.
            applyRows(page.messages, addToChat = true, tagVersion = afterTag ?: 0L)
            applyRows(page.editedMessages, addToChat = false, tagVersion = afterTag ?: 0L)
            cursor = maxOf(cursor, page.nextCursor)
            retractionCursor = maxOf(retractionCursor, page.nextRetractionCursor)
            editCursor = maxOf(editCursor, page.nextEditCursor)
            noteOpenTimeline(cursor, page.messages, snapshot = false)
            val more = (page.messages.size == FerryJson.MESSAGE_PAGE_LIMIT && cursor > previousCursor) ||
                (page.retractedIds.size == FerryJson.MESSAGE_PAGE_LIMIT && retractionCursor > previousRetractionCursor) ||
                (page.editedMessages.size == FerryJson.MESSAGE_PAGE_LIMIT && editCursor > previousEditCursor) ||
                (page.favoriteChanges.size == FerryJson.MESSAGE_PAGE_LIMIT && afterFavorite != null && next > afterFavorite) ||
                (nextTag != null && afterTag != null && page.tagChanges.size == FerryJson.MESSAGE_PAGE_LIMIT && nextTag > afterTag)
            val unknownStar = applyStars(page.favoriteChanges)
            if (nextTag != null) {
                applyTagChanges(page.tagChanges)
                updateTags { it.copy(pollCursor = maxOf(nextTag, it.pollCursor ?: 0L)) }
                noteTagRevision(page.tagsRevision)
            }
            mutableState.update { s -> s.copy(favorites = s.favorites.copy(pollCursor = maxOf(next, afterFavorite ?: 0)),
                phase = ConnectionPhase.CONNECTED, statusMessage = null) }
            // The stream has no creation sequence/body for an unknown starred ID. Read one
            // favorites page, retaining visible rows. Further pages still need a user action.
            if (unknownStar && state.value.viewingFavorites) loadPage(History.FAVORITES, refresh = true)
            trimOverlappingEdits()
            return more
        } catch (_: CancellationException) {
            return false
        } catch (error: Exception) {
            if (current == generation && request == pollRevision) {
                if (error is PagingUnavailable) {
                    discardCamera(); discardVoice()
                    cancelFavoriteWrites()
                    mutableState.update { it.copy(incompatible = true, favorites = it.favorites.copy(pollCursor = null, pending = emptySet())) }
                }
                handle(error, current, authenticated = true)
            }
            return false
        }
    }

    private fun mergeMessage(message: FerryMessage) = applyRows(listOf(message), addToChat = true)

    private fun trimOverlappingEdits() {
        if (pageJobs.isEmpty() && state.value.search?.busy != true) {
            // A later read sees committed edits. Keep only edits running ahead of their
            // creation stream; there is no lifetime cache of unrelated history bodies.
            latestEdits.entries.removeAll { it.value.sequence <= cursor }
        }
    }

    private fun applyRows(rows: List<FerryMessage>, addToChat: Boolean, tagVersion: Long = 0L): List<FerryMessage> {
        val updates = rows.filter { it.id !in retracted }.associateByTo(linkedMapOf()) { it.id }
        if (updates.isEmpty()) return emptyList()
        val read = updates.values.toList() // tags as read, before any newer edit replaces a row
        fun prefer(row: FerryMessage?) {
            val old = updates[row?.id] ?: return
            if (row != null && row::class == old::class && row.version > old.version) updates[row.id] = row
        }
        val s = state.value
        updates.keys.forEach { prefer(latestEdits[it]) }
        s.messages.forEach(::prefer); s.favoriteRows.forEach(::prefer); s.search?.hits?.forEach(::prefer)
        val edited = updates.values.filter { it.version > 0 }
        for (row in edited) if (pageJobs.isNotEmpty() || s.search?.busy == true || row.sequence > cursor) latestEdits[row.id] = row
        val messages = if (addToChat) (updates.values + s.messages).distinctBy { it.id }.sortedBy { it.sequence }
            else if (edited.isEmpty()) s.messages else s.messages.map { updates[it.id] ?: it }
        val favorites = if (edited.isEmpty()) s.favoriteRows else s.favoriteRows.map { updates[it.id] ?: it }
        val search = edited.fold(s.search) { panel, row -> panel?.invalidate(row.id, row.version) }
        mutableState.update { it.copy(messages = messages, search = search, favoriteRows = favorites, tags = it.tags.seed(read, tagVersion),
            senders = it.senders.note(read)) }
        noteMenus(updates.values)
        noteUnknownTags()
        return updates.values.toList()
    }

    /** Apply explicit versions even for unloaded IDs. Return whether an unlocated new
     * star could change the open favorites window; never advance a feed cursor here. */
    private fun applyStars(changes: List<FavoriteChange>): Boolean {
        val s = state.value
        val newer = changes.filter { it.id !in retracted && it.sequence > (s.favorites.versions[it.id]?.sequence ?: 0L) }
        if (newer.isEmpty()) return false
        val known = if (s.viewingFavorites) (s.favoriteRows + s.messages + s.search?.hits.orEmpty()).associateBy { it.id } else emptyMap()
        mutableState.update { state ->
            val updates = newer.associateBy { it.id }
            val stars = state.favorites.copy(versions = state.favorites.versions + updates, errors = state.favorites.errors - updates.keys)
            val additions = if (!state.viewingFavorites || state.favoritePage.before == null) emptyList() else
                newer.filter { it.favorite }.mapNotNull { known[it.id] }.filter { it.sequence >= state.favoritePage.before }
            state.copy(favorites = stars, favoriteRows = (state.favoriteRows + additions).filter { stars.starred(it.id) }
                .distinctBy { it.id }.sortedByDescending { it.sequence })
        }
        return newer.any { it.favorite && it.id !in known }
    }

    private fun handle(error: Exception, current: Long, authenticated: Boolean) {
        if (current != generation || error is CancellationException) return
        stopStorageRead(clear = true)
        if (authenticated && isUnauthorized(error)) {
            val oldEndpoint = endpoint
            val editWarning = if (mutableState.value.edit != null) " The message editor was closed." else ""
            val draftWarning = if (mutableState.value.draft.isNotEmpty()) " The unsent text draft was cleared." else ""
            val queueWarning = if (mutableState.value.files.isNotEmpty() || mutableState.value.preparingFile)
                " The unsent file queue was cleared." else ""
            invalidateSession()
            val removalError = oldEndpoint?.let {
                runCatching { credentials.remove(it.origin) }.exceptionOrNull()
            }
            val destinationWarning = if ((error as FerryApiException).cleanupFailed)
                " The incomplete destination file could not be removed." else ""
            mutableState.update {
                it.copy(
                    phase = ConnectionPhase.SETUP,
                    currentDevice = null, features = ServerFeatures(), reply = null,
                    messages = emptyList(),
                    draft = "",
                    statusMessage = "This device is no longer connected." + destinationWarning + queueWarning + draftWarning + editWarning +
                        (removalError?.let { " Its saved credential could not be removed: ${readable(it)}" } ?: ""),
                )
            }
            return
        }
        mutableState.update {
            it.copy(
                phase = if (authenticated) ConnectionPhase.OFFLINE else ConnectionPhase.SETUP,
                statusMessage = readable(error),
            )
        }
    }

    private fun messageCount(count: Long) = if (count == 1L) "1 message" else "$count messages"

    private fun isUnauthorized(error: Exception): Boolean = error is FerryApiException && error.status == 401
    private fun readable(error: Throwable): String =
        if (error is FerryApiException && error.code == "timeline_not_found") "This timeline no longer exists. Choose another timeline from the menu."
        else error.message?.takeIf { it.isNotBlank() } ?: "Ferry request failed."

    private fun normalizedDeviceName(value: String): String {
        val name = value.trim()
        if (name.isEmpty() || name.toByteArray(Charsets.UTF_8).size > 64 || name.any(Char::isISOControl)) {
            throw IllegalArgumentException("Device name must be 1–64 UTF-8 bytes without control characters.")
        }
        return name
    }

    // ---- Devices ---------------------------------------------------------------------------------
    // The Web Devices page: the server address to join from, and the joined devices with Revoke for
    // the others. Devices are server-wide, so requests use the session endpoint, never a timeline scope.
    // One list or revoke runs at a time. [devicesRequest] names it; a close or a newer operation
    // replaces it, and the generation gate drops a response that outlives the session, timeline or opening.

    private var devicesJob: Job? = null
    private var devicesRequest = 0L
    private var devicesGeneration = -1L

    private fun updateDevices(change: (DevicesPanel) -> DevicesPanel) =
        mutableState.update { s -> s.devices?.let { s.copy(devices = change(it)) } ?: s }

    fun openDevices() {
        val server = endpoint ?: return
        val s = state.value
        if (!active || s.locked || token == null || s.currentDevice == null || s.devices != null || s.access != null ||
            s.viewingFavorites || s.bulkRecall != null) return
        discardCamera(); discardVoice()
        mutableState.update { it.copy(devices = DevicesPanel(address = server.origin)) }
        refreshDevices()
    }

    fun closeDevices() {
        devicesRequest++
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
        val request = ++devicesRequest
        val current = generation
        devicesGeneration = current
        updateDevices(start)
        devicesJob = scope.launch {
            fun live() = current == generation && request == devicesRequest && state.value.devices != null
            try {
                work(::live)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (current == generation && isUnauthorized(error)) handle(error, current, authenticated = true)
                else if (live()) updateDevices { it.copy(error = failure(error)) }
            } finally {
                // Never leave the screen busy: a request outlived by a lock or timeline change says so.
                if (request == devicesRequest) {
                    devicesJob = null
                    updateDevices { it.copy(loading = false, revoking = null, error = if (current != generation) interrupted() else it.error) }
                }
            }
        }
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
    private var recentTurn: Pair<AgentWait, Long>? = null // with its elapsedMillis() at submission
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
        try { notices.store.prefs = next } catch (error: Exception) { settingsNotice(readable(error)); return }
        noticePanel.value = noticePanelFor(next)
        if ((next.agentReplies && !before.agentReplies) || (next.newMessages && !before.newMessages)) promptForNotifications()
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
                        val watched = notificationCatalog(service, server, credential).filter(prefs::watches)
                        if (!live()) break
                        notices.store.retain(server.origin, watched.mapTo(mutableSetOf()) { it.id })
                        val open = state.value.timelineId // Its own feed alerts for it.
                        checkTimelines(service, notices.store, server, credential, watched.filter { it.id != open }, prefs,
                            hidePreview = state.value.lockConfigured, pages = 8, live = { live() }) { if (session()) notices.post(server.origin, it) }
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
        val s = state.value
        val prefs = noticePanel.value.prefs
        if (snapshot) notices.dismiss(s.timelineId)
        if (!prefs.watches(s.timeline)) return
        val previous = notices.store.claim(origin, s.timelineId, head)
        if (previous == null) { notices.store.seed(origin, s.timelineId, head); return }
        if (snapshot || !notices.allowed()) return
        val viewing = windowFocused && active && !s.locked && s.access == null && s.devices == null
        val alerts = rows.filter { it.sequence > previous }.mapNotNull { alertFor(it, s.timeline, prefs, viewing, hidePreview = s.lockConfigured) }
        if (alerts.isNotEmpty()) notices.post(origin, summarize(alerts))
    }

    /** onStart: the open app reads the feeds itself, so a background Agent wait ends. */
    fun enteredForeground() {
        FerryProcess.visible = true
        notices.stopAgentWait()
        if (state.value.currentDevice != null) notices.dismiss(state.value.timelineId) // Back on screen.
        noticePanel.update { noticePanelFor(it.prefs) } // The permission may have changed in system settings.
        reconcileNotifications()
    }

    /** onStop: with this device's Agent turn still queued or working, follow it in a short foreground service.
     * In the open managed timeline its receipts decide; elsewhere, the last turn submitted within 30 minutes. */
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
        notices.startAgentWait(wait.copy(after = notices.store.cursor(server.origin, wait.timeline) ?: wait.after))
    }

    /** Focus of the activity (top resumed on Android 10+); a focused, open timeline is being viewed. */
    internal fun setWindowFocused(value: Boolean) { windowFocused = value }

    /** A tapped notification. Switches through [requestTimeline]: busy work must finish, unsent work asks first. */
    fun openFromNotification(origin: String, timeline: String) {
        if (origin != (endpoint?.origin ?: settings.origin)) return // From a server this app has left.
        noticeTarget = timeline
        noticeOpen?.cancel()
        // Wait for the resumed session, an unlock and the catalog. A newer tap or a disconnect replaces this.
        noticeOpen = scope.launch { state.collect { openNoticeTarget() } }
    }

    private fun openNoticeTarget() {
        val timeline = noticeTarget ?: return
        val s = state.value
        if (!active || s.locked || s.currentDevice == null) return
        val target = s.timelines.find { it.id == timeline } ?: s.timeline.takeIf { it.id == timeline } ?: return
        noticeTarget = null
        noticeOpen?.cancel(); noticeOpen = null
        if (s.devices?.busy == false) closeDevices()
        if (s.access != null && !s.lockBusy && s.integrations.manager == null) closeSettings()
        if (target.id != s.timelineId) requestTimeline(target)
    }

    private fun notificationsDisconnected() {
        noticeOpen?.cancel(); noticeOpen = null; noticeTarget = null; recentTurn = null
        stopNotificationWatch()
        notices.stopAgentWait()
        notices.scheduleChecks(false)
        notices.store.clearCursors()
        notices.dismiss(null) // They would open a server this app has left.
    }
}

/** The Devices screen. [devices] is null until the first list arrives. [confirm] is a revoke awaiting consent. */
data class DevicesPanel(
    val address: String,
    val devices: List<FerryDevice>? = null,
    /** [elapsedRealtime][android.os.SystemClock.elapsedRealtime] when [devices] arrived; last-seen ages grow from it. */
    val listedAt: Long = 0L,
    /** The last periodic read failed; [devices] may be out of date. */
    val refreshError: String? = null,
    val loading: Boolean = false,
    val revoking: String? = null,
    val confirm: FerryDevice? = null,
    val error: String? = null,
) {
    val busy: Boolean get() = loading || revoking != null
}

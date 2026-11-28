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

const val MAX_QUEUED_FILES = 16

data class QueuedFile(val id: Long, val file: SelectedContent, val error: String? = null,
                      val assigned: Boolean = false, val batchId: String? = null)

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
    val recalling: Set<String> = emptySet(),
    val edit: MessageEdit? = null,
    val bulkRecall: BulkRecall? = null,
    val search: ChatSearch? = null,
    val favorites: Favorites = Favorites(),
    val viewingFavorites: Boolean = false,
    val export: ExportPanel? = null,
    val downloadingMessageId: String? = null,
    val statusMessage: String? = null,
    val sendError: String? = null,
    val credentialWarning: String? = null,
    // Decoded attachments by message id. A present-but-null value means the
    // fetch or decode failed and the row keeps its file card rather than
    // retrying on every recomposition.
    val images: Map<String, Bitmap?> = emptyMap(),
) {
    val editTarget: FerryMessage.Text? get() = edit?.let { editor -> messages.find { it.id == editor.id } as? FerryMessage.Text }
    internal val canReadStorage: Boolean get() = display.showStorageIndicator && phase == ConnectionPhase.CONNECTED &&
        activePreviewSurface == PreviewSurface.Timeline && bulkRecall == null && !capturing
    internal val capturing: Boolean get() = voice != null || cameraTicket != null
    internal val captureEligible: Boolean get() = activePreviewSurface == PreviewSurface.Timeline && bulkRecall == null &&
        timelinePage.before != null && !incompatible && !isSending && !preparingFile && files.size < MAX_QUEUED_FILES
    val canAddFiles: Boolean get() = !capturing && !isSending && !preparingFile && files.size < MAX_QUEUED_FILES
    val canSend: Boolean
        get() = !capturing && !isSending && !preparingFile && timelinePage.before != null && !incompatible && phase != ConnectionPhase.SETUP &&
            (files.isNotEmpty() || draft.any { !it.isWhitespace() })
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
    private val latestEdits = mutableMapOf<String, FerryMessage.Text>()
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
    private var playbackJob: Job? = null // owned by the tapped row, not viewModelScope
    private var bulkRecallJob: Job? = null
    private var lockJob: Job? = null
    private var accessJob: Job? = null
    private var photoJob: Job? = null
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
        if (mutableState.value.phase == ConnectionPhase.CONNECTING) invalidateSession()
        mutableState.update { it.copy(serverAddress = value, phase = ConnectionPhase.SETUP, statusMessage = null) }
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
                mutableState.update {
                    it.copy(
                        password = "",
                        phase = ConnectionPhase.CONNECTED,
                        currentDevice = claim.device,
                        credentialWarning = warning,
                    )
                }
                startPolling()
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

    fun stopUploads() {
        mutableState.update { if (it.isSending && it.files.isNotEmpty()) it.copy(stoppingUploads = true) else it }
    }

    override fun onCleared() {
        invalidateSession()
        super.onCleared()
    }

    fun send() {
        val parsed = endpoint ?: return
        val credential = token ?: return
        val snapshot = mutableState.value
        if (!active || snapshot.locked || !snapshot.canSend) return
        if (snapshot.files.isEmpty() && exceedsMessageLimit(snapshot.draft)) {
            rejectDrop("Text exceeds 64 KiB. Shorten it or attach a .txt file. Your draft was kept."); return
        }
        // Assign only new entries: retrying a suffix after adding files cannot merge two sends.
        val newBatch = if (snapshot.files.count { !it.assigned } >= 2) java.util.UUID.randomUUID().toString().replace("-", "") else null
        val queue = snapshot.files.map { if (it.assigned) it else it.copy(assigned = true, batchId = newBatch) }
        val current = generation
        val sentDraftRevision = draftRevision
        mutableState.update { it.copy(files = queue, isSending = true, stoppingUploads = false, sendError = null) }
        sendJob?.cancel()
        sendJob = scope.launch {
            try {
                if (snapshot.files.isEmpty()) {
                    val message = service.sendText(parsed, credential, snapshot.draft)
                    if (current != generation) return@launch
                    mergeMessage(message)
                    if (sentDraftRevision == draftRevision) updateDraft("")
                } else {
                    for (entry in queue) {
                        if (current != generation) return@launch
                        if (mutableState.value.stoppingUploads) {
                            mutableState.update { it.copy(sendError = "Stopped. ${it.files.size} file(s) still queued.") }
                            break
                        }
                        val message = service.sendFile(parsed, credential, entry.file, entry.batchId)
                        if (current != generation) return@launch
                        mergeMessage(message)
                        mutableState.update { it.copy(files = it.files.filterNot { file -> file.id == entry.id }) }
                        entry.file.droppedFile?.close()
                    }
                }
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
                if (current == generation) mutableState.update { it.copy(isSending = false, stoppingUploads = false) }
            }
        }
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
        val parsed = endpoint ?: return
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
        val parsed = endpoint ?: return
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
        val parsed = endpoint ?: return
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
    }

    private fun FerryUiState.owns(surface: PreviewSurface, message: FerryMessage): Boolean = activePreviewSurface == surface && when (surface) {
        PreviewSurface.Timeline -> message in messages
        PreviewSurface.Favorites -> message in favoriteRows
        PreviewSurface.Search -> message in search?.hits.orEmpty() // Search already invalidates recalled and superseded versions.
    }

    /** Only a tap enters this scope. Losing the row, foreground or session disposes both the
     * ticket POST and native player; neither the URL nor player belongs in saved UI state. */
    internal suspend fun playAttachment(message: FerryMessage.File, surface: PreviewSurface, visible: () -> Boolean,
                                        play: suspend (String) -> Unit): Unit = coroutineScope {
        val current = generation
        fun allowed(s: FerryUiState) = active && generation == current && s.bulkRecall == null && message.id !in s.recalling && s.owns(surface, message)
        if (!visible() || !allowed(state.value) || message.file.playbackKind == null) return@coroutineScope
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

    private suspend fun <T> loadLinkPart(memory: PreviewMemory<T>, message: FerryMessage.Text, url: String,
        surface: PreviewSurface, visible: () -> Boolean, fetch: suspend (MessageLink, () -> Boolean) -> T): T? {
        val current = generation
        val link = messageLinks(message.text).firstOrNull { it.url == url } ?: throw CancellationException("Link changed")
        fun live() = active && current == generation && visible() && state.value.let {
            link.enabled(it.display) && message.id !in it.recalling && it.owns(surface, message)
        }
        return memory.load(message, url, ::live) { fetch(link, ::live) }
    }

    internal suspend fun loadLinkPreview(message: FerryMessage.Text, url: String, surface: PreviewSurface = PreviewSurface.Timeline,
        visible: () -> Boolean = { true }): LinkPreview? {
        val current = generation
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

    // Fetches one image attachment. A message that already resolved -- decoded
    // or failed -- is never fetched again, and a response that outlives its
    // session is dropped instead of entering the timeline that replaced it.
    internal suspend fun loadImage(message: FerryMessage.File, surface: PreviewSurface = PreviewSurface.Timeline) {
        val current = generation
        fun live() = active && current == generation && state.value.owns(surface, message)
        if (!live() || !message.file.canPreviewInline) return
        val parsed = endpoint ?: return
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

    fun download(file: FerryFile, messageId: String, destinationUri: String) {
        val parsed = endpoint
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
        mutableState.update { it.copy(downloadingMessageId = messageId, sendError = null) }
        downloadJob = scope.launch {
            try {
                service.download(parsed, credential, file, destinationUri)
                if (current == generation) mutableState.update { it.copy(statusMessage = "Saved ${file.name}") }
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                if (current == generation) {
                    if (isUnauthorized(error)) handle(error, current, authenticated = true)
                    else mutableState.update { it.copy(sendError = readable(error)) }
                }
            } finally {
                if (current == generation) mutableState.update { it.copy(downloadingMessageId = null) }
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
        val server = endpoint ?: return@coroutineScope false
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

    private fun mergeOriginal(member: FerryMessage, target: FerryMessage?) {
        if (target == null || target.id != member.id || target.sequence != member.sequence || member.id in retracted) {
            removeMessage(member.id)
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
        val parsed = endpoint ?: return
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
                val rows = applyRows(page.rows.messages, addToChat = kind == History.TIMELINE)
                applyStars(page.rows.favoriteChanges)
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
        val parsed = endpoint ?: return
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

    fun openSearch() {
        val state = mutableState.value
        if (!active || state.timelinePage.before == null || state.incompatible || state.currentDevice == null || state.viewingFavorites || state.search != null || state.edit != null || state.bulkRecall != null || state.export != null) return
        discardCamera(); discardVoice()
        mutableState.update { it.copy(search = ChatSearch()) }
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
        mutableState.update { it.withSearch(ChatSearch(query)) }
    }

    private fun <T> searchRequest(panel: ChatSearch, fetch: suspend (ServerEndpoint, String) -> T,
                                  apply: (T, ChatSearch, Long) -> Unit) {
        val parsed = endpoint ?: return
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
        val start = if (more) panel else ChatSearch(panel.query)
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

    fun disconnect() {
        val removalError = endpoint?.let {
            runCatching { credentials.remove(it.origin) }.exceptionOrNull()
        }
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
        auxiliary.toList().forEach { it.cancel() }; auxiliary.clear()
        if (state.value.preparingFile) cancelPreparation()
        mutableState.update { s -> s.copy(locked = s.locked || !keepOpening, password = "", lockError = null, lockBusy = false,
            pasteOffer = null, edit = null, bulkRecall = null, recalling = emptySet(), search = null,
            favorites = s.favorites.copy(pending = emptySet()), access = s.access?.copy(busy = false, required = null),
            settingsMessage = null, isSending = false, stoppingUploads = false, downloadingMessageId = null,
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
            settings.display = value
            if (!value.showStorageIndicator) stopStorageRead(clear = true)
            mutableState.update { it.copy(display = value, settingsMessage = null) }
        } catch (error: Exception) { settingsNotice(readable(error)) }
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
    }
    fun closeSettings() {
        accessJob?.cancel(); photoJob?.cancel(); lockJob?.cancel()
        mutableState.update { it.copy(access = null, settingsMessage = null, lockBusy = false, lockError = null) }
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

    internal fun startPicker(kind: PickKind, message: FerryMessage.File?): Boolean {
        if (!active || state.value.locked || state.value.capturing || pick != null) return false
        val ticket = when (kind) {
            PickKind.Photos, PickKind.Files -> beginFilePick()
            PickKind.Folder -> beginExportPick() ?: return false
            else -> null
        }
        pick = PickRequest(kind, ticket, message); return true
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
                currentDevice = null,
                messages = emptyList(),
                files = emptyList(),
                draft = "",
                isSending = false,
                downloadingMessageId = null,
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
        mutableState.update { it.copy(pasteOffer = null) }
        cancelFavoriteWrites()
        favoriteLookup?.cancel(); favoriteLookup = null
        for (kind in pageJobs.keys.toList()) cancelPage(kind)
        latestEdits.clear()
        mutableState.update { it.copy(favorites = Favorites(), viewingFavorites = false, timelinePage = PagePosition(),
            favoriteRows = emptyList(), favoritePage = PagePosition(), incompatible = false) }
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
        mutableState.update { it.copy(images = emptyMap(), recalling = emptySet(), edit = null, bulkRecall = null, isSending = false, stoppingUploads = false) }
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
        if (!active || state.value.locked || pollJob != null || endpoint == null || token == null) return
        val current = generation
        pollJob = scope.launch {
            while (current == generation) {
                val more = refresh(current)
                if (state.value.incompatible) return@launch
                readStorageIfDue()
                if (more) yield() else delay(2_000)
            }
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
                        val device = service.session(parsed, credential)
                        if (current != generation) return@launch
                        mutableState.update { it.copy(phase = ConnectionPhase.CONNECTED, currentDevice = device, statusMessage = null) }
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
        if (!active || state.value.locked || current != generation) return false
        val parsed = endpoint ?: return false
        val credential = token ?: return false
        val request = ++pollRevision
        val afterFavorite = mutableState.value.favorites.pollCursor
        try {
            if (state.value.timelinePage.before == null) {
                val snapshot = service.history(parsed, credential, History.TIMELINE)
                if (current != generation || request != pollRevision) return false
                cursor = snapshot.nextCursor
                retractionCursor = snapshot.nextRetractionCursor
                editCursor = snapshot.nextEditCursor
                applyRows(snapshot.rows.messages, addToChat = true)
                applyStars(snapshot.rows.favoriteChanges)
                mutableState.update { it.copy(timelinePage = PagePosition(snapshot.rows.nextBefore), phase = ConnectionPhase.CONNECTED,
                    favorites = it.favorites.copy(pollCursor = snapshot.nextFavoriteCursor), statusMessage = null) }
                return true
            }
            val page = service.messages(parsed, credential, cursor, retractionCursor, editCursor, afterFavorite)
            if (current != generation || request != pollRevision) return false
            val previousCursor = cursor
            val previousRetractionCursor = retractionCursor
            val previousEditCursor = editCursor
            val next = page.nextFavoriteCursor ?: throw PagingUnavailable()
            page.retractedIds.forEach(::removeMessage)
            applyRows(page.messages, addToChat = true)
            applyRows(page.editedMessages, addToChat = false)
            cursor = maxOf(cursor, page.nextCursor)
            retractionCursor = maxOf(retractionCursor, page.nextRetractionCursor)
            editCursor = maxOf(editCursor, page.nextEditCursor)
            val more = (page.messages.size == FerryJson.MESSAGE_PAGE_LIMIT && cursor > previousCursor) ||
                (page.retractedIds.size == FerryJson.MESSAGE_PAGE_LIMIT && retractionCursor > previousRetractionCursor) ||
                (page.editedMessages.size == FerryJson.MESSAGE_PAGE_LIMIT && editCursor > previousEditCursor) ||
                (page.favoriteChanges.size == FerryJson.MESSAGE_PAGE_LIMIT && afterFavorite != null && next > afterFavorite)
            val unknownStar = applyStars(page.favoriteChanges)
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

    private fun applyRows(rows: List<FerryMessage>, addToChat: Boolean): List<FerryMessage> {
        val updates = rows.filter { it.id !in retracted }.associateByTo(linkedMapOf()) { it.id }
        if (updates.isEmpty()) return emptyList()
        fun prefer(row: FerryMessage?) {
            if (row !is FerryMessage.Text) return
            val old = updates[row.id] as? FerryMessage.Text ?: return
            if (row.editSequence > old.editSequence) updates[row.id] = row
        }
        val s = state.value
        updates.keys.forEach { prefer(latestEdits[it]) }
        s.messages.forEach(::prefer); s.favoriteRows.forEach(::prefer); s.search?.hits?.forEach(::prefer)
        val edited = updates.values.filterIsInstance<FerryMessage.Text>().filter { it.editSequence > 0 }
        for (row in edited) if (pageJobs.isNotEmpty() || s.search?.busy == true || row.sequence > cursor) latestEdits[row.id] = row
        val messages = if (addToChat) (updates.values + s.messages).distinctBy { it.id }.sortedBy { it.sequence }
            else if (edited.isEmpty()) s.messages else s.messages.map { updates[it.id] ?: it }
        val favorites = if (edited.isEmpty()) s.favoriteRows else s.favoriteRows.map { updates[it.id] ?: it }
        val search = edited.fold(s.search) { panel, row -> panel?.invalidate(row.id, row.editSequence) }
        mutableState.update { it.copy(messages = messages, search = search, favoriteRows = favorites) }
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
                    currentDevice = null,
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

    private fun isUnauthorized(error: Exception): Boolean = error is FerryApiException && error.status == 401
    private fun readable(error: Throwable): String = error.message?.takeIf { it.isNotBlank() } ?: "Ferry request failed."

    private fun normalizedDeviceName(value: String): String {
        val name = value.trim()
        if (name.isEmpty() || name.toByteArray(Charsets.UTF_8).size > 64 || name.any(Char::isISOControl)) {
            throw IllegalArgumentException("Device name must be 1–64 UTF-8 bytes without control characters.")
        }
        return name
    }
}

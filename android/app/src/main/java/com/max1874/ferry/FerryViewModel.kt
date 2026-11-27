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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    val messages: List<FerryMessage> = emptyList(),
    val files: List<QueuedFile> = emptyList(),
    val stoppingUploads: Boolean = false,
    val preparingFile: Boolean = false,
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
    val canAddFiles: Boolean get() = !isSending && !preparingFile && files.size < MAX_QUEUED_FILES
    val canSend: Boolean
        get() = !isSending && !preparingFile && phase != ConnectionPhase.SETUP &&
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
    private var searchRevision = 0L
    private val retracted = mutableSetOf<String>()
    private var generation = 0L
    private var draftRevision = 0L
    private var fileRevision = 0L
    private var nextFileId = 0L
    private var pickerTicket: String? = null
    private var selectionJob: Job? = null
    private var dragGrant: Closeable? = null
    private var sessionJob: Job? = null
    private var restoreJob: Job? = null
    private var pollJob: Job? = null
    private var pollRevision = 0L
    private val favoriteJobs = mutableMapOf<String, Job>()
    private var sendJob: Job? = null
    private var exportJob: Job? = null
    private var downloadJob: Job? = null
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
                refresh(current)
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
        if (bytes.size > FerryJson.MAX_FILE_BYTES) { rejectDrop("Text exceeds the file limit. Nothing queued."); return }
        val file = SelectedContent("", "Pasted text.txt", "text/plain", bytes.size.toLong(), bytes)
        mutableState.update { it.copy(files = it.files + QueuedFile(++nextFileId, file), sendError = null) }
    }

    fun rejectDrop(reason: String): Boolean {
        mutableState.update { it.copy(sendError = reason) }
        return false
    }

    private fun canPrepare(count: Int): Boolean {
        val state = mutableState.value
        if (!active || state.locked || state.access != null || state.currentDevice == null || state.viewingFavorites || state.bulkRecall != null || state.edit != null) return false
        if (state.isSending || state.preparingFile) return rejectDrop("Wait for the current operation to finish. No files added.")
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
        if (state.isSending || state.preparingFile) return
        val entry = state.files.find { it.id == id } ?: return
        mutableState.update { it.copy(files = it.files.filterNot { file -> file.id == id }, sendError = null) }
        entry.file.droppedFile?.close()
    }

    fun clearFiles() {
        if (mutableState.value.isSending) return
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
        if (message == null || state.currentDevice == null || state.bulkRecall != null || state.edit != null || id in state.recalling) state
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
        if (it.messages.isEmpty() || it.recalling.isNotEmpty() || it.edit != null || it.bulkRecall != null || it.isSending || it.preparingFile) it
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
            state.copy(messages = messages, images = state.images - id, favorites = state.favorites.remove(id), search = search, bulkRecall = batch, edit = state.edit?.takeUnless { it.id == id })
        }
    }

    private fun FerryUiState.owns(surface: PreviewSurface, message: FerryMessage): Boolean = activePreviewSurface == surface && when (surface) {
        PreviewSurface.Timeline -> message in messages
        PreviewSurface.Favorites -> favorites.starred(message.id) && message in messages
        PreviewSurface.Search -> message in search?.hits.orEmpty() // Search already invalidates recalled and superseded versions.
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

    fun openFavorites() = mutableState.update { state ->
        if (!active || state.currentDevice == null || state.search != null || state.edit != null || state.bulkRecall != null || state.export != null) state
        else state.copy(viewingFavorites = true)
    }

    fun closeFavorites() = mutableState.update { it.copy(viewingFavorites = false) }

    fun setFavorite(id: String, favorite: Boolean) {
        val parsed = endpoint ?: return
        val credential = token ?: return
        val state = mutableState.value
        val stars = state.favorites
        if (!active || state.locked || !stars.canSet(id) || favorite == stars.starred(id) || id in state.recalling ||
            state.messages.none { it.id == id }) return
        val current = generation
        val base = stars.versions[id]?.sequence
        mutableState.update { it.copy(favorites = stars.copy(pending = stars.pending + id, errors = stars.errors - id)) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            fun live() = current == generation && favoriteJobs[id] === owner && id !in retracted
            try {
                val change = service.setFavorite(parsed, credential, id, favorite)
                if (live()) mutableState.update { it.copy(favorites = it.favorites.merge(change)) }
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
        if (!active || state.currentDevice == null || state.viewingFavorites || state.search != null || state.edit != null || state.bulkRecall != null || state.export != null) return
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
                if (current != generation) return@launch
                if (isUnauthorized(error)) handle(error, current, authenticated = true)
                else if (request == searchRevision) mutableState.update { it.copy(search = it.search?.copy(
                    loading = false, locating = null, error = readable(error))) }
            }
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
            val messages = mutableState.value.messages
            val hits = page.messages.filter { row -> row.id !in retracted && !(row is FerryMessage.Text &&
                messages.any { it is FerryMessage.Text && it.id == row.id && it.editSequence > row.editSequence })
            }
            mutableState.update { it.copy(search = live.copy(hits = (live.hits + hits).distinctBy { hit -> hit.id },
                nextBefore = page.nextBefore, loading = false, searched = true, changed = live.changed || hits.size < page.messages.size)) }
        }
    }

    fun goToSearchHit(hit: FerryMessage) {
        val panel = mutableState.value.search ?: return
        if (panel.busy || hit !in panel.hits) return
        // Fetch the current original even when the poller has not reached it yet. This targeted read
        // must not advance the poller's cursors: the intervening messages and changes still matter.
        searchRequest(panel.copy(locating = hit.id, error = null), { server, credential ->
            service.messages(server, credential, hit.sequence - 1, retractionCursor, editCursor)
        }) { page, _, request ->
            page.retractedIds.forEach(::removeMessage)
            val target = page.messages.firstOrNull { it.id == hit.id && it.sequence == hit.sequence }
            if (target == null || hit.id in retracted) {
                removeMessage(hit.id)
                throw FerryProtocolException("That message is no longer available.")
            }
            page.messages.forEach(::mergeMessage)
            page.editedMessages.forEach(::mergeMessage)
            mutableState.update { it.copy(search = it.search?.copy(locating = null, jump = SearchJump(hit.id, request))) }
        }
    }

    fun finishSearchJump(jump: SearchJump) {
        if (mutableState.value.search?.jump == jump) closeSearch()
    }

    fun openExport() {
        val origin = endpoint?.origin ?: return
        if (!active || token == null || mutableState.value.export != null) return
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
        if (value) {
            if (!state.value.lockConfigured && hasOpeningLock()) {
                mutableState.update { it.copy(lockConfigured = true) }; sealOpening(keepOpening = false)
            }
            if (state.value.locked) return
            finishPickerIfReady()
            if (token != null && mutableState.value.currentDevice == null) startRestoring()
            else if (mutableState.value.phase in setOf(ConnectionPhase.CONNECTED, ConnectionPhase.OFFLINE)) startPolling()
        } else {
            if (mutableState.value.search?.busy == true) {
                cancelSearchRequest()
                mutableState.update { it.copy(search = it.search?.copy(loading = false, locating = null, error = "Search interrupted. Try again.")) }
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
        generation++; pollRevision++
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
        if (!active || state.value.locked || pick != null) return false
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
        generation++
        metadata.clear(); videoImages.clear()
        pick = null; pickUris = null
        auxiliary.toList().forEach { it.cancel() }; auxiliary.clear()
        closeSettings()
        mutableState.update { it.copy(pasteOffer = null) }
        cancelFavoriteWrites()
        mutableState.update { it.copy(favorites = Favorites(), viewingFavorites = false) }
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

    private fun startPolling() {
        if (!active || state.value.locked || pollJob != null || endpoint == null || token == null) return
        val current = generation
        pollJob = scope.launch {
            while (current == generation) {
                if (refresh(current)) yield() else delay(2_000)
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
        if (!active || state.value.locked || current != generation) return false
        val parsed = endpoint ?: return false
        val credential = token ?: return false
        val request = ++pollRevision
        val afterFavorite = mutableState.value.favorites.pollCursor
        try {
            val page = service.messages(parsed, credential, cursor, retractionCursor, editCursor, afterFavorite)
            if (current != generation || request != pollRevision) return false
            val previousCursor = cursor
            val previousRetractionCursor = retractionCursor
            val previousEditCursor = editCursor
            page.retractedIds.forEach(::removeMessage)
            page.messages.forEach(::mergeMessage)
            page.editedMessages.forEach(::mergeMessage)
            cursor = maxOf(cursor, page.nextCursor)
            retractionCursor = maxOf(retractionCursor, page.nextRetractionCursor)
            editCursor = maxOf(editCursor, page.nextEditCursor)
            val next = page.nextFavoriteCursor
            val more = (page.messages.size == FerryJson.MESSAGE_PAGE_LIMIT && cursor > previousCursor) ||
                (page.retractedIds.size == FerryJson.MESSAGE_PAGE_LIMIT && retractionCursor > previousRetractionCursor) ||
                (page.editedMessages.size == FerryJson.MESSAGE_PAGE_LIMIT && editCursor > previousEditCursor) ||
                (page.favoriteChanges.size == FerryJson.MESSAGE_PAGE_LIMIT && next != null && afterFavorite != null && next > afterFavorite)
            if (next == null && afterFavorite != null) cancelFavoriteWrites()
            mutableState.update { s ->
                val favorites = if (next == null) Favorites(pollCursor = null) else {
                    page.favoriteChanges.fold(s.favorites) { f, change -> if (change.id in retracted) f else f.merge(change) }
                        .copy(pollCursor = maxOf(next, afterFavorite ?: 0), caughtUp = s.favorites.caughtUp || !more)
                }
                s.copy(favorites = favorites, phase = ConnectionPhase.CONNECTED, statusMessage = null)
            }
            return more
        } catch (_: CancellationException) {
            return false
        } catch (error: Exception) {
            if (request == pollRevision) handle(error, current, authenticated = true)
            return false
        }
    }

    private fun mergeMessage(message: FerryMessage) {
        if (message.id in retracted) return
        mutableState.update { previous ->
            val search = if (message is FerryMessage.Text) previous.search?.invalidate(message.id, message.editSequence) else previous.search
            val state = if (search === previous.search) previous else previous.copy(search = search)
            val index = state.messages.indexOfFirst { it.id == message.id }
            if (index < 0) state.copy(messages = (state.messages + message).sortedBy { it.sequence })
            else {
                val old = state.messages[index]
                if (old is FerryMessage.Text && message is FerryMessage.Text && message.editSequence > old.editSequence) {
                    val rows = state.messages.toMutableList()
                    rows[index] = old.copy(text = message.text, editSequence = message.editSequence, editedBy = message.editedBy)
                    state.copy(messages = rows)
                } else state
            }
        }
    }

    private fun handle(error: Exception, current: Long, authenticated: Boolean) {
        if (current != generation || error is CancellationException) return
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

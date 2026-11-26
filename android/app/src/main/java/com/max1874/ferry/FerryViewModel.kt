package com.max1874.ferry

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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

data class FerryUiState(
    val serverAddress: String = "",
    val deviceName: String,
    val password: String = "",
    val draft: String = "",
    val phase: ConnectionPhase = ConnectionPhase.SETUP,
    val currentDevice: FerryDevice? = null,
    val messages: List<FerryMessage> = emptyList(),
    val selectedFile: SelectedContent? = null,
    val preparingFile: Boolean = false,
    val isSending: Boolean = false,
    val recalling: Set<String> = emptySet(),
    val bulkRecall: BulkRecall? = null,
    val downloadingMessageId: String? = null,
    val statusMessage: String? = null,
    val sendError: String? = null,
    val credentialWarning: String? = null,
    // Decoded attachments by message id. A present-but-null value means the
    // fetch or decode failed and the row keeps its file card rather than
    // retrying on every recomposition.
    val images: Map<String, Bitmap?> = emptyMap(),
) {
    val sendingDrop: Boolean get() = isSending && selectedFile?.droppedFile != null
    val canSend: Boolean
        get() = !isSending && !preparingFile && phase != ConnectionPhase.SETUP &&
            (selectedFile != null || draft.any { !it.isWhitespace() })
}

class FerryViewModel(
    private val service: FerryService,
    private val credentials: CredentialStore,
    private val settings: SettingsStore,
    private val contentStore: ContentStore,
    defaultDeviceName: String,
    private val externalScope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val mutableState = MutableStateFlow(
        FerryUiState(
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
    private val retracted = mutableSetOf<String>()
    private var generation = 0L
    private var draftRevision = 0L
    private var fileRevision = 0L
    private var selectionJob: Job? = null
    private var dragGrant: Closeable? = null
    private var sessionJob: Job? = null
    private var restoreJob: Job? = null
    private var pollJob: Job? = null
    private var sendJob: Job? = null
    private var downloadJob: Job? = null
    private var bulkRecallJob: Job? = null
    private val loadingImages = mutableSetOf<String>()
    private var active = true
    private var started = false

    fun start() {
        if (started) return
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

    fun selectContent(uri: String) = choose { contentStore.describe(uri) }

    /**
     * An image pasted into the message field takes the same single attachment
     * slot as a picked file; only its bytes are read at once. A provider that
     * reports no type falls back to the one the clip declared, so the image is
     * still previewed instead of arriving as bytes.
     */
    fun pasteContent(uri: String, declaredType: String? = null) = choose {
        val file = contentStore.snapshot(uri)
        if (declaredType != null && !file.mediaType.startsWith("image/")) file.copy(mediaType = declaredType) else file
    }

    fun rejectDrop(reason: String): Boolean {
        mutableState.update { it.copy(sendError = reason) }
        return false
    }

    fun dropContent(uri: String, cacheDir: File, acquireGrant: () -> Closeable?): Boolean {
        val state = mutableState.value
        if (!active || state.currentDevice == null || state.bulkRecall != null) return false
        if (state.isSending) return rejectDrop("Wait for the current send to finish.")
        if (state.preparingFile) return rejectDrop("Wait for the current file to finish preparing.")
        if (state.selectedFile != null) return rejectDrop("Remove the current attachment before dropping another file.")
        val grant = try { acquireGrant() } catch (_: SecurityException) { null }
            ?: return rejectDrop("Ferry did not receive permission to read the dropped file.")
        choose(grant) { contentStore.stageDrop(uri, cacheDir) }
        return true
    }

    private fun choose(grant: Closeable? = null, read: suspend () -> SelectedContent) {
        if (mutableState.value.sendingDrop) return
        cancelPreparation()
        val current = generation
        val selection = fileRevision
        dragGrant = grant
        mutableState.update { it.copy(preparingFile = true, sendError = null) }
        selectionJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var pending: SelectedContent? = null
            try {
                // Assign inside the IO block: cancellation on dispatch back to main must not lose a new descriptor.
                withContext(ioDispatcher) { pending = read() }
                val file = checkNotNull(pending)
                if (current != generation || selection != fileRevision) return@launch
                if (file.size != null && (file.size < 0 || file.size > FerryJson.MAX_FILE_BYTES)) {
                    throw FerryApiException(413, "payload_too_large", "Files must be 64 MB or smaller.")
                }
                mutableState.value.selectedFile?.droppedFile?.close()
                mutableState.update { it.copy(selectedFile = file, sendError = null) }
                pending = null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (current == generation && selection == fileRevision) {
                    mutableState.update { it.copy(sendError = readable(error)) }
                }
            } finally {
                pending?.droppedFile?.close()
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
        mutableState.update { it.copy(preparingFile = false) }
    }

    fun cancelPendingDrop() {
        if (dragGrant == null) return
        cancelPreparation()
        rejectDrop("File preparation was interrupted. Drop the file again.")
    }

    fun clearSelectedFile() {
        if (mutableState.value.sendingDrop) return
        discardSelection()
    }

    private fun discardSelection() {
        cancelPreparation()
        mutableState.value.selectedFile?.droppedFile?.close()
        mutableState.update { it.copy(selectedFile = null) }
    }

    override fun onCleared() {
        discardSelection()
        super.onCleared()
    }

    fun send() {
        val parsed = endpoint ?: return
        val credential = token ?: return
        val snapshot = mutableState.value
        if (!snapshot.canSend) return
        val current = generation
        val sentDraftRevision = draftRevision
        val sentFileRevision = fileRevision
        mutableState.update { it.copy(isSending = true, sendError = null) }
        sendJob?.cancel()
        sendJob = scope.launch {
            try {
                val message = snapshot.selectedFile?.let { service.sendFile(parsed, credential, it) }
                    ?: service.sendText(parsed, credential, snapshot.draft)
                if (current != generation) return@launch
                append(message)
                mutableState.update {
                    it.copy(
                        draft = if (sentDraftRevision == draftRevision && snapshot.selectedFile == null) "" else it.draft,
                        selectedFile = if (sentFileRevision == fileRevision && snapshot.selectedFile != null) null else it.selectedFile,
                    )
                }
                if (sentDraftRevision == draftRevision && snapshot.selectedFile == null) draftRevision++
                if (sentFileRevision == fileRevision && snapshot.selectedFile != null) {
                    fileRevision++
                    snapshot.selectedFile.droppedFile?.close()
                }
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                if (current == generation) {
                    if (isUnauthorized(error)) handle(error, current, authenticated = true)
                    else mutableState.update { it.copy(sendError = readable(error)) }
                }
            } finally {
                if (current == generation) mutableState.update { it.copy(isSending = false) }
            }
        }
    }

    fun recall(message: FerryMessage) {
        val parsed = endpoint ?: return
        val credential = token ?: return
        if (mutableState.value.bulkRecall != null || message.id in mutableState.value.recalling) return
        val current = generation
        mutableState.update { it.copy(recalling = it.recalling + message.id, sendError = null) }
        scope.launch {
            try {
                service.retract(parsed, credential, message.id)
                if (current == generation) removeMessage(message.id)
            } catch (_: CancellationException) {
                return@launch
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
        if (it.messages.isEmpty() || it.recalling.isNotEmpty() || it.bulkRecall != null) it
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
        if (batch.phase != BulkRecallPhase.CONFIRMING || batch.selectedIds.isEmpty()) return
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
        mutableState.update { state ->
            val messages = state.messages.filterNot { it.id == id }
            val batch = state.bulkRecall?.let {
                val ids = it.selectedIds - id
                if (!it.busy && (messages.isEmpty() || (id in it.selectedIds && ids.isEmpty()))) null
                else it.copy(selectedIds = ids, failures = it.failures - id)
            }
            state.copy(messages = messages, images = state.images - id, bulkRecall = batch)
        }
    }

    // Fetches one image attachment. A message that already resolved -- decoded
    // or failed -- is never fetched again, and a response that outlives its
    // session is dropped instead of entering the timeline that replaced it.
    fun loadImage(message: FerryMessage.File) {
        if (!message.file.mediaType.startsWith("image/")) return
        val parsed = endpoint ?: return
        val credential = token ?: return
        if (mutableState.value.images.containsKey(message.id)) return
        if (!loadingImages.add(message.id)) return
        val current = generation
        scope.launch {
            val decoded = try {
                val bytes = service.attachment(parsed, credential, message.file)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                null
            }
            loadingImages.remove(message.id)
            if (current != generation || message.id in retracted) return@launch
            mutableState.update { it.copy(images = it.images + (message.id to decoded)) }
        }
    }

    fun download(file: FerryFile, messageId: String, destinationUri: String) {
        val parsed = endpoint
        val credential = token
        if (parsed == null || credential == null) {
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

    fun disconnect() {
        val removalError = endpoint?.let {
            runCatching { credentials.remove(it.origin) }.exceptionOrNull()
        }
        invalidateSession()
        mutableState.update {
            FerryUiState(
                serverAddress = it.serverAddress,
                deviceName = it.deviceName,
                statusMessage = removalError?.let {
                    "Disconnected for now, but the saved credential could not be removed: ${readable(it)}"
                },
            )
        }
    }

    fun setActive(value: Boolean) {
        active = value
        if (value) {
            if (token != null && mutableState.value.currentDevice == null) startRestoring()
            else if (mutableState.value.phase in setOf(ConnectionPhase.CONNECTED, ConnectionPhase.OFFLINE)) startPolling()
        } else {
            if (mutableState.value.bulkRecall?.busy == true) cancelBulkRecall()
            restoreJob?.cancel(); restoreJob = null
            pollJob?.cancel(); pollJob = null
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
                selectedFile = null,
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
        sessionJob?.cancel(); sessionJob = null
        restoreJob?.cancel(); restoreJob = null
        pollJob?.cancel(); pollJob = null
        sendJob?.cancel(); sendJob = null
        downloadJob?.cancel(); downloadJob = null
        bulkRecallJob?.cancel(); bulkRecallJob = null
        discardSelection()
        endpoint = null
        token = null
        cursor = 0
        retractionCursor = 0
        retracted.clear()
        loadingImages.clear()
        mutableState.update { it.copy(images = emptyMap(), recalling = emptySet(), bulkRecall = null) }
    }

    private fun startPolling() {
        if (!active || pollJob != null || endpoint == null || token == null) return
        val current = generation
        pollJob = scope.launch {
            while (current == generation) {
                if (refresh(current)) yield() else delay(2_000)
            }
        }
    }

    private fun startRestoring() {
        if (!active || restoreJob != null || endpoint == null || token == null) return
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
        val parsed = endpoint ?: return false
        val credential = token ?: return false
        try {
            val page = service.messages(parsed, credential, cursor, retractionCursor)
            if (current != generation) return false
            val previousCursor = cursor
            val previousRetractionCursor = retractionCursor
            page.retractedIds.forEach(::removeMessage)
            page.messages.forEach(::append)
            cursor = maxOf(cursor, page.nextCursor)
            retractionCursor = page.nextRetractionCursor
            mutableState.update { it.copy(phase = ConnectionPhase.CONNECTED, statusMessage = null) }
            return (page.messages.size == FerryJson.MESSAGE_PAGE_LIMIT && cursor > previousCursor) ||
                (page.retractedIds.size == FerryJson.MESSAGE_PAGE_LIMIT && retractionCursor > previousRetractionCursor)
        } catch (_: CancellationException) {
            return false
        } catch (error: Exception) {
            handle(error, current, authenticated = true)
            return false
        }
    }

    private fun append(message: FerryMessage) {
        if (message.id in retracted) return
        mutableState.update { state ->
            if (state.messages.any { it.id == message.id }) state
            else state.copy(messages = (state.messages + message).sortedBy { it.sequence })
        }
    }

    private fun handle(error: Exception, current: Long, authenticated: Boolean) {
        if (current != generation || error is CancellationException) return
        if (authenticated && isUnauthorized(error)) {
            val oldEndpoint = endpoint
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
                    statusMessage = "This device is no longer connected." + destinationWarning +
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

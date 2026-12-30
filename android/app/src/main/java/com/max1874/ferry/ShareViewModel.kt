package com.max1874.ferry

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface ShareState {
    data class Locked(val checking: Boolean = false, val error: String? = null) : ShareState
    data object Preparing : ShareState
    data class Review(val origin: String, val files: List<String>, val text: String?,
                      val timelines: List<TimelineInfo>, val target: TimelineInfo? = null,
                      val expiresIn: Long? = null) : ShareState
    data class Sending(val target: TimelineInfo, val progress: UploadProgress? = null) : ShareState
    /** [closes] when everything arrived and there is nothing else to read. */
    data class Result(val message: String, val sent: Boolean = false, val closes: Boolean = false) : ShareState
}

/** An independent, foreground-only transaction. Never opens, edits or submits a timeline's composer. */
internal class ShareViewModel(
    private val settings: SettingsStore,
    private val credentials: CredentialStore,
    private val service: FerryService,
    private val content: ContentStore,
    private val cache: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    testScope: CoroutineScope? = null,
) : ViewModel() {
    private val scope = testScope ?: viewModelScope
    private val mutable = MutableStateFlow<ShareState>(ShareState.Preparing)
    val state = mutable.asStateFlow()
    private var task: Job? = null
    private var input: IncomingShare? = null
    private var lock: String? = null
    private var token: String? = null
    private var limit = 0L
    private var files = emptyList<SelectedContent>()
    private val receiptIds = mutableSetOf<String>()
    private val confirmed get() = receiptIds.size
    private var downgraded = 0
    private var attempted = false
    private var closed = false
    var started = false
        private set
    var protectScreen = true
        private set

    fun start(request: ShareInput) {
        if (closed || started) return
        started = true
        val share = when (request) {
            is IncomingShare -> request
            is RejectedShare -> {
                mutable.value = ShareState.Result(request.reason)
                return
            }
        }
        input = share
        try {
            lock = settings.read()
            protectScreen = lock != null
            if (lock != null) mutable.value = ShareState.Locked() else prepare(share)
        } catch (_: Exception) {
            mutable.value = ShareState.Result("Could not read the local app lock. Open FerryDrop and try again.")
        }
    }

    fun unlock(password: String) {
        val record = lock ?: return
        val share = input ?: return
        val current = mutable.value as? ShareState.Locked ?: return
        if (closed || current.checking) return
        mutable.value = ShareState.Locked(checking = true)
        task = scope.launch {
            val valid = try {
                withContext(io) { OpeningPassword.verify(record, password) && settings.read() == record }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            ensureActive()
            if (valid) prepare(share)
            else mutable.value = ShareState.Locked(error = "Incorrect local password or unreadable lock.")
        }
    }

    private fun prepare(share: IncomingShare) {
        mutable.value = ShareState.Preparing
        task = scope.launch {
            val pending = mutableListOf<SelectedContent>()
            var failure = "Open FerryDrop and connect to a server before sharing."
            try {
                val server = ServerEndpoint.parse(checkNotNull(settings.origin))
                val credential = checkNotNull(credentials.token(server.origin))
                failure = "Could not load timelines. Check your connection in FerryDrop and share again."
                val session = service.sessionInfo(server, credential)
                val catalog = service.timelines(server, credential).filterNot { it.protected }
                check(catalog.isNotEmpty())
                failure = "Could not read the shared files. Share them again from the source app."
                // The caller's grant may expire. Snapshot exactly what will be sent before showing review.
                val message = withContext(io) {
                    for (uri in share.files) pending.add(content.snapshot(uri, cache, session.maxFileBytes))
                    val text = share.text
                    if (text != null && exceedsMessageLimit(text)) {
                        val bytes = text.toByteArray(Charsets.UTF_8)
                        val size = bytes.size.toLong()
                        checkUploadSize(size, session.maxFileBytes, "Shared text.txt")
                        pending.add(SelectedContent("", "Shared text.txt", "text/plain", size, bytes))
                        null
                    } else text
                }
                ensureActive()
                failure = "Your connection or local lock changed. Share again."
                check(unchanged(server, credential))
                files = pending.toList()
                pending.clear()
                limit = session.maxFileBytes
                token = credential
                mutable.value = ShareState.Review(server.origin, files.map {
                    it.name + " · " + FileLimitFormat.formatLimit(checkNotNull(it.size))
                }, message, catalog, catalog.singleOrNull(), expiry())
                // With one possible destination, a share is sent on arrival. Another app can also start this exported
                // activity without the share sheet; that is accepted in docs/product-core.md (Decided 2026-12-30).
                if (catalog.size == 1) send()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                ensureActive()
                mutable.value = ShareState.Result(when {
                    e is FerryApiException && e.status == 413 -> "A shared file exceeds the server's file size limit."
                    e is SecurityException && share.files.isNotEmpty() ->
                        "FerryDrop can’t access a shared file. Try sharing it from Files or the source app."
                    else -> failure
                })
            } finally {
                pending.forEach { it.droppedFile?.close() }
            }
        }
    }

    private fun expiry() = settings.display.run { defaultExpiry.takeIf { expiringMessages && it > 0 } }

    private fun unchanged(server: ServerEndpoint, credential: String) =
        settings.read() == lock && settings.origin == server.origin && credentials.token(server.origin) == credential

    fun choose(id: String) {
        val review = mutable.value as? ShareState.Review ?: return
        if (!closed) mutable.value = review.copy(target = review.timelines.singleOrNull { it.id == id })
    }

    fun send() {
        val review = mutable.value as? ShareState.Review ?: return
        val target = review.target ?: return
        val credential = token ?: return
        if (closed) return
        mutable.value = ShareState.Sending(target)
        val destination = ServerEndpoint.parse(review.origin).scoped(target.id)
        task = scope.launch {
            try {
                check(unchanged(destination, credential) && expiry() == review.expiresIn)
                check(service.timelines(destination, credential).any {
                    it.id == target.id && it.name == target.name && !it.protected
                })
                ensureActive()
                if (review.text != null) {
                    check(unchanged(destination, credential) && expiry() == review.expiresIn)
                    attempted = true
                    val message = service.sendText(destination, credential, review.text, review.expiresIn)
                    ensureActive()
                    check(message is FerryMessage.Text && message.text == review.text)
                    if (!confirm(message, review)) return@launch
                } else {
                    var batch: String? = null
                    val total = files.sumOf { checkNotNull(it.size) }
                    var done = 0L
                    for ((index, file) in files.withIndex()) {
                        ensureActive()
                        check(unchanged(destination, credential) && expiry() == review.expiresIn)
                        // Keep each group downloadable as a ZIP, even for one large selection.
                        if (index % TimelineJson.MAX_GROUP_FILES == 0) {
                            batch = if (files.size - index > 1) UUID.randomUUID().toString().replace("-", "") else null
                        }
                        val progress = UploadProgress(1, index + 1, files.size, file.name, done, 0, file.size, total)
                        mutable.value = ShareState.Sending(target, progress)
                        attempted = true
                        val message = service.sendExpiringFile(destination, credential, file, limit, batch, review.expiresIn) { bytes ->
                            mutable.update { current ->
                                if (current is ShareState.Sending && current.progress?.position == progress.position)
                                    current.copy(progress = progress.copy(written = bytes)) else current
                            }
                        }
                        ensureActive()
                        check(message is FerryMessage.File && message.file.size == file.size)
                        if (!confirm(message, review)) return@launch
                        attempted = false
                        done += checkNotNull(file.size)
                    }
                }
                ensureActive()
                finishSend("Sent to ${target.name}.", sent = true)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                ensureActive()
                // A rejected request has a definite outcome. A lost or invalid receipt does not.
                val status = (e as? FerryApiException)?.status
                finishSend(when {
                    !attempted -> "$confirmed confirmed. Check the connection and timeline in FerryDrop before sharing again."
                    status == 413 -> "$confirmed confirmed. The server rejected the current item because it was too large."
                    status == 401 || status == 403 -> "$confirmed confirmed. The server denied access. Check your connection in FerryDrop."
                    status == 404 -> "$confirmed confirmed. The destination is no longer available."
                    status == 400 || status == 415 -> "$confirmed confirmed. The server rejected the current item."
                    else -> uncertain(target)
                })
            } finally {
                release()
            }
        }
    }

    private fun confirm(message: FerryMessage, review: ShareState.Review): Boolean {
        // A repeated receipt cannot confirm another upload, even if the files have the same size.
        check(receiptIds.add(message.id))
        if (message is FerryMessage.File && message.file.presentation == FilePresentation.File) downgraded++
        if (review.expiresIn == null || message.expiresAt != null) return true
        finishSend("$confirmed sent. The server did not apply expiry to the last item. Sharing stopped.")
        return false
    }

    private fun finishSend(message: String, sent: Boolean = false) {
        val notice = photosAsFilesNotice(downgraded)
        mutable.value = ShareState.Result(listOfNotNull(message, notice).joinToString("\n"), sent, closes = sent && notice == null)
    }

    private fun uncertain(target: TimelineInfo) =
        "$confirmed confirmed. The current item may have arrived. Check ${target.name} before sharing again."

    private fun release() {
        files.forEach { it.droppedFile?.close() }
        files = emptyList()
        token = null
        input = null
    }

    fun cancel() {
        closed = true
        task?.cancel()
        val sending = mutable.value as? ShareState.Sending
        if (sending != null) finishSend(
            if (attempted) uncertain(sending.target) else "Sharing cancelled. $confirmed sent.")
        release()
    }

    override fun onCleared() = cancel()
}

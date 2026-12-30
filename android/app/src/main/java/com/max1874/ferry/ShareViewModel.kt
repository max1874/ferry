package com.max1874.ferry

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface ShareState {
    data class Locked(val checking: Boolean = false, val error: String? = null) : ShareState
    data object Preparing : ShareState
    data class Review(val origin: String, val files: List<String>, val text: String?,
                      val timelines: List<TimelineInfo>, val target: TimelineInfo? = null,
                      val expiresIn: Long? = null) : ShareState
    /** [closes] once the share is on its way and nothing is left to read. */
    data class Result(val message: String, val closes: Boolean = false) : ShareState
}

/** Takes one share into the outbox. Never opens, edits or submits a timeline's composer. */
internal class ShareViewModel(
    private val settings: SettingsStore,
    private val credentials: CredentialStore,
    private val service: FerryService,
    private val content: ContentStore,
    private val cache: File,
    private val outbox: ShareOutbox,
    private val dispatch: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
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
    private var files = emptyList<SelectedContent>()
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
                val owner = shareOwner(server.origin, credential)
                val known = ShareDestinations.decode(settings.shareDestinations)?.takeIf { it.owner == owner }
                    ?: ShareDestinations.of(owner, service.timelines(server, credential), service.sessionInfo(server, credential).maxFileBytes)
                        .also { settings.shareDestinations = it.encode() }
                val catalog = known.timelines
                check(catalog.isNotEmpty())
                failure = "Could not read the shared files. Share them again from the source app."
                // The caller's grant may expire. Snapshot exactly what will be sent before showing review.
                val message = withContext(io) {
                    for (uri in share.files) pending.add(content.snapshot(uri, cache, known.limit))
                    val text = share.text
                    if (text != null && exceedsMessageLimit(text)) {
                        val bytes = text.toByteArray(Charsets.UTF_8)
                        val size = bytes.size.toLong()
                        checkUploadSize(size, known.limit, "Shared text.txt")
                        pending.add(SelectedContent("", "Shared text.txt", "text/plain", size, bytes))
                        null
                    } else text
                }
                ensureActive()
                failure = "Your connection or local lock changed. Share again."
                check(unchanged(server, credential))
                files = pending.toList()
                pending.clear()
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
        mutable.value = ShareState.Preparing
        val server = ServerEndpoint.parse(review.origin)
        task = scope.launch {
            val added = mutableListOf<OutboxItem>()
            try {
                check(unchanged(server, credential) && expiry() == review.expiresIn)
                withContext(io) {
                    val deadline = now() + OutboxItem.PATIENCE_MS
                    fun item(name: String, type: String?, size: Long, batch: String?) = OutboxItem(OutboxItem.newId(), shareOwner(server.origin, credential),
                        server.origin, target, name, type, size, batch, review.expiresIn, added.size, deadline)
                    review.text?.let { text ->
                        val bytes = text.toByteArray(Charsets.UTF_8)
                        added += item("Message", null, bytes.size.toLong(), null)
                        outbox.add(added.last(), bytes.inputStream())
                    }
                    var batch: String? = null
                    for ((index, file) in files.withIndex()) {
                        ensureActive()
                        // Keep each group downloadable as a ZIP, even for one large selection.
                        if (index % TimelineJson.MAX_GROUP_FILES == 0) batch = if (files.size - index > 1) OutboxItem.newId() else null
                        added += item(file.name, file.mediaType, checkNotNull(file.size), batch)
                        file.open(content).use { outbox.add(added.last(), it) }
                    }
                    // All or nothing: past this point the share is on its way, even if the screen is closed now.
                    ensureActive()
                    outbox.commit(added)
                    added.clear()
                    dispatch()
                }
                mutable.value = ShareState.Result("Sending to ${target.name}…", closes = true)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                ensureActive()
                mutable.value = ShareState.Result("Not sent. Check the connection in FerryDrop and share again.")
            } finally {
                outbox.remove(added)
                release()
            }
        }
    }

    private fun release() {
        files.forEach { it.droppedFile?.close() }
        files = emptyList()
        token = null
        input = null
    }

    fun cancel() {
        closed = true
        task?.cancel()
        release()
    }

    override fun onCleared() = cancel()
}

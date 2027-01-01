package com.max1874.ferry

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class ShareResult(val sending: Boolean, val message: String)

/**
 * Takes one share into the outbox, asking neither the user nor the server anything. It goes to the ordinary timeline
 * last open in FerryDrop. Another app can start this exported activity without the share sheet, and a local password
 * does not stop a share; both are accepted in docs/product-core.md (Decided 2026-12-31).
 */
internal class ShareViewModel(
    private val settings: SettingsStore,
    private val credentials: CredentialStore,
    private val content: ContentStore,
    private val cache: File,
    private val outbox: ShareOutbox,
    private val dispatch: () -> Unit,
    /** Says how the share ended, also when its activity is gone. */
    private val tell: (ShareResult) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    testScope: CoroutineScope? = null,
    private val confirmWaitMs: Long = CONFIRM_WAIT_MS,
) : ViewModel() {
    private val scope = testScope ?: viewModelScope
    private val mutable = MutableStateFlow<ShareResult?>(null)
    /** Null while the content is being copied. */
    val result = mutable.asStateFlow()
    private var task: Job? = null
    var started = false
        private set

    fun start(request: ShareInput) {
        if (started) return
        started = true
        when (request) {
            is IncomingShare -> task = scope.launch {
                var end = INTERRUPTED
                var committed = false
                ShareOutbox.copying.update { it + 1 }
                // Assigned before a cancellation is noticed, so a share already on its way is never called unsent.
                try {
                    withContext(io) { end = take(request) { committed = true } }
                } finally {
                    ShareOutbox.copying.update { it - 1 }
                    if (committed && end === INTERRUPTED) end = ShareResult(true, "Sending in background")
                    finish(end)
                }
            }
            is RejectedShare -> finish(ShareResult(false, request.reason))
        }
    }

    private fun finish(end: ShareResult) {
        mutable.value = end
        tell(end)
    }

    private suspend fun take(share: IncomingShare, onCommitted: () -> Unit): ShareResult = coroutineScope {
        val copied = mutableListOf<SelectedContent>()
        val added = mutableListOf<OutboxItem>()
        var failure = "Not sent. Open FerryDrop and connect to a server first."
        try {
            val server = ServerEndpoint.parse(checkNotNull(settings.origin))
            val credential = checkNotNull(credentials.token(server.origin))
            val owner = shareOwner(server.origin, credential)
            val known = checkNotNull(ShareDestination.of(owner, settings.shareDestination))
            val expiry = settings.display.run { defaultExpiry.takeIf { expiringMessages && it > 0 } }
            failure = "Not sent. The shared content could not be read. Share it again from the source app."
            for (uri in share.files) copied += content.snapshot(uri, cache, known.limit)
            var text = share.text
            if (text != null && exceedsMessageLimit(text)) {
                val bytes = text.toByteArray(Charsets.UTF_8)
                checkUploadSize(bytes.size.toLong(), known.limit, "Shared text.txt")
                copied += SelectedContent("", "Shared text.txt", "text/plain", bytes.size.toLong(), bytes)
                text = null
            }
            val deadline = now() + OutboxItem.PATIENCE_MS
            fun item(name: String, type: String?, size: Long, batch: String?) =
                OutboxItem(OutboxItem.newId(), owner, server.origin, known.timeline, name, type, size, batch, expiry, added.size, deadline)
            if (text != null) {
                val bytes = text.toByteArray(Charsets.UTF_8)
                added += item("Message", null, bytes.size.toLong(), null)
                outbox.add(added.last(), bytes.inputStream())
            }
            var batch: String? = null
            for ((index, file) in copied.withIndex()) {
                ensureActive()
                // Keep each group downloadable as a ZIP, even for one large selection.
                if (index % TimelineJson.MAX_GROUP_FILES == 0) batch = if (copied.size - index > 1) OutboxItem.newId() else null
                added += item(file.name, file.mediaType, checkNotNull(file.size), batch)
                file.open(content).use { outbox.add(added.last(), it) }
            }
            failure = "Not sent. Your connection changed. Share again."
            // The copy can take long enough for the connection to change.
            check(settings.origin == server.origin && credentials.token(server.origin) == credential &&
                ShareDestination.of(owner, settings.shareDestination) != null)
            // All or nothing: past this point the share is on its way, even if the source app is closed now.
            ensureActive()
            val targets = added.map { it.id }.toSet()
            val remaining = targets.toMutableSet()
            val answers = Channel<Pair<String, ShareOutcome?>>(Channel.UNLIMITED)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                ShareOutbox.answered.collect { if (it.first in targets) answers.trySend(it) }
            }
            try {
                outbox.commit(added)
                added.clear()
                dispatch()
                onCommitted()
                // Behind a local password the name stays inside the app.
                val open = runCatching { settings.read() == null }.getOrDefault(false)
                if (confirmWaitMs <= 0L) return@coroutineScope ShareResult(true, "Sending in background")
                try {
                    withTimeoutOrNull(confirmWaitMs) {
                        while (remaining.isNotEmpty()) {
                            val (id, outcome) = answers.receive()
                            if (!remaining.remove(id)) continue
                            if (outcome?.failed == true) return@withTimeoutOrNull ShareResult(false, outcome.message)
                        }
                        ShareResult(true, if (open) "Sent to ${known.timeline.name}" else "Sent to FerryDrop")
                    } ?: ShareResult(true, "Sending in background")
                } catch (_: CancellationException) {
                    ShareResult(true, "Sending in background")
                }
            } finally {
                collector.cancel()
                answers.close()
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            ensureActive()
            ShareResult(false, when {
                e is FerryApiException && e.status == 413 -> "Not sent. A shared file exceeds the server's file size limit."
                e is SecurityException -> "Not sent. FerryDrop can’t access a shared file. Try sharing it from Files."
                else -> failure
            })
        } finally {
            outbox.remove(added)
            copied.forEach { it.droppedFile?.close() }
        }
    }

    fun cancel() { task?.cancel() }

    companion object {
        const val CONFIRM_WAIT_MS = 1_800L
        val INTERRUPTED = ShareResult(false, "Not sent. FerryDrop was closed before the content was copied. Share it again.")
    }
}

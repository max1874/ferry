package com.max1874.ferry

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.READ
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONException
import org.json.JSONObject

/** Names the sign-in a share belongs to without storing its credential. */
internal fun shareOwner(origin: String, token: String): String = digestString(sha256().digest("$origin\n$token".toByteArray()))

/** Where shares go: the ordinary timeline last open in the app, so a share asks nobody anything before it is sent. */
internal data class ShareDestination(val owner: String, val timeline: TimelineInfo = TimelineInfo(ServerEndpoint.DEFAULT_TIMELINE, "Default"),
                                     val limit: Long = FerryJson.MAX_FILE_BYTES) {
    fun encode(): String = JSONObject().put("owner", owner).put("limit", limit)
        .put("timeline", timeline.id).put("timeline_name", timeline.name).toString()

    companion object {
        /** A record from before 1.0.17 names no timeline, which means Default. */
        fun decode(value: String?): ShareDestination? = try {
            value?.let(::JSONObject)?.run {
                val room = ShareDestination(getString("owner"), limit = getLong("limit"))
                if (has("timeline")) room.copy(timeline = TimelineInfo(getString("timeline"), getString("timeline_name"))) else room
            }?.takeIf { it.limit in 1..FerryJson.MAX_FILE_BYTES }
        } catch (_: JSONException) { null }

        /** Left by a disconnect. */
        const val NONE = ""

        /**
         * Where [owner] shares, or null when the app is not signed in as [owner]: a saved credential that could not be
         * removed or replaced must not send. Without any record the sign-in is from before 1.0.16.
         */
        fun of(owner: String, value: String?): ShareDestination? =
            if (value == null) ShareDestination(owner) else decode(value)?.takeIf { it.owner == owner }
    }
}

/** [failed]: not confirmed and kept, and sending it again cannot store it twice. Otherwise stored, with something to say. */
data class ShareOutcome(val failed: Boolean, val message: String)

/** One shared item. Its record and body stay in private storage until the server has it. */
data class OutboxItem(
    /** Also the send ID, which lets the server recognize a repeat. */
    val id: String,
    val owner: String,
    val origin: String,
    val timeline: TimelineInfo,
    val name: String,
    /** Null for a text message. */
    val mediaType: String?,
    val size: Long,
    val batchId: String?,
    val expiresIn: Long?,
    val order: Int,
    val deadline: Long,
    val outcome: ShareOutcome? = null,
) {
    fun encode(): String = JSONObject().put("id", id).put("owner", owner).put("origin", origin)
        .put("timeline", timeline.id).put("timeline_name", timeline.name).put("name", name).putOpt("media_type", mediaType)
        .put("size", size).putOpt("batch", batchId).putOpt("expires_in", expiresIn).put("order", order).put("deadline", deadline)
        .apply { outcome?.let { put("failed", it.failed).put("message", it.message) } }.toString()

    companion object {
        /** How long an unreachable server is tried before the share counts as failed, as on iOS. */
        const val PATIENCE_MS = 60 * 60_000L

        fun newId(): String = UUID.randomUUID().toString().replace("-", "")

        fun decode(value: String): OutboxItem = JSONObject(value).run {
            fun text(key: String) = if (has(key)) getString(key) else null
            OutboxItem(getString("id"), getString("owner"), getString("origin"), TimelineInfo(getString("timeline"), getString("timeline_name")),
                getString("name"), text("media_type"), getLong("size"), text("batch"), if (has("expires_in")) getLong("expires_in") else null,
                getInt("order"), getLong("deadline"), text("message")?.let { ShareOutcome(getBoolean("failed"), it) })
        }
    }
}

/** Shares that outlive the share screen. [ShareSendService] sends them; only what needs the user's attention stays. */
class ShareOutbox(private val directory: File) {
    private fun record(id: String) = File(directory, "$id.json")
    private fun body(id: String) = File(directory, "$id.body")

    fun items(): List<OutboxItem> = synchronized(lock) {
        directory.listFiles { file -> file.extension == "json" }.orEmpty()
            .mapNotNull { try { OutboxItem.decode(it.readText()) } catch (_: JSONException) { null } catch (_: IOException) { null } }
            .sortedWith(compareBy({ it.deadline }, { it.order }))
    }

    /** Stores the body only. The item exists for nobody else before [commit]. */
    fun add(item: OutboxItem, content: InputStream) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot store the share.")
        body(item.id).outputStream().use { content.copyTo(it) }
    }

    /** Makes a whole share visible to [ShareSendService], or none of it. */
    fun commit(items: List<OutboxItem>) = synchronized(lock) {
        try { items.forEach(::save) } catch (error: Exception) { remove(items); throw error }
    }

    /** A record removed meanwhile stays removed. What the server has needs no body here. */
    fun update(item: OutboxItem) = synchronized(lock) {
        if (record(item.id).exists()) save(item)
        if (item.outcome?.failed == false) body(item.id).delete()
        Unit
    }

    private fun save(item: OutboxItem) = synchronized(lock) {
        val draft = File(directory, "${item.id}.tmp")
        draft.writeText(item.encode())
        Files.move(draft.toPath(), record(item.id).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        Unit
    }

    fun remove(items: List<OutboxItem>) = synchronized(lock) {
        for (item in items) { record(item.id).delete(); body(item.id).delete() }
    }

    /** A copy cut short by the end of the process has no record. A day is longer than any copy still running. */
    fun sweep(now: Long) = synchronized(lock) {
        for (file in directory.listFiles().orEmpty())
            if (file.extension != "json" && !record(file.nameWithoutExtension).exists() && now - file.lastModified() > 24 * 60 * 60_000L) file.delete()
    }

    fun text(item: OutboxItem): String = body(item.id).readText()
    fun file(item: OutboxItem) = SelectedContent("", item.name, checkNotNull(item.mediaType), item.size,
        droppedFile = DroppedFile(FileChannel.open(body(item.id).toPath(), READ)))

    companion object {
        private val lock = Any()
        /** Counts stored outcomes, so an open app can show them. */
        val settled = MutableStateFlow(0)
        /** Emits each settled item ID and outcome (null when delivered cleanly) for active share confirmations. */
        val answered = MutableSharedFlow<Pair<String, ShareOutcome?>>(extraBufferCapacity = 256)
        /** Shares still being copied, for which [ShareSendService] stays. */
        val copying = MutableStateFlow(0)
        fun directory(files: File) = File(files, "share-outbox")
    }
}

/**
 * Sends what is waiting, in order. [token] is the credential of the item's sign-in, or null once that ended. An
 * unreachable server is tried again until the item's deadline; an answer settles the item. Returns when nothing waits.
 */
internal suspend fun ShareOutbox.deliver(service: FerryService, token: (OutboxItem) -> String?, now: () -> Long,
                                         pause: suspend (Long) -> Unit, settled: () -> Unit) {
    var wait = FIRST_WAIT_MS
    while (true) {
        val item = items().firstOrNull { it.outcome == null } ?: return
        val credential = token(item)
        if (credential == null) {
            remove(listOf(item))
            ShareOutbox.answered.tryEmit(item.id to ShareOutcome(true, "This device is no longer connected to ${item.origin}."))
            continue
        }
        val outcome = try {
            send(service, item, credential)
        } catch (error: CancellationException) { throw error }
        catch (error: FerryApiException) {
            when {
                error.status == 409 && error.code == "already_sent" -> null
                error.status == 413 -> ShareOutcome(true, "“${item.name}” is larger than this server accepts.")
                error.status == 401 -> ShareOutcome(true, "This device is no longer connected to ${item.origin}.")
                else -> ShareOutcome(true, error.message ?: "Ferry Server returned HTTP ${error.status}.")
            }
        } catch (_: FerryProtocolException) { ShareOutcome(true, "Ferry Server returned an unexpected answer.") }
        catch (_: IOException) {
            if (now() < item.deadline) {
                pause(wait)
                wait = minOf(wait * 2, LAST_WAIT_MS)
                continue
            }
            ShareOutcome(true, "Couldn’t reach ${item.origin}.")
        }
        wait = FIRST_WAIT_MS
        if (outcome == null) {
            remove(listOf(item))
            ShareOutbox.answered.tryEmit(item.id to null)
            continue
        }
        update(item.copy(outcome = outcome))
        // The server ignores expiries. Do not send it the rest of a share that asked for one.
        if (outcome.message == EXPIRY_IGNORED) {
            val interrupted = ShareOutcome(true, "Sending was interrupted.")
            items().filter { it.outcome == null && it.expiresIn != null }.forEach {
                update(it.copy(outcome = interrupted))
                ShareOutbox.answered.tryEmit(it.id to interrupted)
            }
        }
        ShareOutbox.answered.tryEmit(item.id to outcome)
        ShareOutbox.settled.update { it + 1 }
        settled()
    }
}

private suspend fun ShareOutbox.send(service: FerryService, item: OutboxItem, token: String): ShareOutcome? {
    val target = ServerEndpoint.parse(item.origin).scoped(item.timeline.id)
    val message = if (item.mediaType == null) service.sendSharedText(target, token, text(item), item.expiresIn, item.id) else {
        val file = file(item)
        try { service.sendSharedFile(target, token, file, FerryJson.MAX_FILE_BYTES, item.batchId, item.expiresIn, item.id) }
        finally { file.droppedFile?.close() }
    }
    return when {
        item.expiresIn != null && message.expiresAt == null -> ShareOutcome(false, EXPIRY_IGNORED)
        message is FerryMessage.File && item.mediaType?.startsWith("image/") == true && message.file.presentation == FilePresentation.File ->
            ShareOutcome(false, "“${item.name}” was sent as a file. To keep larger photos as images, change Maximum image size in Settings → Timeline & sending.")
        else -> null
    }
}

private const val FIRST_WAIT_MS = 5_000L
private const val LAST_WAIT_MS = 60_000L
private const val EXPIRY_IGNORED = "This Ferry server did not apply the expiry, so the last message was sent without one. Update the server to send expiring messages."

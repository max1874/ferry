package com.max1874.ferry

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

interface FerryService {
    suspend fun join(endpoint: ServerEndpoint, deviceName: String, password: String): AccessClaim
    suspend fun access(endpoint: ServerEndpoint, token: String, newPassword: String? = null): Boolean
    suspend fun session(endpoint: ServerEndpoint, token: String): FerryDevice
    suspend fun serverStorage(endpoint: ServerEndpoint, token: String): ServerStorage
    suspend fun history(endpoint: ServerEndpoint, token: String, kind: History, before: Long = 0): HistoryPage
    suspend fun search(endpoint: ServerEndpoint, token: String, query: SearchQuery, before: Long): SearchPage
    suspend fun messages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long = 0, afterEdit: Long = 0, afterFavorite: Long? = null,
                         afterTag: Long? = null): MessagesPage
    suspend fun liveMessage(endpoint: ServerEndpoint, token: String, id: String, sequence: Long, afterRetraction: Long): FerryMessage?
    /** Notifications: live rows created after [after], forward, without edits or favorites. */
    suspend fun arrivals(endpoint: ServerEndpoint, token: String, after: Long, limit: Int): MessagesPage = unsupported()
    /** Notifications: the timeline's newest creation sequence (history high-water mark), to start a cursor. */
    suspend fun headCursor(endpoint: ServerEndpoint, token: String): Long = unsupported()
    suspend fun linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String): LinkPreview
    suspend fun setFavorite(endpoint: ServerEndpoint, token: String, id: String, favorite: Boolean): FavoriteChange
    suspend fun editText(endpoint: ServerEndpoint, token: String, id: String, text: String, expectedEditSequence: Long): FerryMessage.Text
    suspend fun retract(endpoint: ServerEndpoint, token: String, id: String)
    suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String): FerryMessage
    suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, batchId: String? = null): FerryMessage
    /** Streams [file] into [destinationUri]; [onProgress] receives the bytes written so far, from the transfer thread. */
    suspend fun download(endpoint: ServerEndpoint, token: String, file: FerryFile, destinationUri: String, onProgress: (Long) -> Unit = {})
    suspend fun playbackUrl(endpoint: ServerEndpoint, token: String, message: FerryMessage.File): String
    suspend fun attachment(endpoint: ServerEndpoint, token: String, file: FerryFile): ByteArray
    // Optional on older servers and in narrow test doubles. Each caller reports the failure.
    suspend fun timelines(endpoint: ServerEndpoint, token: String): List<TimelineInfo> = unsupported()
    suspend fun timelineDetail(endpoint: ServerEndpoint, token: String, id: String): TimelineDetail = unsupported()
    suspend fun clearTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String): Long = unsupported()
    /** Streams one exact group ZIP of [ids] into [destinationUri]; [limit] bounds the response bytes. */
    suspend fun saveGroup(endpoint: ServerEndpoint, token: String, ids: List<String>, batch: String, destinationUri: String, limit: Long,
                          onProgress: (Long) -> Unit = {}): Unit = unsupported()
    suspend fun integrations(endpoint: ServerEndpoint, token: String): List<IntegrationToken> = unsupported()
    suspend fun createIntegration(endpoint: ServerEndpoint, token: String, name: String, scope: TokenScope, timeline: String?): IssuedToken = unsupported()
    suspend fun regenerateIntegration(endpoint: ServerEndpoint, token: String, id: String): IssuedToken = unsupported()
    suspend fun revokeIntegration(endpoint: ServerEndpoint, token: String, id: String): Unit = unsupported()
    /** GET when [enabled] is null, otherwise PUT against the reviewed binding [revision]. */
    suspend fun localAi(endpoint: ServerEndpoint, token: String, enabled: Boolean? = null, revision: String? = null): LocalAiStatus = unsupported()
    /** Submits one deliberate turn to the managed timeline. Returns the receipt; an identical resubmission returns the same one. */
    suspend fun submitInteraction(endpoint: ServerEndpoint, token: String, timeline: String, body: ByteArray, id: String): AiReceipt = unsupported()
    suspend fun interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String): AiReceipt = unsupported()
    suspend fun createTimeline(endpoint: ServerEndpoint, token: String, name: String): TimelineInfo = unsupported()
    suspend fun renameTimeline(endpoint: ServerEndpoint, token: String, id: String, name: String, expectedName: String): TimelineInfo = unsupported()
    suspend fun removeTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String): Long = unsupported()
    /** Joined identities, server-wide. Not live presence. */
    suspend fun devices(endpoint: ServerEndpoint, token: String): List<FerryDevice> = unsupported()
    /** Revokes another device and every integration token it owns. The server refuses the current device with 409. */
    suspend fun revokeDevice(endpoint: ServerEndpoint, token: String, id: String): Unit = unsupported()
    /** A joined device's shared photo (X-Ferry-Sender-Photos). 404 when it has none. */
    suspend fun devicePhoto(endpoint: ServerEndpoint, token: String, id: String): DevicePhoto = unsupported()
    /** This device's own shared photo: set returns the new revision. */
    suspend fun setDevicePhoto(endpoint: ServerEndpoint, token: String, id: String, png: ByteArray): String = unsupported()
    suspend fun removeDevicePhoto(endpoint: ServerEndpoint, token: String, id: String): Unit = unsupported()
    /** This device's own shared display name (X-Ferry-Sender-Names). */
    suspend fun setDisplayName(endpoint: ServerEndpoint, token: String, id: String, name: String): String = unsupported()
    suspend fun removeDisplayName(endpoint: ServerEndpoint, token: String, id: String): Unit = unsupported()
    /** Live connector progress in the managed timeline: at once without a cursor, else a long-poll of up to 25 seconds. */
    suspend fun aiProgress(endpoint: ServerEndpoint, token: String, timeline: String, epoch: String?, after: Long?): ProgressView = unsupported()
    /** The session with the optional capabilities its response headers advertise. A test double without headers advertises none. */
    suspend fun sessionInfo(endpoint: ServerEndpoint, token: String): SessionInfo = SessionInfo(session(endpoint, token))
    /** [replyGroup]: the reply quotes the whole send of the [replyTo] file; only on a server advertising X-Ferry-Reply-Groups. */
    suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?, replyTo: String?, replyGroup: Boolean): FerryMessage =
        if (!replyGroup) sendText(endpoint, token, text, expiresIn, replyTo) else unsupported()
    /** A text reply naming the original's ID; only on a server advertising X-Ferry-Replies. */
    suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?, replyTo: String?): FerryMessage =
        if (replyTo == null) sendText(endpoint, token, text, expiresIn) else unsupported()
    // Expiring sends: [expiresIn] is whole seconds (60…31536000), or null for a message that never expires.
    suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?): FerryMessage =
        if (expiresIn == null) sendText(endpoint, token, text) else unsupported()
    suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, batchId: String?, expiresIn: Long?): FerryMessage =
        if (expiresIn == null) sendFile(endpoint, token, file, batchId) else unsupported()
    /** [onProgress] receives the file bytes written into the request body so far, from the transfer thread. */
    suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, batchId: String?, expiresIn: Long?,
                         onProgress: (Long) -> Unit): FerryMessage = sendFile(endpoint, token, file, batchId, expiresIn)
    /** The timeline's auto-cleanup (0 = off); with [seconds], also how many live messages are already that old. */
    suspend fun timelineRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Long? = null): TimelineRetention = unsupported()
    /** Sets auto-cleanup to [seconds] (0 = off) only while it is still [expected]; 409 `timeline_changed` otherwise. Returns the stored value. */
    suspend fun setTimelineRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Long, expected: Long): Long = unsupported()
    /** The server-wide tag catalog. Writes need the device bearer and bind to the catalog revision. */
    suspend fun tags(endpoint: ServerEndpoint, token: String): TagCatalog = unsupported()
    /** A shared tag, or one local to [timeline] (the open timeline) when the draft isn't shared. */
    suspend fun createTag(endpoint: ServerEndpoint, token: String, draft: TagDraft, timeline: String): TagInfo = unsupported()
    /** Turning sharing off keeps the tag only in [timeline] and removes it from messages everywhere else. */
    suspend fun updateTag(endpoint: ServerEndpoint, token: String, tag: TagInfo, draft: TagDraft, timeline: String, expectedRevision: String): TagUpdate = unsupported()
    /** Returns how many assignments the deletion removed. */
    suspend fun deleteTag(endpoint: ServerEndpoint, token: String, id: String, expectedRevision: String): Long = unsupported()
    suspend fun tagUsage(endpoint: ServerEndpoint, token: String, id: String): TagUsage = unsupported()
    /** Copies the names and colors of [ids], local tags of [from], into [to] as its own tags. Assignments stay. */
    suspend fun copyTags(endpoint: ServerEndpoint, token: String, from: String, to: String, ids: List<String>, expectedRevision: String): TagCopyResult = unsupported()
    /** One atomic change of the open timeline's messages [ids]: all of them change, or none. */
    suspend fun setMessageTags(endpoint: ServerEndpoint, token: String, ids: List<String>, add: List<String>, remove: List<String>): List<TagChange> = unsupported()
}

private fun unsupported(): Nothing = throw FerryApiException(404, "not_found", "This Ferry server does not support this action.")

class FerryClient(
    private val contentStore: ContentStore,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) : FerryService, ExportApi {
    override suspend fun exportPage(endpoint: ServerEndpoint, token: String, after: Long, revision: String?): ExportPage =
        ExportManifest.parse(jsonRequest(endpoint.content("/api/v1/export", ExportManifest.query(after, revision)), "GET", token), after, revision)

    override suspend fun exportBytes(endpoint: ServerEndpoint, token: String, file: ExportFile, output: OutputStream) =
        withContext(dispatcher) {
            withDownload(endpoint, token, file.url, file.size) { input -> copyDownload(input, output, file.size) }
        }

    override suspend fun join(endpoint: ServerEndpoint, deviceName: String, password: String): AccessClaim {
        val response = jsonRequest(
            endpoint.url("/api/v1/access/join"), "POST", null,
            FerryJson.joinBody(deviceName, password), mapOf("X-Ferry-Device-Kind" to "android"),
        )
        return FerryJson.accessClaim(response)
    }

    override suspend fun access(endpoint: ServerEndpoint, token: String, newPassword: String?): Boolean {
        val body = newPassword?.let { org.json.JSONObject().put("password", it).toString().toByteArray() }
        return FerryJson.accessRequired(jsonRequest(endpoint.url("/api/v1/settings/access"), if (body == null) "GET" else "PUT", token, body))
    }

    override suspend fun session(endpoint: ServerEndpoint, token: String): FerryDevice = sessionInfo(endpoint, token).device

    override suspend fun sessionInfo(endpoint: ServerEndpoint, token: String): SessionInfo {
        var features = ServerFeatures()
        val body = jsonRequest(endpoint.url("/api/v1/session"), "GET", token) { connection ->
            fun on(name: String) = connection.getHeaderField(name) == "1"
            features = ServerFeatures(replies = on("X-Ferry-Replies"), senderPhotos = on("X-Ferry-Sender-Photos"), senderNames = on("X-Ferry-Sender-Names"),
                replyGroups = on("X-Ferry-Reply-Groups"))
        }
        return SessionInfo(FerryJson.session(body), features)
    }

    override suspend fun serverStorage(endpoint: ServerEndpoint, token: String): ServerStorage =
        FerryJson.serverStorage(jsonRequest(endpoint.url("/api/v1/server/storage"), "GET", token, limit = 4096, expectedStatus = 200))

    override suspend fun search(endpoint: ServerEndpoint, token: String, query: SearchQuery, before: Long): SearchPage = withContext(dispatcher) {
        FerryJson.searchPage(readPage(endpoint.content("/api/v1/search", query.parameters(before)), token), before)
    }

    override suspend fun history(endpoint: ServerEndpoint, token: String, kind: History, before: Long): HistoryPage = withContext(dispatcher) {
        require(before >= 0)
        val query = "history=${kind.wire}&limit=${FerryJson.HISTORY_LIMIT}" + if (before == 0L) "" else "&before=$before"
        FerryJson.history(readPage(endpoint.content("/api/v1/messages", query), token), kind, before)
    }

    private suspend fun readPage(url: String, token: String): ByteArray = try {
        jsonRequest(url, "GET", token, limit = FerryJson.MAX_HISTORY_BYTES)
    } catch (error: FerryApiException) {
        if (error.status in setOf(400, 404, 405)) throw PagingUnavailable()
        throw error
    }

    override suspend fun messages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long, afterEdit: Long, afterFavorite: Long?,
                                  afterTag: Long?): MessagesPage = withContext(dispatcher) {
        require(after >= 0 && afterRetraction >= 0 && afterEdit >= 0 && (afterFavorite == null || afterFavorite >= 0) && (afterTag == null || afterTag >= 0))
        val favorites = afterFavorite?.let { "&after_favorite=$it" }.orEmpty()
        val tags = afterTag?.let { "&after_tag=$it" }.orEmpty()
        forwardPage(endpoint, token, "after=$after&after_retraction=$afterRetraction&after_edit=$afterEdit$favorites$tags&limit=${FerryJson.MESSAGE_PAGE_LIMIT}")
    }

    override suspend fun liveMessage(endpoint: ServerEndpoint, token: String, id: String, sequence: Long, afterRetraction: Long): FerryMessage? = withContext(dispatcher) {
        FerryJson.requireId(id)
        require(sequence > 0 && afterRetraction >= 0)
        val page = forwardPage(endpoint, token, "after=${sequence - 1}&after_retraction=$afterRetraction&limit=1")
        // A pending recall is skipped without a completed retraction ID. Never
        // substitute the next live neighbor or advance any feed cursor from this read.
        page.messages.singleOrNull()?.takeIf { it.id == id && it.sequence == sequence && id !in page.retractedIds }
    }

    override suspend fun arrivals(endpoint: ServerEndpoint, token: String, after: Long, limit: Int): MessagesPage = withContext(dispatcher) {
        require(after >= 0 && limit in 1..NOTIFY_PAGE)
        forwardPage(endpoint, token, "after=$after&limit=$limit")
    }

    override suspend fun headCursor(endpoint: ServerEndpoint, token: String): Long = withContext(dispatcher) {
        FerryJson.history(jsonRequest(endpoint.content("/api/v1/messages", "history=timeline&limit=1"), "GET", token), History.TIMELINE, 0).nextCursor
    }

    private suspend fun forwardPage(endpoint: ServerEndpoint, token: String, query: String) =
        FerryJson.messages(jsonRequest(endpoint.content("/api/v1/messages", "live_only=1&$query"), "GET", token))

    override suspend fun linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String): LinkPreview = withContext(dispatcher) {
        FerryJson.requireId(id)
        require(url.length in 1..4096)
        val body = org.json.JSONObject().put("url", url).toString().toByteArray()
        val bytes = jsonRequest(endpoint.content("/api/v1/messages/$id/link-preview"), "POST", token, body,
            limit = LinkPreview.MAX_RESPONSE_BYTES)
        LinkPreview.decode(bytes, url)
    }

    override suspend fun setFavorite(endpoint: ServerEndpoint, token: String, id: String, favorite: Boolean): FavoriteChange {
        FerryJson.requireId(id)
        val change = FerryJson.favorite(jsonRequest(endpoint.content("/api/v1/messages/$id/favorite"), "PUT", token,
            FerryJson.favoriteBody(favorite)))
        if (change.id != id || change.favorite != favorite) throw FerryProtocolException("Favorite response does not match the request")
        return change
    }

    override suspend fun editText(endpoint: ServerEndpoint, token: String, id: String, text: String, expectedEditSequence: Long): FerryMessage.Text {
        val message = FerryJson.message(jsonRequest(endpoint.content("/api/v1/messages/$id/text"), "PUT", token,
            FerryJson.editBody(text, expectedEditSequence)))
        if (message !is FerryMessage.Text || message.id != id || message.text != text || message.editSequence <= expectedEditSequence) {
            throw FerryProtocolException("Edit response does not match the request")
        }
        return message
    }

    override suspend fun retract(endpoint: ServerEndpoint, token: String, id: String) {
        jsonRequest(endpoint.content("/api/v1/messages/$id"), "DELETE", token)
    }

    override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String): FerryMessage = sendText(endpoint, token, text, null)

    override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?): FerryMessage =
        sendText(endpoint, token, text, expiresIn, null)

    override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?, replyTo: String?): FerryMessage =
        sendText(endpoint, token, text, expiresIn, replyTo, false)

    override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?, replyTo: String?, replyGroup: Boolean): FerryMessage =
        FerryJson.message(
            jsonRequest(endpoint.content("/api/v1/messages/text"), "POST", token, FerryJson.textBody(text, expiresIn, replyTo, replyGroup)),
        )

    override suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, batchId: String?): FerryMessage =
        sendFile(endpoint, token, file, batchId, null)

    override suspend fun sendFile(
        endpoint: ServerEndpoint,
        token: String,
        file: SelectedContent,
        batchId: String?,
        expiresIn: Long?,
    ): FerryMessage = sendFile(endpoint, token, file, batchId, expiresIn) {}

    override suspend fun sendFile(
        endpoint: ServerEndpoint,
        token: String,
        file: SelectedContent,
        batchId: String?,
        expiresIn: Long?,
        onProgress: (Long) -> Unit,
    ): FerryMessage = withContext(dispatcher) {
        batchId?.let(FerryJson::requireId)
        expiresIn?.let { require(Durations.valid(it)) }
        checkUploadSize(file.size)
        val boundary = "Ferry-${UUID.randomUUID()}"
        val connection = configured(endpoint.content("/api/v1/messages/file"), "POST", token)
        val cancellation = disconnectOnCancellation(connection)
        batchId?.let { connection.setRequestProperty("X-Ferry-Batch-ID", it) }
        expiresIn?.let { connection.setRequestProperty("X-Ferry-Expires-In", it.toString()) }
        connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        connection.doOutput = true
        connection.setChunkedStreamingMode(BUFFER_BYTES)
        try {
            connection.outputStream.use { output ->
                val safeName = safeFilename(file.name)
                output.write("--$boundary\r\n".toByteArray())
                output.write("Content-Disposition: form-data; name=\"file\"; filename=\"$safeName\"\r\n".toByteArray())
                output.write("Content-Type: ${safeMediaType(file.mediaType)}\r\n\r\n".toByteArray())
                file.open(contentStore).use { it.copyUploadTo(output, file.size, currentCoroutineContext(), onProgress) }
                output.write("\r\n--$boundary--\r\n".toByteArray())
            }
            FerryJson.message(readJsonResponse(connection))
        } finally {
            cancellation?.dispose()
            connection.disconnect()
        }
    }

    override suspend fun download(
        endpoint: ServerEndpoint,
        token: String,
        file: FerryFile,
        destinationUri: String,
        onProgress: (Long) -> Unit,
    ) = withContext(dispatcher) {
        try {
            withDownload(endpoint, token, file.downloadUrl, file.size) { input ->
                contentStore.create(destinationUri).use { output -> copyDownload(input, output, file.size, onProgress) }
            }
        } catch (error: Exception) {
            if (contentStore.delete(destinationUri)) throw error
            val message = (error.message ?: "Download failed") +
                " The incomplete destination file could not be removed."
            throw if (error is FerryApiException) FerryApiException(error.status, error.code, message, cleanupFailed = true)
            else FerryProtocolException(message, error)
        }
    }

    private suspend fun withDownload(endpoint: ServerEndpoint, token: String, path: String, size: Long, receive: suspend (InputStream) -> Unit) {
        require(size in 0..FerryJson.MAX_FILE_BYTES)
        val connection = configured(endpoint.content(path), "GET", token)
        val cancellation = disconnectOnCancellation(connection)
        try {
            connection.setRequestProperty("Accept-Encoding", "identity")
            val status = connection.responseCode
            if (status != 200) throw FerryJson.error(readBounded(connection.errorStream, FerryJson.MAX_JSON_BYTES), status)
            val length = connection.getHeaderField("Content-Length")
            if (length != null && length.toLongOrNull() != size) throw FerryProtocolException("Unexpected download length.")
            connection.inputStream.use { receive(it) }
        } finally {
            cancellation?.dispose()
            connection.disconnect()
        }
    }

    private suspend fun copyDownload(input: InputStream, output: OutputStream, size: Long, onProgress: (Long) -> Unit = {}) {
        var written = 0L
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            written += count
            if (written > size) throw FerryProtocolException("Downloaded file is larger than declared.")
            output.write(buffer, 0, count)
            onProgress(written)
        }
        if (written != size) throw FerryProtocolException("Downloaded file size does not match the message.")
    }

    override suspend fun playbackUrl(endpoint: ServerEndpoint, token: String, message: FerryMessage.File): String {
        FerryJson.requireId(message.id)
        val path = "/api/v1/files/${message.id}"
        require(message.file.downloadUrl == path && message.file.playbackKind != null)
        val bytes = jsonRequest(endpoint.content("$path/link"), "POST", token, limit = 4096, expectedStatus = 201)
        return FerryJson.playbackUrl(bytes, endpoint, token)
    }

    override suspend fun timelines(endpoint: ServerEndpoint, token: String): List<TimelineInfo> =
        TimelineJson.catalog(jsonRequest(endpoint.url("/api/v1/timelines"), "GET", token, expectedStatus = 200))

    override suspend fun timelineDetail(endpoint: ServerEndpoint, token: String, id: String): TimelineDetail =
        TimelineJson.detail(jsonRequest(endpoint.url("/api/v1/timelines/${checkedTimeline(id)}"), "GET", token, expectedStatus = 200), id)

    override suspend fun clearTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String): Long =
        TimelineJson.cleared(jsonRequest(endpoint.url("/api/v1/timelines/${checkedTimeline(id)}/clear"), "POST", token,
            TimelineJson.clearBody(revision), expectedStatus = 200), id)

    override suspend fun timelineRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Long?): TimelineRetention {
        seconds?.let { require(Durations.valid(it)) }
        return RetentionJson.decode(jsonRequest(endpoint.url("/api/v1/timelines/${checkedTimeline(id)}/retention", seconds?.let { "seconds=$it" }.orEmpty()),
            "GET", token, limit = 4096, expectedStatus = 200), preview = seconds != null)
    }

    override suspend fun setTimelineRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Long, expected: Long): Long {
        val stored = RetentionJson.decode(jsonRequest(endpoint.url("/api/v1/timelines/${checkedTimeline(id)}/retention"), "PUT", token,
            RetentionJson.body(seconds, expected), limit = 4096, expectedStatus = 200), preview = false).seconds
        if (stored != seconds) throw FerryProtocolException("The server did not confirm this auto-cleanup setting.")
        return stored
    }

    private fun checkedTimeline(id: String) = id.also { endpointScope(it) }
    private fun endpointScope(id: String) = require(id == ServerEndpoint.DEFAULT_TIMELINE || Regex("^[0-9a-f]{32}$").matches(id))

    override suspend fun saveGroup(endpoint: ServerEndpoint, token: String, ids: List<String>, batch: String,
                                   destinationUri: String, limit: Long, onProgress: (Long) -> Unit) = withContext(dispatcher) {
        try {
            val path = TimelineJson.zipPath(jsonRequest(endpoint.content("/api/v1/export/group-zip-link"), "POST", token,
                TimelineJson.groupBody(ids, batch), limit = 4096, expectedStatus = 201))
            // The ticket selects the timeline. Navigate to it exactly as issued, without a bearer.
            val connection = configured(endpoint.url(path), "GET", null)
            val cancellation = disconnectOnCancellation(connection)
            try {
                connection.setRequestProperty("Accept", "application/zip")
                connection.setRequestProperty("Accept-Encoding", "identity")
                val status = connection.responseCode
                if (status != 200) throw FerryJson.error(readBounded(connection.errorStream, FerryJson.MAX_JSON_BYTES), status)
                connection.inputStream.use { input ->
                    contentStore.create(destinationUri).use { output ->
                        var written = 0L
                        val buffer = ByteArray(BUFFER_BYTES)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            written += count
                            if (written > limit) throw FerryProtocolException("The group ZIP is larger than its files allow.")
                            output.write(buffer, 0, count)
                            onProgress(written)
                        }
                        // A ZIP that was not sealed ends before its central directory.
                        if (written < 22) throw FerryProtocolException("The group ZIP ended early.")
                    }
                }
            } finally {
                cancellation?.dispose()
                connection.disconnect()
            }
        } catch (error: Exception) {
            if (contentStore.delete(destinationUri)) throw error
            val message = (error.message ?: "Group ZIP failed") + " The incomplete destination file could not be removed."
            throw if (error is FerryApiException) FerryApiException(error.status, error.code, message, cleanupFailed = true)
            else FerryProtocolException(message, error)
        }
    }

    override suspend fun integrations(endpoint: ServerEndpoint, token: String): List<IntegrationToken> =
        IntegrationJson.list(jsonRequest(endpoint.url("/api/v1/settings/integrations"), "GET", token, expectedStatus = 200))

    override suspend fun createIntegration(endpoint: ServerEndpoint, token: String, name: String, scope: TokenScope, timeline: String?): IssuedToken =
        IntegrationJson.issued(jsonRequest(endpoint.url("/api/v1/settings/integrations"), "POST", token,
            IntegrationJson.createBody(name, scope, timeline), limit = 4096, expectedStatus = 201))

    override suspend fun regenerateIntegration(endpoint: ServerEndpoint, token: String, id: String): IssuedToken {
        FerryJson.requireId(id)
        return IntegrationJson.issued(jsonRequest(endpoint.url("/api/v1/settings/integrations/$id/regenerate"), "POST", token,
            limit = 4096, expectedStatus = 200))
    }

    override suspend fun revokeIntegration(endpoint: ServerEndpoint, token: String, id: String) = withContext(dispatcher) {
        FerryJson.requireId(id)
        val connection = configured(endpoint.url("/api/v1/settings/integrations/$id"), "DELETE", token)
        val cancellation = disconnectOnCancellation(connection)
        try {
            val status = connection.responseCode
            if (status != 204) throw FerryJson.error(readBounded(connection.errorStream, FerryJson.MAX_JSON_BYTES), status)
        } finally {
            cancellation?.dispose()
            connection.disconnect()
        }
    }

    override suspend fun localAi(endpoint: ServerEndpoint, token: String, enabled: Boolean?, revision: String?): LocalAiStatus =
        IntegrationJson.ai(if (enabled == null) jsonRequest(endpoint.url("/api/v1/settings/local-ai"), "GET", token, expectedStatus = 200)
            else jsonRequest(endpoint.url("/api/v1/settings/local-ai"), "PUT", token, IntegrationJson.aiBody(enabled, checkNotNull(revision)),
                expectedStatus = 200))

    override suspend fun submitInteraction(endpoint: ServerEndpoint, token: String, timeline: String, body: ByteArray, id: String): AiReceipt {
        FerryJson.requireId(timeline)
        return IntegrationJson.receipt(jsonRequest(endpoint.url("/api/v1/timelines/$timeline/interactions"), "POST", token, body, limit = 4096), id)
    }

    override suspend fun aiProgress(endpoint: ServerEndpoint, token: String, timeline: String, epoch: String?, after: Long?): ProgressView {
        FerryJson.requireId(timeline)
        require((epoch == null) == (after == null))
        val query = if (epoch == null) "" else "epoch=${epoch.also(FerryJson::requireId)}&after=$after"
        return AgentProgressJson.view(jsonRequest(endpoint.url("/api/v1/timelines/$timeline/ai/progress", query), "GET", token,
            expectedStatus = 200, readTimeout = PROGRESS_TIMEOUT_MS))
    }

    override suspend fun interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String): AiReceipt {
        FerryJson.requireId(timeline); FerryJson.requireId(id)
        return IntegrationJson.receipt(jsonRequest(endpoint.url("/api/v1/timelines/$timeline/interactions/$id"), "GET", token,
            limit = 4096, expectedStatus = 200), id)
    }

    override suspend fun createTimeline(endpoint: ServerEndpoint, token: String, name: String): TimelineInfo =
        TimelineJson.created(jsonRequest(endpoint.url("/api/v1/timelines"), "POST", token, TimelineJson.nameBody(name, null),
            expectedStatus = 201), name)

    override suspend fun renameTimeline(endpoint: ServerEndpoint, token: String, id: String, name: String, expectedName: String): TimelineInfo {
        FerryJson.requireId(id)
        return TimelineJson.created(jsonRequest(endpoint.url("/api/v1/timelines/$id"), "PATCH", token, TimelineJson.nameBody(name, expectedName),
            expectedStatus = 200), name).also { if (it.id != id) throw FerryProtocolException("Invalid timeline response.") }
    }

    override suspend fun removeTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String): Long {
        FerryJson.requireId(id)
        return TimelineJson.cleared(jsonRequest(endpoint.url("/api/v1/timelines/$id"), "DELETE", token,
            TimelineJson.removeBody(revision), expectedStatus = 200), id)
    }

    override suspend fun devices(endpoint: ServerEndpoint, token: String): List<FerryDevice> =
        FerryJson.devices(jsonRequest(endpoint.url("/api/v1/devices"), "GET", token, expectedStatus = 200))

    override suspend fun revokeDevice(endpoint: ServerEndpoint, token: String, id: String) =
        deleteNoContent(endpoint, token, "/api/v1/devices/${id.also(FerryJson::requireId)}")

    override suspend fun devicePhoto(endpoint: ServerEndpoint, token: String, id: String): DevicePhoto = withContext(dispatcher) {
        FerryJson.requireId(id)
        val connection = configured(endpoint.url("/api/v1/devices/$id/photo"), "GET", token)
        connection.setRequestProperty("Accept", "image/jpeg, image/png, image/webp")
        val cancellation = disconnectOnCancellation(connection)
        try {
            val status = connection.responseCode
            if (status != 200) throw FerryJson.error(readBounded(connection.errorStream, FerryJson.MAX_JSON_BYTES), status)
            val type = connection.contentType?.substringBefore(';')?.trim()?.lowercase()
            if (type !in setOf("image/jpeg", "image/png", "image/webp")) throw FerryProtocolException("Ferry Server returned an invalid photo.")
            DevicePhoto(readBounded(connection.inputStream, MAX_PHOTO_BYTES), FerryJson.photoRevision(connection.getHeaderField("ETag")))
        } finally {
            cancellation?.dispose()
            connection.disconnect()
        }
    }

    override suspend fun setDevicePhoto(endpoint: ServerEndpoint, token: String, id: String, png: ByteArray): String =
        FerryJson.photoRevisionBody(jsonRequest(endpoint.url("/api/v1/devices/${id.also(FerryJson::requireId)}/photo"), "PUT", token, png,
            headers = mapOf("Content-Type" to "image/png"), expectedStatus = 200))

    override suspend fun removeDevicePhoto(endpoint: ServerEndpoint, token: String, id: String) =
        deleteNoContent(endpoint, token, "/api/v1/devices/${id.also(FerryJson::requireId)}/photo")

    override suspend fun setDisplayName(endpoint: ServerEndpoint, token: String, id: String, name: String): String =
        FerryJson.displayNameBody(jsonRequest(endpoint.url("/api/v1/devices/${id.also(FerryJson::requireId)}/name"), "PUT", token,
            FerryJson.nameBody(name), expectedStatus = 200))

    override suspend fun removeDisplayName(endpoint: ServerEndpoint, token: String, id: String) =
        deleteNoContent(endpoint, token, "/api/v1/devices/${id.also(FerryJson::requireId)}/name")

    private suspend fun deleteNoContent(endpoint: ServerEndpoint, token: String, path: String) = withContext(dispatcher) {
        val connection = configured(endpoint.url(path), "DELETE", token)
        val cancellation = disconnectOnCancellation(connection)
        try {
            val status = connection.responseCode
            if (status != 204) throw FerryJson.error(readBounded(connection.errorStream, FerryJson.MAX_JSON_BYTES), status)
        } finally {
            cancellation?.dispose()
            connection.disconnect()
        }
    }

    override suspend fun tags(endpoint: ServerEndpoint, token: String): TagCatalog =
        TagJson.catalog(jsonRequest(endpoint.url("/api/v1/tags"), "GET", token, expectedStatus = 200))

    override suspend fun createTag(endpoint: ServerEndpoint, token: String, draft: TagDraft, timeline: String): TagInfo =
        TagJson.created(jsonRequest(endpoint.url("/api/v1/tags"), "POST", token, TagJson.createBody(draft, timeline), expectedStatus = 201), draft, timeline)

    override suspend fun updateTag(endpoint: ServerEndpoint, token: String, tag: TagInfo, draft: TagDraft, timeline: String, expectedRevision: String): TagUpdate {
        FerryJson.requireId(tag.id)
        return TagJson.updated(jsonRequest(endpoint.url("/api/v1/tags/${tag.id}"), "PATCH", token,
            TagJson.updateBody(expectedRevision, tag, draft, timeline), expectedStatus = 200), tag.id, draft, timeline)
    }

    override suspend fun copyTags(endpoint: ServerEndpoint, token: String, from: String, to: String, ids: List<String>, expectedRevision: String): TagCopyResult =
        TagJson.copied(jsonRequest(endpoint.url("/api/v1/tags/copy"), "POST", token, TagJson.copyBody(expectedRevision, from, to, ids),
            expectedStatus = 200), to, ids)

    override suspend fun deleteTag(endpoint: ServerEndpoint, token: String, id: String, expectedRevision: String): Long {
        FerryJson.requireId(id)
        return TagJson.removed(jsonRequest(endpoint.url("/api/v1/tags/$id"), "DELETE", token, TagJson.deleteBody(expectedRevision), expectedStatus = 200))
    }

    override suspend fun tagUsage(endpoint: ServerEndpoint, token: String, id: String): TagUsage {
        FerryJson.requireId(id)
        return TagJson.usage(jsonRequest(endpoint.url("/api/v1/tags/$id/usage"), "GET", token, expectedStatus = 200))
    }

    override suspend fun setMessageTags(endpoint: ServerEndpoint, token: String, ids: List<String>, add: List<String>, remove: List<String>): List<TagChange> =
        TagJson.changes(jsonRequest(endpoint.content("/api/v1/messages/tags"), "POST", token, TagJson.assignBody(ids, add, remove),
            expectedStatus = 200), ids, add, remove)

    // Inline preview only. Refuse over-budget metadata before making a request.
    override suspend fun attachment(
        endpoint: ServerEndpoint,
        token: String,
        file: FerryFile,
    ): ByteArray = withContext(dispatcher) {
        if (!file.canPreviewInline) throw FerryProtocolException("Save this file to view it.")
        val connection = configured(endpoint.content(file.downloadUrl), "GET", token)
        val cancellation = disconnectOnCancellation(connection)
        try {
            val status = connection.responseCode
            if (status !in 200..299) {
                throw FerryJson.error(readBounded(connection.errorStream, FerryJson.MAX_JSON_BYTES), status)
            }
            // Allocate the admitted size once, not a growing buffer plus a second full copy.
            val bytes = ByteArray(file.size.toInt())
            DataInputStream(connection.inputStream).use { input ->
                try { input.readFully(bytes) } catch (error: EOFException) {
                    throw FerryProtocolException("Image preview is shorter than declared.", error)
                }
                if (input.read() != -1) throw FerryProtocolException("Image preview is larger than declared.")
            }
            bytes
        } finally {
            cancellation?.dispose()
            connection.disconnect()
        }
    }

    private suspend fun jsonRequest(
        url: String,
        method: String,
        token: String?,
        body: ByteArray? = null,
        headers: Map<String, String> = emptyMap(),
        limit: Int = FerryJson.MAX_JSON_BYTES,
        expectedStatus: Int? = null,
        readTimeout: Int? = null,
        responseHeaders: ((HttpURLConnection) -> Unit)? = null,
    ): ByteArray = withContext(dispatcher) {
        val connection = configured(url, method, token)
        if (readTimeout != null) connection.readTimeout = readTimeout
        val cancellation = disconnectOnCancellation(connection)
        headers.forEach(connection::setRequestProperty)
        try {
            if (body != null) {
                connection.doOutput = true
                if ("Content-Type" !in headers) connection.setRequestProperty("Content-Type", "application/json")
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            readJsonResponse(connection, limit).also {
                if (expectedStatus != null && connection.responseCode != expectedStatus) throw FerryProtocolException("Unexpected Ferry response status.")
                responseHeaders?.invoke(connection)
            }
        } finally {
            cancellation?.dispose()
            connection.disconnect()
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private suspend fun disconnectOnCancellation(connection: HttpURLConnection): DisposableHandle? {
        val job = currentCoroutineContext()[Job] ?: return null
        return job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            if (cause is kotlinx.coroutines.CancellationException) connection.disconnect()
        }
    }

    private fun configured(url: String, method: String, token: String?): HttpURLConnection {
        return openConnection(URL(url)).apply {
            requestMethod = method
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
        }
    }

    private fun readJsonResponse(connection: HttpURLConnection, limit: Int = FerryJson.MAX_JSON_BYTES): ByteArray {
        val status = connection.responseCode
        val bytes = readBounded(
            if (status in 200..299) connection.inputStream else connection.errorStream,
            limit,
        )
        if (status !in 200..299) throw FerryJson.error(bytes, status)
        val mediaType = connection.contentType?.substringBefore(';')?.trim()?.lowercase()
        if (mediaType != "application/json") throw FerryProtocolException("Ferry Server returned non-JSON data.")
        return bytes
    }

    private fun readBounded(input: InputStream?, limit: Int): ByteArray {
        if (input == null) return ByteArray(0)
        input.use {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val count = it.read(buffer)
                if (count < 0) return output.toByteArray()
                total += count
                if (total > limit) throw FerryProtocolException("Ferry response is too large.")
                output.write(buffer, 0, count)
            }
        }
    }

    private fun safeFilename(value: String): String {
        val leaf = value.substringAfterLast('/').substringAfterLast('\\')
        return leaf.replace("\\", "_").replace("\"", "_").replace("\r", "_").replace("\n", "_")
            .takeIf { it.isNotBlank() } ?: "file"
    }

    private fun safeMediaType(value: String): String = value.takeIf {
        it.length <= 127 && it.count { character -> character == '/' } == 1 &&
            it.none { character -> character <= ' ' || character == '\u007f' }
    } ?: "application/octet-stream"

    companion object {
        private const val BUFFER_BYTES = 256 shl 10
        private const val TIMEOUT_MS = 15_000
        private const val MAX_PHOTO_BYTES = 256 shl 10
        // The server holds a progress read for up to 25 seconds.
        private const val PROGRESS_TIMEOUT_MS = 40_000
    }
}

package com.max1874.ferry

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

interface FerryService {
    suspend fun join(endpoint: ServerEndpoint, deviceName: String, password: String): AccessClaim
    suspend fun session(endpoint: ServerEndpoint, token: String): FerryDevice
    suspend fun sessionInfo(endpoint: ServerEndpoint, token: String): SessionInfo = SessionInfo(session(endpoint, token))
    suspend fun arrivals(endpoint: ServerEndpoint, token: String, after: Long, limit: Int): MessagesPage =
        throw FerryProtocolException("Notifications are unavailable.")
    suspend fun headCursor(endpoint: ServerEndpoint, token: String): Long =
        throw FerryProtocolException("Notifications are unavailable.")
    suspend fun aiProgress(endpoint: ServerEndpoint, token: String, timeline: String, epoch: String?, after: Long?): ProgressView =
        throw FerryProtocolException("Agent progress is unavailable.")
    suspend fun submitInteraction(endpoint: ServerEndpoint, token: String, timeline: String, body: ByteArray, id: String): AiReceipt =
        throw FerryProtocolException("Agent interactions are unavailable.")
    suspend fun interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String): AiReceipt =
        throw FerryProtocolException("Agent receipts are unavailable.")
    suspend fun localAi(endpoint: ServerEndpoint, token: String, enabled: Boolean? = null, revision: String? = null): LocalAiStatus =
        throw FerryProtocolException("AI compatibility is unavailable.")
    suspend fun serverStorage(endpoint: ServerEndpoint, token: String): ServerStorage
    suspend fun revokeDevice(endpoint: ServerEndpoint, token: String, id: String): Unit = throw FerryProtocolException("Device revocation is unavailable.")
    suspend fun devices(endpoint: ServerEndpoint, token: String): List<FerryDevice>
    suspend fun devicePhoto(endpoint: ServerEndpoint, token: String, id: String): DevicePhoto
    suspend fun setDevicePhoto(endpoint: ServerEndpoint, token: String, id: String, png: ByteArray): String
    suspend fun removeDevicePhoto(endpoint: ServerEndpoint, token: String, id: String)
    suspend fun setDisplayName(endpoint: ServerEndpoint, token: String, id: String, name: String): String
    suspend fun removeDisplayName(endpoint: ServerEndpoint, token: String, id: String)
    suspend fun deviceProfile(endpoint: ServerEndpoint, token: String, id: String): FerryDevice
    suspend fun imageLimit(endpoint: ServerEndpoint, token: String): Long =
        throw FerryProtocolException("Image size settings are unavailable on this server.")
    suspend fun setImageLimit(endpoint: ServerEndpoint, token: String, value: Long, expected: Long): Long =
        throw FerryProtocolException("Image size settings are unavailable on this server.")
    suspend fun fileLimit(endpoint: ServerEndpoint, token: String): Long
    suspend fun setFileLimit(endpoint: ServerEndpoint, token: String, value: Long, expected: Long): Long
    /** Reads the server-wide link preview switch, or sets it to [enabled]; the answer is the stored value. */
    suspend fun linkPreviews(endpoint: ServerEndpoint, token: String, enabled: Boolean? = null): Boolean = false
    suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?): FerryMessage = sendText(endpoint, token, text)
    suspend fun sendReply(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?, replyTo: String, replyGroup: Boolean): FerryMessage =
        throw FerryProtocolException("Replies are not supported by this client adapter.")
    suspend fun sendExpiringFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, limit: Long, batchId: String?, expiresIn: Long?, progress: (Long) -> Unit): FerryMessage =
        sendGroupedFile(endpoint, token, file, limit, batchId, progress)
    /** [sendId] lets the server recognize a repeat of the same send; it then answers 409 `already_sent`. */
    suspend fun sendSharedText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?, sendId: String): FerryMessage =
        sendText(endpoint, token, text, expiresIn)
    suspend fun sendSharedFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, limit: Long, batchId: String?, expiresIn: Long?, sendId: String): FerryMessage =
        sendExpiringFile(endpoint, token, file, limit, batchId, expiresIn) {}
    suspend fun timelineRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Long? = null): TimelineRetention = throw FerryProtocolException("Auto-cleanup unavailable.")
    suspend fun setTimelineRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Long, expected: Long): Long = throw FerryProtocolException("Auto-cleanup unavailable.")
    suspend fun timelines(endpoint: ServerEndpoint, token: String): List<TimelineInfo> = throw FerryProtocolException("Timelines are unavailable.")
    suspend fun timelineDetail(endpoint: ServerEndpoint, token: String, id: String): TimelineDetail = throw FerryProtocolException("Timelines are unavailable.")
    suspend fun clearTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String): Long = throw FerryProtocolException("Timelines are unavailable.")
    suspend fun createTimeline(endpoint: ServerEndpoint, token: String, name: String): TimelineInfo = throw FerryProtocolException("Timelines are unavailable.")
    suspend fun renameTimeline(endpoint: ServerEndpoint, token: String, id: String, name: String, expectedName: String): TimelineInfo = throw FerryProtocolException("Timelines are unavailable.")
    suspend fun removeTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String): Long = throw FerryProtocolException("Timelines are unavailable.")
    suspend fun integrations(endpoint: ServerEndpoint, token: String): List<IntegrationToken> = throw FerryProtocolException("Tokens are unavailable.")
    suspend fun createIntegration(endpoint: ServerEndpoint, token: String, name: String, scope: TokenScope, timeline: String?): IssuedToken = throw FerryProtocolException("Tokens are unavailable.")
    suspend fun regenerateIntegration(endpoint: ServerEndpoint, token: String, id: String): IssuedToken = throw FerryProtocolException("Tokens are unavailable.")
    suspend fun revokeIntegration(endpoint: ServerEndpoint, token: String, id: String) { throw FerryProtocolException("Tokens are unavailable.") }
    suspend fun tags(endpoint: ServerEndpoint, token: String): TagCatalog = throw FerryApiException(404, "not_found", "Tags are unavailable on this server.")
    suspend fun createTag(endpoint: ServerEndpoint, token: String, draft: TagDraft, timeline: String): TagInfo = throw FerryApiException(404, "not_found", "Tags are unavailable on this server.")
    suspend fun updateTag(endpoint: ServerEndpoint, token: String, tag: TagInfo, draft: TagDraft, timeline: String, expectedRevision: String): TagUpdate = throw FerryApiException(404, "not_found", "Tags are unavailable on this server.")
    suspend fun copyTags(endpoint: ServerEndpoint, token: String, from: String, to: String, ids: List<String>, expectedRevision: String): TagCopyResult = throw FerryApiException(404, "not_found", "Tags are unavailable on this server.")
    suspend fun deleteTag(endpoint: ServerEndpoint, token: String, id: String, expectedRevision: String): Long = throw FerryApiException(404, "not_found", "Tags are unavailable on this server.")
    suspend fun tagUsage(endpoint: ServerEndpoint, token: String, id: String): TagUsage = throw FerryApiException(404, "not_found", "Tags are unavailable on this server.")
    suspend fun setMessageTags(endpoint: ServerEndpoint, token: String, ids: List<String>, add: List<String>, remove: List<String>): List<TagChange> = throw FerryApiException(404, "not_found", "Tags are unavailable on this server.")
    suspend fun taggedMessages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long, afterEdit: Long, afterFavorite: Long, afterTag: Long?): MessagesPage =
        favoriteMessages(endpoint, token, after, afterRetraction, afterEdit, afterFavorite)
    suspend fun access(endpoint: ServerEndpoint, token: String, newPassword: String? = null): Boolean
    suspend fun messages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long = 0, afterEdit: Long = 0): MessagesPage
    suspend fun history(endpoint: ServerEndpoint, token: String, kind: History, before: Long = 0): HistoryPage = throw PagingUnavailable(plainFeed = true)
    suspend fun plainFeed(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long): MessagesPage =
        messages(endpoint, token, after, afterRetraction)
    suspend fun search(endpoint: ServerEndpoint, token: String, query: SearchQuery, before: Long): SearchPage =
        throw FerryProtocolException("Search is unavailable on this server.")
    suspend fun liveMessage(endpoint: ServerEndpoint, token: String, id: String, sequence: Long): FerryMessage? =
        messages(endpoint, token, sequence - 1).messages.singleOrNull { it.id == id && it.sequence == sequence }
    suspend fun favoriteMessages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long, afterEdit: Long, afterFavorite: Long): MessagesPage =
        messages(endpoint, token, after, afterRetraction, afterEdit)
    suspend fun linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String): LinkPreview =
        throw FerryProtocolException("Link previews are unavailable.")
    suspend fun setFavorite(endpoint: ServerEndpoint, token: String, id: String, favorite: Boolean): FavoriteChange =
        throw FerryProtocolException("Favorites are unavailable on this server.")
    suspend fun editText(endpoint: ServerEndpoint, token: String, id: String, text: String, expectedEditSequence: Long): FerryMessage.Text
    suspend fun editText(endpoint: ServerEndpoint, token: String, id: String, text: String, expectedEditSequence: Long, dismissedPreviews: Set<String>): FerryMessage.Text =
        if (dismissedPreviews.isEmpty()) editText(endpoint, token, id, text, expectedEditSequence)
        else throw FerryProtocolException("Removing previews is unavailable.")
    suspend fun textHistory(endpoint: ServerEndpoint, token: String, id: String, before: Long = 0): TextHistoryPage =
        throw FerryProtocolException("Edit history is unavailable.")
    suspend fun retract(endpoint: ServerEndpoint, token: String, id: String)
    suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String): FerryMessage
    suspend fun forwardMessage(endpoint: ServerEndpoint, token: String, sourceTimeline: String, source: FerryMessage): FerryMessage =
        throw FerryProtocolException("Message forwarding is unavailable.")
    suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, limit: Long = FerryJson.MAX_FILE_BYTES): FerryMessage
    suspend fun sendGroupedFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, limit: Long, batchId: String?): FerryMessage =
        sendFile(endpoint, token, file, limit)
    suspend fun sendGroupedFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, limit: Long, batchId: String?, progress: (Long) -> Unit): FerryMessage =
        sendGroupedFile(endpoint, token, file, limit, batchId)
    suspend fun saveGroup(endpoint: ServerEndpoint, token: String, ids: List<String>, batch: String, destinationUri: String, limit: Long) {
        throw FerryProtocolException("Group ZIP is unavailable.")
    }
    suspend fun saveGroup(endpoint: ServerEndpoint, token: String, ids: List<String>, batch: String, destinationUri: String, limit: Long, onProgress: (Long) -> Unit) =
        saveGroup(endpoint, token, ids, batch, destinationUri, limit)
    suspend fun playbackUrl(endpoint: ServerEndpoint, token: String, message: FerryMessage.File): String =
        throw FerryProtocolException("Playback is unavailable.")
    suspend fun exportZipName(endpoint: ServerEndpoint, token: String): String = throw FerryProtocolException("ZIP export is unavailable.")
    suspend fun exportZip(endpoint: ServerEndpoint, token: String, destinationUri: String, onProgress: (Long) -> Unit = {}): Unit =
        throw FerryProtocolException("ZIP export is unavailable.")
    suspend fun download(endpoint: ServerEndpoint, token: String, file: FerryFile, destinationUri: String)
    suspend fun download(endpoint: ServerEndpoint, token: String, file: FerryFile, destinationUri: String, onProgress: (Long) -> Unit) =
        download(endpoint, token, file, destinationUri)
    suspend fun attachment(endpoint: ServerEndpoint, token: String, file: FerryFile): ByteArray
    suspend fun thumbnail(endpoint: ServerEndpoint, token: String, message: FerryMessage.File): ByteArray =
        throw FerryProtocolException("Update the Ferry server to load lightweight image previews.")
    suspend fun reconcileImagePreviews(endpoint: ServerEndpoint, token: String, ids: Set<String>): Set<String> = emptySet()
    fun pauseImagePreviews() {}
    fun forgetImagePreview(endpoint: ServerEndpoint, token: String, id: String) {}
    fun retireImagePreviews(endpoint: ServerEndpoint, token: String): Deferred<Exception?>? = null
}

class FerryClient(
    private val contentStore: ContentStore,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    imagePreviewDirectory: java.io.File? = null,
) : FerryService, ExportApi {
    private val imagePreviews = ImagePreviewCache(ImagePreviewDisk(imagePreviewDirectory), dispatcher)
    override fun pauseImagePreviews() = imagePreviews.pause()
    override fun forgetImagePreview(endpoint: ServerEndpoint, token: String, id: String) =
        imagePreviews.forget(ImagePreviewDisk.scope(endpoint.origin, token), id)
    override fun retireImagePreviews(endpoint: ServerEndpoint, token: String) =
        imagePreviews.retire(ImagePreviewDisk.scope(endpoint.origin, token))

    override suspend fun reconcileImagePreviews(endpoint: ServerEndpoint, token: String, ids: Set<String>): Set<String> =
        withContext(dispatcher) {
            imagePreviews.reconcile(ImagePreviewDisk.scope(endpoint.origin, token), ids,
                { validateImagePreviews(endpoint, token, it) }, force = true)
        }

    private suspend fun validateImagePreviews(endpoint: ServerEndpoint, token: String, ids: List<String>): Set<String> {
        require(ids.size <= 256)
        ids.forEach(FerryJson::requireId)
        val body = org.json.JSONObject().put("ids", org.json.JSONArray(ids)).toString().toByteArray()
        val bytes = jsonRequest(endpoint.url("/api/v1/image-previews/validate"), "POST", token, body,
            responseLimit = 16 * 1024, expectedStatus = 200)
        val values = org.json.JSONObject(String(bytes, Charsets.UTF_8)).getJSONArray("valid_ids")
        if (values.length() > ids.size) throw FerryProtocolException("Invalid image preview validation.")
        val valid = (0 until values.length()).map { values.getString(it) }
        if (valid.toSet().size != valid.size || !ids.containsAll(valid))
            throw FerryProtocolException("Invalid image preview validation.")
        return valid.toSet()
    }

    override suspend fun thumbnail(endpoint: ServerEndpoint, token: String, message: FerryMessage.File): ByteArray =
        withContext(dispatcher) {
            FerryJson.requireId(message.id)
            if (!message.file.canPreviewInline || message.file.downloadUrl != "/api/v1/files/${message.id}")
                throw FerryProtocolException("Save this file to view it.")
            imagePreviews.load(ImagePreviewDisk.scope(endpoint.origin, token), message.id,
                { validateImagePreviews(endpoint, token, it) }) {
                val connection = configured(endpoint.route("/api/v1/files/${message.id}/thumbnail"), "GET", token)
                connection.setRequestProperty("Accept", "image/jpeg")
                val cancellation = disconnectOnCancellation(connection)
                try {
                    val status = connection.responseCode
                    if (status != 200) throw FerryJson.error(readBounded(connection.errorStream, FerryJson.MAX_JSON_BYTES), status)
                    if (connection.contentType?.substringBefore(';')?.trim()?.lowercase() != "image/jpeg")
                        throw FerryProtocolException("Invalid image thumbnail type.")
                    val expires = connection.getHeaderField("X-Ferry-Preview-Expires-At")
                    if (runCatching { java.time.Instant.parse(expires) }.getOrNull() == null)
                        throw FerryProtocolException("Missing image preview expiry.")
                    val age = connection.getHeaderField("X-Ferry-Preview-Max-Age")?.toLongOrNull()
                        ?.takeIf { it in 1..ImagePreviewDisk.MAX_AGE_SECONDS }
                        ?: throw FerryProtocolException("Invalid image preview lifetime.")
                    val canPersist = connection.getHeaderField("X-Ferry-Thumbnail-Format") == "2"
                    val started = System.nanoTime()
                    val bytes = readBounded(connection.inputStream, ImagePreviewDisk.MAX_ENTRY_BYTES)
                    if (bytes.isEmpty()) throw FerryProtocolException("Empty image thumbnail.")
                    val remaining = age - (System.nanoTime() - started + 999_999_999) / 1_000_000_000
                    if (remaining < 1) throw FerryProtocolException("Image thumbnail expired during transfer.")
                    ImagePreviewBytes(bytes, remaining, canPersist)
                } finally { cancellation?.dispose(); connection.disconnect() }
            }
        }

    override suspend fun exportPage(endpoint: ServerEndpoint, token: String, after: Long, revision: String?): ExportPage =
        ExportManifest.parse(jsonRequest(endpoint.route("/api/v1/export", ExportManifest.query(after, revision)), "GET", token), after, revision)

    override suspend fun exportBytes(endpoint: ServerEndpoint, token: String, file: ExportFile, output: java.io.OutputStream) =
        withContext(dispatcher) {
            require(file.size in 0..FerryJson.MAX_FILE_BYTES)
            val connection = configured(endpoint.route(file.url), "GET", token)
            connection.setRequestProperty("Accept-Encoding", "identity")
            val cancellation = disconnectOnCancellation(connection)
            try {
                val status = connection.responseCode
                if (status != 200) throw FerryJson.error(readBounded(connection.errorStream, FerryJson.MAX_JSON_BYTES), status)
                val length = connection.getHeaderField("Content-Length")
                if (length != null && length.toLongOrNull() != file.size) throw FerryProtocolException("Unexpected download length.")
                connection.inputStream.use { input ->
                    val buffer = ByteArray(BUFFER_BYTES); var written = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer); if (count < 0) break
                        written += count
                        if (written > file.size) throw FerryProtocolException("Downloaded file is larger than declared.")
                        output.write(buffer, 0, count)
                    }
                    if (written != file.size) throw FerryProtocolException("Downloaded file size does not match the manifest.")
                }
            } finally { cancellation?.dispose(); connection.disconnect() }
        }

    override suspend fun join(endpoint: ServerEndpoint, deviceName: String, password: String): AccessClaim {
        val response = jsonRequest(
            endpoint.route("/api/v1/access/join"), "POST", null,
            FerryJson.joinBody(deviceName, password), mapOf("X-Ferry-Device-Kind" to "android"),
        )
        return FerryJson.accessClaim(response)
    }

    override suspend fun session(endpoint: ServerEndpoint, token: String): FerryDevice = sessionInfo(endpoint, token).device

    override suspend fun sessionInfo(endpoint: ServerEndpoint, token: String): SessionInfo {
        imagePreviews.maintenance()
        var features = ServerFeatures()
        val body = jsonRequest(endpoint.route("/api/v1/session"), "GET", token, responseHeaders = { connection ->
            features = ServerFeatures(connection.getHeaderField("X-Ferry-Sender-Names") == "1", connection.getHeaderField("X-Ferry-Sender-Photos") == "1", connection.getHeaderField("X-Ferry-Search") == "1",
                connection.getHeaderField("X-Ferry-Replies") == "1", connection.getHeaderField("X-Ferry-Reply-Groups") == "1",
                connection.getHeaderField("X-Ferry-Preview-Dismissal") == "1",
                connection.getHeaderField("X-Ferry-Text-History") == "1",
                messageForward = connection.getHeaderField("X-Ferry-Message-Forward") == "1",
                imageLimit = connection.getHeaderField("X-Ferry-Image-Limit") == "1",
                imagePreviews = connection.getHeaderField("X-Ferry-Image-Previews") == "1")
        })
        return SessionInfo(FerryJson.session(body), FerryJson.sessionFileLimit(body), features, FerryJson.sessionLinkPreviews(body),
            FerryJson.sessionImageLimit(body, features.imageLimit))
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

    override suspend fun submitInteraction(endpoint: ServerEndpoint, token: String, timeline: String, body: ByteArray, id: String): AiReceipt {
        FerryJson.requireId(timeline)
        return IntegrationJson.receipt(jsonRequest(endpoint.url("/api/v1/timelines/$timeline/interactions"), "POST", token, body, responseLimit = 4096), id)
    }

    override suspend fun aiProgress(endpoint: ServerEndpoint, token: String, timeline: String, epoch: String?, after: Long?): ProgressView {
        FerryJson.requireId(timeline)
        require((epoch == null) == (after == null) && (after ?: 0L) >= 0)
        val query = if (epoch == null) "" else "epoch=${epoch.also(FerryJson::requireId)}&after=$after"
        return AgentProgressJson.view(jsonRequest(endpoint.url("/api/v1/timelines/$timeline/ai/progress", query), "GET", token,
            expectedStatus = 200, readTimeout = 40_000, responseLimit = 8 shl 20))
    }

    override suspend fun interactionReceipt(endpoint: ServerEndpoint, token: String, timeline: String, id: String): AiReceipt {
        FerryJson.requireId(timeline); FerryJson.requireId(id)
        return IntegrationJson.receipt(jsonRequest(endpoint.url("/api/v1/timelines/$timeline/interactions/$id"), "GET", token,
            responseLimit = 4096, expectedStatus = 200), id)
    }

    override suspend fun localAi(endpoint: ServerEndpoint, token: String, enabled: Boolean?, revision: String?): LocalAiStatus =
        IntegrationJson.ai(if (enabled == null) jsonRequest(endpoint.url("/api/v1/settings/local-ai"), "GET", token, expectedStatus = 200)
            else jsonRequest(endpoint.url("/api/v1/settings/local-ai"), "PUT", token, IntegrationJson.aiBody(enabled, checkNotNull(revision)),
                expectedStatus = 200))

    override suspend fun serverStorage(endpoint: ServerEndpoint, token: String): ServerStorage =
        FerryJson.serverStorage(jsonRequest(endpoint.route("/api/v1/server/storage"), "GET", token, responseLimit = 4096))

    override suspend fun revokeDevice(endpoint: ServerEndpoint, token: String, id: String) =
        deleteNoContent(endpoint, token, "/api/v1/devices/${id.also(FerryJson::requireId)}")

    override suspend fun devices(endpoint: ServerEndpoint, token: String): List<FerryDevice> =
        FerryJson.devices(jsonRequest(endpoint.route("/api/v1/devices"), "GET", token))

    override suspend fun devicePhoto(endpoint: ServerEndpoint, token: String, id: String): DevicePhoto = withContext(dispatcher) {
        FerryJson.requireId(id)
        val connection = configured(endpoint.route("/api/v1/devices/$id/photo"), "GET", token)
        connection.setRequestProperty("Accept", "image/jpeg, image/png, image/webp")
        val cancellation = disconnectOnCancellation(connection)
        try {
            val status = connection.responseCode
            if (status != 200) throw FerryJson.error(readBounded(connection.errorStream, FerryJson.MAX_JSON_BYTES), status)
            val type = connection.contentType?.substringBefore(';')?.trim()?.lowercase()
            if (type !in setOf("image/jpeg", "image/png", "image/webp")) throw FerryProtocolException("Ferry Server returned an invalid photo.")
            DevicePhoto(readBounded(connection.inputStream, 256 * 1024), FerryJson.photoRevision(connection.getHeaderField("ETag")))
        } finally {
            cancellation?.dispose()
            connection.disconnect()
        }
    }

    override suspend fun setDevicePhoto(endpoint: ServerEndpoint, token: String, id: String, png: ByteArray): String {
        FerryJson.requireId(id)
        require(png.size in 1..256 * 1024)
        return FerryJson.photoRevisionBody(jsonRequest(endpoint.route("/api/v1/devices/$id/photo"), "PUT", token, png,
            headers = mapOf("Content-Type" to "image/png")))
    }

    override suspend fun removeDevicePhoto(endpoint: ServerEndpoint, token: String, id: String) =
        deleteNoContent(endpoint, token, "/api/v1/devices/${id.also(FerryJson::requireId)}/photo")

    override suspend fun setDisplayName(endpoint: ServerEndpoint, token: String, id: String, name: String): String {
        FerryJson.requireId(id)
        require(name.isNotBlank() && validProfileName(name))
        return FerryJson.displayNameBody(jsonRequest(endpoint.route("/api/v1/devices/$id/name"), "PUT", token,
            org.json.JSONObject().put("name", name).toString().toByteArray(Charsets.UTF_8)))
    }

    override suspend fun removeDisplayName(endpoint: ServerEndpoint, token: String, id: String) =
        deleteNoContent(endpoint, token, "/api/v1/devices/${id.also(FerryJson::requireId)}/name")

    override suspend fun deviceProfile(endpoint: ServerEndpoint, token: String, id: String): FerryDevice {
        FerryJson.requireId(id)
        return FerryJson.deviceProfile(jsonRequest(endpoint.route("/api/v1/devices"), "GET", token), id)
    }

    private suspend fun deleteNoContent(endpoint: ServerEndpoint, token: String, path: String) = withContext(dispatcher) {
        val connection = configured(endpoint.route(path), "DELETE", token)
        val cancellation = disconnectOnCancellation(connection)
        try {
            val status = connection.responseCode
            if (status != 204) throw FerryJson.error(readBounded(connection.errorStream, FerryJson.MAX_JSON_BYTES), status)
        } finally {
            cancellation?.dispose()
            connection.disconnect()
        }
    }

    override suspend fun imageLimit(endpoint: ServerEndpoint, token: String): Long =
        FerryJson.imageLimit(jsonRequest(endpoint.url("/api/v1/settings/image-limit"), "GET", token, expectedStatus = 200))

    override suspend fun setImageLimit(endpoint: ServerEndpoint, token: String, value: Long, expected: Long): Long {
        require(FerryImageLimit.valid(value) && FerryImageLimit.valid(expected))
        val stored = FerryJson.imageLimit(jsonRequest(endpoint.url("/api/v1/settings/image-limit"), "PUT", token,
            FerryJson.imageLimitBody(value, expected), expectedStatus = 200))
        if (stored != value) throw FerryProtocolException("The server did not confirm this maximum image size.")
        return stored
    }

    override suspend fun fileLimit(endpoint: ServerEndpoint, token: String): Long =
        FerryJson.fileLimit(jsonRequest(endpoint.route("/api/v1/settings/file-limit"), "GET", token))

    override suspend fun setFileLimit(endpoint: ServerEndpoint, token: String, value: Long, expected: Long): Long {
        require(value in 1..FerryFileLimit.MAX_BYTES && expected in 1..FerryFileLimit.MAX_BYTES)
        val stored = FerryJson.fileLimit(jsonRequest(endpoint.route("/api/v1/settings/file-limit"), "PUT", token,
            FerryJson.fileLimitBody(value, expected)))
        if (stored != value) throw FerryProtocolException("The server did not confirm this maximum file size.")
        return stored
    }

    override suspend fun linkPreviews(endpoint: ServerEndpoint, token: String, enabled: Boolean?): Boolean {
        val url = endpoint.route("/api/v1/settings/link-previews")
        val stored = FerryJson.linkPreviews(if (enabled == null) jsonRequest(url, "GET", token)
            else jsonRequest(url, "PUT", token, FerryJson.linkPreviewsBody(enabled)))
        if (enabled != null && stored != enabled) throw FerryProtocolException("The server did not confirm link previews.")
        return stored
    }

    override suspend fun timelines(endpoint: ServerEndpoint, token: String): List<TimelineInfo> =
        TimelineJson.catalog(jsonRequest(endpoint.url("/api/v1/timelines"), "GET", token))

    override suspend fun timelineDetail(endpoint: ServerEndpoint, token: String, id: String): TimelineDetail =
        TimelineJson.detail(jsonRequest(endpoint.url("/api/v1/timelines/${checkedTimeline(id)}"), "GET", token), id)

    override suspend fun clearTimeline(endpoint: ServerEndpoint, token: String, id: String, revision: String): Long =
        TimelineJson.cleared(jsonRequest(endpoint.url("/api/v1/timelines/${checkedTimeline(id)}/clear"), "POST", token,
            TimelineJson.clearBody(revision)), id)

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
            TimelineJson.removeBody(revision)), id)
    }
    override suspend fun timelineRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Long?): TimelineRetention {
        seconds?.let { require(Durations.valid(it)) }
        return RetentionJson.decode(jsonRequest(endpoint.url("/api/v1/timelines/${checkedTimeline(id)}/retention", seconds?.let { "seconds=$it" }.orEmpty()),
            "GET", token, responseLimit = 4096, expectedStatus = 200), preview = seconds != null)
    }

    override suspend fun setTimelineRetention(endpoint: ServerEndpoint, token: String, id: String, seconds: Long, expected: Long): Long {
        val stored = RetentionJson.decode(jsonRequest(endpoint.url("/api/v1/timelines/${checkedTimeline(id)}/retention"), "PUT", token,
            RetentionJson.body(seconds, expected), responseLimit = 4096, expectedStatus = 200), preview = false).seconds
        if (stored != seconds) throw FerryProtocolException("The server did not confirm this auto-cleanup setting.")
        return stored
    }

    private fun checkedTimeline(id: String): String {
        require(id == ServerEndpoint.DEFAULT_TIMELINE || Regex("^[0-9a-f]{32}$").matches(id))
        return id
    }

    override suspend fun integrations(endpoint: ServerEndpoint, token: String): List<IntegrationToken> =
        IntegrationJson.list(jsonRequest(endpoint.route("/api/v1/settings/integrations"), "GET", token))

    override suspend fun createIntegration(endpoint: ServerEndpoint, token: String, name: String, scope: TokenScope, timeline: String?): IssuedToken =
        IntegrationJson.issued(jsonRequest(endpoint.route("/api/v1/settings/integrations"), "POST", token,
            IntegrationJson.createBody(name, scope, timeline), responseLimit = 4096))

    override suspend fun regenerateIntegration(endpoint: ServerEndpoint, token: String, id: String): IssuedToken {
        FerryJson.requireId(id)
        return IntegrationJson.issued(jsonRequest(endpoint.route("/api/v1/settings/integrations/$id/regenerate"), "POST", token,
            responseLimit = 4096))
    }

    override suspend fun revokeIntegration(endpoint: ServerEndpoint, token: String, id: String) = withContext(dispatcher) {
        FerryJson.requireId(id)
        val connection = configured(endpoint.route("/api/v1/settings/integrations/$id"), "DELETE", token)
        val cancellation = disconnectOnCancellation(connection)
        try {
            val status = connection.responseCode
            if (status != 204) throw FerryJson.error(readBounded(connection.errorStream, FerryJson.MAX_JSON_BYTES), status)
        } finally {
            cancellation?.dispose()
            connection.disconnect()
        }
    }

    override suspend fun access(endpoint: ServerEndpoint, token: String, newPassword: String?): Boolean {
        val body = newPassword?.let { org.json.JSONObject().put("password", it).toString().toByteArray(Charsets.UTF_8) }
        return FerryJson.accessRequired(jsonRequest(
            endpoint.route("/api/v1/settings/access"), if (body == null) "GET" else "PUT", token, body,
        ))
    }

    override suspend fun history(endpoint: ServerEndpoint, token: String, kind: History, before: Long): HistoryPage {
        require(before >= 0)
        val query = "history=${kind.wire}&limit=${FerryJson.HISTORY_LIMIT}" + if (before == 0L) "" else "&before=$before"
        return FerryJson.history(jsonRequest(endpoint.route("/api/v1/messages", query), "GET", token, responseLimit = FerryJson.MAX_HISTORY_BYTES), kind, before)
    }
    override suspend fun plainFeed(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long): MessagesPage =
        FerryJson.messages(jsonRequest(endpoint.route("/api/v1/messages", "after=$after&after_retraction=$afterRetraction&limit=${FerryJson.MESSAGE_PAGE_LIMIT}"), "GET", token))

    override suspend fun search(endpoint: ServerEndpoint, token: String, query: SearchQuery, before: Long): SearchPage =
        FerryJson.searchPage(jsonRequest(endpoint.route("/api/v1/search", query.parameters(before)), "GET", token, responseLimit = FerryJson.MAX_HISTORY_BYTES), before)

    override suspend fun liveMessage(endpoint: ServerEndpoint, token: String, id: String, sequence: Long): FerryMessage? {
        FerryJson.requireId(id); require(sequence > 0)
        val page = FerryJson.messages(jsonRequest(endpoint.route("/api/v1/messages", "live_only=1&after=${sequence - 1}&after_edit=0&limit=1"), "GET", token))
        return page.messages.singleOrNull { it.id == id && it.sequence == sequence && id !in page.retractedIds }
    }

    override suspend fun linkPreview(endpoint: ServerEndpoint, token: String, id: String, url: String): LinkPreview = withContext(dispatcher) {
        FerryJson.requireId(id)
        require(url.length in 1..4096)
        val body = org.json.JSONObject().put("url", url).toString().toByteArray()
        val bytes = jsonRequest(endpoint.route("/api/v1/messages/$id/link-preview"), "POST", token, body,
            responseLimit = LinkPreview.MAX_RESPONSE_BYTES)
        LinkPreview.decode(bytes, url)
    }

    override suspend fun setFavorite(endpoint: ServerEndpoint, token: String, id: String, favorite: Boolean): FavoriteChange {
        FerryJson.requireId(id)
        val change = FerryJson.favorite(jsonRequest(endpoint.route("/api/v1/messages/$id/favorite"), "PUT", token, FerryJson.favoriteBody(favorite)))
        if (change.id != id || change.favorite != favorite) throw FerryProtocolException("Favorite response does not match the request")
        return change
    }

    override suspend fun favoriteMessages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long, afterEdit: Long, afterFavorite: Long): MessagesPage =
        FerryJson.messages(jsonRequest(endpoint.route("/api/v1/messages",
            "live_only=1&after=$after&after_retraction=$afterRetraction&after_edit=$afterEdit&after_favorite=$afterFavorite&limit=${FerryJson.MESSAGE_PAGE_LIMIT}"), "GET", token))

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

    override suspend fun taggedMessages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long, afterEdit: Long, afterFavorite: Long, afterTag: Long?): MessagesPage =
        FerryJson.messages(jsonRequest(endpoint.route("/api/v1/messages",
            "live_only=1&after=$after&after_retraction=$afterRetraction&after_edit=$afterEdit&after_favorite=$afterFavorite" + (afterTag?.let { "&after_tag=$it" } ?: "") + "&limit=${FerryJson.MESSAGE_PAGE_LIMIT}"), "GET", token))

    override suspend fun messages(endpoint: ServerEndpoint, token: String, after: Long, afterRetraction: Long, afterEdit: Long): MessagesPage {
        require(after >= 0 && afterRetraction >= 0 && afterEdit >= 0)
        return FerryJson.messages(
            jsonRequest(
                endpoint.route("/api/v1/messages", "live_only=1&after=$after&after_retraction=$afterRetraction&after_edit=$afterEdit&limit=${FerryJson.MESSAGE_PAGE_LIMIT}"),
                "GET",
                token,
            ),
        )
    }

    override suspend fun editText(endpoint: ServerEndpoint, token: String, id: String, text: String, expectedEditSequence: Long): FerryMessage.Text {
        FerryJson.requireId(id)
        require(expectedEditSequence >= 0 && MessageEdit(id, expectedEditSequence, text).validation == null)
        val message = FerryJson.message(jsonRequest(endpoint.route("/api/v1/messages/$id/text"), "PUT", token,
            FerryJson.editBody(text, expectedEditSequence)))
        if (message !is FerryMessage.Text || message.id != id || message.text != text || message.editSequence <= expectedEditSequence) {
            throw FerryProtocolException("The server did not confirm this edit. Compare the current version before retrying.")
        }
        return message
    }

    override suspend fun editText(endpoint: ServerEndpoint, token: String, id: String, text: String,
                                  expectedEditSequence: Long, dismissedPreviews: Set<String>): FerryMessage.Text {
        FerryJson.requireId(id)
        require(expectedEditSequence >= 0 && MessageEdit(id, expectedEditSequence, text).validation == null)
        val message = FerryJson.message(jsonRequest(endpoint.route("/api/v1/messages/$id/text"), "PUT", token,
            FerryJson.editBody(text, expectedEditSequence, dismissedPreviews)))
        if (message !is FerryMessage.Text || message.id != id || message.text != text ||
            message.editSequence <= expectedEditSequence || !message.dismissedPreviews.containsAll(dismissedPreviews))
            throw FerryProtocolException("The server did not confirm this edit. Compare the current version before retrying.")
        return message
    }

    override suspend fun textHistory(endpoint: ServerEndpoint, token: String, id: String, before: Long): TextHistoryPage {
        FerryJson.requireId(id)
        require(before >= 0)
        val query = "limit=50" + if (before > 0) "&before=$before" else ""
        return TextHistoryJson.decode(jsonRequest(endpoint.route("/api/v1/messages/$id/text-history", query), "GET", token,
            responseLimit = FerryJson.MAX_HISTORY_BYTES), id, before)
    }

    override suspend fun retract(endpoint: ServerEndpoint, token: String, id: String) {
        jsonRequest(endpoint.route("/api/v1/messages/$id"), "DELETE", token)
    }

    override suspend fun sendReply(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?, replyTo: String, replyGroup: Boolean): FerryMessage =
        FerryJson.message(jsonRequest(endpoint.route("/api/v1/messages/text"), "POST", token,
            FerryJson.textBody(text, expiresIn, replyTo, replyGroup)))

    override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String): FerryMessage = sendText(endpoint, token, text, null)

    override suspend fun sendText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?): FerryMessage =
        FerryJson.message(
            jsonRequest(endpoint.route("/api/v1/messages/text"), "POST", token, FerryJson.textBody(text, expiresIn)),
        )

    override suspend fun forwardMessage(endpoint: ServerEndpoint, token: String, sourceTimeline: String, source: FerryMessage): FerryMessage {
        FerryJson.requireId(source.id)
        val version = when (source) { is FerryMessage.Text -> source.editSequence; is FerryMessage.File -> 0L }
        require(version >= 0)
        val body = org.json.JSONObject().put("source_timeline_id", checkedTimeline(sourceTimeline))
            .put("source_message_id", source.id).put("source_edit_sequence", version).toString().toByteArray(Charsets.UTF_8)
        val copied = FerryJson.message(jsonRequest(endpoint.route("/api/v1/messages/forward"), "POST", token, body,
            expectedStatus = 201, readTimeout = if (source is FerryMessage.File) 75_000 else TIMEOUT_MS))
        if (!forwardCopyMatches(source, copied)) throw FerryProtocolException("The destination did not confirm this forward.")
        return copied
    }

    override suspend fun sendFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, limit: Long): FerryMessage =
        sendGroupedFile(endpoint, token, file, limit, null)

    override suspend fun sendGroupedFile(
        endpoint: ServerEndpoint,
        token: String,
        file: SelectedContent,
        limit: Long,
        batchId: String?,
    ): FerryMessage = sendGroupedFile(endpoint, token, file, limit, batchId, {})

    override suspend fun sendGroupedFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, limit: Long,
                                        batchId: String?, progress: (Long) -> Unit): FerryMessage =
        sendExpiringFile(endpoint, token, file, limit, batchId, null, progress)

    override suspend fun sendSharedText(endpoint: ServerEndpoint, token: String, text: String, expiresIn: Long?, sendId: String): FerryMessage =
        FerryJson.message(jsonRequest(endpoint.route("/api/v1/messages/text"), "POST", token, FerryJson.textBody(text, expiresIn),
            mapOf("X-Ferry-Send-ID" to sendId)))

    override suspend fun sendSharedFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, limit: Long,
                                        batchId: String?, expiresIn: Long?, sendId: String): FerryMessage =
        uploadFile(endpoint, token, file, limit, batchId, expiresIn, sendId) {}

    override suspend fun sendExpiringFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, limit: Long,
                                          batchId: String?, expiresIn: Long?, progress: (Long) -> Unit): FerryMessage =
        uploadFile(endpoint, token, file, limit, batchId, expiresIn, null, progress)

    private suspend fun uploadFile(endpoint: ServerEndpoint, token: String, file: SelectedContent, limit: Long, batchId: String?,
                                   expiresIn: Long?, sendId: String?, progress: (Long) -> Unit): FerryMessage = withContext(dispatcher) {
        expiresIn?.let { require(Durations.valid(it)) }
        require(limit in 1..FerryJson.MAX_FILE_BYTES)
        checkUploadSize(file.size, limit, file.name)
        val boundary = "Ferry-${UUID.randomUUID()}"
        val connection = configured(endpoint.route("/api/v1/messages/file"), "POST", token)
        connection.readTimeout = 75_000 // The server may sync a large file before acknowledging it.
        batchId?.let { FerryJson.requireId(it); connection.setRequestProperty("X-Ferry-Batch-ID", it) }
        expiresIn?.let { connection.setRequestProperty("X-Ferry-Expires-In", it.toString()) }
        sendId?.let { connection.setRequestProperty("X-Ferry-Send-ID", it) }
        val cancellation = disconnectOnCancellation(connection)
        connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        connection.doOutput = true
        connection.setChunkedStreamingMode(BUFFER_BYTES)
        try {
            connection.outputStream.use { output ->
                val safeName = safeFilename(file.name)
                output.write("--$boundary\r\n".toByteArray())
                output.write("Content-Disposition: form-data; name=\"file\"; filename=\"$safeName\"\r\n".toByteArray())
                output.write("Content-Type: ${safeMediaType(file.mediaType)}\r\n\r\n".toByteArray())
                file.open(contentStore).use { it.copyUploadTo(output, file.size, limit, file.name, currentCoroutineContext(), progress) }
                output.write("\r\n--$boundary--\r\n".toByteArray())
            }
            FerryJson.message(readJsonResponse(connection))
        } finally {
            cancellation?.dispose()
            connection.disconnect()
        }
    }

    override suspend fun download(endpoint: ServerEndpoint, token: String, file: FerryFile, destinationUri: String) =
        download(endpoint, token, file, destinationUri) {}

    override suspend fun download(
        endpoint: ServerEndpoint,
        token: String,
        file: FerryFile,
        destinationUri: String,
        onProgress: (Long) -> Unit,
    ) = withContext(dispatcher) {
        require(file.size in 0..FerryJson.MAX_FILE_BYTES)
        val connection = configured(endpoint.route(file.downloadUrl), "GET", token)
        connection.setRequestProperty("Accept-Encoding", "identity")
        val cancellation = disconnectOnCancellation(connection)
        try {
            val status = connection.responseCode
            if (status !in 200..299) {
                throw FerryJson.error(readBounded(connection.errorStream, FerryJson.MAX_JSON_BYTES), status)
            }
            val length = connection.getHeaderField("Content-Length")
            if (length != null && length.toLongOrNull() != file.size) throw FerryProtocolException("Unexpected download length.")
            var written = 0L
            contentStore.create(destinationUri).use { output ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        written += count
                        if (written > FerryJson.MAX_FILE_BYTES || written > file.size) {
                            throw FerryProtocolException("Downloaded file is larger than declared.")
                        }
                        output.write(buffer, 0, count)
                        onProgress(written)
                    }
                }
            }
            if (written != file.size) throw FerryProtocolException("Downloaded file size does not match the message.")
        } catch (error: Exception) {
            if (contentStore.delete(destinationUri)) throw error
            val message = (error.message ?: "Download failed") +
                " The incomplete destination file could not be removed."
            throw if (error is FerryApiException) FerryApiException(error.status, error.code, message, cleanupFailed = true)
            else FerryProtocolException(message, error)
        } finally {
            cancellation?.dispose()
            connection.disconnect()
        }
    }

    // Inline images have their own memory budget, independent of the server transfer limit.
    override suspend fun attachment(
        endpoint: ServerEndpoint,
        token: String,
        file: FerryFile,
    ): ByteArray = withContext(dispatcher) {
        if (!file.canPreviewInline) throw FerryProtocolException("Save this file to view it.")
        val connection = configured(endpoint.route(file.downloadUrl), "GET", token)
        val cancellation = disconnectOnCancellation(connection)
        try {
            val status = connection.responseCode
            if (status !in 200..299) {
                throw FerryJson.error(readBounded(connection.errorStream, FerryJson.MAX_JSON_BYTES), status)
            }
            val bytes = ByteArray(file.size.toInt())
            java.io.DataInputStream(connection.inputStream).use { input ->
                try { input.readFully(bytes) } catch (error: java.io.EOFException) {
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

    override suspend fun saveGroup(endpoint: ServerEndpoint, token: String, ids: List<String>, batch: String, destinationUri: String, limit: Long) =
        saveGroup(endpoint, token, ids, batch, destinationUri, limit) {}

    override suspend fun saveGroup(endpoint: ServerEndpoint, token: String, ids: List<String>, batch: String, destinationUri: String, limit: Long, onProgress: (Long) -> Unit) =
        streamZip(endpoint, destinationUri, "group ZIP", limit, onProgress) {
            jsonRequest(endpoint.route("/api/v1/export/group-zip-link"), "POST", token, GroupZipJson.body(ids, batch), responseLimit = 4096)
        }

    override suspend fun playbackUrl(endpoint: ServerEndpoint, token: String, message: FerryMessage.File): String {
        FerryJson.requireId(message.id)
        val path = "/api/v1/files/${message.id}"
        require(message.file.downloadUrl == path && message.file.playbackKind != null)
        val bytes = jsonRequest(endpoint.route("$path/link"), "POST", token, responseLimit = 4096, expectedStatus = 201)
        return FerryJson.playbackUrl(bytes, endpoint, token)
    }

    override suspend fun exportZipName(endpoint: ServerEndpoint, token: String): String =
        "Ferry-${exportPage(endpoint, token, 0, null).archiveId}.zip"

    override suspend fun exportZip(endpoint: ServerEndpoint, token: String, destinationUri: String, onProgress: (Long) -> Unit) =
        streamZip(endpoint, destinationUri, "export ZIP", Long.MAX_VALUE, onProgress) {
            jsonRequest(endpoint.route("/api/v1/export/zip-link"), "POST", token, responseLimit = 4096)
        }

    private suspend fun streamZip(endpoint: ServerEndpoint, destinationUri: String, label: String, limit: Long, onProgress: (Long) -> Unit,
                                  ticket: suspend () -> ByteArray) = withContext(dispatcher) {
        try {
            val path = GroupZipJson.path(ticket())
            // The ticket selects the timeline. Navigate to it exactly as issued, without a bearer.
            val connection = configured(endpoint.route(path), "GET", null)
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
                            if (written > limit) throw FerryProtocolException("The $label is larger than its files allow.")
                            output.write(buffer, 0, count)
                            onProgress(written)
                        }
                        // A ZIP that was not sealed ends before its central directory.
                        if (written < 22) throw FerryProtocolException("The $label ended early.")
                    }
                }
            } finally {
                cancellation?.dispose()
                connection.disconnect()
            }
        } catch (error: Exception) {
            if (contentStore.delete(destinationUri)) {
                // Cancelling disconnects the read; report the cancellation, not the I/O error it caused.
                currentCoroutineContext().ensureActive()
                throw error
            }
            val message = (error.message ?: "${label.replaceFirstChar { it.uppercase() }} failed") + " The incomplete destination file could not be removed."
            throw if (error is FerryApiException) FerryApiException(error.status, error.code, message, cleanupFailed = true)
            else FerryProtocolException(message, error)
        }
    }

    private suspend fun jsonRequest(
        url: String,
        method: String,
        token: String?,
        body: ByteArray? = null,
        headers: Map<String, String> = emptyMap(),
        responseHeaders: ((HttpURLConnection) -> Unit)? = null,
        responseLimit: Int = FerryJson.MAX_JSON_BYTES,
        expectedStatus: Int? = null,
        readTimeout: Int = TIMEOUT_MS,
    ): ByteArray = withContext(dispatcher) {
        val connection = configured(url, method, token)
        connection.readTimeout = readTimeout
        val cancellation = disconnectOnCancellation(connection)
        headers.forEach(connection::setRequestProperty)
        try {
            if (body != null) {
                connection.doOutput = true
                if ("Content-Type" !in headers) connection.setRequestProperty("Content-Type", "application/json")
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            readJsonResponse(connection, responseLimit).also {
                if (expectedStatus != null && connection.responseCode != expectedStatus) throw FerryProtocolException("Unexpected response status.")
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
    }
}

package com.max1874.ferry

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.Base64

enum class DeviceKind(val wire: String) {
    IPHONE("iphone"), IPAD("ipad"), MAC("mac"), ANDROID("android"), WINDOWS("windows"), BROWSER("browser");

    companion object {
        fun decode(value: String): DeviceKind = entries.firstOrNull { it.wire == value }
            ?: throw FerryProtocolException("Unknown device kind: $value")
    }
}

data class FerryDevice(val id: String, val name: String, val kind: DeviceKind, val createdAt: String)

data class FerryFile(
    val name: String,
    val mediaType: String,
    val size: Long,
    val downloadUrl: String,
) {
    val canPreviewInline: Boolean get() = mediaType.startsWith("image/") && size in 1..MAX_INLINE_IMAGE_BYTES

    companion object {
        // Encoded bytes fetched automatically. Save always uses the streaming download instead.
        const val MAX_INLINE_IMAGE_BYTES = 8L shl 20
    }
}

sealed interface FerryMessage {
    val id: String
    val sequence: Long
    val senderName: String
    val senderKind: DeviceKind
    val createdAt: String
    val isCurrentDevice: Boolean

    data class Text(
        override val id: String,
        override val sequence: Long,
        override val senderName: String,
        override val senderKind: DeviceKind,
        override val createdAt: String,
        val text: String,
        override val isCurrentDevice: Boolean = false,
        val editSequence: Long = 0,
        val editedBy: String? = null,
    ) : FerryMessage {
        val editLabel: String? get() = if (editSequence == 0L) null else editedBy?.let { "Edited by $it" } ?: "Edited"
    }

    data class File(
        override val id: String,
        override val sequence: Long,
        override val senderName: String,
        override val senderKind: DeviceKind,
        override val createdAt: String,
        val file: FerryFile,
        override val isCurrentDevice: Boolean = false,
        // Canonical server key, already qualified by the authenticated sender.
        val batchId: String? = null,
    ) : FerryMessage
}

data class AccessClaim(val device: FerryDevice, val token: String)
data class FavoriteChange(val id: String, val favorite: Boolean, val sequence: Long)
data class MessagesPage(val messages: List<FerryMessage>, val nextCursor: Long,
                        val retractedIds: List<String> = emptyList(), val nextRetractionCursor: Long = 0,
                        val editedMessages: List<FerryMessage.Text> = emptyList(), val nextEditCursor: Long = 0,
                        val favoriteChanges: List<FavoriteChange> = emptyList(), val nextFavoriteCursor: Long? = null)

open class FerryProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)
class PagingUnavailable : FerryProtocolException("Update your Ferry server and reconnect to use paged chat history, favorites and search.")
class FerryApiException(val status: Int, val code: String, message: String, val cleanupFailed: Boolean = false) : Exception(message)

object FerryJson {
    private val idPattern = Regex("^[0-9a-f]{32}$")
    const val MAX_FILE_BYTES = FerryFileLimit.MAX_BYTES
    const val MAX_TEXT_BYTES = 64 shl 10
    const val MESSAGE_PAGE_LIMIT = 2
    const val MAX_JSON_BYTES = 2 shl 20
    const val HISTORY_LIMIT = 50
    // One text body can use six JSON bytes per UTF-8 byte. Forward polling may also
    // carry edits, and deliberately keeps its smaller request and response budgets.
    const val MAX_HISTORY_BYTES = HISTORY_LIMIT * (6 * MAX_TEXT_BYTES + 4096)

    fun accessClaim(bytes: ByteArray): AccessClaim = decode(bytes) { root ->
        val token = requiredString(root, "token")
        requireToken(token)
        AccessClaim(device(root.getJSONObject("device")), token)
    }

    fun accessRequired(bytes: ByteArray): Boolean = decode(bytes) {
        it.get("password_required") as? Boolean ?: throw FerryProtocolException("Invalid access settings")
    }

    internal fun playbackUrl(bytes: ByteArray, endpoint: ServerEndpoint, deviceToken: String): String = decode(bytes) { root ->
        val prefix = "/api/v1/downloads/"
        val path = root.opt("url") as? String ?: throw FerryProtocolException("Missing playback link")
        if (!path.startsWith(prefix)) throw FerryProtocolException("Invalid playback link")
        val ticket = path.substring(prefix.length)
        if (ticket == deviceToken) throw FerryProtocolException("Invalid playback link")
        requireToken(ticket) // Exactly one canonical 256-bit ticket, never a URL, query or relative path.
        endpoint.url(path, "play=1")
    }

    fun serverStorage(bytes: ByteArray): ServerStorage = decode(bytes) {
        ServerStorage(integer(it, "available_bytes"), integer(it, "total_bytes"))
    }

    fun session(bytes: ByteArray): FerryDevice = decode(bytes) { device(it.getJSONObject("device")) }

    fun messages(bytes: ByteArray): MessagesPage = decode(bytes) { root ->
        val values = root.getJSONArray("messages")
        val messages = buildList(values.length()) {
            for (index in 0 until values.length()) add(message(values.getJSONObject(index)))
        }
        val cursor = root.getLong("next_cursor")
        if (cursor < 0 || messages.zipWithNext().any { (a, b) -> a.sequence >= b.sequence }) {
            throw FerryProtocolException("Invalid message cursor or ordering")
        }
        val retractions = root.optJSONArray("retracted_ids") ?: JSONArray()
        val ids = buildList(retractions.length()) {
            for (index in 0 until retractions.length()) add(retractions.getString(index).also(::requireId))
        }
        val retractionCursor = root.optLong("next_retraction_cursor", 0)
        if (retractionCursor < 0) throw FerryProtocolException("Invalid retraction cursor")
        val updates = if (root.isNull("edited_messages")) JSONArray() else root.getJSONArray("edited_messages")
        val edited = buildList(updates.length()) {
            for (index in 0 until updates.length()) {
                val text = message(updates.getJSONObject(index)) as? FerryMessage.Text
                    ?: throw FerryProtocolException("Edit stream contains a non-text message")
                if (text.editSequence <= 0) throw FerryProtocolException("Missing edit version")
                add(text)
            }
        }
        val editCursor = if (root.has("next_edit_cursor")) root.getLong("next_edit_cursor") else 0L
        if (editCursor < (edited.lastOrNull()?.editSequence ?: 0L) || edited.zipWithNext().any { (a, b) -> a.editSequence >= b.editSequence }) {
            throw FerryProtocolException("Invalid edit cursor or ordering")
        }
        val favoriteCursor = if (root.has("next_favorite_cursor")) integer(root, "next_favorite_cursor") else null
        if ((favoriteCursor != null) != root.has("favorite_changes")) throw FerryProtocolException("Incomplete favorite stream")
        val favorites = if (favoriteCursor == null) emptyList() else {
            val rows = root.getJSONArray("favorite_changes")
            if (rows.length() > MESSAGE_PAGE_LIMIT) throw FerryProtocolException("Oversized favorite page")
            List(rows.length()) { favorite(rows.getJSONObject(it)) }.also { changes ->
                if (favoriteCursor < (changes.lastOrNull()?.sequence ?: 0L) || changes.any { it.sequence == 0L } ||
                    changes.zipWithNext().any { (a, b) -> a.sequence >= b.sequence } || changes.distinctBy { it.id }.size != changes.size) {
                    throw FerryProtocolException("Invalid favorite cursor or ordering")
                }
            }
        }
        MessagesPage(messages, cursor, ids, retractionCursor, edited, editCursor, favorites, favoriteCursor)
    }

    fun searchPage(bytes: ByteArray, before: Long): SearchPage = decode(bytes) { root ->
        descendingPage(root, before)
    }

    fun history(bytes: ByteArray, kind: History, before: Long): HistoryPage = decode(bytes) { root ->
        val rows = descendingPage(root, before)
        fun cursor(key: String): Long {
            if (!root.has(key)) throw PagingUnavailable()
            return integer(root, key).also { if (it < 0) throw FerryProtocolException("Invalid $key") }
        }
        val page = HistoryPage(rows, cursor("next_cursor"), cursor("next_retraction_cursor"), cursor("next_edit_cursor"), cursor("next_favorite_cursor"))
        if (rows.messages.any { it.sequence > page.nextCursor || (it is FerryMessage.Text && it.editSequence > page.nextEditCursor) } ||
            rows.favoriteChanges.any { it.sequence > page.nextFavoriteCursor || (kind == History.FAVORITES && !it.favorite) }) {
            throw FerryProtocolException("Invalid history snapshot")
        }
        page
    }

    private fun descendingPage(root: JSONObject, before: Long): SearchPage {
        // Old servers may ignore history= and return a perfectly valid *forward* page.
        if (!root.has("has_more") || !root.has("next_before") || !root.has("favorite_changes")) throw PagingUnavailable()
        val rows = root.getJSONArray("messages")
        if (rows.length() > HISTORY_LIMIT) throw FerryProtocolException("Oversized history page")
        val messages = List(rows.length()) { message(rows.getJSONObject(it)) }
        val more = root.get("has_more") as? Boolean ?: throw FerryProtocolException("Invalid history continuation")
        val next = integer(root, "next_before")
        if ((before != 0L && messages.any { it.sequence >= before }) ||
            messages.zipWithNext().any { (a, b) -> a.sequence <= b.sequence } ||
            messages.distinctBy { it.id }.size != messages.size ||
            (more && next != messages.lastOrNull()?.sequence) || (!more && next != 0L)) {
            throw FerryProtocolException("Invalid history ordering or cursor")
        }
        val states = root.getJSONArray("favorite_changes")
        if (states.length() > messages.size) throw FerryProtocolException("Excess favorite states")
        val ids = messages.mapTo(mutableSetOf()) { it.id }
        val favorites = List(states.length()) { favorite(states.getJSONObject(it)) }
        if (favorites.any { !ids.remove(it.id) }) throw FerryProtocolException("Mismatched favorite states")
        // No version for this ID means never starred, not a newer unstar event.
        return SearchPage(messages, next, favorites + ids.map { FavoriteChange(it, false, 0) })
    }

    fun message(bytes: ByteArray): FerryMessage = decode(bytes, ::message)

    fun error(bytes: ByteArray, status: Int): FerryApiException {
        return try {
            val detail = JSONObject(bytes.toString(Charsets.UTF_8)).getJSONObject("error")
            FerryApiException(status, requiredString(detail, "code"), requiredString(detail, "message"))
        } catch (_: Exception) {
            FerryApiException(status, "http_error", "Ferry Server returned HTTP $status")
        }
    }

    fun joinBody(deviceName: String, password: String): ByteArray = JSONObject()
        .put("device_name", deviceName)
        .put("password", password)
        .toString().toByteArray(Charsets.UTF_8)

    fun favoriteBody(favorite: Boolean): ByteArray = JSONObject().put("favorite", favorite).toString().toByteArray(Charsets.UTF_8)

    fun favorite(bytes: ByteArray): FavoriteChange = decode(bytes, ::favorite)

    private fun favorite(value: JSONObject): FavoriteChange {
        val id = requiredString(value, "id").also(::requireId)
        val starred = value.get("favorite") as? Boolean ?: throw FerryProtocolException("Invalid favorite state")
        val sequence = integer(value, "sequence")
        if (sequence < 0 || (sequence == 0L && starred)) throw FerryProtocolException("Invalid favorite version")
        return FavoriteChange(id, starred, sequence)
    }

    private fun integer(value: JSONObject, key: String): Long = when (val number = value.get(key)) {
        is Long -> number
        is Int -> number.toLong()
        else -> throw FerryProtocolException("Invalid $key")
    }

    fun textBody(text: String): ByteArray = JSONObject().put("text", text).toString().toByteArray(Charsets.UTF_8)

    fun editBody(text: String, expected: Long): ByteArray = JSONObject().put("text", text)
        .put("expected_edit_sequence", expected).toString().toByteArray(Charsets.UTF_8)

    private fun device(value: JSONObject): FerryDevice {
        val id = requiredString(value, "id")
        requireId(id)
        val name = requiredString(value, "name")
        val createdAt = requiredString(value, "created_at")
        requireTimestamp(createdAt)
        return FerryDevice(id, name, DeviceKind.decode(requiredString(value, "kind")), createdAt)
    }

    private fun message(value: JSONObject): FerryMessage {
        val id = requiredString(value, "id")
        requireId(id)
        val sequence = value.getLong("sequence")
        if (sequence < 1) throw FerryProtocolException("Invalid message sequence")
        val sender = requiredString(value, "sender_name")
        val senderKind = DeviceKind.decode(requiredString(value, "sender_kind"))
        val createdAt = requiredString(value, "created_at")
        requireTimestamp(createdAt)
        val mine = value.optBoolean("is_current_device", false)
        val hasText = value.has("text") && !value.isNull("text")
        val hasFile = value.has("file") && !value.isNull("file")
        return when (requiredString(value, "kind")) {
            "text" -> {
                if (!hasText || hasFile) throw FerryProtocolException("Text message payload does not match kind")
                val version = if (value.has("edit_sequence")) value.getLong("edit_sequence") else 0L
                if (version < 0) throw FerryProtocolException("Invalid edit version")
                val editor = if (value.isNull("edited_by")) null else value.getString("edited_by").takeIf { it.isNotBlank() }
                FerryMessage.Text(id, sequence, sender, senderKind, createdAt, requiredString(value, "text"), mine, version, editor)
            }
            "file" -> {
                if (hasText || !hasFile) throw FerryProtocolException("File message payload does not match kind")
                val file = value.getJSONObject("file")
                val size = file.getLong("size")
                if (size < 0 || size > MAX_FILE_BYTES) throw FerryProtocolException("Invalid file size")
                val downloadUrl = requiredString(file, "download_url")
                if (downloadUrl != "/api/v1/files/$id") throw FerryProtocolException("Invalid file download URL")
                FerryMessage.File(
                    id, sequence, sender, senderKind, createdAt,
                    FerryFile(requiredString(file, "name"), requiredString(file, "media_type"), size, downloadUrl),
                    mine, if (value.isNull("batch_id")) null else (value.get("batch_id") as? String)?.also(::requireId)
                        ?: throw FerryProtocolException("Invalid batch ID"),
                )
            }
            else -> throw FerryProtocolException("Unknown message kind")
        }
    }

    private fun requiredString(value: JSONObject, key: String): String {
        val result = value.getString(key)
        if (result.isEmpty()) throw FerryProtocolException("Empty $key")
        return result
    }

    internal fun requireId(value: String) {
        if (!idPattern.matches(value)) throw FerryProtocolException("Invalid Ferry ID")
    }

    private fun requireTimestamp(value: String) {
        try {
            Instant.parse(value)
        } catch (error: Exception) {
            throw FerryProtocolException("Invalid timestamp", error)
        }
    }

    private fun requireToken(value: String) {
        val decoded = try { Base64.getUrlDecoder().decode(value) } catch (_: IllegalArgumentException) { null }
        if (decoded?.size != 32 || Base64.getUrlEncoder().withoutPadding().encodeToString(decoded) != value) {
            throw FerryProtocolException("Invalid device credential")
        }
    }

    private fun <T> decode(bytes: ByteArray, block: (JSONObject) -> T): T {
        return try {
            block(JSONObject(bytes.toString(Charsets.UTF_8)))
        } catch (error: FerryProtocolException) {
            throw error
        } catch (error: Exception) {
            throw FerryProtocolException("Invalid Ferry response", error)
        }
    }
}

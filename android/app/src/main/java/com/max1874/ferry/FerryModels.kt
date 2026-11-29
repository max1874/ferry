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

/** [lastSeen] is only in the Devices list, and null when the server doesn't report it. */
data class FerryDevice(val id: String, val name: String, val kind: DeviceKind, val createdAt: String, val lastSeen: LastSeen? = null,
                       /** The device's shared photo revision and display name, from the devices list on a capable server. */
                       val photo: String? = null, val displayName: String? = null)

/** The joined device that sent a message, with its current shared photo revision and display name as read. */
data class SenderProfile(val id: String, val photo: String? = null, val displayName: String? = null)

/** A device's shared photo bytes and their revision (the ETag). */
class DevicePhoto(val bytes: ByteArray, val revision: String?)

/** A device's last contact, as the server measured it when it built the list. */
sealed interface LastSeen {
    /** Not seen since the server started recording contacts. */
    data object Unrecorded : LastSeen
    /** This long before the server's `server_time`, so this device's clock doesn't matter. */
    data class Ago(val millis: Long) : LastSeen
}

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

/** Optional capabilities from the session's response headers. Absent on an older server. */
data class ServerFeatures(val replies: Boolean = false, val senderPhotos: Boolean = false, val senderNames: Boolean = false,
                          /** X-Ferry-Reply-Groups: a reply may quote a file group's whole send (reply_to_group). */
                          val replyGroups: Boolean = false)
data class SessionInfo(val device: FerryDevice, val features: ServerFeatures = ServerFeatures())

/** A reply's quoted original. When it was recalled, expired or cleaned up only [id] remains, with [available] false. */
data class ReplyRef(val id: String, val available: Boolean, val sequence: Long? = null, val kind: String? = null,
                    val senderName: String? = null, val text: String? = null, val file: ReplyFile? = null,
                    /** A reply to a whole send: the live files of that send now. Below 2 the group no longer exists. */
                    val groupCount: Long? = null) {
    /** The quote can be opened: the server resolved it with a position and a known kind (and, for a group, a group). */
    val live: Boolean get() = available && sequence != null && sequence > 0 && (kind == "text" || kind == "file") &&
        (groupCount == null || kind == "file" && groupCount >= 2)
    val group: Boolean get() = groupCount != null
    val sender: String get() = senderName?.takeIf { it.isNotBlank() } ?: "Unknown device"
    val excerpt: String get() = when {
        kind == "file" && file != null && groupCount != null -> groupReplyExcerpt(groupCount, file.name)
        kind == "file" && file != null -> "${file.name} · ${file.mediaType}"
        else -> text.orEmpty()
    }
}

/** A whole send is quoted through its first file (the Web's replyExcerpt). */
internal fun groupReplyExcerpt(count: Number, firstName: String) = "$count files · $firstName"
data class ReplyFile(val name: String, val mediaType: String)

/** The quote's sender and excerpt as the composer preview shows them (the Web's replySender / replyExcerpt). */
internal val FerryMessage.replySender: String get() = if (agent) "Agent" else senderName.ifBlank { "Unknown device" }
internal val FerryMessage.replyExcerpt: String get() = when (this) {
    is FerryMessage.File -> "${file.name} · ${file.mediaType}"
    is FerryMessage.Text -> text
}

/** One one-shot choice on a connector reply. callback_data is opaque: never a prompt, command or URL. */
data class ReplyChoice(val text: String, val callbackData: String)

sealed interface FerryMessage {
    val id: String
    /** Ferry recorded this as a connector result. Only such rows may carry a reply menu. */
    val agent: Boolean
    val replyMarkup: List<List<ReplyChoice>>?
    /** Text edits, or a connector's menu change on a file result. Zero when never edited. */
    val version: Long
    val sequence: Long
    val senderName: String
    val senderKind: DeviceKind
    val createdAt: String
    val isCurrentDevice: Boolean
    /** RFC 3339 time the server recalls this message, or null when it never expires. Edits never change it. */
    val expiresAt: String?
    /** Tag IDs as this row was read. The current set lives in [Tags]; see [Tags.ids]. */
    val tags: List<String>
    /** The sending device, absent for connector results and older messages. */
    val profile: SenderProfile?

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
        override val agent: Boolean = false,
        override val replyMarkup: List<List<ReplyChoice>>? = null,
        override val expiresAt: String? = null,
        override val tags: List<String> = emptyList(),
        /** The original this text replies to, resolved by the server on every read. */
        val replyTo: ReplyRef? = null,
        override val profile: SenderProfile? = null,
    ) : FerryMessage {
        override val version: Long get() = editSequence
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
        override val agent: Boolean = false,
        override val replyMarkup: List<List<ReplyChoice>>? = null,
        /** Menu edit version of a connector file result, never a change to its bytes. */
        val menuSequence: Long = 0,
        override val expiresAt: String? = null,
        override val tags: List<String> = emptyList(),
        override val profile: SenderProfile? = null,
    ) : FerryMessage {
        override val version: Long get() = menuSequence
    }
}

data class AccessClaim(val device: FerryDevice, val token: String)
data class FavoriteChange(val id: String, val favorite: Boolean, val sequence: Long)
data class MessagesPage(val messages: List<FerryMessage>, val nextCursor: Long,
                        val retractedIds: List<String> = emptyList(), val nextRetractionCursor: Long = 0,
                        val editedMessages: List<FerryMessage> = emptyList(), val nextEditCursor: Long = 0,
                        val favoriteChanges: List<FavoriteChange> = emptyList(), val nextFavoriteCursor: Long? = null,
                        val tagChanges: List<TagChange> = emptyList(), val nextTagCursor: Long? = null, val tagsRevision: String? = null)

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

    fun devices(bytes: ByteArray): List<FerryDevice> = decode(bytes) { root ->
        val rows = root.getJSONArray("devices")
        // An older server sends neither server_time nor last_seen_at.
        val serverTime = root.optString("server_time").takeIf { root.has("server_time") }?.let(::instant)
        List(rows.length()) {
            val row = rows.getJSONObject(it)
            val device = device(row)
            if (serverTime == null) device else device.copy(lastSeen =
                if (!row.has("last_seen_at") || row.isNull("last_seen_at")) LastSeen.Unrecorded
                else LastSeen.Ago(maxOf(0L, java.time.Duration.between(instant(requiredString(row, "last_seen_at")), serverTime).toMillis())))
        }.also { list ->
            if (list.distinctBy { it.id }.size != list.size) throw FerryProtocolException("Duplicate device in list")
        }
    }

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
                val row = message(updates.getJSONObject(index))
                // A connector can change the menu on the representative file of a file-only result.
                if (row is FerryMessage.File && !row.agent) throw FerryProtocolException("Edit stream contains a non-text message")
                if (row.version <= 0) throw FerryProtocolException("Missing edit version")
                add(row)
            }
        }
        val editCursor = if (root.has("next_edit_cursor")) root.getLong("next_edit_cursor") else 0L
        if (editCursor < (edited.lastOrNull()?.version ?: 0L) || edited.zipWithNext().any { (a, b) -> a.version >= b.version }) {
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
        val tags = TagJson.stream(root, MESSAGE_PAGE_LIMIT)
        MessagesPage(messages, cursor, ids, retractionCursor, edited, editCursor, favorites, favoriteCursor,
            tags?.changes.orEmpty(), tags?.cursor, tags?.revision)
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
        val tags = TagJson.snapshot(root)
        val page = HistoryPage(rows, cursor("next_cursor"), cursor("next_retraction_cursor"), cursor("next_edit_cursor"), cursor("next_favorite_cursor"),
            tags?.first, tags?.second)
        if (rows.messages.any { it.sequence > page.nextCursor || it.version > page.nextEditCursor } ||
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

    fun textBody(text: String, expiresIn: Long? = null, replyTo: String? = null, replyGroup: Boolean = false): ByteArray = JSONObject().put("text", text).apply {
        require(!replyGroup || replyTo != null)
        if (expiresIn != null) put("expires_in", expiresIn.also { require(Durations.valid(it)) })
        if (replyTo != null) put("reply_to", replyTo.also(::requireId))
        if (replyGroup) put("reply_to_group", true)
    }.toString().toByteArray(Charsets.UTF_8)

    fun editBody(text: String, expected: Long): ByteArray = JSONObject().put("text", text)
        .put("expected_edit_sequence", expected).toString().toByteArray(Charsets.UTF_8)

    private fun device(value: JSONObject): FerryDevice {
        val id = requiredString(value, "id")
        requireId(id)
        val name = requiredString(value, "name")
        val createdAt = requiredString(value, "created_at")
        requireTimestamp(createdAt)
        return FerryDevice(id, name, DeviceKind.decode(requiredString(value, "kind")), createdAt,
            photo = (value.opt("photo") as? String)?.takeIf(photoPattern::matches),
            displayName = (value.opt("display_name") as? String)?.trim()?.takeIf { it.isNotEmpty() })
    }

    private val photoPattern = Regex("^[0-9a-f]{16}$")
    internal fun photoRevision(value: String?): String? = value?.trim('"')?.takeIf(photoPattern::matches)

    /** Like the Web, a malformed optional sender field is ignored rather than rejecting the message. */
    internal fun senderProfile(value: JSONObject, agent: Boolean): SenderProfile? {
        if (agent) return null
        val id = (value.opt("sender_id") as? String)?.takeIf(idPattern::matches) ?: return null
        return SenderProfile(id, (value.opt("sender_photo") as? String)?.takeIf(photoPattern::matches),
            (value.opt("sender_display_name") as? String)?.trim()?.takeIf { it.isNotEmpty() })
    }

    fun nameBody(name: String): ByteArray = JSONObject().put("name", name).toString().toByteArray(Charsets.UTF_8)
    fun photoRevisionBody(bytes: ByteArray): String = decode(bytes) { root ->
        photoRevision(requiredString(root, "photo")) ?: throw FerryProtocolException("Invalid photo revision")
    }
    fun displayNameBody(bytes: ByteArray): String = decode(bytes) { root -> requiredString(root, "display_name") }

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
        val agent = value.has("agent")
        if (agent && value.get("agent") != true) throw FerryProtocolException("Invalid agent marker")
        if (value.has("reply_markup") && !agent) throw FerryProtocolException("Reply menu without an agent result")
        // A malformed menu is shown as plain output, never as partial buttons.
        val markup = if (agent && value.has("reply_markup")) replyMarkup(value.opt("reply_markup")) else null
        val tags = TagJson.messageTags(value)
        val hasText = value.has("text") && !value.isNull("text")
        val hasFile = value.has("file") && !value.isNull("file")
        val expiresAt = if (value.isNull("expires_at")) null else requiredString(value, "expires_at").also(::requireTimestamp)
        return when (requiredString(value, "kind")) {
            "text" -> {
                if (!hasText || hasFile) throw FerryProtocolException("Text message payload does not match kind")
                val version = if (value.has("edit_sequence")) value.getLong("edit_sequence") else 0L
                if (version < 0) throw FerryProtocolException("Invalid edit version")
                val editor = if (value.isNull("edited_by")) null else value.getString("edited_by").takeIf { it.isNotBlank() }
                FerryMessage.Text(id, sequence, sender, senderKind, createdAt, requiredString(value, "text"), mine, version, editor, agent, markup,
                    expiresAt = expiresAt, tags = tags, replyTo = if (value.isNull("reply_to")) null else replyRef(value.get("reply_to")),
                    profile = senderProfile(value, agent))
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
                    agent, markup, if (agent && value.has("edit_sequence")) value.getLong("edit_sequence").also {
                        if (it < 0) throw FerryProtocolException("Invalid edit version")
                    } else 0L,
                    expiresAt = expiresAt, tags = tags, profile = senderProfile(value, agent),
                )
            }
            else -> throw FerryProtocolException("Unknown message kind")
        }
    }

    /** A reply_to object. A resolved original missing its position or kind is shown as unavailable, never opened. */
    internal fun replyRef(value: Any?): ReplyRef {
        val ref = value as? JSONObject ?: throw FerryProtocolException("Invalid reply reference")
        val id = requiredString(ref, "id").also(::requireId)
        val available = ref.opt("available") as? Boolean ?: throw FerryProtocolException("Invalid reply reference")
        if (!available) return ReplyRef(id, false)
        fun text(key: String) = if (ref.has(key) && !ref.isNull(key)) ref.get(key) as? String ?: throw FerryProtocolException("Invalid reply $key") else null
        val sequence = if (ref.has("sequence")) (ref.get("sequence") as? Number)?.toLong() ?: throw FerryProtocolException("Invalid reply sequence") else null
        val file = ref.optJSONObject("file")?.let { ReplyFile(requiredString(it, "name"), requiredString(it, "media_type")) }
        // An unreadable count is shown as unavailable, as a group that no longer exists is.
        val group = if (ref.has("group_count")) (ref.get("group_count") as? Number)?.toLong() ?: 0L else null
        return ReplyRef(id, true, sequence, text("kind"), text("sender_name"), text("text"), file, group)
    }

    /** At most 8 rows of up to 4 choices, 16 in total, each nonblank with a unique opaque ID. */
    private fun replyMarkup(value: Any?): List<List<ReplyChoice>>? {
        val rows = (value as? JSONObject)?.optJSONArray("inline_keyboard") ?: return null
        if (rows.length() !in 1..8) return null
        val seen = mutableSetOf<String>()
        return List(rows.length()) { r ->
            val choices = rows.optJSONArray(r) ?: return null
            if (choices.length() !in 1..4 || seen.size + choices.length() > 16) return null
            List(choices.length()) { c ->
                val choice = choices.optJSONObject(c) ?: return null
                val text = choice.opt("text") as? String ?: return null
                val data = choice.opt("callback_data") as? String ?: return null
                if (text.isBlank() || !idPattern.matches(data) || !seen.add(data)) return null
                ReplyChoice(text, data)
            }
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

    private fun requireTimestamp(value: String) { instant(value) }

    private fun instant(value: String): Instant = try {
        Instant.parse(value)
    } catch (error: Exception) {
        throw FerryProtocolException("Invalid timestamp", error)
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

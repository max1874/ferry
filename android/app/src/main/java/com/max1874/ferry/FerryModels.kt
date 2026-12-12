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

data class FerryDevice(val id: String, val name: String, val kind: DeviceKind, val createdAt: String,
    val photo: String? = null, val displayName: String? = null, val lastSeenAt: String? = null,
    val lastSeen: LastSeen? = null)

/** The device's age at the server's sample time; null when that server has no presence support. */
sealed interface LastSeen {
    data object Unrecorded : LastSeen
    data class Ago(val millis: Long) : LastSeen
}
data class SenderProfile(val id: String, val photo: String? = null, val displayName: String? = null)
class DevicePhoto(val bytes: ByteArray, val revision: String?)
data class ServerFeatures(val senderNames: Boolean = false, val senderPhotos: Boolean = false, val search: Boolean = false, val replies: Boolean = false, val replyGroups: Boolean = false, val previewDismissal: Boolean = false, val textHistory: Boolean = false, val messageForward: Boolean = false, val imageLimit: Boolean = false, val imagePreviews: Boolean = false)

data class FerryFile(
    val name: String,
    val mediaType: String,
    val size: Long,
    val downloadUrl: String,
    val presentation: FilePresentation? = null,
) {
    val canPreviewInline: Boolean get() = mediaType.startsWith("image/") && when (presentation) {
        FilePresentation.File -> false
        FilePresentation.Image -> size in 1..MAX_INLINE_IMAGE_BYTES
        null -> size in 1..LEGACY_INLINE_IMAGE_BYTES
    }
    companion object {
        const val LEGACY_INLINE_IMAGE_BYTES = 8L shl 20
        const val MAX_INLINE_IMAGE_BYTES = FerryImageLimit.MAX_BYTES
    }
}

/** A reply's quoted original. When it was recalled, expired or cleaned up only [id] remains, with [available] false. */
data class ReplyRef(val id: String, val available: Boolean, val sequence: Long? = null, val kind: String? = null,
                    val senderName: String? = null, val text: String? = null, val file: ReplyFile? = null,
                    /** A reply to a whole send: the live files of that send now. Below 2 the group no longer exists. */
                    val groupCount: Long? = null,
                    /** The original sender device's current shared name; never set for an Agent result. */
                    val senderDisplayName: String? = null) {
    /** The quote can be opened: the server resolved it with a position and a known kind (and, for a group, a group). */
    val live: Boolean get() = available && sequence != null && sequence > 0 && (kind == "text" || kind == "file") &&
        (groupCount == null || kind == "file" && groupCount >= 2)
    val group: Boolean get() = groupCount != null
    /** The run header's rule: the shared name, else the stored device name. */
    val sender: String get() = senderDisplayName ?: senderName?.takeIf { it.isNotBlank() } ?: "Unknown device"
    val excerpt: String get() = when {
        kind == "file" && file != null && groupCount != null -> groupReplyExcerpt(groupCount, file.name)
        kind == "file" && file != null -> "${file.name} · ${file.mediaType}"
        else -> text.orEmpty()
    }
}

/** A whole send is quoted through its first file (the Web's replyExcerpt). */
internal fun groupReplyExcerpt(count: Number, firstName: String) = "$count files · $firstName"
data class ReplyFile(val name: String, val mediaType: String)

/**
 * The quote's sender and excerpt as the composer preview shows them (the Web's replySender / replyExcerpt). The sender
 * follows the run header's rule: the device's shared name, else the stored device name; the connector stays "Agent".
 */
internal val FerryMessage.replySender: String get() = if (agent) "Agent" else profile?.displayName ?: senderName.ifBlank { "Unknown device" }
internal val FerryMessage.replyExcerpt: String get() = when (this) {
    is FerryMessage.File -> "${file.name} · ${file.mediaType}"
    is FerryMessage.Text -> text
}

data class ReplyChoice(val text: String, val callbackData: String)

sealed interface FerryMessage {
    val id: String
    val agent: Boolean
    val replyMarkup: List<List<ReplyChoice>>?
    val version: Long get() = when (this) { is Text -> editSequence; is File -> menuSequence }
    val sequence: Long
    val senderName: String
    val senderKind: DeviceKind
    val createdAt: String
    val isCurrentDevice: Boolean
    val expiresAt: String?
    val tags: List<String>
    val profile: SenderProfile?

    data class Text(
        override val id: String,
        override val sequence: Long,
        override val senderName: String,
        override val senderKind: DeviceKind,
        override val createdAt: String,
        val text: String,
        override val isCurrentDevice: Boolean = false,
        override val profile: SenderProfile? = null,
        val editSequence: Long = 0,
        val editedBy: String? = null,
        /** The editor's shared name; as with senders, the connection name stays beside it. */
        val editedByDisplayName: String? = null,
        override val expiresAt: String? = null,
        override val tags: List<String> = emptyList(),
        val replyTo: ReplyRef? = null,
        override val agent: Boolean = false,
        override val replyMarkup: List<List<ReplyChoice>>? = null,
        val dismissedPreviews: Set<String> = emptySet(),
    ) : FerryMessage {
        val editLabel: String? get() = if (editSequence == 0L) null
            else editedBy?.let { by -> "Edited by ${editedByDisplayName?.let { "$it · $by" } ?: by}" } ?: "Edited"
    }

    data class File(
        override val id: String,
        override val sequence: Long,
        override val senderName: String,
        override val senderKind: DeviceKind,
        override val createdAt: String,
        val file: FerryFile,
        override val isCurrentDevice: Boolean = false,
        override val profile: SenderProfile? = null,
        val batchId: String? = null,
        override val expiresAt: String? = null,
        override val tags: List<String> = emptyList(),
        override val agent: Boolean = false,
        override val replyMarkup: List<List<ReplyChoice>>? = null,
        val menuSequence: Long = 0,
    ) : FerryMessage
}

data class AccessClaim(val device: FerryDevice, val token: String)
data class SessionInfo(val device: FerryDevice, val maxFileBytes: Long = FerryJson.LEGACY_MAX_FILE_BYTES, val features: ServerFeatures = ServerFeatures(),
                       val linkPreviews: Boolean = false, val maxImageBytes: Long = FerryImageLimit.DEFAULT_BYTES, val timeZone: String? = null)
data class FavoriteChange(val id: String, val favorite: Boolean, val sequence: Long)
data class MessagesPage(val messages: List<FerryMessage>, val nextCursor: Long,
                        val retractedIds: List<String> = emptyList(), val nextRetractionCursor: Long = 0,
                        val editedMessages: List<FerryMessage> = emptyList(), val nextEditCursor: Long? = null,
                        val favoriteChanges: List<FavoriteChange> = emptyList(), val nextFavoriteCursor: Long? = null,
                        val tagChanges: List<TagChange> = emptyList(), val nextTagCursor: Long? = null, val tagsRevision: String? = null)

open class FerryProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)
class PagingUnavailable(val plainFeed: Boolean = false) : FerryProtocolException("This server does not support paged history.")
class FerryApiException(val status: Int, val code: String, message: String, val cleanupFailed: Boolean = false) : Exception(message)

object FerryJson {
    const val MAX_TEXT_BYTES = 64 * 1024
    private val idPattern = Regex("^[0-9a-f]{32}$")
    const val MAX_FILE_BYTES = FerryFileLimit.MAX_BYTES
    const val LEGACY_MAX_FILE_BYTES = 64L shl 20
    const val MESSAGE_PAGE_LIMIT = 2
    const val MAX_JSON_BYTES = 2 shl 20
    const val HISTORY_LIMIT = 50
    const val MAX_HISTORY_BYTES = HISTORY_LIMIT * (6 * 65536 + 4096)

    fun accessClaim(bytes: ByteArray): AccessClaim = decode(bytes) { root ->
        val token = requiredString(root, "token")
        requireToken(token)
        AccessClaim(device(root.getJSONObject("device")), token)
    }

    fun session(bytes: ByteArray): FerryDevice = decode(bytes) { device(it.getJSONObject("device")) }

    fun devices(bytes: ByteArray): List<FerryDevice> = decode(bytes) { root ->
        val values = root.getJSONArray("devices")
        val serverTime = if (root.has("server_time")) Instant.parse(requiredString(root, "server_time")) else null
        List(values.length()) { index ->
            val row = values.getJSONObject(index)
            val device = device(row)
            if (serverTime == null) device else device.copy(lastSeen =
                if (!row.has("last_seen_at") || row.isNull("last_seen_at")) LastSeen.Unrecorded
                else LastSeen.Ago(maxOf(0L, java.time.Duration.between(
                    Instant.parse(requiredString(row, "last_seen_at")), serverTime).toMillis())))
        }.also { list ->
            if (list.distinctBy { it.id }.size != list.size) throw FerryProtocolException("Duplicate device in list")
        }
    }

    fun sessionFileLimit(bytes: ByteArray): Long = decode(bytes) {
        if (it.has("max_file_bytes")) fileLimit(it) else LEGACY_MAX_FILE_BYTES
    }

    fun sessionImageLimit(bytes: ByteArray, supported: Boolean): Long = decode(bytes) {
        if (supported || it.has("max_image_bytes")) imageLimit(it) else FerryImageLimit.DEFAULT_BYTES
    }

    fun imageLimit(bytes: ByteArray): Long = decode(bytes, ::imageLimit)

    private fun imageLimit(root: JSONObject): Long {
        val value = when (val raw = root.get("max_image_bytes")) {
            is Long -> raw
            is Int -> raw.toLong()
            else -> throw FerryProtocolException("Invalid max_image_bytes")
        }
        return value.takeIf(FerryImageLimit::valid) ?: throw FerryProtocolException("Invalid max_image_bytes")
    }

    fun imageLimitBody(value: Long, expected: Long): ByteArray = JSONObject().put("max_image_bytes", value)
        .put("expected_max_image_bytes", expected).toString().toByteArray(Charsets.UTF_8)

    /** Absent on servers without the switch, which have no link previews either. */
    fun sessionLinkPreviews(bytes: ByteArray): Boolean = decode(bytes) { it.optBoolean("link_previews", false) }

    fun linkPreviews(bytes: ByteArray): Boolean = decode(bytes) { it.opt("enabled") as? Boolean ?: throw FerryProtocolException("Invalid enabled") }
    fun linkPreviewsBody(enabled: Boolean): ByteArray = JSONObject().put("enabled", enabled).toString().toByteArray(Charsets.UTF_8)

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
        fun integer(key: String): Long = when (val raw = it.get(key)) {
            is Long -> raw
            is Int -> raw.toLong()
            else -> throw FerryProtocolException("Invalid server storage measurement")
        }
        ServerStorage(integer("available_bytes"), integer("total_bytes"))
    }

    fun fileLimit(bytes: ByteArray): Long = decode(bytes, ::fileLimit)

    private fun fileLimit(root: JSONObject): Long {
        val value = when (val raw = root.get("max_file_bytes")) {
            is Long -> raw
            is Int -> raw.toLong()
            else -> throw FerryProtocolException("Invalid max_file_bytes")
        }
        return value.takeIf { it in 1..FerryFileLimit.MAX_BYTES } ?: throw FerryProtocolException("Invalid max_file_bytes")
    }

    fun fileLimitBody(value: Long, expected: Long): ByteArray = JSONObject().put("max_file_bytes", value)
        .put("expected_max_file_bytes", expected).toString().toByteArray(Charsets.UTF_8)

    fun accessRequired(bytes: ByteArray): Boolean = decode(bytes) {
        it.get("password_required") as? Boolean ?: throw FerryProtocolException("Invalid access settings")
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
        val hasEdits = root.has("next_edit_cursor")
        if (root.has("edited_messages") != hasEdits) throw FerryProtocolException("Incomplete edit stream")
        val edits = if (hasEdits) root.getJSONArray("edited_messages") else JSONArray()
        if (edits.length() > MESSAGE_PAGE_LIMIT) throw FerryProtocolException("Oversized edit page")
        val edited = buildList {
            for (index in 0 until edits.length()) {
                val message = message(edits.getJSONObject(index))
                if ((message !is FerryMessage.Text && !message.agent) || message.version <= 0) throw FerryProtocolException("Invalid edited message")
                add(message)
            }
        }
        val editCursor = if (hasEdits) integer(root, "next_edit_cursor") else null
        if (editCursor != null && (editCursor < 0 || editCursor < (edited.lastOrNull()?.version ?: 0L) ||
                edited.zipWithNext().any { (a, b) -> a.version >= b.version })) {
            throw FerryProtocolException("Invalid edit cursor or ordering")
        }
        if (root.has("favorite_changes") != root.has("next_favorite_cursor")) throw FerryProtocolException("Incomplete favorite stream")
        val stars = root.optJSONArray("favorite_changes") ?: JSONArray()
        if (stars.length() > MESSAGE_PAGE_LIMIT) throw FerryProtocolException("Oversized favorite page")
        val favoriteCursor = if (root.has("next_favorite_cursor")) integer(root, "next_favorite_cursor") else null
        val changes = List(stars.length()) { favorite(stars.getJSONObject(it)) }
        if (favoriteCursor != null && (favoriteCursor < 0 || changes.any { it.sequence <= 0 || it.sequence > favoriteCursor } || changes.zipWithNext().any { (a, b) -> a.sequence >= b.sequence }))
            throw FerryProtocolException("Invalid favorite cursor")
        val labels = TagJson.stream(root, MESSAGE_PAGE_LIMIT)
        MessagesPage(messages, cursor, ids, retractionCursor, edited, editCursor, changes, favoriteCursor, labels?.changes.orEmpty(), labels?.cursor, labels?.revision)
    }

    fun favoriteBody(favorite: Boolean): ByteArray = JSONObject().put("favorite", favorite).toString().toByteArray(Charsets.UTF_8)
    fun favorite(bytes: ByteArray): FavoriteChange = decode(bytes, ::favorite)
    private fun favorite(value: JSONObject): FavoriteChange {
        val id = requiredString(value, "id").also(::requireId)
        val starred = value.get("favorite") as? Boolean ?: throw FerryProtocolException("Invalid favorite state")
        val sequence = integer(value, "sequence")
        if (sequence < 0 || (sequence == 0L && starred)) throw FerryProtocolException("Invalid favorite version")
        return FavoriteChange(id, starred, sequence)
    }

    fun history(bytes: ByteArray, kind: History, before: Long): HistoryPage = decode(bytes) { root ->
        val rows = descendingPage(root, before)
        fun cursor(key: String) = integer(root, key).also { if (it < 0) throw FerryProtocolException("Invalid $key") }
        val labels = TagJson.snapshot(root)
        val page = HistoryPage(rows, cursor("next_cursor"), cursor("next_retraction_cursor"), cursor("next_edit_cursor"), cursor("next_favorite_cursor"), labels?.first, labels?.second)
        if (rows.messages.any { it.sequence > page.nextCursor || it.version > page.nextEditCursor } ||
            rows.favoriteChanges.any { it.sequence > page.nextFavoriteCursor || (kind == History.FAVORITES && !it.favorite) })
            throw FerryProtocolException("Invalid history snapshot")
        page
    }

    fun searchPage(bytes: ByteArray, before: Long): SearchPage = decode(bytes) { descendingPage(it, before) }

    private fun descendingPage(root: JSONObject, before: Long): SearchPage {
        // Old servers may ignore history= and return a perfectly valid *forward* page.
        if (!root.has("has_more") || !root.has("next_before") || !root.has("favorite_changes")) {
            val plain = root.has("messages") && root.has("next_cursor") && !root.has("has_more") && !root.has("next_before")
            if (plain) messages(root.toString().toByteArray(Charsets.UTF_8)) // Validate the old envelope before opting into it.
            throw PagingUnavailable(plainFeed = plain)
        }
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

    fun textBody(text: String, expiresIn: Long? = null, replyTo: String? = null, replyGroup: Boolean = false): ByteArray = JSONObject().put("text", text).apply {
        require(!replyGroup || replyTo != null)
        if (expiresIn != null) put("expires_in", expiresIn.also { require(Durations.valid(it)) })
        if (replyTo != null) put("reply_to", replyTo.also(::requireId))
        if (replyGroup) put("reply_to_group", true)
    }.toString().toByteArray(Charsets.UTF_8)

    fun editBody(text: String, expected: Long, dismissedPreviews: Set<String>? = null): ByteArray = JSONObject().put("text", text)
        .put("expected_edit_sequence", expected).apply {
            if (dismissedPreviews != null) {
                require(dismissedPreviews.size <= 128 && dismissedPreviews.all { it.isNotEmpty() && it.toByteArray().size <= 4096 })
                put("dismissed_previews", JSONArray(dismissedPreviews.sorted()))
            }
        }.toString().toByteArray(Charsets.UTF_8)

    private fun dismissedPreviews(value: JSONObject): Set<String> {
        if (!value.has("dismissed_previews")) return emptySet()
        val values = value.optJSONArray("dismissed_previews") ?: throw FerryProtocolException("Invalid dismissed previews")
        if (values.length() > 128) throw FerryProtocolException("Too many dismissed previews")
        return List(values.length()) {
            val url = values.get(it) as? String ?: throw FerryProtocolException("Invalid dismissed preview")
            if (url.isEmpty() || url.toByteArray().size > 4096) throw FerryProtocolException("Invalid dismissed preview")
            url
        }.toSet()
    }

    private fun device(value: JSONObject): FerryDevice {
        val id = requiredString(value, "id")
        requireId(id)
        val name = requiredString(value, "name")
        val createdAt = requiredString(value, "created_at")
        requireTimestamp(createdAt)
        return FerryDevice(id, name, DeviceKind.decode(requiredString(value, "kind")), createdAt,
            photo = photoRevision(value.opt("photo") as? String), displayName = optionalName(value, "display_name"),
            lastSeenAt = (value.opt("last_seen_at") as? String)?.takeIf { runCatching { Instant.parse(it) }.isSuccess })
    }

    private val photoPattern = Regex("^[0-9a-f]{16}$")
    internal fun photoRevision(value: String?): String? = value?.trim('"')?.takeIf(photoPattern::matches)
    private fun optionalName(value: JSONObject, key: String): String? = (value.opt(key) as? String)?.trim()
        ?.takeIf { it.isNotEmpty() && validProfileName(it) }
    private fun senderProfile(value: JSONObject): SenderProfile? {
        if (value.opt("agent") == true) return null
        val id = (value.opt("sender_id") as? String)?.takeIf(idPattern::matches) ?: return null
        return SenderProfile(id, photoRevision(value.opt("sender_photo") as? String), optionalName(value, "sender_display_name"))
    }
    // Session/Join keep the connection identity. Shared profile fields come
    // from the matching row in the authenticated Devices envelope.
    fun deviceProfile(bytes: ByteArray, id: String): FerryDevice = decode(bytes) { root ->
        requireId(id)
        val values = root.getJSONArray("devices")
        val own = (0 until values.length()).asSequence().map(values::getJSONObject)
            .singleOrNull { it.opt("id") == id }
            ?: throw FerryProtocolException("This device is not in the current profile list.")
        device(own)
    }

    fun photoRevisionBody(bytes: ByteArray): String = decode(bytes) {
        photoRevision(requiredString(it, "photo")) ?: throw FerryProtocolException("Invalid photo revision")
    }
    fun displayNameBody(bytes: ByteArray): String = decode(bytes) {
        optionalName(it, "display_name") ?: throw FerryProtocolException("Invalid display name")
    }

    private fun message(value: JSONObject): FerryMessage {
        val id = requiredString(value, "id")
        requireId(id)
        val sequence = value.getLong("sequence")
        if (sequence < 1) throw FerryProtocolException("Invalid message sequence")
        val sender = requiredString(value, "sender_name")
        val agent = value.opt("agent") == true
        if (value.has("agent") && !agent) throw FerryProtocolException("Invalid agent marker")
        if (!agent && value.has("reply_markup")) throw FerryProtocolException("Reply menu without an agent result")
        val markup = if (agent && value.has("reply_markup")) replyMarkup(value.opt("reply_markup")) else null
        val senderKind = if (agent) DeviceKind.BROWSER else DeviceKind.decode(requiredString(value, "sender_kind"))
        val createdAt = requiredString(value, "created_at")
        requireTimestamp(createdAt)
        val mine = value.optBoolean("is_current_device", false)
        val expiresAt = if (!value.has("expires_at") || value.isNull("expires_at")) null
            else (value.opt("expires_at") as? String ?: throw FerryProtocolException("Invalid expiry")).also(::requireTimestamp)
        val hasText = value.has("text") && !value.isNull("text")
        val hasFile = value.has("file") && !value.isNull("file")
        return when (requiredString(value, "kind")) {
            "text" -> {
                if (!hasText || hasFile) throw FerryProtocolException("Text message payload does not match kind")
                val version = if (value.has("edit_sequence")) integer(value, "edit_sequence") else 0L
                if (version < 0) throw FerryProtocolException("Invalid edit version")
                FerryMessage.Text(id, sequence, sender, senderKind, createdAt, requiredString(value, "text"), mine,
                    senderProfile(value), version, optionalName(value, "edited_by"), optionalName(value, "edited_by_display_name"), expiresAt, TagJson.messageTags(value),
                    replyTo = if (!value.has("reply_to") || value.isNull("reply_to")) null else replyRef(value.get("reply_to")), agent = agent, replyMarkup = markup,
                    dismissedPreviews = dismissedPreviews(value))
            }
            "file" -> {
                if (hasText || !hasFile) throw FerryProtocolException("File message payload does not match kind")
                val file = value.getJSONObject("file")
                val size = file.getLong("size")
                if (size < 0 || size > MAX_FILE_BYTES) throw FerryProtocolException("Invalid file size")
                val downloadUrl = requiredString(file, "download_url")
                if (downloadUrl != "/api/v1/files/$id") throw FerryProtocolException("Invalid file download URL")
                val mediaType = requiredString(file, "media_type")
                val presentation = if (!file.has("presentation")) null else when (file.get("presentation")) {
                    "image" -> FilePresentation.Image
                    "file" -> FilePresentation.File
                    else -> null // A newer server's value keeps the legacy preview rule instead of failing the page.
                }
                if (presentation != null && (!mediaType.startsWith("image/") ||
                        presentation == FilePresentation.Image && size > FerryImageLimit.MAX_BYTES))
                    throw FerryProtocolException("Inconsistent file presentation")
                FerryMessage.File(
                    id, sequence, sender, senderKind, createdAt,
                    FerryFile(requiredString(file, "name"), mediaType, size, downloadUrl, presentation),
                    mine, senderProfile(value),
                    (value.opt("batch_id") as? String)?.also(::requireId), expiresAt, TagJson.messageTags(value), agent = agent, replyMarkup = markup,
                    menuSequence = if (agent && value.has("edit_sequence")) integer(value, "edit_sequence").also { if (it < 0) throw FerryProtocolException("Invalid menu version") } else 0,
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
        // Like the row's own sender_display_name, a malformed or blank name is ignored rather than rejecting the message.
        val shared = (ref.opt("sender_display_name") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        return ReplyRef(id, true, sequence, text("kind"), text("sender_name"), text("text"), file, group, shared)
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

    private fun integer(value: JSONObject, key: String): Long = when (val raw = value.get(key)) {
        is Long -> raw
        is Int -> raw.toLong()
        else -> throw FerryProtocolException("Invalid $key")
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

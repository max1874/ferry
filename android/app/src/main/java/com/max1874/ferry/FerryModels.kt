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
    ) : FerryMessage
}

data class AccessClaim(val device: FerryDevice, val token: String)
data class MessagesPage(val messages: List<FerryMessage>, val nextCursor: Long,
                        val retractedIds: List<String> = emptyList(), val nextRetractionCursor: Long = 0,
                        val editedMessages: List<FerryMessage.Text> = emptyList(), val nextEditCursor: Long = 0)

class FerryProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)
class FerryApiException(val status: Int, val code: String, message: String, val cleanupFailed: Boolean = false) : Exception(message)

object FerryJson {
    private val idPattern = Regex("^[0-9a-f]{32}$")
    const val MAX_FILE_BYTES = 512L shl 20
    const val MAX_TEXT_BYTES = 64 shl 10
    const val MESSAGE_PAGE_LIMIT = 2
    const val MAX_JSON_BYTES = 2 shl 20

    fun accessClaim(bytes: ByteArray): AccessClaim = decode(bytes) { root ->
        val token = requiredString(root, "token")
        requireToken(token)
        AccessClaim(device(root.getJSONObject("device")), token)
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
        MessagesPage(messages, cursor, ids, retractionCursor, edited, editCursor)
    }

    fun searchPage(bytes: ByteArray, before: Long): SearchPage = decode(bytes) { root ->
        val rows = root.getJSONArray("messages")
        if (rows.length() > MESSAGE_PAGE_LIMIT) throw FerryProtocolException("Oversized search page")
        val messages = List(rows.length()) { message(rows.getJSONObject(it)) }
        val more = root.get("has_more") as? Boolean ?: throw FerryProtocolException("Invalid search continuation")
        val next = when (val value = root.get("next_before")) {
            is Int -> value.toLong()
            is Long -> value
            else -> throw FerryProtocolException("Invalid search cursor")
        }
        if ((before != 0L && messages.any { it.sequence >= before }) ||
            messages.zipWithNext().any { (a, b) -> a.sequence <= b.sequence } ||
            messages.distinctBy { it.id }.size != messages.size ||
            (more && next != messages.lastOrNull()?.sequence) || (!more && next != 0L)) {
            throw FerryProtocolException("Invalid search ordering or cursor")
        }
        SearchPage(messages, next)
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
                    mine,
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

    private fun requireId(value: String) {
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

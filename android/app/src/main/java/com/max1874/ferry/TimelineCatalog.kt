package com.max1874.ferry

import org.json.JSONObject

/** A catalog row. Default is recognized by ID; protected timelines cannot be renamed or removed.
 * [retentionSeconds] is its auto-cleanup age, null while off. */
data class TimelineInfo(val id: String, val name: String, val protected: Boolean = false, val retentionSeconds: Long? = null) {
    val isDefault: Boolean get() = id == ServerEndpoint.DEFAULT_TIMELINE
}

/** Fresh detail for a destructive confirmation. The revision binds the confirmation to what was reviewed. */
data class TimelineDetail(val id: String, val name: String, val revision: String, val messageCount: Long, val protected: Boolean,
                          val retentionSeconds: Long? = null)

internal object TimelineJson {
    private val id = Regex("^(default|[0-9a-f]{32})$")
    private val hex = Regex("^[0-9a-f]{32}$")
    private val zipPath = Regex("^/api/v1/export/downloads/[A-Za-z0-9_-]{43}$")
    const val CLEAR_PHRASE = "Delete all"

    private fun <T> decode(bytes: ByteArray, block: (JSONObject) -> T): T = try {
        block(JSONObject(bytes.toString(Charsets.UTF_8)))
    } catch (error: FerryProtocolException) { throw error } catch (error: Exception) {
        throw FerryProtocolException("Invalid timeline response", error)
    }

    private fun entry(value: JSONObject): TimelineInfo {
        val key = value.get("id") as? String ?: throw FerryProtocolException("Invalid timeline ID")
        val name = value.get("name") as? String ?: throw FerryProtocolException("Invalid timeline name")
        val protected = if (value.has("protected")) value.get("protected") == true else false
        if (!id.matches(key) || name.isBlank() || (key == ServerEndpoint.DEFAULT_TIMELINE && value.has("protected")) ||
            (value.has("protected") && value.get("protected") != true)) throw FerryProtocolException("Invalid timeline")
        return TimelineInfo(key, name, protected, value.optLong("retention_seconds", 0).takeIf { it > 0 })
    }

    fun catalog(bytes: ByteArray): List<TimelineInfo> = decode(bytes) { root ->
        val rows = root.getJSONArray("timelines")
        val list = List(rows.length()) { entry(rows.getJSONObject(it)) }
        if (list.firstOrNull()?.isDefault != true || list.distinctBy { it.id }.size != list.size || list.size > 64) {
            throw FerryProtocolException("Invalid timeline list")
        }
        list
    }

    fun detail(bytes: ByteArray, expected: String): TimelineDetail = decode(bytes) { root ->
        val info = entry(root)
        val revision = root.get("revision") as? String ?: ""
        val count = when (val n = root.get("message_count")) { is Int -> n.toLong(); is Long -> n; else -> -1L }
        if (info.id != expected || !hex.matches(revision) || count < 0) throw FerryProtocolException("Invalid timeline detail")
        TimelineDetail(info.id, info.name, revision, count, info.protected, info.retentionSeconds)
    }

    fun clearBody(revision: String): ByteArray {
        require(hex.matches(revision))
        return JSONObject().put("confirmation", CLEAR_PHRASE).put("revision", revision).toString().toByteArray()
    }

    fun cleared(bytes: ByteArray, expected: String): Long = decode(bytes) { root ->
        val count = when (val n = root.get("cleared")) { is Int -> n.toLong(); is Long -> n; else -> -1L }
        if (root.get("id") != expected || count < 0) throw FerryProtocolException("Invalid confirmation from server")
        count
    }

    const val REMOVE_PHRASE = "Delete timeline"

    /** Same rules as the server: no control characters, 1–64 UTF-8 bytes after trimming. */
    fun nameProblem(name: String): String? {
        val trimmed = name.trim()
        return when {
            trimmed.isEmpty() -> "Enter a timeline name."
            trimmed.toByteArray().size > 64 -> "Use at most 64 bytes for the name."
            trimmed.any { it.isISOControl() } -> "Remove control characters from the name."
            else -> null
        }
    }

    fun nameBody(name: String, expected: String?): ByteArray {
        require(nameProblem(name) == null)
        return JSONObject().put("name", name.trim()).apply { if (expected != null) put("expected_name", expected) }.toString().toByteArray()
    }

    fun removeBody(revision: String): ByteArray {
        require(hex.matches(revision))
        return JSONObject().put("confirmation", REMOVE_PHRASE).put("revision", revision).toString().toByteArray()
    }

    /** A created or renamed ordinary timeline: never Default, never protected, with the name we sent. */
    fun created(bytes: ByteArray, name: String): TimelineInfo = decode(bytes) { root ->
        val info = entry(root)
        if (info.isDefault || info.protected || info.name != name.trim()) throw FerryProtocolException("Invalid timeline response.")
        info
    }

    fun groupBody(ids: List<String>, batch: String): ByteArray {
        require(hex.matches(batch) && ids.isNotEmpty() && ids.size <= MAX_GROUP_FILES && ids.distinct().size == ids.size && ids.all(hex::matches))
        return JSONObject().put("batch_id", batch).put("message_ids", org.json.JSONArray(ids)).toString().toByteArray()
    }

    /** Only the exact same-origin ticket path; never resolve an arbitrary URL from the response. */
    fun zipPath(bytes: ByteArray): String = decode(bytes) { root ->
        val path = root.get("url") as? String
        if (path == null || !zipPath.matches(path) || root.get("expires_at") !is String) throw FerryProtocolException("Invalid ZIP ticket")
        path
    }

    const val MAX_GROUP_FILES = 200
}

enum class TimelineEdit { Add, Rename, Remove }
data class TimelineEditor(val mode: TimelineEdit, val busy: Boolean = false, val error: String? = null,
    val detail: TimelineDetail? = null, val message: String? = null)
data class ClearHistoryPanel(val detail: TimelineDetail? = null, val busy: Boolean = true, val error: String? = null)

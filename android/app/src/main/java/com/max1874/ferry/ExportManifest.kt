package com.max1874.ferry

import org.json.JSONObject
import java.io.OutputStream

interface ExportApi {
    suspend fun exportPage(endpoint: ServerEndpoint, token: String, after: Long, revision: String?): ExportPage
    suspend fun exportBytes(endpoint: ServerEndpoint, token: String, file: ExportFile, output: OutputStream)
}

data class ExportPage(val archiveId: String, val revision: String, val items: List<ExportItem>, val next: Long, val more: Boolean)
data class ExportItem(val id: String, val sequence: Long, val entry: String, val file: ExportFile?)
data class ExportFile(val leaf: String, val size: Long, val url: String)

internal object ExportManifest {
    const val PAGE = 25 // the same page as the CLI and Web exporters
    private val id = Regex("[0-9a-f]{32}")
    private val token = Regex("[A-Za-z0-9._~-]+") // unreserved query characters; never interpret its contents
    fun query(after: Long, revision: String?): String {
        require(after >= 0 && (revision == null || token.matches(revision)))
        return "after=$after&limit=$PAGE" + (revision?.let { "&revision=$it" } ?: "")
    }

    // Same ASCII component as the server; map Unicode code points, not UTF-16 code units.
    private fun basename(original: String): String {
        val safe = buildString {
            original.codePoints().forEach { r ->
                val c = r.toChar()
                append(if (r < 128 && (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in ".-_")) c else '_')
            }
        }.trim('.')
        if (safe.length <= 120) return safe.ifEmpty { "file" }
        val dot = safe.lastIndexOf('.')
        val ext = if (dot >= 0 && safe.length - dot <= 16) safe.substring(dot) else ""
        return safe.take(120 - ext.length).trimEnd('.') + ext
    }

    private fun JSONObject.number(key: String): Long = when (val n = get(key)) {
        is Int -> n.toLong()
        is Long -> n
        else -> throw IllegalArgumentException("Expected integer $key")
    }

    fun parse(bytes: ByteArray, after: Long, revision: String?): ExportPage = try {
        val root = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
        val archive = root.get("archive_id") as String
        val rev = root.get("revision") as String
        require(id.matches(archive) && token.matches(rev) && (revision == null || rev == revision))
        val values = root.getJSONArray("items")
        require(values.length() <= PAGE)
        var cursor = after
        val items = List(values.length()) { index ->
            val item = values.getJSONObject(index)
            val messageId = item.get("id") as String
            val sequence = item.number("sequence")
            require(id.matches(messageId) && sequence > cursor)
            cursor = sequence
            val entry = item.get("entry") as String
            val file = if (item.isNull("file")) null else item.getJSONObject("file").let { f ->
                val name = f.get("name") as String
                require(name.isNotEmpty() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.isISOControl() })
                val leaf = "$messageId-${basename(name)}"
                val url = f.get("download_url") as String
                val size = f.number("size")
                require(f.get("path") == "files/$leaf" && url == "/api/v1/files/$messageId" && size in 0..FerryJson.MAX_FILE_BYTES)
                ExportFile(leaf, size, url)
            }
            ExportItem(messageId, sequence, entry, file)
        }
        val more = root.get("has_more") as Boolean
        require(root.number("next_cursor") == cursor && (!more || items.isNotEmpty()))
        ExportPage(archive, rev, items, cursor, more)
    } catch (error: Exception) {
        throw FerryProtocolException("Invalid or inconsistent export page. Retry with a compatible Ferry Server.", error)
    }
}

package com.max1874.ferry

import org.json.JSONObject
import java.time.Instant

data class TextRevision(val sequence: Long, val text: String, val editedAt: String?, val editedBy: String,
                        val editedByDisplayName: String? = null)
data class TextHistoryPage(val currentSequence: Long, val revisions: List<TextRevision>, val hasMore: Boolean, val nextBefore: Long)
data class TextEditHistory(val rows: List<TextRevision> = emptyList(), val version: Long = 0, val loading: Boolean = false,
                           val loaded: Boolean = false, val hasMore: Boolean = false, val nextBefore: Long = 0,
                           val stale: Boolean = false, val error: String? = null)

/** Revisions belong to one message in one scoped timeline; never accept an unrelated or unordered page. */
internal object TextHistoryJson {
    fun decode(bytes: ByteArray, id: String, before: Long = 0): TextHistoryPage = try {
        val root = JSONObject(bytes.toString(Charsets.UTF_8))
        fun number(row: JSONObject, key: String): Long = when (val value = row.get(key)) {
            is Int -> value.toLong()
            is Long -> value
            else -> throw FerryProtocolException("Invalid edit history cursor")
        }
        if (root.opt("message_id") != id) throw FerryProtocolException("Mismatched edit history")
        val current = number(root, "current_edit_sequence")
        val values = root.getJSONArray("revisions")
        if (current < 0 || values.length() > 50) throw FerryProtocolException("Invalid edit history page")
        val revisions = List(values.length()) { i ->
            val row = values.getJSONObject(i)
            val sequence = number(row, "edit_sequence")
            val text = row.get("text") as? String ?: throw FerryProtocolException("Invalid edit history text")
            val by = row.get("edited_by") as? String ?: throw FerryProtocolException("Invalid edit history editor")
            val at = if (!row.has("edited_at") || row.isNull("edited_at")) null
                else (row.get("edited_at") as? String ?: throw FerryProtocolException("Invalid edit history date")).also { Instant.parse(it) }
            val shared = if (!row.has("edited_by_display_name") || row.isNull("edited_by_display_name")) null
                else row.get("edited_by_display_name") as? String ?: throw FerryProtocolException("Invalid edit history editor")
            if (sequence < 0 || sequence > current || before > 0 && sequence >= before ||
                MessageEdit(id, sequence, text).validation != null) throw FerryProtocolException("Invalid edit history revision")
            TextRevision(sequence, text, at, by, shared)
        }
        val more = root.get("has_more") as? Boolean ?: throw FerryProtocolException("Invalid edit history continuation")
        val next = number(root, "next_before")
        if (revisions.zipWithNext().any { (a, b) -> a.sequence <= b.sequence } ||
            (more && (revisions.isEmpty() || next <= 0 || next != revisions.last().sequence)) || (!more && next != 0L))
            throw FerryProtocolException("Invalid edit history ordering")
        TextHistoryPage(current, revisions, more, next)
    } catch (error: FerryProtocolException) { throw error }
    catch (error: Exception) { throw FerryProtocolException("Invalid edit history response", error) }
}

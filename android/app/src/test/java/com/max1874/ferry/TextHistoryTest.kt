package com.max1874.ferry

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextHistoryTest {
    private val id = "a".repeat(32)

    private fun revision(sequence: Long, text: String) = JSONObject().put("edit_sequence", sequence)
        .put("text", text).put("edited_by", "Pixel").put("edited_at", "2026-12-05T12:00:00Z")
    private fun page(rows: List<JSONObject>, more: Boolean = false, next: Long = 0) = JSONObject()
        .put("message_id", id).put("current_edit_sequence", 9).put("revisions", JSONArray(rows))
        .put("has_more", more).put("next_before", next)

    @Test fun historyAcceptsCurrentAndOriginalAndRejectsWrongMessageOrBadPagination() {
        val parsed = TextHistoryJson.decode(page(listOf(revision(9, "new"), revision(0, "old"))).toString().toByteArray(), id)
        assertEquals(listOf("new", "old"), parsed.revisions.map { it.text })
        assertEquals(9L, parsed.currentSequence)
        val old = revision(0, "baseline").apply { remove("edited_at") }
        assertNull(TextHistoryJson.decode(page(listOf(old)).toString().toByteArray(), id, 9).revisions.single().editedAt)
        for (bad in listOf(
            page(listOf(revision(0, "old"), revision(9, "new"))),
            page(listOf(revision(9, "new"))).put("message_id", "b".repeat(32)),
            page(listOf(revision(9, "new")), more = true, next = 8),
            page(listOf(revision(0, "old")), more = true),
            page(listOf(revision(9, "new"))).put("has_more", "false"),
        )) assertTrue(runCatching { TextHistoryJson.decode(bad.toString().toByteArray(), id) }.exceptionOrNull() is FerryProtocolException)
        assertTrue(runCatching { TextHistoryJson.decode(page(listOf(revision(9, "new"))).toString().toByteArray(), id, 9) }.isFailure)
    }

}

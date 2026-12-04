package com.max1874.ferry

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RepliesTest {
    private val id = "a".repeat(32)
    private fun text(version: Long = 0) = FerryMessage.Text(id, 1, "Phone", DeviceKind.IPHONE,
        "2026-11-28T10:00:00Z", "Original", editSequence = version)

    @Test fun replyBodyNamesOriginalAndWholeGroupWithoutPublishingQuotedContent() {
        val body = JSONObject(String(FerryJson.textBody("Answer", 60, id, true)))
        assertEquals(setOf("text", "expires_in", "reply_to", "reply_to_group"), body.keys().asSequence().toSet())
        assertEquals(id, body.getString("reply_to"))
        assertTrue(body.getBoolean("reply_to_group"))
        assertFalse(JSONObject(String(FerryJson.textBody("Plain"))).has("reply_to"))
        assertThrows(IllegalArgumentException::class.java) { FerryJson.textBody("Invalid", replyGroup = true) }
    }

    @Test fun quoteUsesCurrentSharedNameAndBecomesUnavailableWhenItsGroupDisappears() {
        fun quote(count: Int) = FerryJson.replyRef(JSONObject("""{"id":"$id","available":true,"sequence":1,"kind":"file","sender_name":"Phone","sender_display_name":" Ada ","file":{"name":"first.png","media_type":"image/png"},"group_count":$count}"""))
        val live = quote(3)
        assertTrue(live.live)
        assertEquals("Ada", live.sender)
        assertEquals("3 files · first.png", live.excerpt)
        assertFalse(quote(1).live)
        assertFalse(FerryJson.replyRef(JSONObject("""{"id":"$id","available":false}""")).live)
    }

    @Test fun removalBlocksSendAndOrdinaryEditsRefreshPreviewWithoutDiscardingDraft() {
        val original = text()
        val pending = PendingReply(id, original, false, ServerEndpoint.DEFAULT_TIMELINE)
        val edited = text(1).copy(text = "Updated")
        val state = FerryUiState(deviceName = "Phone", draft = "Answer", reply = pending,
            messages = listOf(edited), sessionInfoLoaded = true, timelinePage = PagePosition(0),
            phase = ConnectionPhase.CONNECTED)
        assertTrue(state.canSend)
        assertEquals("Updated", state.replyPreview()?.second)
        assertFalse(state.canAddFiles)
        val removed = state.copy(messages = emptyList())
        assertFalse(removed.canSend)
        assertNotNull(removed.replyProblem)
        assertEquals("Answer", removed.draft)
        assertNotNull(pendingReplyProblem(pending.copy(agent = true), listOf(edited)))
    }

    @Test fun groupTargetUsesSendOrderAndRejectsDifferentBatches() {
        fun file(sequence: Long, batch: String?) = FerryMessage.File(sequence.toString().padStart(32, '0'), sequence,
            "Phone", DeviceKind.IPHONE, "2026-11-28T10:00:00Z",
            FerryFile("a.png", "image/png", 1, "/api/v1/files/$id"), batchId = batch)
        val first = file(1, id)
        assertEquals(first, groupReplyTarget(listOf(file(2, id), first)))
        assertNull(groupReplyTarget(listOf(first)))
        assertNull(groupReplyTarget(listOf(first, file(2, "b".repeat(32)))))
    }
}

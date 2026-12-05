package com.max1874.ferry

import org.junit.Assert.*
import org.junit.Test

class TimelineMuteTest {
    private fun message() = FerryMessage.Text("a".repeat(32), 1, "Browser", DeviceKind.BROWSER, "2026-12-05T12:00:00Z", "A shared note")

    @Test fun muteIsScopedToServerAndSuppressesAgentAndPreparedAlerts() {
        val origin = "http://ferry.local"
        val other = "http://other.local"
        val managed = TimelineInfo("b".repeat(32), "Agent", protected = true)
        val normal = TimelineInfo("default", "Default")
        val all = NotificationPrefs(newMessages = true)
        val muted = all.toggleTimeline(managed, origin).toggleTimeline(normal, origin)
        assertEquals(muted, NotificationPrefs.decode(muted.encode()))
        assertFalse(muted.watches(managed, origin))
        assertFalse(muted.messagesFrom(normal.id, origin))
        assertTrue(muted.watches(managed, other))
        assertTrue(muted.messagesFrom(normal.id, other))
        assertNull(alertFor(message().copy(agent = true), managed, muted, false, false, origin))
        assertNull(NotificationDelivery(muted, false, origin).prepare(FerryAlert(managed.id, true, "The Agent replied")))
        assertNull(NotificationDelivery(muted, false, origin).prepare(FerryAlert(normal.id, false, "New message")))
        val selected = NotificationPrefs(agentReplies = false, newMessages = true, timelines = NotifyScope.Selected)
        assertFalse(selected.watches(normal, origin))
        val restored = selected.toggleTimeline(normal, origin)
        assertTrue(restored.watches(normal, origin))
        assertTrue(normal.id in restored.selected)
    }
}

package com.max1874.ferry

import org.junit.Assert.*
import org.junit.Test

class SenderRunsTest {
    @Test fun runsFollowDeviceIdentityAndAgentMarkerAcrossNamesAndRemovals() {
        val a = "a".repeat(32)
        fun row(id: String, profile: SenderProfile? = null, agent: Boolean = false, name: String = "Phone") =
            FerryMessage.Text(id, 1, name, DeviceKind.IPHONE, "2026-11-28T10:00:00Z", "body", profile = profile, agent = agent)
        val original = row("m1", SenderProfile(a, "1".repeat(16), "Ada"))
        val renamed = row("m2", SenderProfile(a), name = "Changed device")
        val robot = row("m3", agent = true, name = "Agent")
        val rows = listOf(original, renamed, robot, robot.copy(id = "m4"), original.copy(id = "m5"))
        val latest = emptyMap<String, SenderSeen>().note(rows.take(2))
        val starts = senderRunStarts(timelineEntries(rows, false), latest)
        assertEquals(setOf("m1", "m3", "m5"), starts.keys)
        assertEquals("Phone", starts["m1"]?.name)
        assertNull(starts["m1"]?.photo)
        assertTrue(starts["m3"]!!.agent)
        assertEquals("Agent", starts["m3"]?.name)
        assertEquals("device\n$a", original.senderKey())
        assertEquals("?", SenderMark(null, null, " ", false, false).initial)
    }
}

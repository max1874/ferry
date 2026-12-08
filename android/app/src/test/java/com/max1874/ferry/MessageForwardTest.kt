package com.max1874.ferry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageForwardTest {
    @Test fun forwardDestinationsIncludeManagedTimelineAndExcludeOnlyTheSource() {
        val default = TimelineInfo("default", "Default")
        val work = TimelineInfo("c".repeat(32), "Work")
        val agent = TimelineInfo("b".repeat(32), "Agent", protected = true)
        assertEquals(listOf(work, agent), forwardDestinations(listOf(default, work, agent), default.id))
        assertEquals(listOf(default, work), forwardDestinations(listOf(default, work, agent), agent.id))
        assertTrue(forwardDestinations(listOf(default), default.id).isEmpty())
        assertEquals(listOf(work), forwardDestinations(listOf(default, work, agent), default.id, allowAgent = false))
        assertTrue(forwardDestinations(listOf(default, agent), default.id, allowAgent = false).isEmpty())
    }
}

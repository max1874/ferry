package com.max1874.ferry

import org.junit.Assert.*
import org.junit.Test

class AgentProgressTest {
    @Test fun progressParsesStrictlyAndSettlesIntoActivity() {
        val e = "e".repeat(32); val a = "a".repeat(32); val m = "b".repeat(32)
        val view = AgentProgressJson.view(("{\"epoch\":\"$e\",\"revision\":7,\"turns\":[{\"source\":\"$a\",\"state\":\"working\",\"sequence\":2,\"blocks\":[" +
            "{\"type\":\"thinking\",\"text\":\"t\"},{\"type\":\"tool\",\"name\":\"bash\",\"input\":\"ls\\n  -la\",\"status\":\"running\"}," +
            "{\"type\":\"tool\",\"name\":\"read\",\"input\":\"\",\"output\":\"\",\"status\":\"done\"}]}]}").toByteArray())
        assertEquals(7L, view.revision)
        val blocks = view.turns.single().blocks
        assertEquals("ls -la", (blocks[1] as ProgressBlock.Tool).line)
        assertNull((blocks[1] as ProgressBlock.Tool).output); assertEquals("", (blocks[2] as ProgressBlock.Tool).output)
        assertEquals(240, ProgressBlock.Tool("x", "y".repeat(500), null, "done").line.length)
        for (bad in listOf("{\"epoch\":\"x\",\"revision\":1,\"turns\":[]}",
            "{\"epoch\":\"$e\",\"revision\":-1,\"turns\":[]}",
            "{\"epoch\":\"$e\",\"revision\":1,\"turns\":[{\"source\":\"$a\",\"state\":\"working\",\"message_id\":\"$m\",\"sequence\":1,\"blocks\":[]}]}",
            "{\"epoch\":\"$e\",\"revision\":1,\"turns\":[{\"source\":\"$a\",\"state\":\"completed\",\"sequence\":1,\"blocks\":[]}]}",
            "{\"epoch\":\"$e\",\"revision\":1,\"turns\":[{\"source\":\"$a\",\"state\":\"working\",\"sequence\":1,\"blocks\":[{\"type\":\"tool\",\"name\":\"\",\"input\":\"\",\"status\":\"done\"}]}]}",
            "{\"epoch\":\"$e\",\"revision\":1,\"turns\":[{\"source\":\"$a\",\"state\":\"working\",\"sequence\":1,\"blocks\":[{\"type\":\"tool\",\"name\":\"n\",\"input\":\"\",\"status\":\"lost\"}]}]}",
            "not json")) {
            assertTrue(bad, runCatching { AgentProgressJson.view(bad.toByteArray()) }.exceptionOrNull() is FerryProtocolException)
        }
        // The reply shows the final prose; the Activity keeps the work before it.
        val tool = ProgressBlock.Tool("bash", "", null, "done")
        assertNull(agentActivity(listOf(ProgressBlock.Prose("answer"))))
        assertEquals(AgentActivity(listOf(tool, tool), "Activity · 2 tools"), agentActivity(listOf(tool, tool, ProgressBlock.Prose("answer"))))
        assertEquals("Activity · Thinking", agentActivity(listOf(ProgressBlock.Thinking("t"), ProgressBlock.Prose("a")))?.label)
        assertEquals("Activity · Notes", agentActivity(listOf(ProgressBlock.Prose("a"), ProgressBlock.Prose("b")))?.label)
        var progress = AgentProgress()
        for (i in 1..40) progress = progress.apply(ProgressView(e, i.toLong(), listOf(ProgressTurn(a, false, "%032x".format(i), 1, listOf(tool))))).progress
        assertEquals(AgentProgress.KEEP, progress.activity.size)
        assertEquals("%032x".format(40), progress.activity.keys.last()); assertTrue("%032x".format(8) !in progress.activity)
        progress = progress.apply(ProgressView(e, 41, listOf(ProgressTurn(a, true, null, 1, listOf(tool))))).progress
        assertEquals(1, progress.working.size); assertTrue(progress.unknown().working.isEmpty())
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), generateSequence(progressBackoff(0)) { progressBackoff(it) }.take(6).toList())
    }

    @Test fun aKeptActivityWaitsSixtySecondsForItsReplyAndACompletionWithoutItsReplyAsksForARead() {
        val e = "e".repeat(32); val a = "a".repeat(32); val r1 = "1".repeat(32); val r2 = "2".repeat(32)
        val tool = ProgressBlock.Tool("bash", "", null, "done")
        val shown = mutableSetOf<String>()
        val first = AgentProgress().apply(ProgressView(e, 1, listOf(ProgressTurn(a, false, r1, 1, listOf(tool)))), now = 1_000) { it in shown }
        assertTrue(first.arrived) // The reply is not in the chat yet: read the timeline now.
        assertEquals(mapOf(r1 to 61_000L), first.progress.waiting)
        // Its reply arrives in time: kept for good, past the deadline too.
        shown += r1
        val kept = first.progress.settle(30_000) { it in shown }
        assertTrue(kept.waiting.isEmpty()); assertTrue(r1 in kept.settle(500_000) { false }.activity)
        // A reply already shown asks for nothing; one that never arrives is dropped after 60 s, not before.
        val second = kept.apply(ProgressView(e, 2, listOf(ProgressTurn(a, false, r1, 1, listOf(tool)), ProgressTurn(a, false, r2, 2, listOf(tool)))), now = 2_000) { it in shown }
        assertTrue(second.arrived)
        assertTrue(r2 in second.progress.settle(62_000) { it in shown }.activity)
        val dropped = second.progress.settle(62_001) { it in shown }
        assertTrue(r2 !in dropped.activity); assertTrue(dropped.waiting.isEmpty()); assertTrue(r1 in dropped.activity)
        assertTrue(!dropped.apply(ProgressView(e, 3, listOf(ProgressTurn(a, false, r1, 1, listOf(tool)))), now = 3_000) { it in shown }.arrived)
    }

}

package com.max1874.ferry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryPrefetchTest {
    @Test fun touchApproachPrefetchesOnceBeforeTheEdgeAndNeverChainsOnLayoutOrCompletion() {
        val gate = PageApproach()
        // Includes the accessible fallback row. Nine rows away is outside the minimum.
        val idle = PageScroll(35, 12, 40, 51, 6, false, 101, false)
        assertFalse(gate.needsPage(idle))
        assertFalse(gate.needsPage(idle.copy(scrollingForward = true))) // touch down, no movement
        assertFalse(gate.needsPage(idle.copy(scrollingForward = true, offset = 18)))
        val near = idle.copy(scrollingForward = true, first = 36, offset = 2, lastVisible = 41)
        assertTrue(gate.needsPage(near)) // still eight unseen rows, not a footer appearance
        assertFalse(gate.needsPage(near.copy(offset = 3)))
        val more = near.copy(before = 51, count = 101)
        assertFalse(gate.needsPage(more)) // same reader position, new page
        assertFalse(gate.needsPage(more.copy(offset = 4))) // continued gesture far from new edge
        val idleNear = more.copy(scrollingForward = false, first = 88, lastVisible = 93)
        assertFalse(gate.needsPage(idleNear)) // restoration/reflow is not intent
        assertTrue(gate.needsPage(idleNear.copy(scrollingForward = true, offset = 6)))
        assertFalse(gate.needsPage(near.copy(before = 0L, offset = 50)))
    }

    @Test fun oldSiblingsLeaveExistingGridRowsInPlaceAcrossAMixedBatchBoundary() {
        val files = (1..8).map { FerryMessage.File("m$it", it.toLong(), "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z",
            FerryFile("f$it", "image/png", 1, ""), batchId = "shared") }
        for (prepend in listOf(true, false)) {
            fun lines(page: List<FerryMessage.File>) = batchLines(if (prepend) page else page.reversed(), 2, prepend) { it.sequence != 3L }
                .let { if (prepend) it.asReversed() else it }.map { if (prepend) it.files.asReversed() else it.files }
            val initial = lines(files.takeLast(3))
            val full = lines(files)
            assertEquals(initial.first(), full.first()) // newest row: same photos, same columns
            assertEquals(initial[1].first(), full[1].first()) // partial row filled from the older side
            assertEquals(files.reversed(), full.flatten()); assertEquals(listOf(files[2]), full.single { files[2] in it })
        }
    }

    @Test fun oneLargeViewportBackwardGesturesAndTinyOrFailedPages() {
        val gate = PageApproach()
        val wide = PageScroll(24, 20, 38, 51, 15, false, 61, false)
        assertFalse(gate.needsPage(wide)); assertFalse(gate.needsPage(wide.copy(offset = 10)))
        assertTrue(gate.needsPage(wide.copy(scrollingForward = true, offset = 12))) // eleven rows away
        // Even if a batch expands in place (same item count), a new cursor alone never loads another page.
        val batch = PageScroll(0, 0, 1, 2, 2, true, 11, false)
        assertFalse(gate.needsPage(batch)); assertFalse(gate.needsPage(batch))
        assertFalse(gate.needsPage(batch.copy(offset = 2, blocked = true)))
        assertFalse(gate.needsPage(batch.copy(offset = 1))) // displacement is backwards
        assertTrue(gate.needsPage(batch.copy(offset = 3)))
        val reset = batch.copy(before = null, scrollingForward = false)
        assertFalse(gate.needsPage(reset)); assertFalse(gate.needsPage(batch))
        assertTrue(gate.needsPage(batch.copy(offset = 1))) // new search, same eventual cursor
    }
}

package com.max1874.ferry

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JumpToLatestTest {
    @Test fun arrowAppearsOnlyOnceTheNewestMessageIsOutOfView() {
        assertFalse("empty chat", JumpToLatest.away(lastVisibleIndex = null, itemCount = 0))
        assertFalse("not measured yet", JumpToLatest.away(lastVisibleIndex = null, itemCount = 12))
        assertFalse("newest visible", JumpToLatest.away(lastVisibleIndex = 11, itemCount = 12))
        assertTrue("newest below the viewport", JumpToLatest.away(lastVisibleIndex = 10, itemCount = 12))
        assertTrue("reading old history", JumpToLatest.away(lastVisibleIndex = 3, itemCount = 12))
        assertFalse("the end of a tall group", JumpToLatest.away(lastVisibleIndex = 11, itemCount = 12, hiddenBelow = 40, viewport = 2000))
        assertTrue("the top of a tall group", JumpToLatest.away(lastVisibleIndex = 11, itemCount = 12, hiddenBelow = 1400, viewport = 2000))
    }

    @Test fun allNewMessagesFollowOnlyFromTheBottom() {
        assertTrue("first load", JumpToLatest.follows(previousNewest = 0, newest = 40, atBottom = false))
        assertTrue("reader at the end", JumpToLatest.follows(previousNewest = 40, newest = 41, atBottom = true))
        assertFalse("own sends and peer arrivals preserve reading position", JumpToLatest.follows(previousNewest = 40, newest = 41, atBottom = false))
        assertFalse("a recall", JumpToLatest.follows(previousNewest = 41, newest = 40, atBottom = true))
        assertFalse("no change", JumpToLatest.follows(previousNewest = 40, newest = 40, atBottom = true))
    }
}

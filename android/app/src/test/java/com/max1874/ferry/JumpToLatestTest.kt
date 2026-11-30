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
    }

    @Test fun newMessagesFollowOnlyWhileTheArrowIsHidden() {
        assertTrue("first load", JumpToLatest.follows(previousCount = 0, count = 40, away = true, newestIsMine = false))
        assertTrue("reader at the end", JumpToLatest.follows(previousCount = 40, count = 41, away = false, newestIsMine = false))
        assertFalse("reader away from the end", JumpToLatest.follows(previousCount = 40, count = 41, away = true, newestIsMine = false))
        assertTrue("this device's own send", JumpToLatest.follows(previousCount = 40, count = 41, away = true, newestIsMine = true))
        assertFalse("a recall", JumpToLatest.follows(previousCount = 41, count = 40, away = false, newestIsMine = false))
        assertFalse("no change", JumpToLatest.follows(previousCount = 40, count = 40, away = false, newestIsMine = true))
    }
}

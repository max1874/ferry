package com.max1874.ferry

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow

// All three lists scroll *forward* towards older results: chat reverses the layout
// as well as the data. Offsets are relative to the first item in that direction.
internal data class PageScroll(
    val first: Int, val offset: Int, val lastVisible: Int, val count: Int, val visible: Int,
    val scrollingForward: Boolean, val before: Long?, val blocked: Boolean,
)

internal class PageApproach {
    private var last: PageScroll? = null
    private var requested: Long? = null

    fun needsPage(now: PageScroll): Boolean {
        val prev = last
        last = now
        if (prev?.before != now.before) requested = null
        if (prev == null || now.before == null || now.before == 0L || requested == now.before ||
            now.blocked || !now.scrollingForward || now.visible == 0) return false
        // Initial placement, a prepend, or the preceding request completing is not
        // a gesture. Even during a fling, require fresh movement in the new layout.
        if (prev.before != now.before || prev.count != now.count ||
            now.first < prev.first || (now.first == prev.first && now.offset <= prev.offset)) return false
        // Discount the fallback control at the far end; count actual unseen rows.
        if (now.count - 2 - now.lastVisible > maxOf(8, now.visible)) return false
        requested = now.before
        return true
    }
}

@Composable
internal fun PrefetchHistory(list: LazyListState, before: Long?, blocked: Boolean, load: () -> Unit) {
    val cursor by rememberUpdatedState(before)
    val unavailable by rememberUpdatedState(blocked)
    val next by rememberUpdatedState(load)
    LaunchedEffect(list) {
        val approach = PageApproach()
        snapshotFlow {
            val layout = list.layoutInfo
            PageScroll(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset,
                layout.visibleItemsInfo.lastOrNull()?.index ?: -1, layout.totalItemsCount, layout.visibleItemsInfo.size,
                list.isScrollInProgress && list.lastScrolledForward, cursor, unavailable)
        }.collect { if (approach.needsPage(it)) next() }
    }
}

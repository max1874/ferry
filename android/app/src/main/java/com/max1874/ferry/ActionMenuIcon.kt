package com.max1874.ferry

import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

// Action glyphs match the Web menus and use the existing native stroke renderer.
internal val forwardIconPaths = listOf("M9 10h-4v10M5 15c0-5 4-8 9-8V3l7 6-7 6v-4c-4 0-7 1-9 4")
internal val saveIconPaths = listOf("M12 3v12", "M7 10l5 5 5-5", "M5 17v4h14v-4")
internal val photoIconPaths = listOf("M6 4h12a3 3 0 0 1 3 3v10a3 3 0 0 1-3 3H6a3 3 0 0 1-3-3V7a3 3 0 0 1 3-3z",
    "M11 10a2 2 0 1 1-4 0a2 2 0 1 1 4 0", "m5.5 18 4.2-4.2 3.1 3.1 2.5-2.5 3.2 3.6")
internal val folderIconPaths = listOf("M3 7.5A2.5 2.5 0 0 1 5.5 5H10l2 2h6.5A2.5 2.5 0 0 1 21 9.5v7A2.5 2.5 0 0 1 18.5 19h-13A2.5 2.5 0 0 1 3 16.5z")
internal val videoIconPaths = listOf("M3 5h11a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1H3a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1z", "M15 10l6-4v12l-6-4")
internal val selectMessagesIconPaths = listOf("M8 4H5a1 1 0 0 0-1 1v14a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-8", "m8 11 4 4 9-10")
internal val selectTextIconPaths = listOf("M8 7h8", "M12 7v10", "M9 17h6", "M4 4h2", "M4 4v2", "M18 4h2v2", "M4 18v2h2", "M18 20h2v-2")
internal val messageLinkIconPaths = listOf("M9 14l-4-4 4-4", "M5 10h11a4 4 0 1 1 0 8h-1")
internal val moreIconPaths = listOf("M5 12h.01", "M12 12h.01", "M19 12h.01")
internal val addIconPaths = listOf("M12 5v14", "M5 12h14")

/** Decorative: the adjacent menu label remains the sole spoken action name. */
@Composable
internal fun ActionMenuIcon(paths: List<String>, color: Color = LocalContentColor.current) {
    StrokeIcon(paths, color, modifier = Modifier.testTag("action-menu-icon"), size = 20.dp)
}

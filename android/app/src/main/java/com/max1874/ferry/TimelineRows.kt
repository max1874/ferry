package com.max1874.ferry

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/** Lazy-list content types. Rows of one type share a composition shape, so a recycled row is reused, not rebuilt. */
internal fun timelineContentType(entry: TimelineEntry): Int = when (entry) {
    is TimelineEntry.Item -> if (entry.message is FerryMessage.File) 1 else 0
    is TimelineEntry.Batch -> 2
}

/**
 * The state one chat row composes with: [this] with [FerryUiState.images] narrowed to [messages].
 * A row reads decoded previews only for its own messages (a group: its members). Each preview that
 * finishes elsewhere replaces the whole state, which would otherwise recompose every visible row and
 * every member of a visible group. Every other field is the current state's.
 */
internal fun FerryUiState.forRow(messages: List<FerryMessage>): FerryUiState {
    if (images.isEmpty()) return this
    val own = HashMap<String, Bitmap?>()
    for (message in messages) if (images.containsKey(message.id)) own[message.id] = images[message.id]
    return if (own.size == images.size) this else copy(images = own)
}

/** [forRow], returning the previous instance while it is equal, so the row can skip recomposition. */
@Composable
internal fun rememberRowState(state: FerryUiState, messages: List<FerryMessage>): FerryUiState {
    val row = state.forRow(messages)
    return remember(row) { row }
}

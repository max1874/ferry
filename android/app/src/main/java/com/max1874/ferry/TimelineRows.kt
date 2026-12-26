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
 * Narrow preview, activity and download feedback to the row's own messages (a group: its members).
 * Updates elsewhere then avoid recomposing every visible row and every member of a visible group.
 * Session-wide busy flags still reach every row so its available actions stay current.
 */
internal fun FerryUiState.forRow(messages: List<FerryMessage>): FerryUiState {
    val own = HashMap<String, Bitmap?>()
    for (message in messages) if (images.containsKey(message.id)) own[message.id] = images[message.id]
    val ids = messages.mapTo(HashSet()) { it.id }
    val ownProgress = AgentProgress(activity = agent.progress.activity.filterKeys { it in ids })
    val downloadKeys = ids + messages.filterIsInstance<FerryMessage.File>().mapNotNull { it.batchId?.let(::groupDownloadKey) }
    val ownSaved = savedDownloads.filterKeys { it in downloadKeys }
    val ownDownload = downloadProgress?.takeIf { it.id in downloadKeys }
    val ownCopy = imageCopy?.takeIf { it.key in downloadKeys }
    return if (own.size == images.size && ownProgress == agent.progress && ownSaved == savedDownloads && ownDownload == downloadProgress && ownCopy == imageCopy) this
        else copy(images = own, agent = agent.copy(progress = ownProgress), savedDownloads = ownSaved, downloadProgress = ownDownload, imageCopy = ownCopy)
}

/** [forRow], returning the previous instance while it is equal, so the row can skip recomposition. */
@Composable
internal fun rememberRowState(state: FerryUiState, messages: List<FerryMessage>): FerryUiState {
    val row = state.forRow(messages)
    return remember(row) { row }
}

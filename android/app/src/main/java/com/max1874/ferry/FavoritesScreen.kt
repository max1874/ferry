package com.max1874.ferry

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal val starIconPaths = listOf("M12 3l2.8 5.7 6.2.9-4.5 4.4 1.1 6.2-5.6-3-5.6 3 1.1-6.2L3 9.6l6.2-.9z")

// History actions apply to the original member, never the enclosing batch or timeline selection.
internal class HistoryActions(val surface: PreviewSurface, val open: (FerryMessage) -> Unit, val canOpen: Boolean = true)

@Composable
internal fun HistoryControls(message: FerryMessage, history: HistoryActions, state: FerryUiState, model: FerryViewModel) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton({ history.open(message) }, enabled = history.canOpen, modifier = Modifier.weight(1f, fill = false)) {
            Text("Go to message", style = MaterialTheme.typography.labelMedium)
        }
        if (state.favorites.pollCursor != null) {
            val starred = state.favorites.starred(message.id)
            var unstar by remember(message.id) { mutableStateOf<FavoriteChange?>(null) }
            unstar?.let { asked -> RemoveFavoriteDialog({ unstar = null }) { unstar = null; model.removeFavorite(message.id, history.surface, asked) } }
            IconButton({ if (starred) unstar = state.favorites.versions[message.id] else model.setFavorite(message.id, true) },
                enabled = state.favorites.canSet(message.id) && message.id !in state.recalling,
                modifier = Modifier.semantics { contentDescription = if (starred) "Remove from favorites" else "Add to favorites" }) {
                StrokeIcon(starIconPaths, if (starred) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, size = 18.dp)
            }
        }
    }
}

/** Web's single-star confirmation; adding a star never asks. Cancel leaves the star as it is. */
@Composable
internal fun RemoveFavoriteDialog(dismiss: () -> Unit, confirm: () -> Unit) = AlertDialog(onDismissRequest = dismiss,
    title = { Text("Remove from favorites?") },
    text = { Text("The star will be removed for all devices. The message will stay in the timeline.") },
    confirmButton = { TextButton(confirm) { Text("Remove favorite", color = MaterialTheme.colorScheme.error) } },
    dismissButton = { TextButton(dismiss) { Text("Cancel") } })

@Composable
internal fun HistoryEntry(row: TimelineEntry, state: FerryUiState, model: FerryViewModel, save: (String, FerryFile) -> Unit,
                          viewport: LayoutBoundsHolder, history: HistoryActions) {
    when (row) {
        is TimelineEntry.Item -> MessageRow(row.message, state, model, save, focused = false, thumbnailViewport = viewport, history = history)
        is TimelineEntry.Batch -> {
            var expanded by remember(row.key) { mutableStateOf(true) }
            BatchBubble(row, state, model, save, focus = null, reveal = null, revealed = {}, expanded = expanded,
                toggle = { expanded = !expanded }, thumbnailViewport = viewport, history = history)
        }
    }
}

@Composable
internal fun FavoritesScreen(state: FerryUiState, model: FerryViewModel, open: (FerryMessage) -> Unit, save: (String, FerryFile) -> Unit) {
    BackHandler(onBack = model::closeFavorites)
    val scope = rememberCoroutineScope()
    var locating by remember { mutableStateOf(false) }
    var lookupError by remember { mutableStateOf<String?>(null) }
    val actions = HistoryActions(PreviewSurface.Favorites, open = { member ->
        if (!locating) {
            locating = true; lookupError = null
            scope.launch {
                try { if (model.revealFavorite(member)) open(member) }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) { lookupError = error.message ?: "Could not open the original message." }
                finally { locating = false }
            }
        }
    }, canOpen = !locating)
    val page = state.favoritePage
    val list = rememberLazyListState()
    PrefetchHistory(list, page.before, page.loading || page.error != null || state.incompatible, model::loadMoreFavorites)
    val rows = remember(state.favoriteRows, state.display.groupFiles) { timelineEntries(state.favoriteRows, state.display.groupFiles) }
    val viewport = remember { LayoutBoundsHolder() }
    var gallery by remember { mutableStateOf<String?>(null) }
    val images = remember(rows, state.images) { galleryImages(rows, state) }
    gallery?.let { id ->
        if (images.none { it.id == id }) SideEffect { gallery = null }
        else ImageGallery(images, id, state, model, PreviewSurface.Favorites, save, select = { gallery = it }) { gallery = null }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Favorites", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            TextButton(onClick = model::closeFavorites) { Text("Back to timeline") }
        }
        Text("Shared across this Ferry server. Removing a favorite keeps the original message.", style = MaterialTheme.typography.bodySmall)
        lookupError?.let { ErrorText(it) }
        state.group?.takeIf { it.surface == PreviewSurface.Favorites }?.let { GroupFeedback(it, model) }
        if (state.phase == ConnectionPhase.OFFLINE) Text(state.statusMessage ?: "Server offline", color = MaterialTheme.colorScheme.error)
        when {
            page.before == null && page.loading && rows.isEmpty() -> Text("Loading favorites…")
            !state.incompatible && rows.isEmpty() && page.before == 0L -> Text("No favorites yet. Star a message in the timeline to find it here.")
        }
        CompositionLocalProvider(LocalGallery provides { id: String -> gallery = id }) {
        LazyColumn(Modifier.fillMaxWidth().layoutBounds(viewport), state = list, verticalArrangement = Arrangement.spacedBy(state.display.spacing.gap.dp)) {
            items(rows, key = { it.key }) { row -> HistoryEntry(row, state, model, save, viewport, actions) }
            if (!state.incompatible && page.before != 0L) item(key = "favorites:more") {
                Column {
                    page.error?.let { ErrorText(it) }
                    OutlinedButton(model::loadMoreFavorites, enabled = !page.loading) { Text(if (page.error == null) "Load more favorites" else "Retry favorites") }
                }
            }
        }
        }
    }
}

/** Eligible images a history view lists, in its order. Batches here are always shown expanded. */
internal fun galleryImages(rows: List<TimelineEntry>, state: FerryUiState): List<FerryMessage.File> = rows.flatMap { row ->
    when (row) { is TimelineEntry.Item -> listOfNotNull(row.message as? FerryMessage.File); is TimelineEntry.Batch -> row.members }
}.filter { it.file.canPreviewInline && !(state.images.containsKey(it.id) && state.images[it.id] == null) }

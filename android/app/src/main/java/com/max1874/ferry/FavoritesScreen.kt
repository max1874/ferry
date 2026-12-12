package com.max1874.ferry

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal val starIconPaths = listOf("M12 3l2.8 5.7 6.2.9-4.5 4.4 1.1 6.2-5.6-3-5.6 3 1.1-6.2L3 9.6l6.2-.9z")

@Composable
internal fun RemoveFavoriteDialog(dismiss: () -> Unit, confirm: () -> Unit) = AlertDialog(onDismissRequest = dismiss,
    title = { Text("Remove from favorites?") },
    text = { Text("The star will be removed for all devices. The message will stay in the timeline.") },
    confirmButton = { TextButton(confirm) { Text("Remove favorite", color = MaterialTheme.colorScheme.error) } },
    dismissButton = { TextButton(dismiss) { Text("Cancel") } })

@Composable
internal fun FavoriteButton(message: FerryMessage, state: FerryUiState, model: FerryViewModel) {
    val starred = state.favorites.starred(message.id)
    var unstar by remember(message.id, state.messageActionContext) { mutableStateOf<FavoriteChange?>(null) }
    unstar?.let { asked -> RemoveFavoriteDialog({ unstar = null }) { unstar = null; model.removeFavorite(message.id, asked, state.messageActionContext) } }
    IconButton({ if (starred) unstar = state.favorites.versions[message.id] else model.setFavorite(message.id, true, state.messageActionContext) },
        enabled = state.bulkRecall == null && state.favorites.canSet(message.id) && message.id !in state.recalling,
        modifier = Modifier.semantics { contentDescription = if (starred) "Remove from favorites" else "Add to favorites" }) {
        StrokeIcon(starIconPaths, if (starred) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, size = 18.dp)
    }
    state.favorites.errors[message.id]?.let { ErrorText(it) }
}

@Composable
internal fun FavoritesScreen(state: FerryUiState, model: FerryViewModel, save: (String, FerryFile) -> Unit) {
    BackHandler(onBack = model::closeFavorites)
    BackHandler(enabled = state.bulkRecall != null, onBack = model::cancelBulkRecall)
    val rows = timelineEntries(state.favoriteRows, state.display.groupFiles)
    GallerySurface(state.favoriteRows, state, model, save, PreviewSurface.Favorites) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ResultSelectionHeader("Favorites", state, model, model::closeFavorites)
            Text("Shared across this Ferry server. Removing a favorite keeps the original message.", style = MaterialTheme.typography.bodySmall)
            if (state.favoritePage.loading && rows.isEmpty()) Text("Loading favorites…")
            if (rows.isEmpty() && state.favoritePage.before == 0L) Text("No favorites yet. Star a message in the timeline to find it here.")
            state.group?.takeUnless { it.confirming }?.let { GroupFeedback(it, model) }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().layoutBounds(LocalPreviewViewport.current!!), verticalArrangement = Arrangement.spacedBy(state.display.spacing.gap.dp)) {
                items(rows, key = { it.key }) { TimelineEntryRow(it, state, model, save) }
                if (state.favoritePage.before != 0L) item {
                    state.favoritePage.error?.let { ErrorText(it) }
                    FerryOutlinedButton(model::loadMoreFavorites, enabled = !state.favoritePage.loading) { Text(if (state.favoritePage.error == null) "Load more favorites" else "Retry favorites") }
                }
            }
            state.sendError?.let { ErrorText(it) }
            if (state.bulkRecall != null) SelectionFeedback(state)
        }
    }
}

}

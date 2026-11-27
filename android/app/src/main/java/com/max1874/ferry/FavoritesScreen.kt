package com.max1874.ferry

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val starIconPaths = listOf("M12 3l2.8 5.7 6.2.9-4.5 4.4 1.1 6.2-5.6-3-5.6 3 1.1-6.2L3 9.6l6.2-.9z")

@Composable
internal fun FavoriteButton(stars: Favorites, id: String, recalling: Boolean, set: (String, Boolean) -> Unit) {
    if (stars.pollCursor == null) return
    val starred = stars.starred(id)
    val enabled = !recalling && stars.canSet(id)
    val label = if (starred) "Remove from favorites" else "Add to favorites"
    Box(Modifier.size(40.dp).toggleable(value = starred, enabled = enabled, role = Role.Checkbox,
        onValueChange = { set(id, it) }).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        if (id in stars.pending) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        else Text(if (starred) "★" else "☆", Modifier.clearAndSetSemantics {}, fontSize = 22.sp,
            color = (if (starred) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                .copy(alpha = if (enabled) 1f else .45f))
    }
}

@Composable
internal fun FavoritesScreen(state: FerryUiState, close: () -> Unit, open: (String) -> Unit, set: (String, Boolean) -> Unit) {
    BackHandler(onBack = close)
    val stars = state.favorites
    val rows = remember(state.messages, stars.versions) { stars.rows(state.messages) }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Favorites", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            TextButton(onClick = close) { Text("Back to chat") }
        }
        Text("Shared across this Ferry server. Removing a favorite keeps the original message.", style = MaterialTheme.typography.bodySmall)
        if (state.phase == ConnectionPhase.OFFLINE) Text(state.statusMessage ?: "Server offline", color = MaterialTheme.colorScheme.error)
        when {
            stars.pollCursor == null -> Text("Update your Ferry server to use shared favorites.")
            !stars.caughtUp || (rows.isEmpty() && stars.versions.values.any { it.favorite }) -> Text("Syncing favorites and message history…")
            rows.isEmpty() -> Text("No favorites yet. Star a message in the timeline to find it here.")
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(rows, key = { it.id }) { row ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Only render plain text. Attachment and link interactions belong to the original row.
                    Column(Modifier.weight(1f).clickable(onClickLabel = "Go to message") { open(row.id) }.padding(8.dp)) {
                        Text(row.senderName, style = MaterialTheme.typography.labelMedium)
                        Text(remember(row) { row.hit("").snippet }, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Text("Go to message", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                    }
                    FavoriteButton(stars, row.id, row.id in state.recalling, set)
                }
                stars.errors[row.id]?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

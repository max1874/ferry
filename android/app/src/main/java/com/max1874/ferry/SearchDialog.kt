package com.max1874.ferry

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal val searchIconPaths = listOf("M16 16l5 5", "M18 10a8 8 0 1 1-16 0a8 8 0 1 1 16 0")

@Composable
internal fun SearchDialog(panel: ChatSearch, state: FerryUiState, model: FerryViewModel, save: (String, FerryFile) -> Unit) {
    Dialog(onDismissRequest = model::closeSearch, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(color = MaterialTheme.colorScheme.background) { SearchContent(panel, state, model, save) }
    }
}

@Composable
private fun SearchContent(panel: ChatSearch, state: FerryUiState, model: FerryViewModel, save: (String, FerryFile) -> Unit) {
    val keyboard = LocalSoftwareKeyboardController.current
    val submit = { keyboard?.hide(); model.search() }
    val viewport = remember { LayoutBoundsHolder() }
    val list = rememberLazyListState()
    PrefetchHistory(list, panel.nextBefore, panel.busy || panel.error != null) { model.search(more = true) }
    val rows = remember(panel.hits, state.display.groupFiles) { timelineEntries(panel.hits, state.display.groupFiles) }
    var gallery by remember(panel.query) { mutableStateOf<String?>(null) }
    val images = remember(rows, state.images) { galleryImages(rows, state) }
    gallery?.let { id ->
        if (images.none { it.id == id }) SideEffect { gallery = null }
        else ImageGallery(images, id, state, model, PreviewSurface.Search, save, select = { gallery = it }) { gallery = null }
    }
    // This full-screen dialog covers the app's play bar, so it shows the same bar above its own top bar.
    Column(Modifier.fillMaxSize().imePadding()) { NowPlayingBar(model)
    Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 18.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Search history", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = model::closeSearch) { Text("Back to timeline") }
        }
        state.group?.takeIf { it.surface == PreviewSurface.Search }?.let { GroupFeedback(it, model) }
        CompositionLocalProvider(LocalGallery provides { id: String -> gallery = id }) {
        LazyColumn(Modifier.fillMaxWidth().layoutBounds(viewport), state = list, verticalArrangement = Arrangement.spacedBy(state.display.spacing.gap.dp)) {
            item {
                OutlinedTextField(value = panel.query.text, onValueChange = { model.updateSearch(panel.query.copy(text = it)) },
                    label = { Text("Text, URL or filename") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { submit() }))
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box {
                        var expanded by remember { mutableStateOf(false) }
                        OutlinedButton(onClick = { expanded = true }) { Text("Type: ${panel.query.kind.filterLabel}") }
                        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                            SearchKind.search.forEach { kind -> DropdownMenuItem(text = { Text(kind.filterLabel) }, onClick = {
                                expanded = false
                                model.updateSearch(panel.query.copy(kind = kind))
                            }) }
                        }
                    }
                    TagPicker(panel.query, state) { model.updateSearch(panel.query.copy(tag = it)) }
                    Button(onClick = submit, enabled = !panel.busy && panel.query.validation == null) { Text("Search") }
                }
            }
            item {
                val status = panel.query.validation ?: panel.error ?: when {
                    panel.locating != null -> "Finding original message…"
                    panel.loading && panel.hits.isEmpty() -> "Searching…"
                    panel.changed -> "The timeline changed. Search again to refresh these results."
                    panel.searched && panel.hits.isEmpty() -> "No matching messages."
                    panel.searched -> "${panel.hits.size} shown, newest first."
                    else -> "Search the full timeline on your Ferry server."
                }
                Text(status, style = MaterialTheme.typography.bodySmall,
                    color = if (panel.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(rows, key = { it.key }) { row ->
                HistoryEntry(row, state, model, save, viewport, HistoryActions(PreviewSurface.Search, model::goToSearchHit, !panel.busy))
            }
            if (panel.nextBefore != 0L) item(key = "search:more") {
                OutlinedButton(onClick = { model.search(more = true) }, enabled = !panel.busy) { Text("Load more") }
            }
        }
        }
    }
    }
}

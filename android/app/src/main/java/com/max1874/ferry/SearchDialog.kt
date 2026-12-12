package com.max1874.ferry

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal val searchIconPaths = listOf("M16 16l5 5", "M18 10a8 8 0 1 1-16 0a8 8 0 1 1 16 0")

@Composable
internal fun SearchDialog(panel: ChatSearch, state: FerryUiState, model: FerryViewModel, save: (String, FerryFile) -> Unit) {
    Dialog(onDismissRequest = { if (state.bulkRecall != null) model.cancelBulkRecall() else model.closeSearch() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(color = MaterialTheme.colorScheme.background) {
            val keyboard = LocalSoftwareKeyboardController.current
            val submit = { keyboard?.hide(); model.search() }
            val rows = timelineEntries(panel.hits, state.display.groupFiles)
            GallerySurface(panel.hits, state, model, save, PreviewSurface.Search) {
                Column(Modifier.fillMaxSize().imePadding()) {
                    NowPlayingBar(model)
                    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 12.dp)) {
                    ResultSelectionHeader("Search history", state, model, model::closeSearch)
                    LazyColumn(Modifier.weight(1f).fillMaxWidth().layoutBounds(LocalPreviewViewport.current!!), verticalArrangement = Arrangement.spacedBy(state.display.spacing.gap.dp)) {
                        item {
                            OutlinedTextField(panel.query.text, { model.updateSearch(panel.query.copy(text = it)) },
                                label = { Text("Text, URL or filename") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { submit() }))
                            if (state.display.tags) TagPicker(panel.query, state) { model.updateSearch(panel.query.withTag(it)) }
                            ContentTypeMenu(panel.query.kind) { model.updateSearch(panel.query.withKind(it)) }
                            Button(submit, enabled = !panel.busy && panel.query.validation == null) { Text("Search") }
                        }
                        item {
                            Text(panel.query.validation ?: panel.error ?: when {
                                panel.locating != null -> "Finding original message…"
                                panel.loading && panel.hits.isEmpty() -> "Searching…"
                                panel.changed -> "The timeline changed. Search again to refresh these results."
                                panel.searched && panel.hits.isEmpty() -> "No matching messages."
                                panel.searched -> "${panel.hits.size} shown, newest first."
                                else -> "Search the full timeline on your Ferry server."
                            }, style = MaterialTheme.typography.bodySmall)
                        }
                        items(rows, key = { it.key }) { row ->
                            TimelineEntryRow(row, state, model, save)
                            val members = when (row) { is TimelineEntry.Item -> listOf(row.message); is TimelineEntry.Batch -> row.members }
                            if (state.bulkRecall == null) members.forEach { message -> TextButton({ model.goToSearchHit(message) }, enabled = !panel.busy) {
                                Text(if (row is TimelineEntry.Batch) "Go to ${(message as FerryMessage.File).file.name}" else "Go to message")
                            } }
                        }
                        if (panel.nextBefore != 0L) item { FerryOutlinedButton({ model.search(more = true) }, enabled = !panel.busy) { Text("Load more") } }
                    }
                    state.sendError?.let { ErrorText(it) }
                    if (state.bulkRecall != null) SelectionFeedback(state)
                }
            }
            }
        }
    }
}

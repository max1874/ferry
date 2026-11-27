package com.max1874.ferry

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal val searchIconPaths = listOf("M16 16l5 5", "M18 10a8 8 0 1 1-16 0a8 8 0 1 1 16 0")

@Composable
internal fun SearchDialog(panel: ChatSearch, model: FerryViewModel) {
    val keyboard = LocalSoftwareKeyboardController.current
    val submit = { keyboard?.hide(); model.search() }
    val dateTime = remember { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault()) }
    Dialog(onDismissRequest = model::closeSearch) {
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Search history", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = model::closeSearch) { Text("Close") }
                }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        OutlinedTextField(value = panel.query.text, onValueChange = { model.updateSearch(panel.query.copy(text = it)) },
                            label = { Text("Text, URL or filename") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { submit() }))
                    }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box {
                                var expanded by remember { mutableStateOf(false) }
                                OutlinedButton(onClick = { expanded = true }) { Text("Type: ${panel.query.kind.label}") }
                                DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                                    SearchKind.entries.forEach { kind -> DropdownMenuItem(text = { Text(kind.label) }, onClick = {
                                        expanded = false
                                        model.updateSearch(panel.query.copy(kind = kind))
                                    }) }
                                }
                            }
                            Button(onClick = submit, enabled = !panel.busy && panel.query.validation == null) { Text("Search") }
                        }
                    }
                    item {
                        val status = panel.query.validation ?: panel.error ?: when {
                            panel.locating != null -> "Finding original message…"
                            panel.loading -> "Searching…"
                            panel.changed -> "The timeline changed. Search again to refresh these results."
                            panel.searched && panel.hits.isEmpty() -> "No matching messages."
                            panel.searched -> "${panel.hits.size} shown, newest first."
                            else -> "Search the full timeline on your Ferry server."
                        }
                        Text(status, style = MaterialTheme.typography.bodySmall,
                            color = if (panel.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    items(panel.hits, key = { it.id }) { hit ->
                        // Inert snippets only: no attachment fetches or third-party link previews here.
                        Column(Modifier.fillMaxWidth().clickable(enabled = !panel.busy, onClickLabel = "Go to message") {
                            model.goToSearchHit(hit)
                        }.padding(vertical = 8.dp)) {
                            Text("${hit.device} · ${dateTime.format(Instant.parse(hit.time))}", style = MaterialTheme.typography.labelMedium)
                            Text(hit.snippet, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            Text("Go to message", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    if (panel.nextBefore != 0L) item {
                        OutlinedButton(onClick = { model.search(more = true) }, enabled = !panel.busy) { Text("Load more") }
                    }
                }
            }
        }
    }
}

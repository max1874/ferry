package com.max1874.ferry
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.LifecycleResumeEffect

@Composable
internal fun TimelineNavigation(state: FerryUiState, model: FerryViewModel, open: Boolean, close: () -> Unit) {
    var manage by remember { mutableStateOf(false) }
    LaunchedEffect(open) { if (open) model.loadTimelines() else manage = false }
    Row(Modifier.fillMaxWidth().padding(start = 28.dp, end = 12.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Timeline", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        if (state.timelines.isNotEmpty()) Box {
            IconButton({ manage = true }, Modifier.semantics { contentDescription = "Manage timelines" }) {
                StrokeIcon(listOf("M3 5h15", "M3 10h9", "M3 15h5", "M12 15l7-7 3 3-7 7-4 1z", "M17 10l3 3"), LocalContentColor.current, size = 20.dp)
            }
            DropdownMenu(manage, { manage = false }) {
                DropdownMenuItem({ Text("Add timeline") }, { manage = false; model.openTimelineEditor(TimelineEdit.Add) }, enabled = state.timelines.size < 64, leadingIcon = { ActionMenuIcon(addIconPaths) })
                DropdownMenuItem({ Text("Rename timeline") }, { manage = false; model.openTimelineEditor(TimelineEdit.Rename) }, enabled = !state.timeline.isDefault && !state.timeline.protected, leadingIcon = { ActionMenuIcon(editIconPaths) })
                DropdownMenuItem({ Text("Remove timeline") }, { manage = false; model.openTimelineEditor(TimelineEdit.Remove) }, enabled = !state.timeline.isDefault && !state.timeline.protected, leadingIcon = { ActionMenuIcon(recallIconPaths) })
                if (state.timeline.isDefault || state.timeline.protected) Text("Default and protected timelines can’t be renamed or removed.",
                    Modifier.padding(horizontal = 16.dp, vertical = 6.dp).widthIn(max = 240.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    (state.timelines.ifEmpty { listOf(state.timeline) }).forEach { row ->
        val selected = row.id == state.timelineId
        NavigationDrawerItem({ Text(row.name, maxLines = 2, overflow = TextOverflow.Ellipsis) }, selected = selected,
            onClick = { if (!selected) { model.requestTimeline(row); close() } },
            icon = { StrokeIcon(listOf("M4 5h16v12H8l-4 3z"), LocalContentColor.current, size = 18.dp) },
            badge = { if (row.protected) Text("Managed", style = MaterialTheme.typography.labelSmall) },
            modifier = Modifier.padding(horizontal = 12.dp).semantics { this.selected = selected })
    }
    if ((state.legacyFeed || state.timelinesMissing) && state.timelineError == null) Text(if (state.legacyFeed)
        "Older Ferry server: only Default, with sending, saving and deleting. Update the server for favorites, search, tags and the other newer features."
        else "Only Default is available on this server.",
        Modifier.padding(horizontal = 28.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
    state.timelineError?.let { Text(it, Modifier.padding(horizontal = 28.dp), color = MaterialTheme.colorScheme.error) }
    state.pendingTimeline?.let { next ->
        AlertDialog(onDismissRequest = model::cancelTimelineSwitch, title = { Text("Leave this timeline?") },
            text = { Text("Keep this timeline’s text draft on this device, discard unfinished replies, edits and queued attachments, and open “" + next.name + "”? Nothing is sent to another timeline.") },
            confirmButton = { TextButton(model::confirmTimelineSwitch) { Text("Discard and leave") } },
            dismissButton = { TextButton(model::cancelTimelineSwitch) { Text("Cancel") } })
    }
    state.timelineEditor?.let { TimelineEditorDialog(it, state, model) }
    state.clearHistory?.let { panel ->
        var phrase by remember(panel.detail?.revision) { mutableStateOf("") }
        LifecycleResumeEffect(Unit) { onPauseOrDispose { phrase = "" } }
        AlertDialog(onDismissRequest = model::closeClearHistory, title = { Text("Clear history") },
            text = { Column {
                panel.detail?.let { detail ->
                    Text("“" + detail.name + "” — " + detail.messageCount + " messages. Delete the entire history from all devices. Copies, downloads and backups remain.")
                    OutlinedTextField(phrase, { phrase = it }, label = { Text("Type Delete all exactly to confirm") }, enabled = !panel.busy)
                }
                if (panel.busy) Text("Checking…")
                panel.error?.let { ErrorText(it) }
            } },
            confirmButton = { TextButton({ model.confirmClearHistory(phrase); phrase = "" }, enabled = !panel.busy && phrase == TimelineJson.CLEAR_PHRASE) { Text("Delete all") } },
            dismissButton = { TextButton(model::closeClearHistory) { Text("Cancel") } })
    }
}

@Composable
internal fun TimelineEditorDialog(editor: TimelineEditor, state: FerryUiState, model: FerryViewModel) {
    val add = editor.mode == TimelineEdit.Add
    var name by remember(editor.mode) { mutableStateOf(if (editor.mode == TimelineEdit.Rename) state.timeline.name else "") }
    var phrase by remember(editor.detail?.revision) { mutableStateOf("") }
    LifecycleResumeEffect(Unit) { onPauseOrDispose { phrase = "" } }
    val removing = editor.mode == TimelineEdit.Remove
    AlertDialog(onDismissRequest = model::closeTimelineEditor,
        title = { Text(when (editor.mode) { TimelineEdit.Add -> "Add timeline"; TimelineEdit.Rename -> "Rename timeline"; TimelineEdit.Remove -> "Permanently remove timeline" }) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (removing) {
                val detail = editor.detail
                if (detail == null && editor.error == null) Text("Checking “${state.timeline.name}”…")
                if (detail != null) {
                    Text("“${detail.name}” — ${detail.messageCount.toString() + " messages"}. This permanently removes the timeline itself and deletes " +
                        "its entire history from joined devices.")
                    OutlinedTextField(phrase, { phrase = it }, enabled = !editor.busy, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        label = { Text("Type ${TimelineJson.REMOVE_PHRASE} exactly to confirm") }, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
                }
            } else {
                Text(if (add) "All devices joined to this server can open this timeline." else "Change “${state.timeline.name}” for all joined devices. Its history stays here.")
                OutlinedTextField(name, { name = it }, enabled = !editor.busy, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (add) "New timeline name" else "Timeline name") })
            }
            Text("Up to 64 timelines; names use at most 64 UTF-8 bytes.")
            editor.message?.let { Text(it) }
            editor.error?.let { ErrorText(it) }
        } },
        confirmButton = {
            if (removing) TextButton({ model.confirmRemoveTimeline(phrase) }, enabled = editor.detail != null && !editor.busy && phrase == TimelineJson.REMOVE_PHRASE) {
                Text("Remove timeline", color = MaterialTheme.colorScheme.error)
            } else TextButton({ model.saveTimelineName(name) }, enabled = !editor.busy && name.isNotBlank() &&
                (add || name.trim() != state.timeline.name)) { Text(if (add) "Add and open" else "Save name") }
        },
        dismissButton = { TextButton(model::closeTimelineEditor, enabled = !editor.busy || removing && editor.detail == null) { Text("Cancel") } })
}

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
import androidx.lifecycle.compose.LifecycleResumeEffect

@Composable
internal fun TimelineNavigation(state: FerryUiState, model: FerryViewModel, open: Boolean, close: () -> Unit) {
    var manage by remember { mutableStateOf(false) }
    LaunchedEffect(open) { if (open) model.loadTimelines() }
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Timeline", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Box {
            TextButton({ manage = true }) { Text("Manage timelines") }
            DropdownMenu(manage, { manage = false }) {
                DropdownMenuItem({ Text("Add timeline") }, { manage = false; model.openTimelineEditor(TimelineEdit.Add) }, enabled = state.timelines.size < 64)
                DropdownMenuItem({ Text("Rename timeline") }, { manage = false; model.openTimelineEditor(TimelineEdit.Rename) }, enabled = !state.timeline.isDefault && !state.timeline.protected)
                DropdownMenuItem({ Text("Remove timeline") }, { manage = false; model.openTimelineEditor(TimelineEdit.Remove) }, enabled = !state.timeline.isDefault && !state.timeline.protected)
                DropdownMenuItem({ Text("Clear history") }, { manage = false; model.openClearHistory() }, enabled = !state.timelineBusy && !state.hasUnsentWork)
            }
        }
    }
    (state.timelines.ifEmpty { listOf(state.timeline) }).forEach { row ->
        NavigationDrawerItem({ Text(row.name) }, selected = row.id == state.timelineId, onClick = { model.requestTimeline(row); close() },
            modifier = Modifier.padding(horizontal = 12.dp))
    }
    state.timelineError?.let { Text(it, Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.error) }
    state.pendingTimeline?.let { next ->
        AlertDialog(onDismissRequest = model::cancelTimelineSwitch, title = { Text("Leave this timeline?") },
            text = { Text("Discard unsent text, edits and queued attachments and open “" + next.name + "”? Nothing is sent to another timeline.") },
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

package com.max1874.ferry

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

/** [latest] is null once the message was deleted: the draft stays readable for copying. */
@Composable
internal fun EditMessageDialog(edit: MessageEdit, latest: FerryMessage.Text?, supported: Boolean, status: String?, model: FerryViewModel) {
    AlertDialog(
        onDismissRequest = model::cancelEdit,
        // A stray tap outside must not discard the draft; Back and Cancel still close it.
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text("Edit message") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(value = edit.draft, onValueChange = model::updateEditDraft, readOnly = edit.saving || latest == null,
                    label = { Text("Message text") }, maxLines = 18, modifier = Modifier.fillMaxWidth())
                if (latest == null) Text("This message was deleted. Copy your draft before closing it.", color = MaterialTheme.colorScheme.error)
                else edit.validation?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                edit.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (!supported) Text("Editing is unavailable on this server. Your draft has been kept.")
                if (latest != null && !edit.saving && latest.editSequence > edit.base) {
                    Text("Latest version · ${latest.editLabel ?: "Edited"}", style = MaterialTheme.typography.labelLarge)
                    Box(Modifier.heightIn(max = 140.dp).verticalScroll(rememberScrollState())) { Text(latest.text) }
                    Text("Compare this with your draft. Using this version as the base keeps your text and does not save it yet.")
                    TextButton({ model.reviewLatestEdit(latest.editSequence) }) { Text("Use latest version as base") }
                } else if (edit.conflict) {
                    Text("Waiting for the latest version from the server…")
                    status?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = { TextButton(model::saveEdit, enabled = latest != null && supported && edit.canSave(latest)) { Text(if (edit.saving) "Saving…" else "Save") } },
        dismissButton = { TextButton(model::cancelEdit, enabled = !edit.saving) { Text(if (latest == null) "Close" else "Cancel") } },
    )
}

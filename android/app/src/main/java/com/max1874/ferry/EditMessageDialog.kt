package com.max1874.ferry

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

/** [latest] is null once the original is no longer available: the draft stays readable for copying. */
@Composable
internal fun EditMessageDialog(edit: MessageEdit, latest: FerryMessage.Text?, supported: Boolean, status: String?, model: FerryViewModel) {
    val state by model.state.collectAsState()
    val inContext = edit.context == state.messageActionContext && state.visibleActionMessages.any { it.id == edit.id }
    AlertDialog(
        onDismissRequest = model::cancelEdit,
        // A stray tap outside must not discard the draft; Back and Cancel still close it.
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text("Edit message") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(value = edit.draft, onValueChange = model::updateEditDraft, readOnly = edit.saving || latest == null,
                    label = { Text("Message text") }, maxLines = 18, modifier = Modifier.fillMaxWidth())
                if (latest != null && state.features.previewDismissal) {
                    val draftMarkdown = remember(edit.draft) { parseMessageMarkdown(edit.draft) }
                    val links = remember(edit.draft, draftMarkdown, edit.dismissedPreviews, latest.dismissedPreviews) {
                        markdownPreviewLinks(edit.draft, draftMarkdown)
                            .filter { it.canRequestPreview && !previewIsDismissed(it, edit.dismissedPreviews + latest.dismissedPreviews) }.distinctBy { it.url }
                    }
                    for (link in links) {
                        val preview = model.cachedEditPreview(latest, link.url)
                        Surface(Modifier.fillMaxWidth().padding(top = 8.dp), shape = MaterialTheme.shapes.medium, tonalElevation = 2.dp) {
                            Row(Modifier.padding(8.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text(preview?.title ?: if (link.video != null) "YouTube preview" else "Link preview",
                                        style = MaterialTheme.typography.titleSmall)
                                    Text(link.url, style = MaterialTheme.typography.bodySmall)
                                    preview?.description?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 3) }
                                    preview?.image?.let { bitmap -> Image(remember(bitmap) { bitmap.asImageBitmap() }, "Link preview image",
                                        Modifier.sizeIn(maxWidth = 200.dp, maxHeight = 120.dp)) }
                                }
                                IconButton({ model.dismissEditPreview(link.url) }, enabled = !edit.saving,
                                    modifier = Modifier.semantics { contentDescription = "Remove preview for ${link.url}" }) {
                                    Text("×", style = MaterialTheme.typography.titleLarge)
                                }
                            }
                        }
                    }
                    if (edit.dismissedPreviews.any { it !in latest.dismissedPreviews })
                        Text("Removed previews stay hidden after Save. Cancel keeps the original message.", style = MaterialTheme.typography.bodySmall)
                }
                if (latest == null || !inContext) Text("This message is no longer available in this view. Copy your draft before closing it.", color = MaterialTheme.colorScheme.error)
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
                if (state.features.textHistory && latest != null) {
                    val history = edit.history
                    TextButton({ model.loadEditHistory() }, enabled = !edit.saving && !history.loading) {
                        Text(if (history.loading) "Loading edit history…" else if (history.loaded) "Refresh edit history" else "Show edit history")
                    }
                    history.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (history.loaded) {
                        Text("Choose a revision to put its text in this editor. Save publishes the change.",
                            style = MaterialTheme.typography.bodySmall)
                        for (revision in history.rows) Surface(Modifier.fillMaxWidth().padding(top = 8.dp),
                            shape = MaterialTheme.shapes.medium, tonalElevation = 1.dp) {
                            Column(Modifier.padding(10.dp)) {
                                val label = when {
                                    revision.sequence == history.version -> "Current version"
                                    revision.sequence == 0L -> "Original version"
                                    else -> "Revision ${revision.sequence}"
                                }
                                Text(label, style = MaterialTheme.typography.labelLarge)
                                Text(listOfNotNull(revision.editedByDisplayName ?: revision.editedBy,
                                    revision.editedAt?.let { formatDisplayDateTime(it, LocalDisplayTimeZone.current) }).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                                Box(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())) { Text(revision.text) }
                                TextButton({ model.restoreEditRevision(revision.sequence) }, enabled = !edit.saving) { Text("Use this text") }
                            }
                        }
                        if (history.hasMore && !history.stale)
                            TextButton({ model.loadEditHistory(more = true) }, enabled = !edit.saving && !history.loading) { Text("Load older revisions") }
                    }
                }
            }
        },
        confirmButton = { TextButton(model::saveEdit, enabled = inContext && latest != null && supported && edit.canSave(latest)) { Text(if (edit.saving) "Saving…" else "Save") } },
        dismissButton = { TextButton(model::cancelEdit, enabled = !edit.saving) { Text(if (latest == null) "Close" else "Cancel") } },
    )
}

package com.max1874.ferry

import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal const val SELECTED_TAGS_KEY = "selection:tags"

/** The selected originals in timeline order, independent of the order in which they were tapped. */
internal val FerryUiState.selectedMessages: List<FerryMessage>
    get() {
        val batch = bulkRecall ?: return emptyList()
        if (batch.context != messageActionContext) return emptyList()
        return visibleActionMessages.filter { it.id in batch.selectedIds }.distinctBy { it.id }.sortedBy { it.sequence }
    }

internal val FerryUiState.selectedTexts: List<FerryMessage.Text>?
    get() {
        val rows = selectedMessages
        return rows.takeIf { it.isNotEmpty() && it.size == bulkRecall?.selectedIds?.size &&
            it.all { row -> row is FerryMessage.Text } }?.filterIsInstance<FerryMessage.Text>()
    }

internal val FerryUiState.canChangeSelection: Boolean
    get() = bulkRecall?.phase == BulkRecallPhase.SELECTING && bulkRecall.context == messageActionContext &&
        !locked && forward?.busy != true

internal val FerryUiState.selectionActionsReady: Boolean
    get() = canChangeSelection && currentDevice != null && selectedMessages.size == bulkRecall?.selectedIds?.size &&
        edit == null && forward == null && !isSending && !preparingFile && selectedMessages.none {
            it.id in favorites.pending || it.id in tags.pending || it.id in recalling
        }

/** The confirmation is bound to these IDs, timeline and favorite versions, never a later selection. */
data class SelectionFavoriteRequest(
    val selection: Set<String>, val ids: List<String>, val favorite: Boolean,
    val versions: Map<String, FavoriteChange?>, val timeline: String, val context: MessageActionContext,
)

data class SelectionFavoriteAttempt(
    val request: SelectionFavoriteRequest, val remaining: Set<String>,
    val failures: Map<String, String> = emptyMap(), val id: String = java.util.UUID.randomUUID().toString(),
    val skipped: Set<String> = emptySet(),
) {
    val completed: Int get() = request.ids.size - remaining.size - skipped.size
}

data class SelectionTagAttempt(
    val tagId: String, val name: String, val adding: Boolean, val ids: List<String>, val remaining: Set<String>,
    val failures: Map<String, String> = emptyMap(), val id: String = java.util.UUID.randomUUID().toString(),
    val skipped: Set<String> = emptySet(),
) {
    val completed: Int get() = ids.size - remaining.size - skipped.size
}

@Composable
internal fun RowScope.SelectionToolbar(state: FerryUiState, model: FerryViewModel) {
    val batch = state.bulkRecall ?: return
    val count = batch.selectedIds.size
    val stopping = batch.phase == BulkRecallPhase.STOPPING
    TextButton(onClick = model::cancelBulkRecall, enabled = !stopping) {
        Text(if (stopping) "Stopping…" else if (batch.busy) "Stop" else "Cancel")
    }
    Text("$count selected", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
    if (!batch.busy) {
        SelectionActionsMenu(state, model)
        Button(onClick = model::requestBulkRecall, enabled = state.canChangeSelection && count > 0) {
            Text(if (batch.attemptSize == 0) "Delete $count" else "Retry $count")
        }
    }
}

/** One touch-friendly menu keeps the selection bar within narrow phone widths. */
@Composable
internal fun SelectionActionsMenu(state: FerryUiState, model: FerryViewModel) {
    val batch = state.bulkRecall ?: return
    var open by remember(state.messageActionContext, batch.selectedIds) { mutableStateOf(false) }
    var tags by remember(state.messageActionContext, batch.selectedIds) { mutableStateOf(false) }
    var unstar by remember(state.messageActionContext, batch.selectedIds) { mutableStateOf<SelectionFavoriteRequest?>(null) }
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val ready = state.selectionActionsReady && batch.selectedIds.isNotEmpty()
    fun favorites(retry: Boolean) {
        val request = model.selectionFavoriteRequest(retry) ?: return
        open = false
        if (request.favorite) model.setSelectedFavorites(request) else unstar = request
    }
    unstar?.let { request ->
        AlertDialog(
            onDismissRequest = { unstar = null },
            title = { Text("Remove ${request.ids.size} selected messages from favorites?") },
            text = { Text("This changes favorites for all devices. The messages stay in the timeline.") },
            confirmButton = { TextButton({ unstar = null; model.setSelectedFavorites(request) }) { Text("Remove favorites") } },
            dismissButton = { TextButton({ unstar = null }) { Text("Cancel") } },
        )
    }
    Box {
        TextButton({ open = true }, enabled = ready,
            modifier = Modifier.semantics { contentDescription = "Selected message actions" }) { Text("Actions") }
        if (open) {
            if (tags) SelectedTagsMenu(state, model, back = { tags = false }, close = { tags = false; open = false })
            else DropdownMenu(true, { open = false }) {
                DropdownMenuItem({ Text("Copy") }, {
                    open = false
                    model.selectedTextToCopy()?.let {
                        runCatching { clipboard.setText(AnnotatedString(it)) }.onSuccess {
                            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU)
                                Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                        }.onFailure {
                            Toast.makeText(context, "Could not copy selected text. Try fewer messages.", Toast.LENGTH_LONG).show()
                        }
                    }
                }, enabled = ready && state.selectedTexts != null, leadingIcon = { ActionMenuIcon(copyIconPaths) })
                DropdownMenuItem({ Text("Forward") }, { open = false; model.beginForwardSelection() },
                    enabled = ready && model.canForwardSelection(), leadingIcon = { ActionMenuIcon(forwardIconPaths) })
                if (state.display.favorites && state.favorites.pollCursor != null) {
                    val all = state.selectedMessages.isNotEmpty() && state.selectedMessages.all { state.favorites.starred(it.id) }
                    DropdownMenuItem({ Text(if (all) "Remove from favorites" else "Add to favorites") }, { favorites(false) },
                        enabled = ready, leadingIcon = { ActionMenuIcon(starIconPaths) })
                    if (batch.favoriteAttempt?.remaining?.isNotEmpty() == true)
                        DropdownMenuItem({ Text("Retry favorites") }, { favorites(true) },
                            enabled = ready, leadingIcon = { ActionMenuIcon(starIconPaths) })
                }
                TagsMenuItem(state, ready) { tags = true }
            }
        }
    }
}

@Composable
internal fun SelectionActionFeedback(state: FerryUiState) {
    val batch = state.bulkRecall ?: return
    val attempt = batch.favoriteAttempt
    if (attempt != null) {
        Text("${attempt.completed} of ${attempt.request.ids.size} favorites updated.")
        if (attempt.skipped.isNotEmpty()) Text("${attempt.skipped.size} no longer in these results; not changed.")
        if (batch.busy) Text(if (batch.phase == BulkRecallPhase.STOPPING) "Stopping after the current request." else "Updating favorites…")
        if (attempt.failures.isNotEmpty()) ErrorText("${attempt.failures.size} favorite updates were not confirmed and may already be applied. Retry favorites keeps the same action for remaining messages.")
        else if (!batch.busy && attempt.remaining.isNotEmpty()) Text("${attempt.remaining.size} favorites not attempted. Choose Retry favorites.")
    }
    batch.tagAttempt?.let { tags ->
        Text("${tags.completed} of ${tags.ids.size} tag updates confirmed.")
        if (tags.skipped.isNotEmpty()) Text("${tags.skipped.size} no longer in these results; not changed.")
        if (batch.busy) Text(if (batch.phase == BulkRecallPhase.STOPPING) "Stopping after the current request." else if (tags.adding) "Applying ${tags.name}…" else "Removing ${tags.name}…")
        else if (tags.remaining.isNotEmpty()) Text("Choose Tags, then Retry ${if (tags.adding) "Apply" else "Remove"} to process only remaining messages.")
    }
    batch.notice?.let { Text(it) }
    state.tags.errors[SELECTED_TAGS_KEY]?.let { ErrorText(it) }
}

/** Explicit directions keep a mixed tag state or a late stream update from reversing a retry. */
@Composable
private fun SelectedTagsMenu(state: FerryUiState, model: FerryViewModel, back: () -> Unit, close: () -> Unit) {
    var chosenId by remember(state.messageActionContext, state.bulkRecall?.selectedIds) { mutableStateOf<String?>(null) }
    val members = state.selectedMessages
    val available = state.tags.catalog?.availableIn(state.timelineId).orEmpty()
    val chosen = available.find { it.id == chosenId }
    val ready = state.selectionActionsReady && members.isNotEmpty()
    DropdownMenu(true, close) {
        if (chosen == null) {
            DropdownMenuItem({ Text("Tags", style = MaterialTheme.typography.titleSmall) }, back,
                leadingIcon = { Text("‹", Modifier.clearAndSetSemantics { }) },
                modifier = Modifier.semantics { contentDescription = "Back to actions" })
            HorizontalDivider()
            state.bulkRecall?.tagAttempt?.takeIf { it.remaining.isNotEmpty() }?.let { attempt ->
                DropdownMenuItem({ Text("Retry ${if (attempt.adding) "Apply" else "Remove"}: ${attempt.name}") },
                    model::retrySelectedTags, enabled = ready, leadingIcon = { ActionMenuIcon(tagIconPaths) })
            }
            if (available.isEmpty()) DropdownMenuItem({ Text("No tags for this timeline") }, {}, enabled = false)
            for (tag in available) {
                val count = members.count { tag.id in state.tags.ids(it) }
                val all = count > 0 && count == members.size
                DropdownMenuItem({ Text(tag.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }, { chosenId = tag.id },
                    enabled = ready, leadingIcon = { TagDot(tag.color) },
                    trailingIcon = { Text(if (all) "✓" else if (count > 0) "–" else "", Modifier.clearAndSetSemantics { }) },
                    modifier = Modifier.semantics { stateDescription = if (all) "Applied to all" else if (count > 0) "Applied to some" else "Not applied" })
            }
        } else {
            DropdownMenuItem({ Text(chosen.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }, { chosenId = null },
                leadingIcon = { Text("‹", Modifier.clearAndSetSemantics { }) },
                modifier = Modifier.semantics { contentDescription = "Back to tags" })
            HorizontalDivider()
            DropdownMenuItem({ Text("Apply to all selected") }, { model.setSelectedTag(chosen.id, adding = true) },
                enabled = ready && members.any { chosen.id !in state.tags.ids(it) },
                leadingIcon = { ActionMenuIcon(listOf("M12 5v14", "M5 12h14")) })
            DropdownMenuItem({ Text("Remove from all selected") }, { model.setSelectedTag(chosen.id, adding = false) },
                enabled = ready && members.any { chosen.id in state.tags.ids(it) },
                leadingIcon = { ActionMenuIcon(listOf("M5 12h14")) })
        }
        state.tags.errors[SELECTED_TAGS_KEY]?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

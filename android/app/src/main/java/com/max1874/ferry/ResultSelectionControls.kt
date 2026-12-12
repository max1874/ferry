package com.max1874.ferry

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun SelectMessagesMenuItem(state: FerryUiState, model: FerryViewModel, close: () -> Unit,
    members: List<FerryMessage> = emptyList()) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val context = state.messageActionContext
    DropdownMenuItem({ Text("Select messages") }, {
        close()
        keyboard?.hide()
        focus.clearFocus()
        model.selectMessages(members, context)
    }, enabled = state.canStartMessageSelection,
        leadingIcon = { ActionMenuIcon(selectMessagesIconPaths) })
}

/** Favorites and Search use the same selection bar and context menu as the timeline. */
@Composable
internal fun ResultSelectionHeader(title: String, state: FerryUiState, model: FerryViewModel, close: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        if (state.bulkRecall != null) SelectionToolbar(state, model)
        else {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            var more by remember(state.messageActionContext) { mutableStateOf(false) }
            Box {
                IconButton({ more = true }, Modifier.semantics { contentDescription = "More options" }) { Text("⋮", fontSize = 24.sp) }
                DropdownMenu(more, { more = false }) {
                    SelectMessagesMenuItem(state, model, { more = false })
                }
            }
            TextButton(close) { Text("Back to timeline") }
        }
    }
}

@Composable
internal fun SelectionDeleteDialog(state: FerryUiState, model: FerryViewModel) {
    val batch = state.bulkRecall?.takeIf { it.phase == BulkRecallPhase.CONFIRMING && it.context == state.messageActionContext } ?: return
    AlertDialog(
        onDismissRequest = model::cancelBulkRecall,
        title = { Text("Delete ${resultMessageCount(batch.selectedIds.size)}?") },
        text = { Text("Remove the selection from the server and all devices’ timelines. " +
            "Copies, downloads already saved or in progress, and backups will remain.") },
        confirmButton = { TextButton(model::confirmBulkRecall) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(model::cancelBulkRecall) { Text("Cancel") } },
    )
}

@Composable
internal fun SelectionFeedback(state: FerryUiState, minimumHeight: Dp = 0.dp) {
    val batch = state.bulkRecall ?: return
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))) {
        Column(Modifier.fillMaxWidth().heightIn(min = minimumHeight).padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (state.phase == ConnectionPhase.OFFLINE) state.statusMessage?.let { ErrorText(it) }
            if (batch.attemptSize == 0) {
                if (batch.favoriteAttempt == null && batch.tagAttempt == null) Text("Select messages, then choose an action.")
                SelectionActionFeedback(state)
            } else {
                val progress = "${batch.attemptSize - batch.selectedIds.size - batch.skippedIds.size} of ${batch.attemptSize} deleted."
                Text(if (batch.busy) "Deleting… $progress" else progress)
                if (batch.skippedIds.isNotEmpty()) Text("${batch.skippedIds.size} no longer in these results; not changed.")
                if (batch.failures.isNotEmpty()) ErrorText("${resultMessageCount(batch.failures.size)} could not be deleted.")
                val unattempted = batch.selectedIds.size - batch.failures.size
                if (batch.phase == BulkRecallPhase.STOPPING) Text("Stopping after the current request.")
                else if (!batch.busy && unattempted > 0) Text("${resultMessageCount(unattempted)} not attempted.")
            }
        }
    }
}

private fun resultMessageCount(count: Int) = if (count == 1) "1 message" else "$count messages"

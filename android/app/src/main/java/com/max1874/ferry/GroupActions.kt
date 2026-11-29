package com.max1874.ferry

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Opens the system save dialog for one group ZIP. Provided by the activity that owns the pickers. */
internal val LocalGroupSave = staticCompositionLocalOf<(GroupSave) -> Unit> { {} }

/** Items of a group's own menu, distinct from a member file's menu. [members] are exactly the files
 * the originating view lists for this group, never hidden siblings with the same batch ID. */
@Composable
internal fun GroupMenuItems(members: List<FerryMessage.File>, surface: PreviewSurface, state: FerryUiState, model: FerryViewModel,
                            tags: (() -> Unit)? = null, close: () -> Unit) {
    val saveGroup = LocalGroupSave.current
    val idle = state.group?.busy != true && state.bulkRecall == null
    // The Web's group Reply: quotes the whole send through its first file. A tile's own menu still replies to that file.
    if (surface == PreviewSurface.Timeline && model.canReplyGroup(members)) DropdownMenuItem({ Text("Reply") }, {
        close(); model.beginGroupReply(members)
    }, leadingIcon = { StrokeIcon(replyIconPaths, LocalContentColor.current, size = 18.dp) })
    DropdownMenuItem({ Text("Save group") }, {
        close()
        model.groupSaveRequest(members, surface)?.let(saveGroup)
    }, enabled = idle && state.downloadingMessageId == null)
    val stars = state.favorites
    if (stars.pollCursor != null) {
        val all = members.all { stars.starred(it.id) }
        DropdownMenuItem({ Text(if (all) "Unfavorite group" else "Favorite group") }, {
            close(); model.startGroupAction(if (all) GroupMode.Unfavorite else GroupMode.Favorite, members, surface)
        }, enabled = idle && members.none { it.id in stars.pending })
    }
    tags?.let { TagsMenuItem(state, enabled = idle, open = it) }
    DropdownMenuItem({ Text("Delete group", color = MaterialTheme.colorScheme.error) }, {
        close(); model.startGroupAction(GroupMode.Delete, members, surface)
    }, enabled = idle && members.none { it.id in state.recalling })
}

@Composable
internal fun GroupConfirmDialog(action: GroupAction, model: FerryViewModel) {
    val deleting = action.mode == GroupMode.Delete
    val files = if (action.targets.size == 1) "file" else "files"
    AlertDialog(onDismissRequest = model::dismissGroup,
        title = { Text(if (deleting) "Delete group files?" else "Remove group favorites?") },
        text = { Text(if (deleting) "This removes ${action.scope} in this group from all devices. Copies, downloads and backups outside Ferry will remain."
            else "This removes ${action.scope} from favorites for all devices. The $files will stay in the timeline.") },
        confirmButton = { TextButton(model::confirmGroupAction) {
            Text(if (deleting) "Delete files" else "Remove favorites", color = MaterialTheme.colorScheme.error)
        } },
        dismissButton = { TextButton(model::dismissGroup) { Text("Cancel") } })
}

/** Progress and the per-file result of the last group action, kept until dismissed. */
@Composable
internal fun GroupFeedback(action: GroupAction, model: FerryViewModel) {
    if (action.phase == GroupPhase.Confirming) return
    Surface(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp), shape = MaterialTheme.shapes.medium, tonalElevation = 3.dp) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
            val running = when (action.mode) {
                GroupMode.Delete -> "Recalling ${action.scope}… Keep this view open."
                GroupMode.Save -> action.message ?: "Saving group ZIP…"
                else -> "Updating favorites for ${action.scope}… Keep this view open."
            }
            Text(if (action.busy) running else action.message.orEmpty(), style = MaterialTheme.typography.bodyMedium)
            if (action.failures.isNotEmpty()) Column(Modifier.heightIn(max = 120.dp).verticalScroll(rememberScrollState())) {
                for (target in action.targets) action.failures[target.id]?.let { reason ->
                    ErrorText("${target.name}: $reason (message ${target.sequence})")
                }
            }
            if (!action.busy) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                if (action.failures.isNotEmpty()) TextButton(model::retryGroupFailures) {
                    Text(if (action.mode == GroupMode.Delete) "Retry failed deletions" else "Retry failed favorites")
                }
                action.saved?.let { saved -> TextButton({ model.openDownload(saved) }) { Text("Open") } }
                TextButton(model::dismissGroup) { Text("Dismiss") }
            }
        }
    }
}

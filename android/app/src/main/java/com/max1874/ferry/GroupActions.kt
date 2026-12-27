package com.max1874.ferry

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round

enum class GroupMode { Favorite, Unfavorite, Delete }
data class GroupSave(val ids: List<String>, val batch: String, val limit: Long)
data class GroupAction(val mode: GroupMode, val members: List<FerryMessage.File>,
    val versions: Map<String, FavoriteChange?>, val confirming: Boolean = false, val busy: Boolean = false,
    val failures: Map<String, String> = emptyMap(), val message: String? = null, val context: MessageActionContext? = null)
private data class GroupMenuSnapshot(val point: Offset, val members: List<FerryMessage.File>, val context: MessageActionContext)
internal val LocalGroupSave = staticCompositionLocalOf<(GroupSave) -> Unit> { {} }

@Composable
internal fun TimelineEntryRow(row: TimelineEntry, state: FerryUiState, model: FerryViewModel, save: (String, FerryFile) -> Unit) {
    when (row) {
        is TimelineEntry.Item -> MessageRow(row.message, state, model, save)
        is TimelineEntry.Batch -> BatchBubble(row, state, model, save)
    }
}

@Composable
internal fun BatchBubble(row: TimelineEntry.Batch, state: FerryUiState, model: FerryViewModel, save: (String, FerryFile) -> Unit) {
    var expanded by remember(row.key) { mutableStateOf(true) }
    val reveal = state.reveal
    LaunchedEffect(reveal?.request) { if (row.members.any { it.id == reveal?.id }) expanded = true }
    val tagSurface = LocalPreviewSurface.current
    val actionContext = state.messageActionContext
    var tagMenu by remember(row.key, actionContext, state.bulkRecall != null) { mutableStateOf(false) }
    var menu by remember(row.key, actionContext, state.bulkRecall != null) { mutableStateOf<GroupMenuSnapshot?>(null) }
    val groupSave = LocalGroupSave.current
    val first = row.members.first()
    val quotedGroup = reveal?.group == true && row.members.any { it.id == reveal.id }
    val mine = first.isCurrentDevice
    val sender = if (first.isCurrentDevice && state.display.aliasConfigured) state.display.alias.ifBlank { first.senderName }
        else first.profile?.displayName?.let { "$it · ${first.senderName}" } ?: first.senderName
    Box(Modifier.fillMaxWidth(), contentAlignment = if (first.isCurrentDevice) Alignment.CenterEnd else Alignment.CenterStart) {
    Surface(Modifier.fillMaxWidth(.94f).then(if (quotedGroup) Modifier.background(LocalFerryColors.current.selected) else Modifier),
        shape = bubbleShape(mine), color = bubbleColor(mine), contentColor = MaterialTheme.colorScheme.onSurface) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box {
                Row(Modifier.fillMaxWidth().then(if (state.bulkRecall == null) Modifier.messageContext("Group actions") { menu = GroupMenuSnapshot(it, row.members.toList(), actionContext) } else Modifier)
                    .clickable { expanded = !expanded }.padding(horizontal = 6.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ExpiryBadge(earliestExpiry(row.members))
                            OriginIcon(first)
                            if (state.display.tags) TagPills(state.tags.union(row.members, state.timelineId))
                            Text(formatTime(first.createdAt, LocalDisplayTimeZone.current), Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(if (row.members.size == 1) "1 file" else "${row.members.size} files", style = MaterialTheme.typography.titleSmall)
                    }
                    Text(if (expanded) "Collapse" else "Expand", style = MaterialTheme.typography.labelMedium)
                }
                menu?.takeIf { opened -> opened.context == actionContext && state.bulkRecall == null &&
                    opened.members.all { state.admitsMessageAction(it, opened.context) } }?.let { opened ->
                    val members = opened.members
                    Box(Modifier.absoluteOffset { opened.point.round() }) {
                    if (tagMenu) TagMenu(members, row.key, tagSurface, state, model, back = { tagMenu = false }, close = { tagMenu = false; menu = null })
                    else DropdownMenu(true, { menu = null }) {
                        val images = copyableImages(members)
                        if (images.isNotEmpty()) DropdownMenuItem({ Text("Copy ${imageScope(images.size)}") },
                            { menu = null; model.copyImages(images, groupDownloadKey(row.batch), opened.context) }, leadingIcon = { ActionMenuIcon(copyIconPaths) })
                        DropdownMenuItem({ Text("Save group") }, { menu = null; model.groupSaveRequest(members, opened.context)?.let(groupSave) }, enabled = state.downloadingMessageId == null, leadingIcon = { ActionMenuIcon(saveIconPaths) })
                        if (model.canReplyGroup(members)) DropdownMenuItem({ Text("Reply") }, { menu = null; model.beginGroupReply(members, opened.context) }, leadingIcon = { ActionMenuIcon(replyIconPaths) })
                        if (state.display.favorites && state.favorites.pollCursor != null) {
                            val all = members.all { state.favorites.starred(it.id) }
                            DropdownMenuItem({ Text(if (all) "Unfavorite group" else "Favorite group") },
                                { menu = null; model.startGroupAction(if (all) GroupMode.Unfavorite else GroupMode.Favorite, members, opened.context) },
                                enabled = members.none { it.id in state.favorites.pending }, leadingIcon = { ActionMenuIcon(starIconPaths) })
                        }
                        TagsMenuItem(state, members.none { it.id in state.recalling }) { tagMenu = true }
                        SelectMessagesMenuItem(state, model, { menu = null }, members)
                        DropdownMenuItem({ Text("Delete group", color = MaterialTheme.colorScheme.error) },
                            { menu = null; model.startGroupAction(GroupMode.Delete, members, opened.context) },
                            leadingIcon = { ActionMenuIcon(recallIconPaths, MaterialTheme.colorScheme.error) })
                    }
                } }
            }
            if (state.display.tags) state.tags.errors[row.key]?.let { ErrorText(it) }
            RowDownloadFeedback(groupDownloadKey(row.batch), state, model, state.bulkRecall == null)
            ImageCopyFeedback(groupDownloadKey(row.batch), state)
            if (expanded) BoxWithConstraints(Modifier.fillMaxWidth()) {
                val columns = if (maxWidth < 220.dp) 1 else 2
                val lines = batchLines(row.members, columns, prepend = true) { it.file.canPreviewInline && state.display.automaticImages &&
                    !(state.images.containsKey(it.id) && state.images[it.id] == null) }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (line in lines) key(line.files.last().id) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (file in line.files) key(file.id) { Box(Modifier.weight(1f)) { MessageRow(file, rememberRowState(state, listOf(file)), model, save, grouped = true, tile = line.tile) } }
                            if (line.tile) repeat(columns - line.files.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
        }
    }
}

}

@Composable
internal fun GroupConfirmDialog(action: GroupAction, model: FerryViewModel) {
    val deleting = action.mode == GroupMode.Delete
    AlertDialog(onDismissRequest = model::dismissGroup,
        title = { Text(if (deleting) "Delete group files?" else "Remove group favorites?") },
        text = { Text(if (deleting) "This removes ${action.members.size} shown files from all devices. Copies, downloads and backups outside Ferry remain."
            else "This removes ${action.members.size} shown files from favorites for all devices. The files stay in the timeline.") },
        confirmButton = { TextButton(model::confirmGroupAction) { Text(if (deleting) "Delete files" else "Remove favorites", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(model::dismissGroup) { Text("Cancel") } })
}

@Composable
internal fun GroupFeedback(action: GroupAction, model: FerryViewModel) {
    Surface(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp), shape = MaterialTheme.shapes.medium, tonalElevation = 3.dp) {
        Column(Modifier.padding(14.dp)) {
            Text(if (action.busy) "Updating ${action.members.size} files… Keep this view open." else action.message.orEmpty())
            action.members.forEach { row -> action.failures[row.id]?.let { ErrorText("${row.file.name}: $it") } }
            if (!action.busy) Row {
                if (action.failures.isNotEmpty()) TextButton(model::confirmGroupAction) { Text("Retry failed files") }
                TextButton(model::dismissGroup) { Text("Dismiss") }
            }
        }
    }
}

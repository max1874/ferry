package com.max1874.ferry

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun BatchBubble(row: TimelineEntry.Batch, state: FerryUiState, model: FerryViewModel,
                         save: (String, FerryFile) -> Unit, focus: String?, reveal: String?, revealed: () -> Unit,
                         highlighted: Boolean = false,
                         expanded: Boolean, toggle: () -> Unit, thumbnailViewport: LayoutBoundsHolder? = null, history: HistoryActions? = null) {
    val mine = row.members.first().isCurrentDevice
    val surface = history?.surface ?: PreviewSurface.Timeline
    // The group's own menu: header or background, never a member tile (each keeps its file menu).
    var groupMenu by remember(row.key) { mutableStateOf<Offset?>(null) }
    var groupTags by remember(row.key) { mutableStateOf<Offset?>(null) }
    val canGroup = state.bulkRecall == null && state.activePreviewSurface == surface
    val groupGesture = if (canGroup) Modifier.messageContext("Group actions") { groupMenu = it } else Modifier
    Box(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
        MessageBubble(mine, padding = PaddingValues(0.dp), widthFraction = .94f, fill = true) {
          Box {
            Box(Modifier.matchParentSize().then(groupGesture))
            Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // A quote of this whole send was opened (the single-message "Original message" mark, for the group).
                if (highlighted) Text("Original group", Modifier.padding(horizontal = 6.dp), color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge)
                Row(Modifier.fillMaxWidth().then(groupGesture).clickable(onClickLabel = if (expanded) "Collapse files" else "Expand files", onClick = toggle)
                    .padding(horizontal = 6.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    val first = row.members.first()
                    if (mine) TagPills(state.tags.union(row.members, state.timelineId))
                    if (mine) ExpiryBadge(earliestExpiry(row.members))
                    OriginIcon(first)
                    TimeLabel(first)
                    if (!mine) ExpiryBadge(earliestExpiry(row.members))
                    if (!mine) TagPills(state.tags.union(row.members, state.timelineId))
                    Text(if (row.members.size == 1) "1 file" else "${row.members.size} files", Modifier.weight(1f).padding(horizontal = 6.dp), style = MaterialTheme.typography.titleSmall)
                    Text(if (expanded) "Collapse" else "Expand", style = MaterialTheme.typography.labelMedium)
                }
                groupMenu?.let { point -> Box(Modifier.absoluteOffset { point.round() }) {
                    DropdownMenu(true, { groupMenu = null }) {
                        GroupMenuItems(row.members, surface, state, model, tags = { groupMenu = null; groupTags = point }) { groupMenu = null }
                    }
                } }
                groupTags?.let { point -> Box(Modifier.absoluteOffset { point.round() }) {
                    TagMenu(row.members, row.key, surface, state, model, back = { groupTags = null; groupMenu = point }) { groupTags = null }
                } }
                state.tags.errors[row.key]?.let { ErrorText(it) }
                val zip = GROUP_DOWNLOAD + row.batch
                val zipTransfer = state.downloads.active[zip]
                if (zipTransfer != null) DownloadRowProgress(zipTransfer, cancel = null)
                else if (zip in state.downloads.saved) SavedMark { model.openSaved(zip) }
                if (expanded) BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val columns = if (maxWidth < 220.dp) 1 else 2
                    val prepend = history == null
                    val lines = batchLines(row.members, columns, prepend) { it.file.canPreviewInline && state.display.automaticImages &&
                        !(state.images.containsKey(it.id) && state.images[it.id] == null) }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (line in lines) key(if (prepend) line.files.last().id else line.files.first().id) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                val pad = if (line.tile) columns - line.files.size else 0
                                if (prepend) repeat(pad) { Spacer(Modifier.weight(1f)) }
                                for (file in line.files) key(file.id) { Box(Modifier.weight(1f)) {
                                    MessageRow(file, rememberRowState(state, listOf(file)), model, save, focus == file.id, grouped = true, tile = line.tile,
                                        thumbnailViewport = thumbnailViewport, history = history, onReveal = revealed.takeIf { reveal == file.id })
                                } }
                                if (!prepend) repeat(pad) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
          }
        }
    }
}

@Composable
internal fun MessageRow(message: FerryMessage, state: FerryUiState, model: FerryViewModel, save: (String, FerryFile) -> Unit,
                        focused: Boolean, grouped: Boolean = false, tile: Boolean = false, onReveal: (() -> Unit)? = null,
                        thumbnailViewport: LayoutBoundsHolder? = null, history: HistoryActions? = null) {
    val id = message.id
    val mine = message.isCurrentDevice
    val batch = state.bulkRecall
    val interactive = batch == null
    val selected = id in batch?.selectedIds.orEmpty()
    val recalling = id in state.recalling
    var menu by remember(id, interactive) { mutableStateOf<Offset?>(null) }
    var tagMenu by remember(id, interactive) { mutableStateOf<Offset?>(null) }
    var confirm by remember(id) { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val requester = remember { BringIntoViewRequester() }
    if (focused && onReveal != null) LaunchedEffect(id) {
        // The lazy list jumps to the album first; then reveal this specific member, only once.
        withFrameNanos { }
        requester.bringIntoView()
        onReveal()
    }
    if (confirm && interactive) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("Delete this message?") },
        text = { Text("Remove it from the server and all devices. Copies, saved or in-progress downloads, and backups will remain.") },
        confirmButton = { TextButton({ confirm = false; model.recall(message) }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } })
    val surface = history?.surface ?: PreviewSurface.Timeline
    val interaction = if (history != null) Modifier else if (batch == null) Modifier.messageContext { menu = it } else
        Modifier.toggleable(selected, enabled = batch.phase == BulkRecallPhase.SELECTING, role = Role.Checkbox) { model.toggleRecallSelection(id) }
    Box(Modifier.fillMaxWidth().bringIntoViewRequester(requester).then(interaction)) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine && !grouped) Alignment.End else Alignment.Start) {
            if (focused) Text("Original message", color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelLarge)
            // The line keeps the checkbox's height in both modes, so bubbles do not move when selection starts;
            // the checkbox itself takes room only while Select messages is on.
            if (!grouped) Row(Modifier.heightIn(min = SelectionSlotSize), verticalAlignment = Alignment.CenterVertically) {
                if (mine) TagPills(state.tags.of(message, state.timelineId))
                if (mine) ExpiryBadge(message.expiresAt)
                if (message.agent) Text("Agent", Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                OriginIcon(message)
                (message as? FerryMessage.Text)?.editLabel?.let { editor ->
                    Text("Edited", Modifier.padding(start = 4.dp).semantics { contentDescription = editor }, style = MaterialTheme.typography.labelSmall)
                }
                TimeLabel(message)
                if (!mine) ExpiryBadge(message.expiresAt)
                if (!mine) TagPills(state.tags.of(message, state.timelineId))
                if (batch != null) SelectionSlot(batch, selected)
            }
            when (message) {
                is FerryMessage.Text -> {
                    val viewport = thumbnailViewport.takeIf { !recalling && !confirm && state.activePreviewSurface == surface }
                    MessageBubble(mine) {
                        Column {
                            message.replyTo?.let { ReplyQuote(it, model, enabled = interactive) }
                            MessageText(message, state.contentDisplay, viewport, Modifier, interactive, surface, model)
                        }
                    }
                }
                is FerryMessage.File -> Box {
                    // A lone file gets its own bubble, the file card blending into it. A group member's row (file bar,
                    // picture, seek bar) is a card of its own on the group's bubble, so files read apart from the group.
                    val body: @Composable () -> Unit = { Column {
                        val kind = remember(message.file) { message.file.playbackKind }
                        val attachment: @Composable ((@Composable () -> Unit)?) -> Unit = { play ->
                            Attachment(message, state, tile, interactive, thumbnailViewport, kind, load = { model.loadImage(message, surface) },
                                save = { save(id, message.file) }, open = { model.openSaved(id) }, cancel = { model.cancelDownload(id) },
                                play = play, inset = !grouped || tile)
                        }
                        if (kind != null) InlinePlayback(message, kind, model, surface, state.playbackRowActive(id, surface), thumbnailViewport, attachment)
                        else attachment(null)
                    } }
                    if (grouped && !tile) GroupFileCard(body)
                    else if (grouped) body()
                    else MessageBubble(mine, padding = PaddingValues(4.dp), content = body)
                    if (grouped && batch != null) {
                        // A per-ID overlay, outside measurement: neither tiles nor file rows move on selection.
                        Box(Modifier.matchParentSize().wrapContentSize(Alignment.BottomEnd)) {
                            Row(Modifier.background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.small), verticalAlignment = Alignment.CenterVertically) {
                                TimeLabel(message)
                                SelectionSlot(batch, selected)
                            }
                        }
                    }
                }
            }
            if (history == null && state.timelineProtected && message.agent) state.agent.progress.activity[id]?.let { ActivityDisclosure(it) }
            if (history == null && state.timelineProtected) ReplyKeyboard(message, state, model)
            if (history != null) HistoryControls(message, history, state, model)
            if (recalling) Text("Deleting…", style = MaterialTheme.typography.labelSmall)
            if (id in state.favorites.pending) Text("Updating favorite…", style = MaterialTheme.typography.labelSmall)
            state.favorites.errors[id]?.let { ErrorText(it) }
            state.tags.errors[id]?.let { ErrorText(it) }
            batch?.failures?.get(id)?.let { ErrorText(it) }
        }
        var unstar by remember(id) { mutableStateOf<FavoriteChange?>(null) }
        unstar?.let { asked -> if (interactive) RemoveFavoriteDialog({ unstar = null }) { unstar = null; model.removeFavorite(id, surface, asked) } }
        menu?.let { point -> Box(Modifier.absoluteOffset { point.round() }) {
            DropdownMenu(true, { menu = null }) {
                if (history == null && model.canReply(message)) DropdownMenuItem({ Text("Reply") }, { menu = null; model.beginReply(message) },
                    leadingIcon = { StrokeIcon(replyIconPaths, LocalContentColor.current, size = 18.dp) })
                if (message is FerryMessage.Text) {
                    DropdownMenuItem({ Text("Edit") }, { menu = null; model.beginEdit(id) }, enabled = !recalling)
                    DropdownMenuItem({ Text("Copy") }, { menu = null; clipboard.setText(AnnotatedString(message.text)) })
                } else if (message is FerryMessage.File) {
                    DropdownMenuItem({ Text("Save file") }, { menu = null; save(id, message.file) }, enabled = state.downloadingMessageId == null)
                }
                val stars = state.favorites
                if (stars.pollCursor != null) DropdownMenuItem({ Text(if (stars.starred(id)) "Remove from favorites" else "Add to favorites") },
                    { menu = null; if (stars.starred(id)) unstar = stars.versions[id] else model.setFavorite(id, true) }, enabled = !recalling && stars.canSet(id))
                TagsMenuItem(state, enabled = !recalling) { menu = null; tagMenu = point }
                DropdownMenuItem({ Text("Delete", color = MaterialTheme.colorScheme.error) }, { menu = null; confirm = true }, enabled = !recalling)
            }
        } }
        tagMenu?.let { point -> Box(Modifier.absoluteOffset { point.round() }) {
            TagMenu(listOf(message), id, surface, state, model, back = { tagMenu = null; menu = point }) { tagMenu = null }
        } }
    }
}

@Composable
private fun TimeLabel(message: FerryMessage) = Text(formatTime(message.createdAt), Modifier.padding(start = 4.dp),
    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun SelectionSlot(batch: BulkRecall, selected: Boolean) {
    Box(Modifier.size(SelectionSlotSize), contentAlignment = Alignment.Center) {
        Checkbox(selected, onCheckedChange = null, enabled = batch.phase == BulkRecallPhase.SELECTING)
    }
}

private val SelectionSlotSize = 32.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OriginIcon(message: FerryMessage) {
    val label = "${message.senderName} · ${message.senderKind.wire}"
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val tip = rememberTooltipState()
    val size = 16.dp
    // Hover shows the origin; touch holds belong to the message, not the tooltip.
    Box {
        DeviceIcon(message.senderKind, MaterialTheme.colorScheme.onSurfaceVariant,
            Modifier.hoverable(source).semantics { contentDescription = label }, size = size)
        // Each Material TooltipBox registers accessibility listeners (and, on Android 13+, queries the
        // enabled services over binder) when it enters composition. Touch never hovers, so compose it only
        // while hovered or still on screen, over an anchor with the icon's bounds. The icon itself stays put.
        if (hovered || tip.isVisible) {
            LaunchedEffect(hovered) { if (hovered) tip.show() else tip.dismiss() }
            TooltipBox(positionProvider = TooltipDefaults.rememberTooltipPositionProvider(), tooltip = { PlainTooltip { Text(label) } },
                state = tip, enableUserInput = false, focusable = false) { Spacer(Modifier.size(size)) }
        }
    }
}

// Reads the few state fields a file row needs, so that the body below (image, painter, card) skips
// when anything else in the state changes.
@Composable
private fun Attachment(message: FerryMessage.File, state: FerryUiState, tile: Boolean, interactive: Boolean, viewport: LayoutBoundsHolder?, kind: PlaybackKind?,
                       load: suspend () -> Unit, save: () -> Unit, open: () -> Unit, cancel: () -> Unit,
                       play: (@Composable () -> Unit)? = null, inset: Boolean = true) =
    AttachmentBody(message, tile, interactive, viewport, kind, automatic = state.display.automaticImages, resolved = message.id in state.images,
        bitmap = state.images[message.id], saveEnabled = state.downloadingMessageId == null, transfer = state.downloads.active[message.id],
        saved = message.id in state.downloads.saved, textSize = state.display.size, load, save, open, cancel, play, inset)

@Composable
private fun AttachmentBody(message: FerryMessage.File, tile: Boolean, interactive: Boolean, viewport: LayoutBoundsHolder?, kind: PlaybackKind?,
                           automatic: Boolean, resolved: Boolean, bitmap: Bitmap?, saveEnabled: Boolean, transfer: DownloadTransfer?, saved: Boolean,
                           textSize: MessageSize, load: suspend () -> Unit, save: () -> Unit, open: () -> Unit, cancel: () -> Unit,
                           play: (@Composable () -> Unit)? = null, inset: Boolean = true) {
    val file = message.file
    var viewing by remember(message.id) { mutableStateOf(false) }
    val gallery = LocalGallery.current
    var tapped by remember(message.id, automatic) { mutableStateOf(false) }
    val preview = file.canPreviewInline && (automatic || tapped)
    val imageSize = if (tile) Modifier.fillMaxWidth().aspectRatio(1f) else Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 320.dp)
    when {
        preview && bitmap != null -> {
            // One wrapper per bitmap: a new ImageBitmap would give Image a new painter and redraw it.
            val image = remember(bitmap) { bitmap.asImageBitmap() }
            Image(image, file.name, imageSize.clip(MaterialTheme.shapes.medium)
                .then(if (interactive) Modifier.clickable(onClickLabel = "View image") { gallery?.invoke(message.id) ?: run { viewing = true } } else Modifier),
                contentScale = if (tile) ContentScale.Crop else ContentScale.Fit)
            if (viewing && interactive) Dialog(onDismissRequest = { viewing = false }) {
                Column(horizontalAlignment = Alignment.End) {
                    Image(image, file.name, Modifier.fillMaxWidth().clickable { viewing = false }, contentScale = ContentScale.Fit)
                    TextButton({ viewing = false; save() }, enabled = saveEnabled) { Text("Save file") }
                }
            }
        }
        preview && !resolved -> {
            VisibleCard(viewport) { visible ->
                val lifecycle = LocalLifecycleOwner.current.lifecycle
                if (visible) LaunchedEffect(message.id, lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { load() } }
                Surface(modifier = if (tile) imageSize else Modifier.size(176.dp, 118.dp), shape = MaterialTheme.shapes.medium, tonalElevation = 1.dp) {
                    Box(contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = "Loading preview of ${file.name}" }) }
                }
            }
        }
        else -> {
            val tapToLoad = file.canPreviewInline && !preview
            val action = if (!interactive) Modifier else if (tapToLoad) Modifier.clickable(onClickLabel = "Load image preview") { tapped = true }
                else if (saved) Modifier.clickable(onClickLabel = "Open saved file", onClick = open)
                else Modifier.clickable(enabled = saveEnabled, onClickLabel = "Save file", onClick = save)
            // Transparent: the card takes the colour of what holds it (a lone file's bubble, a group member's card).
            Surface(Modifier.fillMaxWidth().then(action), shape = RoundedCornerShape(12.dp),
                color = Color.Transparent, contentColor = LocalContentColor.current) {
                // A media file's compact Play control sits at the end, centred; the name takes the rest of the width.
                // [inset] false: the group card already pads it.
                Row(Modifier.padding(if (inset) 12.dp else 0.dp), verticalAlignment = Alignment.CenterVertically) {
                    StrokeIcon(when (kind) { PlaybackKind.Audio -> musicIconPaths; PlaybackKind.Video -> videoIconPaths; null -> fileIconPaths },
                        MaterialTheme.colorScheme.onSurfaceVariant, size = 24.dp)
                    Column(Modifier.weight(1f).padding(start = 8.dp)) {
                        Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = textSize.sp.sp, lineHeight = (textSize.sp + 4).sp)
                        Text(byteCount(file.size), style = MaterialTheme.typography.bodySmall)
                        if (kind != null && !saved) Text("Save original", style = MaterialTheme.typography.labelSmall)
                        if (tapToLoad) Text("Tap to load image", style = MaterialTheme.typography.labelSmall)
                        if (preview && resolved) Text("Preview unavailable", style = MaterialTheme.typography.labelSmall)
                    }
                    if (play != null) { Spacer(Modifier.width(8.dp)); play() }
                }
            }
        }
    }
    if (transfer != null) DownloadRowProgress(transfer, cancel)
    else if (saved) SavedMark(open)
}

/** The Save in flight on its own row: determinate from the bytes read, indeterminate until the size is known. */
@Composable
internal fun DownloadRowProgress(transfer: DownloadTransfer, cancel: (() -> Unit)?) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
        val percent = transfer.percent
        if (percent == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (percent != null) "Saving… $percent%" else "Saving… ${byteCount(transfer.written)}",
                Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
            if (cancel != null) TextButton(cancel) { Text("Cancel") }
        }
    }
}

/** Saved during this session: stays on the row, and opens the saved file. */
@Composable
internal fun SavedMark(open: () -> Unit) {
    Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        StrokeIcon(listOf("M5 12.5l4.5 4.5L19 7.5"), MaterialTheme.colorScheme.primary, size = 16.dp)
        Text("Saved", Modifier.padding(start = 4.dp).weight(1f, fill = false), color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelMedium)
        TextButton(open) { Text("Open") }
    }
}

/** A file row inside a group: the plain surface, a tonal step from both bubble colours (lighter in the light
 * theme, darker in the dark one). The group keeps the tinted background, as on the Web (`.file-batch` on `--soft`,
 * where file rows are split by dividers); here each row is a card on it. Text on it is onSurface, the same contrast
 * as on the screen itself. */
@Composable
private fun GroupFileCard(content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(8.dp)) { content() }
    }
}

/**
 * The one message bubble, as on the Web (`.message-body`): a rounded background with a smaller corner on the
 * sender's side, consistent padding and a bounded width, at the start for other senders and the end for this
 * device (the caller's column aligns it). Metadata stays outside. [fill] takes the whole bounded width (files,
 * groups); otherwise the bubble wraps its content.
 */
@Composable
internal fun MessageBubble(mine: Boolean, modifier: Modifier = Modifier, padding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
                           widthFraction: Float = .9f, fill: Boolean = false, content: @Composable () -> Unit) {
    val bounded = Modifier.layout { measurable, constraints ->
        val max = if (constraints.hasBoundedWidth) (constraints.maxWidth * widthFraction).toInt() else constraints.maxWidth
        val placeable = measurable.measure(constraints.copy(minWidth = if (fill) max else 0, maxWidth = max))
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
    Surface(modifier.then(bounded), shape = bubbleShape(mine), color = bubbleColor(mine),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))) {
        Box(Modifier.padding(padding)) { content() }
    }
}

internal fun bubbleShape(mine: Boolean) = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp,
    bottomEnd = if (mine) 6.dp else 20.dp, bottomStart = if (mine) 20.dp else 6.dp)

@Composable
internal fun bubbleColor(mine: Boolean): Color =
    if (mine) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant

internal val replyIconPaths = listOf("M10 5L4 11l6 6", "M4 11h10a6 6 0 0 1 6 6v2")

/** A reply's quote above its text, inside the bubble. Tap opens the original and highlights it, even from Search,
 * Favorites or a filter; an original that was recalled or expired reads "Original message unavailable". */
@Composable
internal fun ReplyQuote(ref: ReplyRef, model: FerryViewModel, enabled: Boolean) {
    val scope = rememberCoroutineScope()
    var opening by remember(ref) { mutableStateOf(false) }
    var issue by remember(ref) { mutableStateOf<String?>(null) }
    val accent = MaterialTheme.colorScheme.primary
    val what = if (ref.group) "group" else "message"
    val open = Modifier.clickable(enabled = enabled && !opening, onClickLabel = "Go to original $what") {
        opening = true; issue = null
        scope.launch {
            try { model.openQuoted(ref) }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { issue = error.message ?: "Could not open the original message." }
            finally { opening = false }
        }
    }
    Row(Modifier.padding(bottom = 6.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surface.copy(alpha = .55f))
        .then(if (ref.live) open.semantics(mergeDescendants = true) {
            contentDescription = "Go to original $what from ${ref.sender}: ${ref.excerpt.take(80)}"
        } else Modifier).height(IntrinsicSize.Min)) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(accent))
        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            if (!ref.live) Text("Original message unavailable", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            else {
                Text(ref.sender, style = MaterialTheme.typography.labelMedium, color = accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(ref.excerpt, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            issue?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
        }
    }
}

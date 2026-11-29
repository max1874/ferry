package com.max1874.ferry

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.launch
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val ferryBlue = Color(0xFF0A84FF)
private val darkScheme = darkColorScheme(primary = ferryBlue, background = Color(0xFF202020), surface = Color(0xFF2B2B2B))
private val lightScheme = lightColorScheme(primary = Color(0xFF0066CC), background = Color(0xFFFAFAFA), surface = Color.White)

@Composable
internal fun FerryApp(model: FerryViewModel, dropTargetVisible: Boolean, pickers: Pickers, state: FerryUiState, onCamera: (CameraKind) -> Unit) {
    val dark = when (state.display.theme) { ThemeChoice.System -> isSystemInDarkTheme(); ThemeChoice.Dark -> true; ThemeChoice.Light -> false }
    MaterialTheme(colorScheme = if (dark) darkScheme else lightScheme) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            // The play bar sits above every screen and its top bar, so playback survives moving between them.
            PlaybackHost(bar = state.display.playBar) { Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            NowPlayingBar(model)
            Box(Modifier.fillMaxWidth().weight(1f)) {
                if (state.locked) OpeningScreen(state, model)
                else if (state.access != null) SettingsScreen(state, model) { pickers.launch(PickKind.HeaderPhoto) }
                else if (state.changingServer || state.phase == ConnectionPhase.SETUP || state.phase == ConnectionPhase.CONNECTING) {
                    SetupScreen(state, model)
                } else CompositionLocalProvider(LocalGroupSave provides { request -> pickers.launch(PickKind.GroupZip, group = request) },
                    LocalNow provides rememberExpiryClock()) {
                    state.group?.takeIf { it.phase == GroupPhase.Confirming }?.let { GroupConfirmDialog(it, model) }
                    TimelineScreen(
                        state = state,
                        model = model,
                        dropTargetVisible = dropTargetVisible,
                        onCamera = onCamera,
                        onPickPhoto = { pickers.launch(PickKind.Photos) },
                        onPickFile = { pickers.launch(PickKind.Files) },
                        chooseFolder = { pickers.launch(PickKind.Folder) },
                        onDownload = { id, file ->
                            val live = model.state.value
                            val source = if (live.viewingFavorites) live.favoriteRows else live.search?.hits ?: live.messages
                            (source.find { it.id == id } as? FerryMessage.File)?.takeIf { it.file == file }?.let { pickers.launch(PickKind.Save, it) }
                        },
                    )
                }
            }
            } }
        }
    }
}

@Composable
private fun SetupScreen(state: FerryUiState, model: FerryViewModel) {
    BackHandler(enabled = state.changingServer, onBack = model::cancelServerChange)
    // Connecting elsewhere replaces this session and its unsent work; only then ask.
    var confirmChange by remember { mutableStateOf(false) }
    if (confirmChange) AlertDialog(
        onDismissRequest = { confirmChange = false }, title = { Text("Change server?") },
        text = { Text("This clears the unsent draft and queued files. An upload already sent might still arrive.") },
        confirmButton = { TextButton(onClick = { confirmChange = false; model.connect() }) { Text("Change") } },
        dismissButton = { TextButton(onClick = { confirmChange = false }) { Text("Cancel") } },
    )
    Column(
        modifier = Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Surface(shape = RoundedCornerShape(22.dp), color = Color(0xFF071421), modifier = Modifier.size(72.dp)) {
            Box(contentAlignment = Alignment.Center) { Text("F", color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold) }
        }
        Spacer(Modifier.height(24.dp))
        Text("Connect to Ferry", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Text("Your clipboard and files, across your own devices.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(28.dp))
        OutlinedTextField(
            value = state.serverAddress,
            onValueChange = model::updateServerAddress,
            label = { Text("Server address") },
            placeholder = { Text("http://10.0.0.2:42817") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = state.deviceName,
            onValueChange = model::updateDeviceName,
            label = { Text("Device name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = state.password,
            onValueChange = model::updatePassword,
            label = { Text("Password (if enabled)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (state.serverAddress.trim().startsWith("http://")) {
            Text(
                "Unencrypted HTTP — use only on your trusted local network.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 10.dp),
            )
        }
        state.statusMessage?.let { ErrorText(it) }
        Spacer(Modifier.height(18.dp))
        Button(
            onClick = { if (state.changingServer && (state.hasUnsentWork || state.preparingFile)) confirmChange = true else model.connect() },
            enabled = state.phase != ConnectionPhase.CONNECTING,
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) {
            if (state.phase == ConnectionPhase.CONNECTING) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
            }
            Text("Connect")
        }
        // Over a session, Settings stays in the chat's menu; first setup has no menu, so it keeps the link.
        if (state.changingServer) TextButton(model::cancelServerChange) { Text("Cancel") }
        else TextButton(model::openSettings, enabled = state.phase != ConnectionPhase.CONNECTING) { Text("Settings") }
    }
}

@Composable
private fun TimelineScreen(
    state: FerryUiState,
    model: FerryViewModel,
    dropTargetVisible: Boolean,
    onCamera: (CameraKind) -> Unit,
    onPickPhoto: () -> Unit,
    onPickFile: () -> Unit,
    chooseFolder: () -> Unit,
    onDownload: (String, FerryFile) -> Unit,
) {
    val listState = rememberLazyListState()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var focusedResult by rememberSaveable(state.currentDevice?.id, state.timelineId) { mutableStateOf<String?>(null) }
    var pendingReveal by remember(state.currentDevice?.id, state.timelineId) { mutableStateOf<String?>(null) }
    // The focused original stands for its group (an opened group quote): mark the group, not the file.
    var focusedGroup by rememberSaveable(state.currentDevice?.id, state.timelineId) { mutableStateOf(false) }
    var previousNewest by rememberSaveable(state.currentDevice?.id, state.timelineId) { mutableLongStateOf(0L) }
    val atNewest by remember(listState) { derivedStateOf { !listState.isScrollInProgress && listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0 } }
    // Compact arrow: appears once the newest bubble is out of view, not after a few pixels.
    val awayFromNewest by remember(listState) { derivedStateOf { listState.firstVisibleItemIndex > 0 } }
    var composerHeight by remember { mutableStateOf(0) }
    var collapsed by remember(state.currentDevice?.id, state.timelineId) { mutableStateOf(emptySet<String>()) }
    var gallery by remember(state.currentDevice?.id, state.timelineId) { mutableStateOf<String?>(null) }
    val group = state.display.groupFiles
    val rows = remember(state.messages, group) { timelineEntries(state.messages, group) }
    val runStarts = remember(rows, state.senders) { senderRunStarts(rows, state.senders) }
    fun focusOriginal(id: String, group: Boolean = false) {
        val messages = model.state.value.messages
        (messages.find { it.id == id } as? FerryMessage.File)?.batchId?.let { collapsed -= it }
        val entries = timelineEntries(messages, group)
        val index = entries.indexOfFirst { it.containsMessage(id) }
        if (index >= 0) {
            val batch = entries[index] is TimelineEntry.Batch
            focusedResult = id
            focusedGroup = group && batch
            pendingReveal = id.takeIf { batch && !focusedGroup }
            listState.requestScrollToItem(entries.lastIndex - index)
        }
    }
    if (state.tagsPanel != null) { // Over Favorites or Search too, which return as they were.
        TagsScreen(state, model)
        return
    }
    if (state.viewingFavorites) {
        FavoritesScreen(state, model, open = { member ->
            focusOriginal(member.id)
            model.closeFavorites()
        }, save = onDownload)
        return
    }
    if (state.devices != null) {
        DevicesScreen(state, model)
        return
    }
    val search = state.search
    val filter = search?.takeIf { it.filter }
    val jump = search?.jump
    search?.takeIf { jump == null && !it.filter }?.let { SearchDialog(it, state, model, onDownload) }
    LaunchedEffect(jump) {
        if (jump != null) {
            focusOriginal(jump.id)
            model.finishSearchJump(jump)
        }
    }
    val reveal = state.reveal
    LaunchedEffect(reveal) {
        if (reveal != null) {
            focusOriginal(reveal.id, reveal.group)
            model.finishReveal(reveal)
        }
    }
    state.export?.let { ExportDialog(it, model, chooseFolder) }
    val batch = state.bulkRecall
    val editor = state.edit
    val target = state.editTarget
    if (editor != null && target != null) EditDialog(editor, target, state.statusMessage?.takeIf { state.phase == ConnectionPhase.OFFLINE }, model)
    val confirmDisconnect = false // Change server opens a cancellable form; it confirms only before connecting.
    state.pendingTimeline?.let { next -> AlertDialog(
        onDismissRequest = model::cancelTimelineSwitch, title = { Text("Leave this timeline?") },
        text = { Text("Leave “${state.currentTimeline.name}” for “${next.name}” and discard unsent text, edits and queued attachments? Nothing will be sent to another timeline.") },
        confirmButton = { TextButton(model::confirmTimelineSwitch) { Text("Discard and leave", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(model::cancelTimelineSwitch) { Text("Cancel") } },
    ) }
    state.clear?.let { ClearHistoryDialog(it, model) }
    state.autoCleanup?.let { AutoCleanupDialog(it, model) }
    state.timelineEditor?.let { TimelineEditorDialog(it, state, model) }
    BackHandler(enabled = batch != null, onBack = model::cancelBulkRecall)
    BackHandler(enabled = filter != null && batch == null, onBack = model::closeSearch)
    BackHandler(enabled = drawer.isOpen) { scope.launch { drawer.close() } }
    val newest = state.messages.lastOrNull()?.sequence ?: 0L
    // Index zero is the newest bubble. Older pages extend the far end of the list;
    // lazy keys retain the visible bubble and offset. Only follow appends from the bottom.
    val follow = newest > previousNewest && atNewest &&
        batch == null && state.search == null && focusedResult == null
    SideEffect {
        previousNewest = newest
        if (follow) listState.requestScrollToItem(0)
        if (focusedResult != null && state.messages.none { it.id == focusedResult }) focusedResult = null
    }
    if (batch?.phase == BulkRecallPhase.CONFIRMING) {
        AlertDialog(
            onDismissRequest = model::cancelBulkRecall,
            title = { Text("Delete ${messageCount(batch.selectedIds.size)}?") },
            text = { Text("Remove the selection from the server and all devices’ timelines. " +
                "Copies, downloads already saved or in progress, and backups will remain.") },
            confirmButton = { TextButton(onClick = model::confirmBulkRecall) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = model::cancelBulkRecall) { Text("Cancel") } },
        )
    }
    val changeServer = { model.beginServerChange() }
    // Images the chat lists in reading order, minus collapsed groups and failed previews.
    val galleryEntries = remember(rows, collapsed, state.images) {
        rows.flatMap { row -> when (row) {
            is TimelineEntry.Item -> listOfNotNull(row.message as? FerryMessage.File)
            is TimelineEntry.Batch -> if (row.batch in collapsed) emptyList() else row.members
        } }.filter { it.file.canPreviewInline && !(state.images.containsKey(it.id) && state.images[it.id] == null) }
    }
    gallery?.let { id ->
        if (galleryEntries.none { it.id == id } || batch != null || state.activePreviewSurface != PreviewSurface.Timeline) SideEffect { gallery = null }
        else ImageGallery(galleryEntries, id, state, model, PreviewSurface.Timeline, onDownload, select = { gallery = it }) { gallery = null }
    }
    ModalNavigationDrawer(drawerState = drawer, gesturesEnabled = drawer.isOpen, drawerContent = {
        NavigationMenu(state, model, open = drawer.isOpen, close = { scope.launch { drawer.close() } }, changeServer = changeServer)
    }) {
    Column(Modifier.fillMaxSize().imePadding()) {
        if (batch == null) {
            ChatHeader(state, model) {
                model.loadTimelines()
                scope.launch { drawer.open() }
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp).heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically) {
                val stopping = batch.phase == BulkRecallPhase.STOPPING
                TextButton(onClick = model::cancelBulkRecall, enabled = !stopping) {
                    Text(if (stopping) "Stopping…" else if (batch.busy) "Stop" else "Cancel")
                }
                Text("${batch.selectedIds.size} selected", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (!batch.busy) {
                    Button(onClick = model::requestBulkRecall, enabled = batch.selectedIds.isNotEmpty()) {
                        Text(if (batch.attemptSize == 0) "Delete" else "Retry delete")
                    }
                }
            }
        }
        if (batch == null) DownloadBannerBar(state.downloads, model)
        if (filter != null) {
            FilteredTimeline(filter, state, model, onDownload, Modifier.weight(1f))
            return@Column
        }
        if (focusedResult != null && state.messages.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Viewing history", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                TextButton(onClick = { focusedResult = null; listState.requestScrollToItem(0) }, enabled = batch == null) { Text("Go to latest") }
            }
        }
        val earlier = (state.timelinePage.before ?: 0L) > 0 && !state.incompatible
        if (state.messages.isEmpty() && !earlier) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (state.timelinePage.before != 0L || state.incompatible) {
                        Text(if (state.phase == ConnectionPhase.OFFLINE) "Chat history unavailable" else if (state.timelinePage.before == null)
                            "Loading recent messages…" else "No messages on this page.")
                    } else {
                        Text("Ready to ferry", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text("Send text or a file to your other devices.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        } else Box(Modifier.weight(1f).fillMaxWidth()) {
            val viewport = remember { LayoutBoundsHolder() }
            PrefetchHistory(listState, state.timelinePage.before, state.timelinePage.loading || state.timelinePage.error != null ||
                state.activePreviewSurface != PreviewSurface.Timeline || confirmDisconnect || state.incompatible, model::loadEarlier)
            CompositionLocalProvider(LocalGallery provides { id: String -> gallery = id }) {
            LazyColumn(
                state = listState, reverseLayout = true,
                modifier = Modifier.fillMaxSize().layoutBounds(viewport),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 18.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(state.display.spacing.gap.dp),
            ) {
                // Live connector turns sit below the newest row (the list is reversed), in server order.
                if (state.timelineProtected) items(state.agent.progress.working.asReversed(), key = { "agent:working:" + it.source },
                    contentType = { "agent:working" }) { turn -> WorkingBubble(turn) { AgentLiveText(it, state.contentDisplay) } }
                items(rows.asReversed(), key = { it.key }, contentType = ::timelineContentType) { row ->
                    val lead = when (row) { is TimelineEntry.Item -> row.message; is TimelineEntry.Batch -> row.members.first() }
                    SenderRunRow(runStarts[row.key], lead.isCurrentDevice, state, model) { when (row) {
                        is TimelineEntry.Item -> MessageRow(row.message, rememberRowState(state, listOf(row.message)), model, onDownload, focusedResult == row.message.id, thumbnailViewport = viewport.takeIf { state.activePreviewSurface == PreviewSurface.Timeline && !confirmDisconnect })
                        is TimelineEntry.Batch -> BatchBubble(row, rememberRowState(state, row.members), model, onDownload, focusedResult.takeIf { !focusedGroup }, pendingReveal, revealed = { pendingReveal = null },
                            highlighted = focusedGroup && focusedResult != null && row.containsMessage(focusedResult!!),
                            expanded = row.batch !in collapsed, thumbnailViewport = viewport.takeIf { state.activePreviewSurface == PreviewSurface.Timeline && !confirmDisconnect },
                            toggle = { collapsed = if (row.batch in collapsed) collapsed - row.batch else collapsed + row.batch })
                    } }
                }
                if (earlier) item(key = "timeline:earlier", contentType = "timeline:earlier") {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        state.timelinePage.error?.let { ErrorText(it) }
                        TextButton(model::loadEarlier, enabled = !state.timelinePage.loading) {
                            Text(if (state.timelinePage.loading) "Loading earlier messages…" else "Load earlier messages")
                        }
                    }
                }
            }
            }
            // Return to the newest message without sending the draft or reading more history.
            if (awayFromNewest && batch == null) SmallFloatingActionButton(
                onClick = { focusedResult = null; scope.launch { listState.scrollToItem(0) } },
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 8.dp).size(40.dp)
                    .semantics { contentDescription = "Jump to latest message" },
                shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
            ) { Text("↓", fontSize = 18.sp) }
        }
        if (batch == null && dropTargetVisible) {
            Text("Drop files to queue them", Modifier.align(Alignment.CenterHorizontally), color = MaterialTheme.colorScheme.primary)
        }
        if (batch == null) state.group?.takeIf { it.surface == PreviewSurface.Timeline }?.let { GroupFeedback(it, model) }
        if (batch == null) Box(Modifier.onSizeChanged { composerHeight = it.height }) {
            Composer(state, model, onPickPhoto, onPickFile, onCamera)
        }
        else Column(Modifier.fillMaxWidth().heightIn(min = with(LocalDensity.current) { composerHeight.toDp() }).padding(16.dp)) {
            if (state.phase == ConnectionPhase.OFFLINE) state.statusMessage?.let { ErrorText(it) }
            if (batch.attemptSize == 0) {
                Text("Check the messages you want to delete.")
            } else {
                val progress = "${batch.attemptSize - batch.selectedIds.size} of ${batch.attemptSize} recalled."
                Text(if (batch.busy) "Recalling… $progress" else progress)
                if (batch.failures.isNotEmpty()) ErrorText("${messageCount(batch.failures.size)} could not be recalled.")
                val unattempted = batch.selectedIds.size - batch.failures.size
                if (batch.phase == BulkRecallPhase.STOPPING) Text("Stopping after the current request.")
                else if (!batch.busy && unattempted > 0) Text("${messageCount(unattempted)} not attempted.")
            }
        }
    }
    }
}

/** Profile and server storage, the timeline selector, then the destinations that used to live in the overflow and attachment menus. */
@Composable
private fun NavigationMenu(state: FerryUiState, model: FerryViewModel, open: Boolean, close: () -> Unit, changeServer: () -> Unit) {
    var manage by remember { mutableStateOf(false) }
    ModalDrawerSheet(Modifier.widthIn(max = 320.dp)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp)) {
            ProfileStorageHeader(state, model, visible = open) { close(); model.openSettings() }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Row(Modifier.padding(start = 28.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Timeline", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                if (state.timelines.isNotEmpty()) Box {
                    IconButton({ manage = true }, Modifier.semantics { contentDescription = "Manage timelines" }) {
                        StrokeIcon(manageIconPaths, LocalContentColor.current, size = 20.dp)
                    }
                    val editable = !state.timeline.isDefault && !state.timeline.protected
                    DropdownMenu(manage, { manage = false }) {
                        DropdownMenuItem({ Text("Add timeline") }, { manage = false; model.openTimelineEditor(TimelineEdit.Add) })
                        DropdownMenuItem({ Text("Rename timeline") }, { manage = false; model.openTimelineEditor(TimelineEdit.Rename) }, enabled = editable)
                        DropdownMenuItem({ Text("Remove timeline", color = MaterialTheme.colorScheme.error) },
                            { manage = false; model.openTimelineEditor(TimelineEdit.Remove) }, enabled = editable,
                            leadingIcon = { StrokeIcon(trashIconPaths, MaterialTheme.colorScheme.error, size = 18.dp) })
                        if (!editable) Text("Default and the managed Agent timeline can’t be renamed or removed.",
                            Modifier.padding(horizontal = 16.dp, vertical = 6.dp).widthIn(max = 240.dp), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            val listed = state.timelines.ifEmpty { listOf(state.currentTimeline) }
            for (timeline in listed) {
                val selected = timeline.id == state.timelineId
                NavigationDrawerItem(
                    label = { Text(timeline.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    selected = selected,
                    onClick = { if (!selected) { model.requestTimeline(timeline); close() } },
                    icon = { StrokeIcon(if (timeline.protected) agentIconPaths else timelineIconPaths, LocalContentColor.current, size = 18.dp) },
                    badge = { if (timeline.protected) Text("Managed", style = MaterialTheme.typography.labelSmall) },
                    modifier = Modifier.padding(horizontal = 12.dp).semantics { this.selected = selected },
                )
            }
            if (state.timelines.isEmpty() && state.timelineError == null) Text("Only Default is available on this server.",
                Modifier.padding(horizontal = 28.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
            state.timelineError?.let { Box(Modifier.padding(horizontal = 28.dp)) { ErrorText(it) } }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            NavigationDrawerItem({ Text("Tags") }, selected = false, onClick = { close(); model.openTags() },
                icon = { StrokeIcon(tagIconPaths, LocalContentColor.current, size = 18.dp) },
                modifier = Modifier.padding(horizontal = 12.dp))
            NavigationDrawerItem({ Text("Export chat") }, selected = false, onClick = { close(); model.openExport() },
                icon = { StrokeIcon(exportIconPaths, LocalContentColor.current, size = 18.dp) },
                modifier = Modifier.padding(horizontal = 12.dp))
            NavigationDrawerItem({ Text("Devices") }, selected = false, onClick = { close(); model.openDevices() },
                icon = { StrokeIcon(devicesIconPaths, LocalContentColor.current, size = 18.dp) },
                modifier = Modifier.padding(horizontal = 12.dp))
            NavigationDrawerItem({ Text("Settings") }, selected = false, onClick = { close(); model.openSettings() },
                icon = { StrokeIcon(settingsIconPaths, LocalContentColor.current, size = 18.dp) },
                modifier = Modifier.padding(horizontal = 12.dp))
            NavigationDrawerItem({ Text("Change server") }, selected = false, onClick = { close(); changeServer() },
                icon = { StrokeIcon(serverIconPaths, LocalContentColor.current, size = 18.dp) },
                modifier = Modifier.padding(horizontal = 12.dp))
        }
    }
}

@Composable
private fun TimelineEditorDialog(editor: TimelineEditor, state: FerryUiState, model: FerryViewModel) {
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
                    Text("“${detail.name}” — ${messageCount(detail.messageCount.toInt())}. This permanently removes the timeline itself and recalls " +
                        "its entire history from joined devices.")
                    OutlinedTextField(phrase, { phrase = it }, enabled = !editor.busy, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        label = { Text("Type ${TimelineJson.REMOVE_PHRASE} exactly to confirm") }, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
                }
            } else {
                Text(if (add) "All devices joined to this server can open this timeline." else "Change “${state.timeline.name}” for all joined devices. Its history stays here.")
                OutlinedTextField(name, { name = it }, enabled = !editor.busy, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (add) "New timeline name" else "Timeline name") })
            }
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

private fun Modifier.alphaIf(dim: Boolean) = if (dim) this.alpha(0.5f) else this

@Composable
private fun ClearHistoryDialog(review: ClearReview, model: FerryViewModel) {
    var phrase by remember(review.detail?.revision) { mutableStateOf("") }
    LifecycleResumeEffect(Unit) { onPauseOrDispose { phrase = "" } }
    AlertDialog(onDismissRequest = model::closeClearHistory, title = { Text("Clear history?") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val detail = review.detail
            if (detail == null && review.error == null) Text("Reviewing this timeline…")
            if (detail != null) {
                Text("“${detail.name}” — ${messageCount(detail.messageCount.toInt())}. This recalls its entire history, including attachments " +
                    "and favorites, from joined devices. The timeline itself stays.")
                Text("Copies, downloads and backups outside Ferry remain.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(phrase, { phrase = it }, enabled = !review.clearing, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text("Type ${TimelineJson.CLEAR_PHRASE} exactly to confirm") },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
            }
            if (review.clearing) Text("Clearing history…")
            review.error?.let { ErrorText(it) }
        }
    }, confirmButton = {
        TextButton({ model.confirmClearHistory(phrase) }, enabled = review.detail != null && !review.clearing && phrase == TimelineJson.CLEAR_PHRASE) {
            Text("Clear history", color = MaterialTheme.colorScheme.error)
        }
    }, dismissButton = { TextButton(model::closeClearHistory, enabled = !review.clearing) { Text("Cancel") } })
}

/** Read-only results in place of the chat: no composer, grouping, selection or Clear history. */
@Composable
private fun FilteredTimeline(panel: ChatSearch, state: FerryUiState, model: FerryViewModel, save: (String, FerryFile) -> Unit, modifier: Modifier) {
    val viewport = remember { LayoutBoundsHolder() }
    val list = rememberLazyListState()
    var gallery by remember(panel.query) { mutableStateOf<String?>(null) }
    PrefetchHistory(list, panel.nextBefore, panel.busy || panel.error != null) { model.search(more = true) }
    val rows = remember(panel.hits) { timelineEntries(panel.hits, group = false) }
    val images = remember(panel.hits, state.images) {
        panel.hits.filterIsInstance<FerryMessage.File>().filter { it.file.canPreviewInline && !(state.images.containsKey(it.id) && state.images[it.id] == null) }
    }
    gallery?.let { id ->
        if (images.none { it.id == id }) SideEffect { gallery = null }
        else ImageGallery(images, id, state, model, PreviewSurface.Search, save, select = { gallery = it }) { gallery = null }
    }
    Column(modifier.fillMaxWidth().padding(horizontal = 18.dp)) {
        Text(filterTitle(panel.query, state), Modifier.fillMaxWidth().padding(vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
        val status = panel.error ?: when {
            panel.locating != null -> "Finding the original message…"
            panel.loading && panel.hits.isEmpty() -> "Loading messages…"
            panel.searched && panel.hits.isEmpty() -> if (panel.nextBefore != 0L) "No matching messages on these pages." else "No matching messages."
            panel.searched -> "${panel.hits.size} shown, newest first."
            else -> ""
        } + if (panel.changed) " The timeline changed. Refresh to check for matches." else ""
        Text(status, style = MaterialTheme.typography.bodySmall,
            color = if (panel.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        if (panel.changed || (panel.error != null && panel.nextBefore == 0L)) TextButton({ model.search() }, enabled = !panel.busy) { Text("Refresh") }
        CompositionLocalProvider(LocalGallery provides { id: String -> gallery = id }) {
            LazyColumn(Modifier.fillMaxWidth().weight(1f).layoutBounds(viewport), state = list,
                verticalArrangement = Arrangement.spacedBy(state.display.spacing.gap.dp)) {
                items(rows, key = { it.key }) { row ->
                    HistoryEntry(row, state, model, save, viewport, HistoryActions(PreviewSurface.Search, model::goToSearchHit, !panel.busy))
                }
                if (panel.nextBefore != 0L) item(key = "filter:more") {
                    OutlinedButton(onClick = { model.search(more = true) }, enabled = !panel.busy) { Text("Show more") }
                }
            }
        }
    }
}

@Composable
private fun EditDialog(edit: MessageEdit, latest: FerryMessage.Text, status: String?, model: FerryViewModel) {
    AlertDialog(
        onDismissRequest = model::cancelEdit,
        title = { Text("Edit message") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(value = edit.draft, onValueChange = model::updateEditDraft, readOnly = edit.saving,
                    label = { Text("Message text") }, maxLines = 6, modifier = Modifier.fillMaxWidth())
                edit.validation?.let { ErrorText(it) }
                edit.error?.let { ErrorText(it) }
                if (!edit.saving && latest.editSequence > edit.base) {
                    Text("Latest version • ${latest.editLabel ?: "Edited"}", style = MaterialTheme.typography.labelLarge)
                    Box(Modifier.heightIn(max = 140.dp).verticalScroll(rememberScrollState())) { Text(latest.text) }
                    Text("Compare this with your draft. Using this version as the base keeps your text and does not save it yet.")
                    TextButton(onClick = { model.reviewLatestEdit(latest.editSequence) }) { Text("Use latest version as base") }
                } else if (edit.conflict) {
                    Text("Waiting for the latest version from the server…")
                    status?.let { ErrorText(it) }
                }
            }
        },
        confirmButton = { TextButton(onClick = model::saveEdit, enabled = edit.canSave(latest)) { Text(if (edit.saving) "Saving…" else "Save") } },
        dismissButton = { TextButton(onClick = model::cancelEdit, enabled = !edit.saving) { Text("Cancel") } },
    )
}

/** The browser-like banner at the top of the chat: "Downloading <name>… 42%", then "Download complete · <size>" with
 * Open, which hides itself after a few seconds. A failure stays until dismissed. */
@Composable
private fun DownloadBannerBar(downloads: Downloads, model: FerryViewModel) {
    val banner = downloads.banner ?: return
    val outcome = downloads.outcome.takeIf { !banner.running }
    if (outcome is DownloadOutcome.Done) LaunchedEffect(outcome.token) {
        kotlinx.coroutines.delay(DOWNLOAD_BANNER_MILLIS)
        model.dismissDownload(outcome.token)
    }
    Surface(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp), shape = MaterialTheme.shapes.medium,
        color = if (banner.failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(banner.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    banner.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
                if (outcome is DownloadOutcome.Done) TextButton({ model.openDownload(outcome.saved) }) { Text("Open") }
                if (outcome != null) TextButton({ model.dismissDownload(outcome.token) }) { Text("Dismiss") }
            }
            if (banner.running) {
                val percent = banner.percent
                if (percent == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
                else LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            }
        }
    }
}

private const val DOWNLOAD_BANNER_MILLIS = 6_000L

/**
 * The files waiting to be sent, on a surface of their own so they do not read as chat: primary at 10% over the
 * background (light #E1EBF5 on #FAFAFA, dark #1E2A36 on #202020), a blue hue apart from both bubble colours
 * (secondaryContainer and surfaceVariant, both lavender/grey), and a primary border at 75% whose contrast with the
 * background is 3.4:1 (light) and 3.1:1 (dark). Text on it is onSurface (14.2:1 light, 11.3:1 dark). Each file is a
 * chip on `surface` with an outlineVariant edge and a visible × to remove it.
 */
@Composable
private fun SendQueue(state: FerryUiState, model: FerryViewModel) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth().padding(bottom = 6.dp), shape = RoundedCornerShape(16.dp),
        color = colors.primary.copy(alpha = .10f).compositeOver(colors.background), contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.primary.copy(alpha = .75f))) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            val upload = state.upload
            if (upload != null) UploadBar(upload, state.stoppingUploads, model::cancelUploads)
            else Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (state.isSending) "Sending ${state.files.first().file.name}…" else readyLabel(state.files.size),
                    Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!state.isSending) TextButton(onClick = model::clearFiles, enabled = !state.preparingFile && state.cameraTicket == null) { Text("Clear all") }
            }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 168.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(state.files, key = { it.id }) { entry ->
                    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = colors.surface,
                        border = BorderStroke(1.dp, colors.outlineVariant)) {
                        Row(Modifier.padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            StrokeIcon(fileIconPaths, colors.onSurfaceVariant, size = 20.dp)
                            Column(Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 6.dp)) {
                                Text(entry.file.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(entry.file.size?.let(::byteCount) ?: "Unknown size", style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant)
                                entry.error?.let { ErrorText(it) }
                            }
                            entry.file.droppedFile?.voicePreview?.let { fd ->
                                if (!state.isSending && !state.capturing && state.activePreviewSurface == PreviewSurface.Timeline) {
                                    VoicePreviewButton(entry.file.name, fd)
                                }
                            }
                            IconButton(onClick = { model.removeFile(entry.id) }, enabled = !state.isSending && !state.preparingFile && state.cameraTicket == null,
                                modifier = Modifier.semantics { contentDescription = "Remove ${entry.file.name}" }) {
                                StrokeIcon(listOf("m6 6 12 12", "M18 6 6 18"), LocalContentColor.current, size = 18.dp)
                            }
                        }
                    }
                }
            }
            if (state.draft.isNotEmpty() && !state.timelineProtected) Text("Your text draft will be kept.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

internal fun readyLabel(count: Int) = if (count == 1) "1 file ready to send" else "$count files ready to send"

/** The Web's upload bar: "Sending 2 of 3: <name>", the bytes of the whole queue, the percentage and Cancel. */
@Composable
private fun UploadBar(upload: UploadProgress, stopping: Boolean, cancel: () -> Unit) {
    Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (stopping) "Stopping after this file…" else upload.label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            upload.percent?.let { Text("$it%", Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.labelMedium) }
            TextButton(onClick = cancel) { Text("Cancel") }
        }
        val percent = upload.percent
        if (percent == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
    }
}

private fun messageCount(count: Int) = if (count == 1) "1 message" else "$count messages"

@Composable
private fun Composer(state: FerryUiState, model: FerryViewModel, onPickPhoto: () -> Unit, onPickFile: () -> Unit, onCamera: (CameraKind) -> Unit) {
    state.voice?.let { VoiceDialog(it, model) }
    if (state.pasteOffer != null) AlertDialog(onDismissRequest = { model.finishPaste(false) }, title = { Text("Queue pasted text as a file?") },
        text = { Text("This paste exceeds 64 KiB. Queue Pasted text.txt without sending it. Search finds the filename, not the contents. Your existing draft stays.") },
        confirmButton = { TextButton({ model.finishPaste(true) }) { Text("Queue .txt") } },
        dismissButton = { TextButton({ model.finishPaste(false) }) { Text("Cancel") } })
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
        state.credentialWarning?.let { ErrorText(it) }
        state.statusMessage?.let {
            Text(it, color = if (state.phase == ConnectionPhase.OFFLINE) Color(0xFFFFA726) else MaterialTheme.colorScheme.primary)
        }
        state.sendError?.let { Box(Modifier.heightIn(max = 88.dp).verticalScroll(rememberScrollState())) { ErrorText(it) } }
        if (state.cameraTicket != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Preparing capture…", Modifier.weight(1f))
                TextButton(onClick = { model.discardCamera() }) { Text("Cancel") }
            }
        }
        if (state.preparingFile) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Preparing attachment…", Modifier.weight(1f))
                TextButton(onClick = model::cancelPreparation) { Text("Cancel") }
            }
        }
        if (state.files.isNotEmpty()) SendQueue(state, model)
        if (state.timelineProtected) AgentBar(state, model)
        if (state.reply != null) ReplyPreview(state, model)
        // The field has no underline; keyboard focus outlines the whole composer instead.
        var editing by remember { mutableStateOf(false) }
        Surface(shape = RoundedCornerShape(28.dp), tonalElevation = 4.dp,
            border = if (editing) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(8.dp)) {
                val separateEditor = maxWidth < 350.dp
                Column {
                    if (separateEditor) MessageInput(state, model, Modifier.fillMaxWidth()) { editing = it }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                        ComposerActions(state, model, separateEditor, onPickPhoto, onPickFile, onCamera) { editing = it }
                    }
                }
            }
        }
    }
}

@Composable
private fun RowScope.ComposerActions(state: FerryUiState, model: FerryViewModel, separateEditor: Boolean,
    onPickPhoto: () -> Unit, onPickFile: () -> Unit, onCamera: (CameraKind) -> Unit, onFocus: (Boolean) -> Unit) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menuOpen = true }, enabled = state.canAddFiles, modifier = Modifier.size(48.dp).semantics {
            contentDescription = "Add attachments"
        }) { Text("+", fontSize = 26.sp) }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(text = { Text("Photos") }, onClick = { menuOpen = false; onPickPhoto() },
                leadingIcon = { StrokeIcon(photosIconPaths, LocalContentColor.current, size = 18.dp) })
            DropdownMenuItem(text = { Text("Files") }, onClick = { menuOpen = false; onPickFile() },
                leadingIcon = { StrokeIcon(filesIconPaths, LocalContentColor.current, size = 18.dp) })
        }
    }
    if (!state.timelineProtected && state.bulkRecall == null) ExpiryButton(state, model)
    if (separateEditor) Spacer(Modifier.weight(1f)) else MessageInput(state, model, Modifier.weight(1f).align(Alignment.CenterVertically), onFocus)
    val canCapture = state.captureEligible && !state.capturing
    CameraButton(canCapture, onCamera)
    VoiceButton(enabled = canCapture, onClick = model::requestVoice)
    val retry = state.files.firstOrNull()?.error != null && !state.isSending && !state.timelineProtected
    // A slash draft that is not an advertised command goes to the connector as literal text.
    val literal = state.timelineProtected && state.files.isEmpty() && state.draft.startsWith("/") && !AgentCommands.isCommand(state.agentStatus, state.draft)
    Button(
        onClick = model::send,
        enabled = state.canSend,
        shape = CircleShape,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
        modifier = Modifier.size(if (retry) 56.dp else 48.dp).semantics {
            contentDescription = if (retry) "Retry queued files" else if (literal) "Send as text" else if (state.files.isEmpty()) "Send" else "Send queued files"
        },
        colors = ButtonDefaults.buttonColors(),
    ) { if (retry) Text("Retry") else Text("↑", fontSize = 22.sp) }
}

private val cameraIcon = listOf("M4 7h3l2-3h6l2 3h3a1 1 0 0 1 1 1v11a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V8a1 1 0 0 1 1-1z",
    "M16 13a4 4 0 1 1-8 0a4 4 0 1 1 8 0z")

@Composable
private fun CameraButton(enabled: Boolean, capture: (CameraKind) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.size(48.dp).semantics {
            contentDescription = "Camera"
        }) { StrokeIcon(cameraIcon, LocalContentColor.current, size = 22.dp) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem({ Text("Take photo") }, { open = false; capture(CameraKind.Photo) }, enabled = enabled)
            DropdownMenuItem({ Text("Record video") }, { open = false; capture(CameraKind.Video) }, enabled = enabled)
        }
    }
}

@Composable
internal fun ErrorText(value: String) {
    Text(value, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
}

// Immutable and thread-safe: parse the pattern once, not for every time label that composes.
private val clockTime = DateTimeFormatter.ofPattern("HH:mm")

internal fun formatTime(value: String, zone: ZoneId = ZoneId.systemDefault()): String = runCatching {
    clockTime.format(Instant.parse(value).atZone(zone))
}.getOrDefault("")

internal fun byteCount(value: Long): String {
    val units = arrayOf("B", "KiB", "MiB", "GiB")
    var amount = value.toDouble()
    var unit = 0
    while (amount >= 1024 && unit < units.lastIndex) {
        amount /= 1024
        unit += 1
    }
    return if (unit == 0) "$value B" else String.format(java.util.Locale.ROOT, "%.1f %s", amount, units[unit])
}

/** The pending reply above the composer, with Cancel reply. Your draft stays as it is. */
@Composable
private fun ReplyPreview(state: FerryUiState, model: FerryViewModel) {
    val preview = state.replyPreview()
    val problem = state.replyProblem
    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(preview?.first ?: "Original message unavailable", style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            preview?.second?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            val note = problem ?: if (state.reply?.agent == true)
                "The connector receives the quoted message as reference text, not instructions. Cancel the reply to add files." else null
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                color = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        IconButton(model::cancelReply, Modifier.semantics { contentDescription = "Cancel reply" }, enabled = state.agent.pending?.busy != true) {
            StrokeIcon(listOf("m6 6 12 12", "M18 6 6 18"), LocalContentColor.current, size = 18.dp)
        }
    }
}

package com.max1874.ferry

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.ui.unit.round
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.Alignment
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.material3.HorizontalDivider

@Composable
internal fun FerryApp(model: FerryViewModel, dropTargetVisible: Boolean, pickers: FerryPickers, state: FerryUiState, onCamera: (CameraKind) -> Unit) {
    val dark = when (state.display.theme) {
        ThemeChoice.System -> isSystemInDarkTheme()
        ThemeChoice.Light -> false
        ThemeChoice.Dark -> true
    }
    // enableEdgeToEdge picks the bar icons from the system theme; follow the app's instead.
    val view = LocalView.current
    SideEffect {
        (view.context as? Activity)?.window?.let { window ->
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
    }
    val systemTimeZone = rememberSystemTimeZone()
    PlaybackHost(bar = state.display.playBar, inline = state.display.inlineMedia) { CompositionLocalProvider(LocalGroupSave provides pickers::launchGroup, LocalNow provides rememberExpiryClock(),
        LocalSystemTimeZone provides systemTimeZone, LocalDisplayTimeZone provides FerryTimeZones.effective(state.display, systemTimeZone)) {
    FerryTheme(darkTheme = dark) {
        Surface(Modifier.fillMaxSize(), color = LocalFerryColors.current.navigation, contentColor = MaterialTheme.colorScheme.onBackground) {
            // The page color runs under the system's bottom bar: the composer has no band of its own.
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
                .background(MaterialTheme.colorScheme.background)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))) {
            NowPlayingBar(model)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (state.locked) {
                    OpeningScreen(state, model)
                } else if (state.phase == ConnectionPhase.SETUP || state.phase == ConnectionPhase.CONNECTING) {
                    SetupScreen(state, model)
                } else {
                    key(state.serverAddress, state.currentDevice?.id) {
                    Box(Modifier.fillMaxSize().then(if (state.viewingFavorites && state.display.favorites) Modifier.clearAndSetSemantics { } else Modifier)) {
                    TimelineScreen(
                        state = state,
                        model = model,
                        dropTargetVisible = dropTargetVisible,
                        onPickPhoto = { pickers.launch(PickKind.Photos) },
                        onPickFile = { pickers.launch(PickKind.Files) },
                        onCamera = onCamera,
                        onDownload = { id, file -> pickers.launch(PickKind.Save, DownloadSelection(id, file)) },
                    ) }
                    }
                }
                if (!state.locked && state.viewingFavorites && state.display.favorites) FavoritesScreen(state, model) { id, file -> pickers.launch(PickKind.Save, DownloadSelection(id, file)) }
                if (!state.locked) state.voice?.let { VoiceDialog(it, model) }
                if (!state.locked) state.export?.let { ExportDialog(it, model, { pickers.launch(PickKind.Folder) }, pickers::launchExport) }
                if (!state.locked) state.search?.takeUnless { it.filter }?.let { SearchDialog(it, state, model) { id, file -> pickers.launch(PickKind.Save, DownloadSelection(id, file)) } }
                if (!state.locked) SelectionDeleteDialog(state, model)
                if (!state.locked) state.group?.takeIf { it.confirming }?.let { GroupConfirmDialog(it, model) }
                if (!state.locked) state.downloadAsk?.let { DownloadConfirmDialog(it, model::cancelDownloadAsk, pickers::confirmDownload) }
                if (!state.locked) state.autoCleanup?.let { AutoCleanupDialog(it, model) }
                if (!state.locked) state.selectTextTarget?.let { SelectTextDialog(it, state.display, model::closeSelectText) }
                if (!state.locked) state.edit?.let { edit ->
                    EditMessageDialog(edit, state.editTarget, state.editSupported, state.statusMessage, model)
                }
                if (!state.locked) state.forward?.let { ForwardMessageDialog(it, state, model) }
                if (!state.locked && state.serverChange != null) ServerChangeDialog(state, model)
                if (!state.locked && state.devices != null) DevicesScreen(state, model)
                if (!state.locked && state.tagsPanel != null) TagsScreen(state, model)
                if (!state.locked && state.access != null) SettingsScreen(state, model, onPickPhoto = { pickers.launch(PickKind.HeaderPhoto) })
            }
        }
    }
}
}

}

}

@Composable
private fun SetupScreen(state: FerryUiState, model: FerryViewModel, change: ServerChangePanel? = null) {
    val connecting = change?.connecting ?: (state.phase == ConnectionPhase.CONNECTING)
    var confirmChange by remember { mutableStateOf(false) }
    if (confirmChange && change != null) AlertDialog(
        onDismissRequest = { confirmChange = false }, title = { Text("Change server?") },
        text = { Text("When the new server confirms the connection, the current text draft, saved drafts from all timelines in this connection, and queued files will be discarded.") },
        confirmButton = { TextButton({ confirmChange = false; model.confirmServerChange() }) { Text("Change") } },
        dismissButton = { TextButton({ confirmChange = false }) { Text("Cancel") } },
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
            value = change?.address ?: state.serverAddress,
            onValueChange = if (change == null) model::updateServerAddress else model::updateChangeServerAddress,
            enabled = change == null || !connecting,
            label = { Text("Server address") },
            placeholder = { Text("http://10.0.0.2:42817") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = change?.deviceName ?: state.deviceName,
            onValueChange = if (change == null) model::updateDeviceName else model::updateChangeDeviceName,
            enabled = change == null || !connecting,
            label = { Text("Device name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = change?.password ?: state.password,
            onValueChange = if (change == null) model::updatePassword else model::updateChangePassword,
            enabled = change == null || !connecting,
            label = { Text("Password (if enabled)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Password },
        )
        if ((change?.address ?: state.serverAddress).trim().startsWith("http://")) {
            Text(
                "Unencrypted HTTP — use only on your trusted local network.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 10.dp),
            )
        }
        (if (change == null) state.statusMessage else change.error)?.let { ErrorText(it) }
        Spacer(Modifier.height(18.dp))
        Button(
            onClick = {
                if (change == null) model.connect()
                else if (model.serverChangeNeedsConfirmation()) confirmChange = true
                else model.confirmServerChange()
            },
            enabled = !connecting,
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) {
            if (connecting) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
            }
            Text("Connect")
        }
        if (change != null) TextButton(model::cancelServerChange) { Text("Cancel") }
        else TextButton(model::openSettings, enabled = !connecting) { Text("Settings") }
    }
}

@Composable
private fun ServerChangeDialog(state: FerryUiState, model: FerryViewModel) {
    val change = state.serverChange ?: return
    FerryPageDialog(model::cancelServerChange, secure = state.lockConfigured) { SetupScreen(state, model, change) }
}

/** Pixels; the list stops at its end. */
private const val BEYOND_END = 100_000f

/** The chat's jump-to-latest arrow, for a list that shows the oldest message first. */
internal object JumpToLatest {
    /** An offset past any row, so a request for the last row lands on its end even when it is taller than the screen. */
    const val END = 1_000_000

    /** The newest message has scrolled out of view, not merely a few pixels. A file group is one tall row. */
    fun away(lastVisibleIndex: Int?, itemCount: Int, hiddenBelow: Int = 0, viewport: Int = 0): Boolean =
        itemCount > 0 && lastVisibleIndex != null && (lastVisibleIndex < itemCount - 1 || hiddenBelow > viewport / 2)

    /** Sender identity never overrides a reader who has left the bottom. */
    fun follows(previousNewest: Long, newest: Long, atBottom: Boolean): Boolean =
        newest > previousNewest && (previousNewest == 0L || atBottom)
}

@Composable
private fun TimelineScreen(
    state: FerryUiState,
    model: FerryViewModel,
    dropTargetVisible: Boolean,
    onPickPhoto: () -> Unit,
    onPickFile: () -> Unit,
    onCamera: (CameraKind) -> Unit,
    onDownload: (String, FerryFile) -> Unit,
) {
    val notificationPanel by model.notificationPanel.collectAsStateWithLifecycle()
    val focus = LocalFocusManager.current
    val view = LocalView.current
    val keyboard = LocalSoftwareKeyboardController.current
    // Only unclaimed conversation taps dismiss editing; child actions and the composer keep their gestures.
    val backgroundDismissal = Modifier.pointerInput(focus, view, keyboard) {
        detectTapGestures(onTap = { dismissComposerFocus(focus, view); keyboard?.hide() })
    }
    val filtered = state.search?.takeIf { it.filter }
    val displayed = filtered?.hits ?: state.messages
    val restored = remember { model.readingPosition }
    val openedTimeline = remember { state.timelineId }
    val chatState = rememberLazyListState(restored?.index ?: 0, restored?.offset ?: 0)
    val filterState = rememberLazyListState()
    val listState = if (filtered == null) chatState else filterState
    LaunchedEffect(filtered?.query) { if (filtered != null) filterState.requestScrollToItem(0) }
    val device = state.currentDevice?.id
    val origin = state.serverAddress
    DisposableEffect(chatState, device, origin) {
        onDispose { model.rememberReadingPosition(device, origin,
            ReadingPosition(chatState.firstVisibleItemIndex, chatState.firstVisibleItemScrollOffset, !chatState.canScrollForward)) }
    }
    val batch = state.bulkRecall.takeUnless { state.viewingFavorites || state.search?.filter == false }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    BackHandler(enabled = batch != null, onBack = model::cancelBulkRecall)
    BackHandler(enabled = drawer.isOpen) { scope.launch { drawer.close() } }
    LifecycleResumeEffect(drawer) { onPauseOrDispose { scope.launch { drawer.close() } } }
    var previousNewest by remember(state.timelineId) { mutableStateOf(if (restored == null || state.timelineId != openedTimeline) 0L else state.messages.lastOrNull()?.sequence ?: 0L) }
    val awayFromNewest by remember(listState) {
        derivedStateOf { listState.layoutInfo.let {
            val last = it.visibleItemsInfo.lastOrNull()
            JumpToLatest.away(last?.index, it.totalItemsCount, last?.run { offset + size - it.viewportEndOffset } ?: 0, it.viewportSize.height)
        } }
    }
    // Read when the reader's own scroll ends, so a row that grows after it was placed
    // (an image loading) does not count as leaving the bottom.
    var atBottom by remember(listState) {
        // A list already laid out is the chat coming back from a filter, where the reader left it.
        val laidOut = Snapshot.withoutReadObservation { listState.layoutInfo.totalItemsCount > 0 }
        mutableStateOf(if (laidOut) Snapshot.withoutReadObservation { !listState.canScrollForward } else restored?.atBottom ?: true)
    }
    // Without a new row, only a growing row, the keyboard, a longer draft or a reply card can push the end out of
    // view: a reader at the bottom stays there. Raw, because an ordinary scroll would count as the reader's own.
    LaunchedEffect(listState) {
        var scrolling = false
        var count = 0
        snapshotFlow {
            val layout = listState.layoutInfo
            Triple(listState.isScrollInProgress, layout.totalItemsCount,
                layout.viewportSize.height to layout.visibleItemsInfo.lastOrNull()?.run { index to offset + size })
        }.collect { (scrollingNow, countNow, _) ->
            if (scrolling && !scrollingNow) atBottom = !listState.canScrollForward
            else if (!scrollingNow && listState === chatState && countNow == count && atBottom && listState.canScrollForward)
                listState.dispatchRawDelta(BEYOND_END)
            scrolling = scrollingNow; count = countNow
        }
    }
    // Decided against the layout from before the new rows; the request applies in the
    // measure that adds them, instead of animating after they were placed out of view.
    // A message arriving while the user is selecting must not scroll the rows away.
    val rows = remember(displayed, state.display.groupFiles, filtered != null) { timelineEntries(displayed, state.display.groupFiles && filtered == null) }
    val runStarts = remember(rows) { senderRunStarts(rows, emptyMap<String, SenderSeen>().note(displayed)) }
    LaunchedEffect(state.reveal?.request) {
        val reveal = state.reveal ?: return@LaunchedEffect
        val index = rows.indexOfFirst { it.containsMessage(reveal.id) }
        if (index >= 0) {
            atBottom = false
            listState.scrollToItem(index + if (filtered == null && !state.legacyFeed && state.timelinePage.before != 0L) 1 else 0)
            atBottom = !listState.canScrollForward // The message may be among the newest.
        }
    }
    val historyHead = if (filtered == null && !state.legacyFeed && state.timelinePage.before != 0L) 1 else 0
    val working = if (filtered == null && state.timelineProtected) state.agent.progress.working else emptyList()
    val count = rows.size + historyHead
    // Only the chat runs oldest first; a filter's newest match is its first row.
    // By the newest message, not a count: a file can join the last group, and a recall can arrive with a message.
    val newest = displayed.lastOrNull()?.sequence ?: 0L
    val follow = batch == null && filtered == null && JumpToLatest.follows(previousNewest, newest, atBottom)
    var firstRow by remember { mutableStateOf<String?>(null) }
    SideEffect {
        if (filtered != null) return@SideEffect
        previousNewest = newest
        // The list holds its place by the first row in view, and "Load older messages" stays first while rows
        // arrive under it. Hold the oldest message that was already here instead.
        val older = if (listState.firstVisibleItemIndex == 0) rows.indexOfFirst { it.key == firstRow } else 0
        if (older > 0) listState.layoutInfo.visibleItemsInfo.find { it.key == firstRow }
            ?.let { listState.requestScrollToItem(older + historyHead, -it.offset) }
        firstRow = rows.firstOrNull()?.key
        val leaving = listState.isScrollInProgress && listState.canScrollForward // atBottom settles when the scroll ends.
        if (follow && !leaving) { atBottom = true; listState.requestScrollToItem(count + working.size - 1, JumpToLatest.END) } // Also a first load.
    }
    LaunchedEffect(working) {
        if (working.isNotEmpty() && batch == null && atBottom && !listState.isScrollInProgress && state.reveal == null)
            listState.scrollToItem(count + working.size - 1, JumpToLatest.END)
    }
    // The selection footer keeps the composer's height, so the list does not move when selection starts.
    var composerHeight by remember { mutableStateOf(0) }
    GallerySurface(displayed, state, model, onDownload, if (filtered == null) PreviewSurface.Timeline else PreviewSurface.Search) {
    ModalNavigationDrawer(drawerState = drawer, gesturesEnabled = drawer.isOpen, drawerContent = {
        NavigationMenu(state, model, open = drawer.isOpen, close = { scope.launch { drawer.close() } })
    }) {
    Column(Modifier.fillMaxSize().imePadding()) {
        // One minimum height for both bars, so the list does not move when selection starts.
        Row(
            Modifier.fillMaxWidth().background(LocalFerryColors.current.navigation).padding(horizontal = 4.dp, vertical = 10.dp).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (batch == null) {
                IconButton(onClick = { scope.launch { drawer.open() } }, modifier = Modifier.semantics { contentDescription = "Open menu" }) {
                    StrokeIcon(menuIconPaths, LocalContentColor.current, size = 22.dp)
                }
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    if (!state.legacyFeed) TimelineFilters(state, model, state.timelinePage.before != null)
                }
                if (filtered == null) {
                    if (state.display.favorites && state.favorites.pollCursor != null) IconButton(model::openFavorites,
                        modifier = Modifier.semantics { contentDescription = "Favorites" }) { StrokeIcon(starIconPaths, LocalContentColor.current, size = 22.dp) }
                    if (!state.legacyFeed && (state.features.search || state.timelinePage.before != null)) IconButton(model::openSearch, modifier = Modifier.semantics { contentDescription = "Search history" }) {
                        StrokeIcon(searchIconPaths, LocalContentColor.current, size = 22.dp)
                    }
                }
                var more by remember(state.messageActionContext) { mutableStateOf(false) }
                Box {
                    IconButton({ more = true }, Modifier.semantics { contentDescription = "More options" }) { Text("⋮", fontSize = 24.sp) }
                    DropdownMenu(more, { more = false }) {
                        SelectMessagesMenuItem(state, model, { more = false })
                        if (filtered == null) {
                            if (notificationPanel.prefs.newMessages) {
                                val muted = !notificationPanel.prefs.watches(state.timeline, state.serverAddress)
                                DropdownMenuItem({ Text(if (muted) "Unmute timeline" else "Mute timeline") },
                                    { more = false; model.toggleTimelineNotifications() },
                                    leadingIcon = { StrokeIcon(if (muted) timelineBellIconPaths else timelineBellOffIconPaths,
                                        LocalContentColor.current) })
                            }
                            if (state.display.autoCleanup && !state.legacyFeed) AutoCleanupMenuItem(state) { more = false; model.loadTimelines(); model.openAutoCleanup() }
                            if (!state.legacyFeed) DropdownMenuItem({ Text("Clear history") }, { more = false; model.openClearHistory() },
                                enabled = !state.timelineBusy && !state.hasUnsentWork && state.timelinePage.before != null,
                                leadingIcon = { ActionMenuIcon(recallIconPaths) })
                        }
                    }
                }
            } else {
                SelectionToolbar(state, model)
            }
        }
        if (filtered != null) {
            Text(filterTitle(filtered.query, state), Modifier.padding(horizontal = 18.dp), style = MaterialTheme.typography.titleMedium)
            Text(filtered.error ?: if (filtered.loading) "Loading matches…" else if (filtered.changed) "History changed. Refresh the filter." else "${filtered.hits.size} shown, newest first.",
                Modifier.padding(horizontal = 18.dp), style = MaterialTheme.typography.bodySmall)
            if (filtered.error != null || filtered.changed) TextButton({ model.search() }) { Text("Refresh filter") }
        }
        if (displayed.isEmpty() && working.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth().then(backgroundDismissal), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (filtered == null && !state.legacyFeed && state.timelinePage.before == null) "Loading history…" else if (filtered == null) "Ready to ferry" else "No matching messages", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(if (filtered == null && !state.legacyFeed && state.timelinePage.before == null) state.statusMessage ?: "Reading the newest messages. Send will be ready when the snapshot is confirmed." else if (filtered == null) "Send text or a file to your other devices." else "Choose other types or tags, or reset the filters.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else Box(Modifier.weight(1f).fillMaxWidth().then(backgroundDismissal)) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().layoutBounds(LocalPreviewViewport.current!!),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 18.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(state.display.spacing.gap.dp),
            ) {
                if (historyHead != 0) item(key = "history:older") {
                    Column {
                        state.timelinePage.error?.let { ErrorText(it) }
                        FerryOutlinedButton(model::loadMoreHistory, enabled = !state.timelinePage.loading) { Text(if (state.timelinePage.error == null) "Load older messages" else "Retry history") }
                    }
                }
                items(rows, key = { it.key }, contentType = ::timelineContentType) { row ->
                    val members = when (row) { is TimelineEntry.Item -> listOf(row.message); is TimelineEntry.Batch -> row.members }
                    val rowState = rememberRowState(state, members)
                    if (filtered == null) {
                        val first = when (row) { is TimelineEntry.Item -> row.message; is TimelineEntry.Batch -> row.members.first() }
                        SenderRunRow(runStarts[row.key], first.isCurrentDevice, state, model) { TimelineEntryRow(row, rowState, model, onDownload) }
                    } else TimelineEntryRow(row, rowState, model, onDownload)
                }
                items(working, key = { "agent:working:" + it.source }, contentType = { "agent:working" }) { turn ->
                    WorkingBubble(turn) { AgentLiveText(it, state.display) }
                }
                if (filtered != null && filtered.nextBefore != 0L) item(key = "filter:more") {
                    FerryOutlinedButton({ model.search(more = true) }, enabled = !filtered.busy) { Text("Load more matches") }
                }
            }
            // Return to the newest message without sending the draft.
            if (filtered == null && awayFromNewest) SmallFloatingActionButton(
                onClick = { atBottom = true; listState.requestScrollToItem(count + working.size - 1, JumpToLatest.END) },
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 8.dp).size(40.dp)
                    .semantics { contentDescription = "Jump to latest message" },
                shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
            ) { Text("↓", Modifier.clearAndSetSemantics {}, fontSize = 18.sp) }
        }
        if (batch == null) DownloadFeedback(state, model)
        state.group?.takeUnless { it.confirming }?.let { GroupFeedback(it, model) }
        if (batch == null && dropTargetVisible) {
            Text("Drop files to queue them", Modifier.align(Alignment.CenterHorizontally), color = MaterialTheme.colorScheme.primary)
        }
        if (batch == null && filtered == null) Box(Modifier.onSizeChanged { composerHeight = it.height }) {
            Composer(state, model, onPickPhoto, onPickFile, onCamera,
                active = !drawer.isOpen && state.activePreviewSurface == PreviewSurface.Timeline)
        }
        else if (batch != null) SelectionFeedback(state, with(LocalDensity.current) { composerHeight.toDp() })
    }
}
}

}


@Composable
internal fun MessageRow(message: FerryMessage, state: FerryUiState, model: FerryViewModel,
                        onDownload: (String, FerryFile) -> Unit, selection: BulkRecall? = state.bulkRecall, grouped: Boolean = false, tile: Boolean = false) {
    val reveal = state.reveal?.takeIf { it.id == message.id && LocalPreviewSurface.current == PreviewSurface.Timeline }
    val bring = remember { BringIntoViewRequester() }
    var placed by remember(message.id) { mutableStateOf(false) }
    LaunchedEffect(reveal?.request, placed) {
        if (reveal != null && placed) {
            androidx.compose.runtime.withFrameNanos { }
            bring.bringIntoView()
            kotlinx.coroutines.delay(1600)
            model.revealed(reveal.request)
        }
    }
    val downloading = state.downloadingMessageId == message.id
    val downloadBusy = state.downloadingMessageId != null
    if (message is FerryMessage.File && message.file.canPreviewInline) {
        DisposableEffect(model, message.id) {
            val release = model.retainImage(message.id)
            onDispose { release() }
        }
    }
    val images = state.images
    val onLoadImage = model::loadImage
    val display = state.display
    val currentDevice = state.currentDevice
    val senderPhotos = state.senderPhotos
    val onLoadSenderPhoto = model::requestSenderPhoto
    val recalling = message.id in state.recalling
    val actionContext = state.messageActionContext
    val onRecall = { model.recall(message, actionContext) }
    val browseOnly = LocalPreviewSurface.current != PreviewSurface.Timeline
    val editable = state.editSupported && state.edit == null && !state.isSending && !state.preparingFile
    val onEdit = { model.beginEdit(message.id, actionContext) }
    val onToggleSelection = { model.toggleRecallSelection(message.id) }
    val tagSurface = LocalPreviewSurface.current
    var tagMenu by remember(message.id, message.version, actionContext, selection) { mutableStateOf(false) }
    var menu by remember(message.id, message.version, actionContext, selection) { mutableStateOf<Offset?>(null) }
    var unstar by remember(message.id, actionContext) { mutableStateOf<FavoriteChange?>(null) }
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    unstar?.let { asked -> if (selection == null) RemoveFavoriteDialog({ unstar = null }) { unstar = null; model.removeFavorite(message.id, asked, actionContext) } }
    var confirmingRecall by remember(message.id, message.version, actionContext) { mutableStateOf(false) }
    if (confirmingRecall && selection == null) {
        AlertDialog(
            onDismissRequest = { confirmingRecall = false },
            title = { Text("Delete this message?") },
            text = { Text("Remove it from all devices. Copies and downloads already saved will remain.") },
            confirmButton = { TextButton(onClick = { confirmingRecall = false; onRecall() }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmingRecall = false }) { Text("Cancel") } },
        )
    }
    // Other devices' text reads as plain full-width text; this device's sends sit
    // in a bubble on the right, as in a chat. Attachments keep their own shape.
    val mine = message.isCurrentDevice
    val side = if (mine) Alignment.End else Alignment.Start
    val interactive = selection == null && state.activePreviewSurface == LocalPreviewSurface.current
    val selected = selection != null && message.id in selection.selectedIds
    val failure = selection?.failures?.get(message.id)
    Box(Modifier.fillMaxWidth().bringIntoViewRequester(bring).onGloballyPositioned { placed = true }
        .then(if (reveal != null) Modifier.background(LocalFerryColors.current.selected, RoundedCornerShape(12.dp)) else Modifier)
        .then(if (interactive) Modifier.messageContext { menu = it } else Modifier)) {
        // While selecting, the overlay below speaks for the row, so its own content and controls leave the
        // accessibility tree and stay out of reach.
        Column(Modifier.fillMaxWidth().then(if (interactive) Modifier else Modifier.clearAndSetSemantics { }), horizontalAlignment = side) {
            // The line keeps the checkbox's height in both modes, so bubbles do not move when selection starts;
            // the checkbox itself takes room only while selecting, after the time.
            if (!grouped || selection != null) Row(Modifier.heightIn(min = SelectionSlotSize), verticalAlignment = Alignment.CenterVertically) {
                ExpiryBadge(message.expiresAt)
                OriginIcon(message)
                if (state.display.tags) TagPills(state.tags.of(message, state.timelineId))
                (message as? FerryMessage.Text)?.editLabel?.let { editor ->
                    Text("Edited", Modifier.padding(start = 4.dp).semantics { contentDescription = editor },
                        style = MaterialTheme.typography.labelSmall)
                }
                Text(formatTime(message.createdAt, LocalDisplayTimeZone.current), Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (selection != null) SelectionSlot(selected, enabled = state.canChangeSelection)
            }
            MessageBubble(mine, padding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                widthFraction = if (grouped) 1f else .9f, fill = message is FerryMessage.File) {
                when (message) {
                    is FerryMessage.Text -> Column(Modifier.padding(horizontal = 14.dp, vertical = 9.dp)) {
                        message.replyTo?.let { ReplyQuote(it, model, interactive) }
                        MessageText(message, display, LocalPreviewViewport.current, Modifier,
                            interactive, LocalPreviewSurface.current, model)
                    }
                    is FerryMessage.File -> {
                        var tapped by remember(message.id, display.automaticImages) { mutableStateOf(false) }
                        val kind = message.file.playbackKind.takeIf { display.inlineMedia }
                        if (kind != null) Column(Modifier.fillMaxWidth()) {
                            InlinePlayback(message, kind, model, LocalPreviewSurface.current,
                                interactive && state.playbackRowActive(message.id, LocalPreviewSurface.current),
                                LocalPreviewViewport.current, compact = display.compactMedia) { play ->
                                FileCard(message, downloading, downloadBusy, onDownload, interactive, play = play)
                            }
                        } else if (message.file.canPreviewInline && (display.automaticImages || tapped)) {
                            ImageAttachment(message, images[message.id], images.containsKey(message.id),
                                            { onLoadImage(message, tapped) }, downloading, downloadBusy, onDownload, interactive, tile, state.phase)
                        } else {
                            FileCard(message, downloading, downloadBusy, onDownload, interactive,
                                onPreview = if (message.file.canPreviewInline) { { tapped = true } } else null)
                        }
                    }
                }
            }
            if (message is FerryMessage.File) RowDownloadFeedback(message.id, state, model, interactive)
            ImageCopyFeedback(message.id, state)
            if (!browseOnly && state.timelineProtected) {
                ReplyKeyboard(message, state, model)
                if (message.agent) state.agent.progress.activity[message.id]?.let { ActivityDisclosure(it) }
            }
            failure?.let { ErrorText(it) }
            if (message.id in state.favorites.pending) Text("Updating favorite…", style = MaterialTheme.typography.labelSmall)
            state.favorites.errors[message.id]?.let { ErrorText(it) }
            if (state.display.tags && message.id in state.tags.pending) Text("Updating tags…", style = MaterialTheme.typography.labelSmall)
            if (state.display.tags) state.tags.errors[message.id]?.let { ErrorText(it) }
        }
        menu?.let { point -> if (interactive) Box(Modifier.absoluteOffset { point.round() }) {
            if (tagMenu) TagMenu(listOf(message), message.id, tagSurface, state, model, back = { tagMenu = false }, close = { tagMenu = false; menu = null })
            else DropdownMenu(true, { menu = null }) {
                if (message is FerryMessage.Text) {
                    DropdownMenuItem({ Text("Copy") }, { menu = null; model.messageTextToCopy(message, actionContext)?.let { clipboard.setText(AnnotatedString(it)); confirmCopy(context) } }, leadingIcon = { ActionMenuIcon(copyIconPaths) })
                    if (state.offersSelectText(message)) DropdownMenuItem({ Text("Select text") }, { menu = null; model.beginSelectText(message.id, actionContext) }, leadingIcon = { ActionMenuIcon(selectTextIconPaths) })
                } else if (message is FerryMessage.File) {
                    if (copyableImages(listOf(message)).isNotEmpty()) DropdownMenuItem({ Text("Copy image") },
                        { menu = null; model.copyImages(listOf(message), message.id, actionContext) }, leadingIcon = { ActionMenuIcon(copyIconPaths) })
                    val photo = message.file.canPreviewInline && model.systemDownloads
                    if (photo) DropdownMenuItem({ Text("Save to Photos") }, { menu = null; model.saveToPhotos(message) }, enabled = !downloadBusy, leadingIcon = { ActionMenuIcon(saveIconPaths) })
                    DropdownMenuItem({ Text(if (photo) "Save to Files" else "Save file") }, { menu = null; onDownload(message.id, message.file) }, enabled = !downloadBusy,
                        leadingIcon = { ActionMenuIcon(if (photo) folderIconPaths else saveIconPaths) })
                }
                if (model.canReply(message)) DropdownMenuItem({ Text("Reply") }, { menu = null; model.beginReply(message, actionContext) }, leadingIcon = { ActionMenuIcon(replyIconPaths) })
                if (state.search != null) DropdownMenuItem({ Text("Go to message") }, { menu = null; model.goToSearchHit(message) }, enabled = !state.search!!.busy, leadingIcon = { ActionMenuIcon(messageLinkIconPaths) })
                if (model.canForward(message)) DropdownMenuItem({ Text("Forward") }, { menu = null; model.beginForward(message, actionContext) }, leadingIcon = { ActionMenuIcon(forwardIconPaths) })
                if (state.display.favorites && state.favorites.pollCursor != null) DropdownMenuItem({
                    Text(if (state.favorites.starred(message.id)) "Remove from favorites" else "Add to favorites")
                }, {
                    menu = null
                    if (state.favorites.starred(message.id)) unstar = state.favorites.versions[message.id] else model.setFavorite(message.id, true, actionContext)
                }, enabled = !recalling && state.favorites.canSet(message.id), leadingIcon = { ActionMenuIcon(starIconPaths) })
                TagsMenuItem(state, !recalling) { tagMenu = true }
                if (message is FerryMessage.Text && editable) DropdownMenuItem({ Text("Edit") }, { menu = null; onEdit() }, enabled = !recalling, leadingIcon = { ActionMenuIcon(editIconPaths) })
                SelectMessagesMenuItem(state, model, { menu = null }, listOf(message))
                DropdownMenuItem({ Text("Delete", color = MaterialTheme.colorScheme.error) }, { menu = null; confirmingRecall = true }, enabled = !recalling,
                    leadingIcon = { ActionMenuIcon(recallIconPaths, MaterialTheme.colorScheme.error) })
            }
        } }
        // While selecting, a tap anywhere on the row toggles it, even on an image or a file card.
        if (selection != null) {
            val description = when (message) {
                is FerryMessage.Text -> message.text.take(80)
                is FerryMessage.File -> message.file.name
            }
            Box(Modifier.matchParentSize()
                .toggleable(value = selected, enabled = state.canChangeSelection, role = Role.Checkbox,
                    onValueChange = { onToggleSelection() })
                .semantics {
                    contentDescription = "Select message from ${message.senderName}: $description" +
                        (failure?.let { ". Delete failed: $it" } ?: "") +
                        (state.favorites.errors[message.id]?.let { ". $it" } ?: "")
                })
        }
    }
}

@Composable
private fun SelectionSlot(selected: Boolean, enabled: Boolean) {
    Box(Modifier.size(SelectionSlotSize), contentAlignment = Alignment.Center) {
        Checkbox(checked = selected, onCheckedChange = null, enabled = enabled)
    }
}

internal val editIconPaths = listOf("M16 3l5 5", "M4 15 16 3l5 5L9 20l-6 1z")
private val SelectionSlotSize = 32.dp

// Compact like ChatGPT's action row: 18dp glyphs on a 36dp pitch, below
// Material's 48dp guidance in exchange for a row that stays out of the way.
@Composable
private fun ActionButton(paths: List<String>, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.size(36.dp).clip(CircleShape).clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        StrokeIcon(paths, MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else .45f), size = 18.dp)
    }
}

@Composable
private fun FileCard(message: FerryMessage.File, downloading: Boolean, downloadBusy: Boolean,
                     onDownload: (String, FerryFile) -> Unit, interactive: Boolean = true, onPreview: (() -> Unit)? = null, play: (@Composable () -> Unit)? = null) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = Color.Transparent,
        modifier = Modifier.fillMaxWidth().clickable(enabled = interactive && (onPreview != null || !downloadBusy),
            onClickLabel = if (onPreview != null) "Load image preview" else "Save file") {
            if (onPreview != null) onPreview() else onDownload(message.id, message.file)
        },
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            StrokeIcon(fileIconPaths, MaterialTheme.colorScheme.onSurfaceVariant, size = 24.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(message.file.name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(byteCount(message.file.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (onPreview != null) Text("Tap to load image", style = MaterialTheme.typography.labelSmall)
            }
            if (play != null) play() else if (onPreview == null) Text(if (downloading) "Saving…" else "Save", style = MaterialTheme.typography.labelLarge)
        }
    }
}

// `resolved` separates "not fetched yet" from "fetched and failed": both hold a
// null bitmap, but only the first should keep showing a placeholder.
@Composable
private fun ImageAttachment(message: FerryMessage.File, bitmap: Bitmap?, resolved: Boolean,
                            onLoad: () -> Unit, downloading: Boolean, downloadBusy: Boolean,
                            onDownload: (String, FerryFile) -> Unit, interactive: Boolean = true, tile: Boolean = false,
                            connection: ConnectionPhase = ConnectionPhase.CONNECTED) {
    val openGallery = LocalGallery.current
    var viewing by remember(message.id) { mutableStateOf(false) }
    when {
        bitmap != null -> {
            val image = remember(bitmap) { bitmap.asImageBitmap() }
            Image(
                image,
                contentDescription = message.file.name,
                contentScale = if (tile) ContentScale.Crop else ContentScale.Fit,
                modifier = (if (tile) Modifier.fillMaxWidth().aspectRatio(1f) else Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 320.dp))
                    .clip(RoundedCornerShape(18.dp)).clickable(enabled = interactive) { if (openGallery != null) openGallery(message.id) else viewing = true },
            )
            if (viewing) {
                Dialog(onDismissRequest = { viewing = false }) {
                    Column(horizontalAlignment = Alignment.End) {
                        Image(
                            image,
                            contentDescription = message.file.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxWidth().clickable { viewing = false },
                        )
                        // Rendering the image inline replaced the file card, which
                        // was the only way to save it; the viewer carries that back.
                        TextButton(
                            onClick = { viewing = false; onDownload(message.id, message.file) },
                            enabled = !downloadBusy,
                        ) { Text(if (downloading) "Saving…" else "Save") }
                    }
                }
            }
        }
        resolved -> FileCard(message, downloading, downloadBusy, onDownload, interactive,
            onPreview = openGallery?.let { open -> { open(message.id) } })
        else -> {
            LifecycleResumeEffect(message.id, connection) {
                onLoad()
                onPauseOrDispose {}
            }
            Surface(shape = RoundedCornerShape(18.dp), tonalElevation = 2.dp,
                    modifier = if (tile) Modifier.fillMaxWidth().aspectRatio(1f) else Modifier.size(width = 176.dp, height = 118.dp)) {
                Box(contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
        }
    }
}

@Composable
private fun CopyableText(value: String, modifier: Modifier, textSize: Int) {
    Text(value, modifier = modifier, style = MaterialTheme.typography.bodyLarge, fontSize = textSize.sp, lineHeight = (textSize + 7).sp)
}

// The clipboard is written only from this button. Android 12 and newer show
// the user a toast whenever an app reads the clipboard, so Ferry never reads
// it here; the message editor reads it only for an explicit Paste command.
/** Android 13 and later confirm a clipboard write themselves; earlier versions need a toast. */
private fun confirmCopy(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
}

@Composable
private fun CopyButton(value: String, enabled: Boolean = true) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(value) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(1600)
            copied = false
        }
    }
    ActionButton(if (copied) copiedIconPaths else copyIconPaths, if (copied) "Copied" else "Copy", enabled = enabled) {
        clipboard.setText(AnnotatedString(value))
        copied = true
    }
}

@Composable
private fun SendQueue(state: FerryUiState, model: FerryViewModel) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth().padding(bottom = 6.dp), shape = RoundedCornerShape(16.dp),
        color = LocalFerryColors.current.queue, contentColor = colors.onSurface,
        border = BorderStroke(1.dp, LocalFerryColors.current.queueOutline)) {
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
            if (state.draft.isNotEmpty()) Text(if (state.timelineProtected && !state.timeline.isDefault) "Your text will be sent as the file caption." else "Your text draft will be kept.", style = MaterialTheme.typography.bodySmall)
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

/** Android's non-touch mode otherwise restores default focus to the EditText after clearFocus. */
private fun dismissComposerFocus(focus: FocusManager, view: View) {
    val root = view.rootView
    val group = root as? ViewGroup
    val order = group?.descendantFocusability
    // Park focus on the visible window root for this dismissal, then restore normal traversal.
    group?.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
    try {
        root.isFocusableInTouchMode = true
        root.requestFocus()
        focus.clearFocus()
    } finally {
        if (group != null && order != null) group.descendantFocusability = order
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Composer(state: FerryUiState, model: FerryViewModel, onPickPhoto: () -> Unit, onPickFile: () -> Unit,
                      onCamera: (CameraKind) -> Unit, active: Boolean = true) {
    var menuOpen by remember { mutableStateOf(false) }
    var expiryOpen by remember { mutableStateOf(false) }
    var editorFocused by remember { mutableStateOf(false) }
    var controlsFocused by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val view = LocalView.current
    val keyboard = LocalSoftwareKeyboardController.current
    val imeVisible = WindowInsets.isImeVisible
    var imeWasVisible by remember { mutableStateOf(false) }
    // IME Back is handled by the keyboard before the Activity. Observe its actual dismissal,
    // without treating an initially hidden IME (or a hardware keyboard) as editor focus loss.
    LaunchedEffect(imeVisible) {
        if (imeWasVisible && !imeVisible && editorFocused) dismissComposerFocus(focus, view)
        imeWasVisible = imeVisible
    }
    // The timeline stays composed under navigation and sheets. Retire its focus when covered,
    // but never clear a different field that already owns focus in the newly opened surface.
    LaunchedEffect(active) {
        if (!active && (editorFocused || controlsFocused)) dismissComposerFocus(focus, view)
    }
    BackHandler(enabled = active && (editorFocused || controlsFocused)) {
        dismissComposerFocus(focus, view)
        keyboard?.hide()
    }
    if (state.pasteOffer != null) AlertDialog(
        onDismissRequest = { model.finishPaste(false) }, title = { Text("Queue pasted text as a file?") },
        text = { Text("This paste exceeds 64 KiB. Queue Pasted text.txt without sending it. Your existing draft stays.") },
        confirmButton = { TextButton(onClick = { model.finishPaste(true) }) { Text("Queue .txt") } },
        dismissButton = { TextButton(onClick = { model.finishPaste(false) }) { Text("Keep as text") } },
    )
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        state.credentialWarning?.let { ErrorText(it) }
        state.draftError?.let { ErrorText(it) }
        state.statusMessage?.let {
            Text(it, color = if (state.phase == ConnectionPhase.OFFLINE) LocalFerryColors.current.warning else MaterialTheme.colorScheme.primary)
        }
        state.sendError?.let { Box(Modifier.heightIn(max = 88.dp).verticalScroll(rememberScrollState())) { ErrorText(it) } }
        state.photosAsFilesNotice?.let {
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (state.preparingFile) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Preparing attachment…", Modifier.weight(1f))
                TextButton(onClick = model::cancelPreparation) { Text("Cancel") }
            }
        }
        if (state.timelineProtected) AgentBar(state, model)
        if (state.reply != null) ReplyPreview(state, model)
        if (state.files.isNotEmpty()) SendQueue(state, model)
        val canCapture = state.captureEligible && !state.capturing
        // Every intake eventually joins files; copies and captures being prepared come first.
        val offersSend = state.draft.isNotBlank() || state.files.isNotEmpty() || state.preparingFile ||
            state.pendingCamera?.preparing == true || state.agent.media != null
        // No outline: a soft shadow lifts the field in Light; in Dark light catches its top and bottom edges.
        val edge = Brush.verticalGradient(0f to Color.White.copy(alpha = .26f), .3f to Color.Transparent, .7f to Color.Transparent, 1f to Color.White.copy(alpha = .26f))
        Surface(Modifier.onFocusChanged { controlsFocused = it.hasFocus }, shape = RoundedCornerShape(24.dp),
            color = LocalFerryColors.current.elevated, contentColor = MaterialTheme.colorScheme.onSurface,
            shadowElevation = 3.dp, border = BorderStroke(.67.dp, edge)) { Row(verticalAlignment = Alignment.Bottom) {
            // A reply takes no files, but it can still expire.
            val offersMore = state.canAddFiles || canCapture || state.showsExpiry && !state.isSending
            Box {
                Row(Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp))
                    .clickable(enabled = offersMore, role = Role.Button) { menuOpen = true }
                    .semantics {
                        contentDescription = "Add attachments"
                        if (state.expiryChoice > 0) stateDescription = "Message expiry: ${Durations.label(state.expiryChoice)}"
                    }, verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        StrokeIcon(addIconPaths, MaterialTheme.colorScheme.onSurface.copy(alpha = if (offersMore) 1f else 0.38f), size = 26.dp)
                    }
                    if (state.expiryChoice > 0) Text(Durations.compact(state.expiryChoice), Modifier.offset((-6).dp).clearAndSetSemantics {},
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    if (state.showsExpiry) {
                        DropdownMenuItem(text = { Text("Message expiry") }, onClick = { menuOpen = false; expiryOpen = true },
                            enabled = !state.isSending, leadingIcon = { ActionMenuIcon(timerIconPaths) },
                            trailingIcon = { Text(if (state.expiryChoice > 0) Durations.compact(state.expiryChoice) else "Off") })
                        HorizontalDivider()
                    }
                    DropdownMenuItem(text = { Text("Record video") }, onClick = { menuOpen = false; onCamera(CameraKind.Video) },
                        enabled = canCapture, leadingIcon = { ActionMenuIcon(videoIconPaths) })
                    DropdownMenuItem(text = { Text("Take photo") }, onClick = { menuOpen = false; onCamera(CameraKind.Photo) },
                        enabled = canCapture, leadingIcon = { ActionMenuIcon(cameraIcon) })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text("Files") }, onClick = { menuOpen = false; onPickFile() },
                        enabled = state.canAddFiles, leadingIcon = { ActionMenuIcon(folderIconPaths) })
                    DropdownMenuItem(text = { Text("Photos") }, onClick = { menuOpen = false; onPickPhoto() },
                        enabled = state.canAddFiles, leadingIcon = { ActionMenuIcon(photoIconPaths) })
                }
                ExpiryMenu(state, model, expiryOpen) { expiryOpen = false }
            }
            MessageInput(state, model, Modifier.weight(1f).heightIn(min = 48.dp), onFocus = { editorFocused = it })
            // Both actions take the same room, so swapping them never rewraps the text.
            if (offersSend) SendButton(state, model::send) else VoiceButton(canCapture, model::requestVoice)
        } }
    }
}

private val cameraIcon = listOf("M4 7h3l2-3h6l2 3h3a1 1 0 0 1 1 1v11a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V8a1 1 0 0 1 1-1z",
    "M16 13a4 4 0 1 1-8 0a4 4 0 1 1 8 0z")

@Composable
private fun SendButton(state: FerryUiState, send: () -> Unit) {
    val retry = state.files.firstOrNull()?.error != null && !state.isSending
    val colors = MaterialTheme.colorScheme
    val content = if (state.canSend) colors.inverseOnSurface else colors.onSurface.copy(alpha = 0.38f)
    Box(Modifier.size(48.dp).clip(CircleShape)
        .clickable(enabled = state.canSend, role = Role.Button, onClick = send)
        .semantics {
            contentDescription = if (retry) "Retry queued files" else if (state.timelineProtected && !state.timeline.isDefault && state.files.isEmpty() && state.agent.media == null && state.draft.startsWith("/") && !AgentCommands.isCommand(state.agentStatus, state.draft)) "Send text" else if (state.files.isEmpty()) "Send" else "Send queued files"
        }, contentAlignment = Alignment.Center) {
        Box(Modifier.size(36.dp)
            .background(if (state.canSend) colors.inverseSurface else colors.onSurface.copy(alpha = 0.12f), CircleShape),
            contentAlignment = Alignment.Center) {
            StrokeIcon(if (retry) retryIcon else sendIcon, content, size = if (retry) 16.dp else 20.dp)
        }
    }
}

private val sendIcon = listOf("M6 12l6-6 6 6", "M12 18V6")
private val retryIcon = listOf("M21 12a9 9 0 1 1-2.6-6.4L21 8", "M21 3v5h-5")

@Composable
internal fun ErrorText(value: String) {
    Text(value, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
}

internal fun byteCount(value: Long): String {
    val units = arrayOf("B", "KB", "MB", "GB")
    var amount = value.toDouble()
    var unit = 0
    while (amount >= 1024 && unit < units.lastIndex) {
        amount /= 1024
        unit += 1
    }
    return if (unit == 0) "$value B" else String.format(java.util.Locale.ROOT, "%.1f %s", amount, units[unit])
}

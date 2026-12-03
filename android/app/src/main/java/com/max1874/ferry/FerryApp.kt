package com.max1874.ferry

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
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
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val ferryBlue = Color(0xFF0A84FF)
private val darkScheme = darkColorScheme(primary = ferryBlue, background = Color(0xFF202020), surface = Color(0xFF2B2B2B))
private val lightScheme = lightColorScheme(primary = Color(0xFF0066CC), background = Color(0xFFFAFAFA), surface = Color.White)

@Composable
fun FerryApp(model: FerryViewModel, dropTargetVisible: Boolean = false) {
    val state by model.state.collectAsStateWithLifecycle()
    var pendingDownloadId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDownloadName by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDownloadType by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDownloadSize by rememberSaveable { mutableStateOf<Long?>(null) }
    var pendingDownloadUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var photoTicket by rememberSaveable { mutableStateOf<String?>(null) }
    var fileTicket by rememberSaveable { mutableStateOf<String?>(null) }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_QUEUED_FILES)) { uris ->
        model.finishFilePick(photoTicket, uris.map { it.takeIf { uri -> uri.scheme == "content" }?.toString() })
        photoTicket = null
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        model.finishFilePick(fileTicket, uris.map { it.takeIf { uri -> uri.scheme == "content" }?.toString() })
        fileTicket = null
    }
    val createDocument = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val pendingId = pendingDownloadId
        val pendingName = pendingDownloadName
        val pendingType = pendingDownloadType
        val pendingSize = pendingDownloadSize
        val pendingUrl = pendingDownloadUrl
        pendingDownloadId = null
        pendingDownloadName = null
        pendingDownloadType = null
        pendingDownloadSize = null
        pendingDownloadUrl = null
        if (result.resultCode == Activity.RESULT_OK && pendingId != null && pendingName != null &&
            pendingType != null && pendingSize != null && pendingUrl != null
        ) {
            result.data?.data?.let {
                model.download(FerryFile(pendingName, pendingType, pendingSize, pendingUrl), pendingId, it.toString())
            }
        }
    }
    var profileTicket by rememberSaveable { mutableStateOf<String?>(null) }
    val profilePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        model.finishHeaderPhotoPick(profileTicket, uri?.takeIf { it.scheme == "content" }?.toString())
        profileTicket = null
    }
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
    MaterialTheme(colorScheme = if (dark) darkScheme else lightScheme) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                if (state.phase == ConnectionPhase.SETUP || state.phase == ConnectionPhase.CONNECTING) {
                    SetupScreen(state, model)
                } else {
                    TimelineScreen(
                        state = state,
                        model = model,
                        dropTargetVisible = dropTargetVisible,
                        onPickPhoto = {
                            photoTicket = model.beginFilePick()
                            photoPicker.launch(PickVisualMediaRequest.Builder()
                                .setMediaType(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                                .setOrderedSelection(true).build())
                        },
                        onPickFile = {
                            fileTicket = model.beginFilePick()
                            filePicker.launch(arrayOf("*/*"))
                        },
                        onDownload = { id, file ->
                            pendingDownloadId = id
                            pendingDownloadName = file.name
                            pendingDownloadType = file.mediaType
                            pendingDownloadSize = file.size
                            pendingDownloadUrl = file.downloadUrl
                            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = file.mediaType.ifBlank { "application/octet-stream" }
                                putExtra(Intent.EXTRA_TITLE, file.name)
                            }
                            createDocument.launch(intent)
                        },
                    )
                }
                if (state.access != null) SettingsScreen(state, model, onPickPhoto = {
                    profileTicket = model.beginHeaderPhotoPick()
                    if (profileTicket != null) profilePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                })
            }
        }
    }
}

@Composable
private fun SetupScreen(state: FerryUiState, model: FerryViewModel) {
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
            onClick = model::connect,
            enabled = state.phase != ConnectionPhase.CONNECTING,
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) {
            if (state.phase == ConnectionPhase.CONNECTING) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
            }
            Text("Connect")
        }
        TextButton(model::openSettings, enabled = state.phase != ConnectionPhase.CONNECTING) { Text("Settings") }
    }
}

/** The chat's jump-to-latest arrow, for a list that shows the oldest message first. */
internal object JumpToLatest {
    /** The newest message has scrolled out of view, not merely a few pixels. */
    fun away(lastVisibleIndex: Int?, itemCount: Int): Boolean =
        itemCount > 0 && lastVisibleIndex != null && lastVisibleIndex < itemCount - 1

    /** Sender identity never overrides a reader who has left the bottom. */
    fun follows(previousCount: Int, count: Int, atBottom: Boolean): Boolean =
        count > previousCount && (previousCount == 0 || atBottom)
}

@Composable
private fun TimelineScreen(
    state: FerryUiState,
    model: FerryViewModel,
    dropTargetVisible: Boolean,
    onPickPhoto: () -> Unit,
    onPickFile: () -> Unit,
    onDownload: (String, FerryFile) -> Unit,
) {
    val listState = rememberLazyListState()
    val batch = state.bulkRecall
    var confirmDisconnect by remember { mutableStateOf(false) }
    var serverMenu by remember { mutableStateOf(false) }
    if (confirmDisconnect) AlertDialog(
        onDismissRequest = { confirmDisconnect = false }, title = { Text("Change server?") },
        text = { Text("This clears the unsent draft and queued files. An upload already sent might still arrive.") },
        confirmButton = { TextButton(onClick = { confirmDisconnect = false; model.disconnect() }) { Text("Change") } },
        dismissButton = { TextButton(onClick = { confirmDisconnect = false }) { Text("Cancel") } },
    )
    BackHandler(enabled = batch != null, onBack = model::cancelBulkRecall)
    var previousCount by remember { mutableStateOf(0) }
    val awayFromNewest by remember(listState) {
        derivedStateOf { listState.layoutInfo.let { JumpToLatest.away(it.visibleItemsInfo.lastOrNull()?.index, it.totalItemsCount) } }
    }
    // Read when the reader's own scroll ends, so a row that grows after it was placed
    // (an image loading) does not count as leaving the bottom.
    var atBottom by remember(listState) { mutableStateOf(true) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { if (!it) atBottom = !listState.canScrollForward }
    }
    // Decided against the layout from before the new rows; the request applies in the
    // measure that adds them, instead of animating after they were placed out of view.
    // A message arriving while the user is selecting must not scroll the rows away.
    val count = state.messages.size
    val follow = batch == null &&
        JumpToLatest.follows(previousCount, count, atBottom)
    SideEffect {
        previousCount = count
        if (follow) listState.requestScrollToItem(count - 1)
    }
    // The selection footer keeps the composer's height, so the list does not move when selection starts.
    var composerHeight by remember { mutableStateOf(0) }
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
    Column(Modifier.fillMaxSize().imePadding()) {
        // One minimum height for both bars, so the list does not move when selection starts.
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (batch == null) {
                Text("Ferry", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val device = state.currentDevice
                        SenderAvatar(device?.let { SenderProfile(it.id, it.photo, it.displayName) }, state.display,
                            state.senderPhotos, 28.dp, model::requestSenderPhoto)
                        val localName = if (state.display.aliasConfigured) state.display.alias.ifBlank { device?.name ?: "Android" }
                            else device?.displayName ?: device?.name ?: "Android"
                        Text(localName,
                            style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (state.messages.isNotEmpty()) {
                    TextButton(onClick = model::startRecallSelection,
                        enabled = state.recalling.isEmpty() && !state.isSending && !state.preparingFile) { Text("Select") }
                }
                Box {
                    OutlinedButton(onClick = { serverMenu = true }) { Text("More") }
                    DropdownMenu(expanded = serverMenu, onDismissRequest = { serverMenu = false }) {
                        DropdownMenuItem(text = { Text("Settings") }, onClick = {
                            serverMenu = false
                            model.openSettings()
                        })
                        DropdownMenuItem(text = { Text("Change server") }, onClick = {
                            serverMenu = false
                            if (state.files.isNotEmpty() || state.preparingFile) confirmDisconnect = true
                            else model.disconnect()
                        })
                    }
                }
            } else {
                val stopping = batch.phase == BulkRecallPhase.STOPPING
                TextButton(onClick = model::cancelBulkRecall, enabled = !stopping) {
                    Text(if (stopping) "Stopping…" else if (batch.busy) "Stop" else "Cancel")
                }
                Text("${batch.selectedIds.size} selected", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (!batch.busy) {
                    Button(onClick = model::requestBulkRecall, enabled = batch.selectedIds.isNotEmpty()) {
                        Text(if (batch.attemptSize == 0) "Delete" else "Retry")
                    }
                }
            }
        }
        if (state.messages.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Ready to ferry", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text("Send text or a file to your other devices.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 18.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(state.display.spacing.gap.dp),
            ) {
                items(state.messages, key = { it.id }) { message ->
                    MessageRow(message, state.downloadingMessageId == message.id,
                        state.downloadingMessageId != null, onDownload,
                        images = state.images, onLoadImage = model::loadImage,
                        display = state.display, currentDevice = state.currentDevice, senderPhotos = state.senderPhotos, onLoadSenderPhoto = model::requestSenderPhoto,
                        recalling = message.id in state.recalling, onRecall = { model.recall(message) },
                        selection = batch, onToggleSelection = { model.toggleRecallSelection(message.id) })
                }
            }
            // Return to the newest message without sending the draft.
            if (awayFromNewest) SmallFloatingActionButton(
                onClick = { atBottom = true; listState.requestScrollToItem(state.messages.lastIndex) },
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 8.dp).size(40.dp)
                    .semantics { contentDescription = "Jump to latest message" },
                shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
            ) { Text("↓", Modifier.clearAndSetSemantics {}, fontSize = 18.sp) }
        }
        if (batch == null && dropTargetVisible) {
            Text("Drop files to queue them", Modifier.align(Alignment.CenterHorizontally), color = MaterialTheme.colorScheme.primary)
        }
        if (batch == null) Box(Modifier.onSizeChanged { composerHeight = it.height }) { Composer(state, model, onPickPhoto, onPickFile) }
        else Column(Modifier.fillMaxWidth().heightIn(min = with(LocalDensity.current) { composerHeight.toDp() }).padding(16.dp)) {
            if (state.phase == ConnectionPhase.OFFLINE) state.statusMessage?.let { ErrorText(it) }
            if (batch.attemptSize == 0) {
                Text("Select messages to delete.")
            } else {
                val progress = "${batch.attemptSize - batch.selectedIds.size} of ${batch.attemptSize} deleted."
                Text(if (batch.busy) "Deleting… $progress" else progress)
                if (batch.failures.isNotEmpty()) ErrorText("${messageCount(batch.failures.size)} could not be deleted.")
                val unattempted = batch.selectedIds.size - batch.failures.size
                if (batch.phase == BulkRecallPhase.STOPPING) Text("Stopping after the current request.")
                else if (!batch.busy && unattempted > 0) Text("${messageCount(unattempted)} not attempted.")
            }
        }
    }
}

private fun messageCount(count: Int) = if (count == 1) "1 message" else "$count messages"

@Composable
private fun MessageRow(message: FerryMessage, downloading: Boolean, downloadBusy: Boolean,
                       onDownload: (String, FerryFile) -> Unit,
                       images: Map<String, Bitmap?>, onLoadImage: (FerryMessage.File, Boolean) -> Unit,
                       display: DisplayOptions, currentDevice: FerryDevice?, senderPhotos: Map<String, Bitmap?>, onLoadSenderPhoto: (String, String) -> Unit,
                       recalling: Boolean, onRecall: () -> Unit,
                       selection: BulkRecall?, onToggleSelection: () -> Unit) {
    var confirmingRecall by remember { mutableStateOf(false) }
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
    val interactive = selection == null
    val selected = selection != null && message.id in selection.selectedIds
    val failure = selection?.failures?.get(message.id)
    Box(Modifier.fillMaxWidth()) {
        // While selecting, the overlay below speaks for the row, so its own content and controls leave the
        // accessibility tree and stay out of reach.
        Column(Modifier.fillMaxWidth().then(if (interactive) Modifier else Modifier.clearAndSetSemantics { }), horizontalAlignment = side) {
            // The line keeps the checkbox's height in both modes, so bubbles do not move when selection starts;
            // the checkbox itself takes room only while selecting, after the time.
            Row(Modifier.heightIn(min = SelectionSlotSize), verticalAlignment = Alignment.CenterVertically) {
                if (message.profile != null || mine) {
                    SenderAvatar(message.profile, display.takeIf { mine }, senderPhotos, 24.dp, onLoadSenderPhoto)
                    Spacer(Modifier.width(6.dp))
                }
                val sender = if (mine && display.aliasConfigured) display.alias.ifBlank { currentDevice?.name ?: message.senderName }
                    else message.profile?.displayName?.let { "$it · ${message.senderName}" } ?: message.senderName
                Text("$sender · ${formatTime(message.createdAt)}", Modifier.weight(1f, fill = false),
                     maxLines = 1, overflow = TextOverflow.Ellipsis,
                     style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (selection != null) SelectionSlot(selected, enabled = selection.phase == BulkRecallPhase.SELECTING)
            }
            Box(Modifier.fillMaxWidth(if (mine) .85f else 1f), contentAlignment = if (mine) Alignment.TopEnd else Alignment.TopStart) {
                when (message) {
                    is FerryMessage.Text ->
                        if (mine) {
                            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                                CopyableText(message.text, Modifier.padding(horizontal = 14.dp, vertical = 9.dp), display.size.sp)
                            }
                        } else {
                            CopyableText(message.text, Modifier.fillMaxWidth(), display.size.sp)
                        }
                    is FerryMessage.File -> {
                        var tapped by remember(message.id, display.automaticImages) { mutableStateOf(false) }
                        if (message.file.canPreviewInline && (display.automaticImages || tapped)) {
                            ImageAttachment(message, images[message.id], images.containsKey(message.id),
                                            { onLoadImage(message, tapped) }, downloading, downloadBusy, onDownload, interactive)
                        } else {
                            FileCard(message, downloading, downloadBusy, onDownload, interactive,
                                onPreview = if (message.file.canPreviewInline) { { tapped = true } } else null)
                        }
                    }
                }
            }
            failure?.let { ErrorText(it) }
            // The offset puts the outer glyph on the content's edge. While selecting, the row keeps its
            // place, hidden and disabled, so bubbles do not move.
            Row(Modifier.offset(x = if (mine) 9.dp else (-9).dp).alpha(if (interactive) 1f else 0f)) {
                if (message is FerryMessage.Text) CopyButton(message.text, enabled = interactive)
                ActionButton(recallIconPaths, if (recalling) "Deleting…" else "Delete", enabled = interactive && !recalling) {
                    confirmingRecall = true
                }
            }
        }
        // While selecting, a tap anywhere on the row toggles it, even on an image or a file card.
        if (selection != null) {
            val description = when (message) {
                is FerryMessage.Text -> message.text.take(80)
                is FerryMessage.File -> message.file.name
            }
            Box(Modifier.matchParentSize()
                .toggleable(value = selected, enabled = selection.phase == BulkRecallPhase.SELECTING, role = Role.Checkbox,
                    onValueChange = { onToggleSelection() })
                .semantics {
                    contentDescription = "Select message from ${message.senderName}: $description" +
                        (failure?.let { ". Delete failed: $it" } ?: "")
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
                     onDownload: (String, FerryFile) -> Unit, interactive: Boolean = true, onPreview: (() -> Unit)? = null) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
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
            if (onPreview == null) Text(if (downloading) "Saving…" else "Save", style = MaterialTheme.typography.labelLarge)
        }
    }
}

// `resolved` separates "not fetched yet" from "fetched and failed": both hold a
// null bitmap, but only the first should keep showing a placeholder.
@Composable
private fun ImageAttachment(message: FerryMessage.File, bitmap: Bitmap?, resolved: Boolean,
                            onLoad: () -> Unit, downloading: Boolean, downloadBusy: Boolean,
                            onDownload: (String, FerryFile) -> Unit, interactive: Boolean = true) {
    var viewing by remember(message.id) { mutableStateOf(false) }
    when {
        bitmap != null -> {
            Image(
                bitmap.asImageBitmap(),
                contentDescription = message.file.name,
                contentScale = ContentScale.Fit,
                modifier = Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 320.dp)
                    .clip(RoundedCornerShape(18.dp)).clickable(enabled = interactive) { viewing = true },
            )
            if (viewing) {
                Dialog(onDismissRequest = { viewing = false }) {
                    Column(horizontalAlignment = Alignment.End) {
                        Image(
                            bitmap.asImageBitmap(),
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
        resolved -> FileCard(message, downloading, downloadBusy, onDownload, interactive)
        else -> {
            LaunchedEffect(message.id) { onLoad() }
            Surface(shape = RoundedCornerShape(18.dp), tonalElevation = 2.dp,
                    modifier = Modifier.size(width = 176.dp, height = 118.dp)) {
                Box(contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
        }
    }
}

@Composable
private fun CopyableText(value: String, modifier: Modifier, textSize: Int) {
    SelectionContainer {
        Text(value, modifier = modifier, style = MaterialTheme.typography.bodyLarge, fontSize = textSize.sp, lineHeight = (textSize + 7).sp)
    }
}

// The clipboard is written only from this button. Android 12 and newer show
// the user a toast whenever an app reads the clipboard, so Ferry never reads
// it; putting a message on the clipboard needs no permission and no prompt.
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Composer(state: FerryUiState, model: FerryViewModel, onPickPhoto: () -> Unit, onPickFile: () -> Unit) {
    var menuOpen by remember { mutableStateOf(false) }
    // The value-based text field never offers Paste for an image, so this field
    // owns its text and reports each edit to the model. The model writes back
    // only to empty it, after a send or a session reset.
    val draftField = rememberTextFieldState(state.draft)
    LaunchedEffect(draftField) {
        snapshotFlow { draftField.text.toString() }.collect { if (it != model.state.value.draft) model.updateDraft(it) }
    }
    LaunchedEffect(state.draft) {
        if (state.draft.isEmpty() && model.state.value.draft.isEmpty() && draftField.text.isNotEmpty()) draftField.clearText()
    }
    // A pasted or keyboard-inserted image joins the queue, as a picked photo would; text that
    // came with it is dropped, as on the Web. Paste keeps one bounded in-memory image, so it is
    // accepted only into an empty queue. TimelineDropHost handles platform drops before they
    // reach this receiver.
    val imageReceiver = remember(model) {
        object : ReceiveContentListener {
            override fun onReceive(transferableContent: TransferableContent): TransferableContent? {
                if (!transferableContent.hasMediaType(MediaType.Image)) return transferableContent
                if (model.state.value.files.isNotEmpty() || !model.state.value.canAddFiles) return transferableContent
                val clip = transferableContent.clipEntry.clipData
                val uri = (0 until clip.itemCount).firstNotNullOfOrNull { clip.getItemAt(it).uri } ?: return transferableContent
                val declared = (0 until clip.description.mimeTypeCount).map(clip.description::getMimeType)
                    .firstOrNull { it.startsWith("image/") && !it.contains('*') }
                model.pasteContent(uri.toString(), declared)
                return null
            }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
        state.credentialWarning?.let { ErrorText(it) }
        state.statusMessage?.let {
            Text(it, color = if (state.phase == ConnectionPhase.OFFLINE) Color(0xFFFFA726) else MaterialTheme.colorScheme.primary)
        }
        state.sendError?.let { Box(Modifier.heightIn(max = 88.dp).verticalScroll(rememberScrollState())) { ErrorText(it) } }
        if (state.preparingFile) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Preparing attachment…", Modifier.weight(1f))
                TextButton(onClick = model::cancelPreparation) { Text("Cancel") }
            }
        }
        if (state.files.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (state.stoppingUploads) "Stopping after this file…" else if (state.isSending)
                    "Sending ${state.files.first().file.name}…" else "${state.files.size} queued",
                    modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (state.isSending) TextButton(onClick = model::stopUploads, enabled = !state.stoppingUploads) { Text("Stop") }
                else TextButton(onClick = model::clearFiles, enabled = !state.preparingFile) { Text("Clear all") }
            }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 160.dp)) {
                items(state.files, key = { it.id }) { entry ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(entry.file.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(entry.file.size?.let(::byteCount) ?: "Unknown size", style = MaterialTheme.typography.bodySmall)
                            entry.error?.let { ErrorText(it) }
                        }
                        TextButton(onClick = { model.removeFile(entry.id) }, enabled = !state.isSending && !state.preparingFile) { Text("Remove") }
                    }
                }
            }
            if (state.draft.isNotEmpty()) Text("Your text draft will be kept.", style = MaterialTheme.typography.bodySmall)
        }
        Surface(shape = RoundedCornerShape(28.dp), tonalElevation = 4.dp) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.Bottom) {
                Box {
                    TextButton(onClick = { menuOpen = true }, enabled = state.canAddFiles, modifier = Modifier.size(48.dp)) { Text("+", fontSize = 26.sp) }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(text = { Text("Photos") }, onClick = { menuOpen = false; onPickPhoto() })
                        DropdownMenuItem(text = { Text("Files") }, onClick = { menuOpen = false; onPickFile() })
                        Text("Pasted images: up to 16 MiB. Use Files for larger images.",
                            Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
                    }
                }
                OutlinedTextField(
                    state = draftField,
                    placeholder = { Text("Message Ferry") },
                    enabled = state.files.isEmpty(),
                    lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = 5),
                    modifier = Modifier.weight(1f).contentReceiver(imageReceiver),
                )
                Spacer(Modifier.width(8.dp))
                val retry = state.files.firstOrNull()?.error != null && !state.isSending
                Button(
                    onClick = model::send,
                    enabled = state.canSend,
                    shape = CircleShape,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                    modifier = Modifier.size(if (retry) 56.dp else 48.dp).semantics {
                        contentDescription = if (retry) "Retry queued files" else if (state.files.isEmpty()) "Send" else "Send queued files"
                    },
                    colors = ButtonDefaults.buttonColors(),
                ) { if (retry) Text("Retry") else Text("↑", fontSize = 22.sp) }
            }
        }
        Text(
            "Your data stays on this Ferry server.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 7.dp),
        )
    }
}

@Composable
private fun ErrorText(value: String) {
    Text(value, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
}

private fun formatTime(value: String): String = runCatching {
    DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(value))
}.getOrDefault("")

private fun byteCount(value: Long): String {
    val units = arrayOf("B", "KB", "MB", "GB")
    var amount = value.toDouble()
    var unit = 0
    while (amount >= 1024 && unit < units.lastIndex) {
        amount /= 1024
        unit += 1
    }
    return if (unit == 0) "$value B" else String.format(java.util.Locale.ROOT, "%.1f %s", amount, units[unit])
}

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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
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
    val dark = isSystemInDarkTheme()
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
    }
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
    var focusedResult by rememberSaveable(state.currentDevice?.id) { mutableStateOf<String?>(null) }
    var previousCount by remember { mutableStateOf(0) }
    fun focusOriginal(id: String) {
        val index = model.state.value.messages.indexOfFirst { it.id == id }
        if (index >= 0) {
            focusedResult = id
            listState.requestScrollToItem(index)
        }
    }
    if (state.viewingFavorites) {
        FavoritesScreen(state, close = model::closeFavorites, open = { id ->
            if (model.state.value.favorites.starred(id)) {
                focusOriginal(id)
                model.closeFavorites()
            }
        }, set = model::setFavorite)
        return
    }
    val jump = state.search?.jump
    state.search?.takeIf { jump == null }?.let { SearchDialog(it, model) }
    LaunchedEffect(jump) {
        if (jump != null) {
            focusOriginal(jump.id)
            model.finishSearchJump(jump)
        }
    }
    state.export?.let { ExportDialog(it, model) }
    val batch = state.bulkRecall
    val editor = state.edit
    val target = state.editTarget
    if (editor != null && target != null) EditDialog(editor, target, state.statusMessage?.takeIf { state.phase == ConnectionPhase.OFFLINE }, model)
    var confirmDisconnect by remember { mutableStateOf(false) }
    if (confirmDisconnect) AlertDialog(
        onDismissRequest = { confirmDisconnect = false }, title = { Text("Change server?") },
        text = { Text("This clears the unsent draft and queued files. An upload already sent might still arrive.") },
        confirmButton = { TextButton(onClick = { confirmDisconnect = false; model.disconnect() }) { Text("Change") } },
        dismissButton = { TextButton(onClick = { confirmDisconnect = false }) { Text("Cancel") } },
    )
    BackHandler(enabled = batch != null, onBack = model::cancelBulkRecall)
    LaunchedEffect(state.messages.size, batch != null, state.search != null) {
        val grew = state.messages.size > previousCount
        previousCount = state.messages.size
        if (focusedResult != null && state.messages.none { it.id == focusedResult }) focusedResult = null
        if (batch == null && state.search == null && focusedResult == null && grew) listState.animateScrollToItem(state.messages.lastIndex)
    }
    if (batch?.phase == BulkRecallPhase.CONFIRMING) {
        AlertDialog(
            onDismissRequest = model::cancelBulkRecall,
            title = { Text("Recall ${messageCount(batch.selectedIds.size)}?") },
            text = { Text("Remove the selection from the server and all devices’ timelines. " +
                "Copies, downloads already saved or in progress, and backups will remain.") },
            confirmButton = { TextButton(onClick = model::confirmBulkRecall) { Text("Recall", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = model::cancelBulkRecall) { Text("Cancel") } },
        )
    }
    Column(Modifier.fillMaxSize().imePadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (batch == null) {
                Text("Ferry", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    Text(state.currentDevice?.name ?: "Android", style = MaterialTheme.typography.labelMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                ActionButton(starIconPaths, "Favorites", enabled = state.currentDevice != null, onClick = model::openFavorites)
                ActionButton(searchIconPaths, "Search history", enabled = state.currentDevice != null, onClick = model::openSearch)
                if (state.messages.isNotEmpty()) {
                    TextButton(onClick = model::startRecallSelection, enabled = state.recalling.isEmpty() && !state.isSending && !state.preparingFile) { Text("Select") }
                }
                OutlinedButton(onClick = {
                    if (state.files.isNotEmpty() || state.preparingFile || state.draft.isNotEmpty()) confirmDisconnect = true
                    else model.disconnect()
                }) { Text("Change") }
            } else {
                val stopping = batch.phase == BulkRecallPhase.STOPPING
                TextButton(onClick = model::cancelBulkRecall, enabled = !stopping) {
                    Text(if (stopping) "Stopping…" else if (batch.busy) "Stop" else "Cancel")
                }
                Text("${batch.selectedIds.size} selected", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (!batch.busy) {
                    Button(onClick = model::requestBulkRecall, enabled = batch.selectedIds.isNotEmpty()) {
                        Text(if (batch.attemptSize == 0) "Recall" else "Retry")
                    }
                }
            }
        }
        if (focusedResult != null && batch == null && state.messages.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Viewing history", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                TextButton(onClick = { focusedResult = null; listState.requestScrollToItem(state.messages.lastIndex) }) { Text("Go to latest") }
            }
        }
        if (state.messages.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Ready to ferry", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text("Send text or a file to your other devices.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 18.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                items(state.messages, key = { it.id }) { message ->
                    if (batch != null) {
                        RecallSelectionRow(message, batch, state.images[message.id]) { model.toggleRecallSelection(message.id) }
                    } else {
                        if (message.id == focusedResult) Text("Original message", color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge)
                        MessageRow(message, state.downloadingMessageId == message.id,
                            state.downloadingMessageId != null, onDownload,
                            images = state.images, onLoadImage = model::loadImage,
                            favorites = state.favorites, onFavorite = model::setFavorite,
                            recalling = message.id in state.recalling, onRecall = { model.recall(message) },
                            onEdit = { model.beginEdit(message.id) })
                    }
                }
            }
        }
        if (batch == null && dropTargetVisible) {
            Text("Drop files to queue them", Modifier.align(Alignment.CenterHorizontally), color = MaterialTheme.colorScheme.primary)
        }
        if (batch == null) Composer(state, model, onPickPhoto, onPickFile)
        else Column(Modifier.fillMaxWidth().padding(16.dp)) {
            if (state.phase == ConnectionPhase.OFFLINE) state.statusMessage?.let { ErrorText(it) }
            if (batch.attemptSize == 0) {
                Text("Select messages to recall.")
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

private fun messageCount(count: Int) = if (count == 1) "1 message" else "$count messages"

@Composable
private fun RecallSelectionRow(message: FerryMessage, batch: BulkRecall, bitmap: Bitmap?, onToggle: () -> Unit) {
    val selected = message.id in batch.selectedIds
    val enabled = batch.phase == BulkRecallPhase.SELECTING
    Row(
        Modifier.fillMaxWidth().toggleable(value = selected, enabled = enabled, role = Role.Checkbox,
            onValueChange = { onToggle() }).sizeIn(minHeight = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = selected, onCheckedChange = null, enabled = enabled)
        Column(Modifier.weight(1f)) {
            Text("${message.senderName} · ${formatTime(message.createdAt)}", style = MaterialTheme.typography.labelMedium)
            if (message is FerryMessage.Text) message.editLabel?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
            when (message) {
                is FerryMessage.Text -> Text(message.text)
                is FerryMessage.File -> {
                    if (bitmap != null) Image(bitmap.asImageBitmap(), contentDescription = null, modifier = Modifier.size(64.dp))
                    Text("${message.file.name} · ${byteCount(message.file.size)}")
                }
            }
            batch.failures[message.id]?.let { ErrorText(it) }
        }
    }
}

@Composable
private fun MessageRow(message: FerryMessage, downloading: Boolean, downloadBusy: Boolean,
                       onDownload: (String, FerryFile) -> Unit,
                       images: Map<String, Bitmap?>, onLoadImage: (FerryMessage.File) -> Unit,
                       favorites: Favorites, onFavorite: (String, Boolean) -> Unit,
                       recalling: Boolean, onRecall: () -> Unit, onEdit: () -> Unit) {
    var confirmingRecall by remember { mutableStateOf(false) }
    if (confirmingRecall) {
        AlertDialog(
            onDismissRequest = { confirmingRecall = false },
            title = { Text("Recall this message?") },
            text = { Text("Remove it from all devices. Copies and downloads already saved will remain.") },
            confirmButton = { TextButton(onClick = { confirmingRecall = false; onRecall() }) { Text("Recall") } },
            dismissButton = { TextButton(onClick = { confirmingRecall = false }) { Text("Cancel") } },
        )
    }
    // Other devices' text reads as plain full-width text; this device's sends sit
    // in a bubble on the right, as in a chat. Attachments keep their own shape.
    val mine = message.isCurrentDevice
    val side = if (mine) Alignment.End else Alignment.Start
    Column(Modifier.fillMaxWidth(), horizontalAlignment = side) {
        Text("${message.senderName} · ${formatTime(message.createdAt)}", maxLines = 1, overflow = TextOverflow.Ellipsis,
             style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (message is FerryMessage.Text) message.editLabel?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
        Spacer(Modifier.height(6.dp))
        Box(Modifier.fillMaxWidth(if (mine) .85f else 1f), contentAlignment = if (mine) Alignment.TopEnd else Alignment.TopStart) {
            when (message) {
                is FerryMessage.Text ->
                    if (mine) {
                        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                            CopyableText(message.text, Modifier.padding(horizontal = 14.dp, vertical = 9.dp))
                        }
                    } else {
                        CopyableText(message.text, Modifier.fillMaxWidth())
                    }
                is FerryMessage.File ->
                    if (message.file.canPreviewInline) {
                        ImageAttachment(message, images[message.id], images.containsKey(message.id),
                                        { onLoadImage(message) }, downloading, downloadBusy, onDownload)
                    } else {
                        FileCard(message, downloading, downloadBusy, onDownload)
                    }
            }
        }
        // The offset puts the outer glyph on the content's edge.
        Row(Modifier.offset(x = if (mine) 9.dp else (-9).dp), verticalAlignment = Alignment.CenterVertically) {
            FavoriteButton(favorites, message.id, recalling, onFavorite)
            if (message is FerryMessage.Text) {
                CopyButton(message.text)
                ActionButton(editIconPaths, "Edit", enabled = !recalling, onClick = onEdit)
            }
            ActionButton(recallIconPaths, if (recalling) "Recalling…" else "Recall", enabled = !recalling) {
                confirmingRecall = true
            }
        }
        favorites.errors[message.id]?.let { ErrorText(it) }
        if (message is FerryMessage.Text) {
            remember(message.text) { firstSiteLink(message.text) }?.let { link ->
                SiteLinkCard(link, Modifier.fillMaxWidth(if (mine) .85f else 1f))
            }
        }
    }
}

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
                     onDownload: (String, FerryFile) -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth().clickable(enabled = !downloadBusy) { onDownload(message.id, message.file) },
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            StrokeIcon(fileIconPaths, MaterialTheme.colorScheme.onSurfaceVariant, size = 24.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(message.file.name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(byteCount(message.file.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(if (downloading) "Saving…" else "Save", style = MaterialTheme.typography.labelLarge)
        }
    }
}

// `resolved` separates "not fetched yet" from "fetched and failed": both hold a
// null bitmap, but only the first should keep showing a placeholder.
@Composable
private fun ImageAttachment(message: FerryMessage.File, bitmap: Bitmap?, resolved: Boolean,
                            onLoad: () -> Unit, downloading: Boolean, downloadBusy: Boolean,
                            onDownload: (String, FerryFile) -> Unit) {
    var viewing by remember(message.id) { mutableStateOf(false) }
    when {
        bitmap != null -> {
            Image(
                bitmap.asImageBitmap(),
                contentDescription = message.file.name,
                contentScale = ContentScale.Fit,
                modifier = Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 320.dp)
                    .clip(RoundedCornerShape(18.dp)).clickable { viewing = true },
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
        resolved -> FileCard(message, downloading, downloadBusy, onDownload)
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
private fun CopyableText(value: String, modifier: Modifier) {
    SelectionContainer {
        Text(value, modifier = modifier, style = MaterialTheme.typography.bodyLarge)
    }
}

// The clipboard is written only from this button. Android 12 and newer show
// the user a toast whenever an app reads the clipboard, so Ferry never reads
// it; putting a message on the clipboard needs no permission and no prompt.
@Composable
private fun CopyButton(value: String) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(value) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(1600)
            copied = false
        }
    }
    ActionButton(if (copied) copiedIconPaths else copyIconPaths, if (copied) "Copied" else "Copy") {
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
    // Paste keeps its single bounded in-memory image; additional picked/dropped files stream.
    // TimelineDropHost handles platform drops before they reach this paste receiver.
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
                        DropdownMenuItem(text = { Text("Export chat") }, onClick = { menuOpen = false; model.openExport() })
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
    val units = arrayOf("B", "KiB", "MiB", "GiB")
    var amount = value.toDouble()
    var unit = 0
    while (amount >= 1024 && unit < units.lastIndex) {
        amount /= 1024
        unit += 1
    }
    return if (unit == 0) "$value B" else String.format(java.util.Locale.ROOT, "%.1f %s", amount, units[unit])
}

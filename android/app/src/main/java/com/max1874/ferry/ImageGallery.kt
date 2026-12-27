package com.max1874.ferry

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope.SlideDirection
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay

/** Opens the originating view's gallery at a message ID. Absent outside a view that lists images. */
internal val LocalGallery = staticCompositionLocalOf<((String) -> Unit)?> { null }

internal fun galleryStep(size: Int, index: Int, delta: Int): Int = if (size < 2) index else (index + delta + size) % size

/**
 * Browse only the eligible images the originating view already lists, in its order; swiping wraps at both
 * ends. The photo has the screen to itself: a tap or a swipe down closes it, and its actions wait at the
 * bottom right. The selected image is always loaded; with automatic previews its two neighbors load only
 * lightweight thumbnails. An original is read only when the user selects that image.
 */
@Composable
internal fun ImageGallery(entries: List<FerryMessage.File>, currentId: String, state: FerryUiState, model: FerryViewModel,
                          save: (String, FerryFile) -> Unit, select: (String) -> Unit, close: () -> Unit) {
    val index = entries.indexOfFirst { it.id == currentId }.takeIf { it >= 0 } ?: return
    val current = entries[index]
    var forward by remember { mutableStateOf(true) }
    val step: (Int) -> Unit = { delta -> forward = delta > 0; select(entries[galleryStep(entries.size, index, delta)].id) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = if (state.display.automaticImages) listOf(index - 1, index, index + 1) else listOf(index)
    val requested = window.map { entries[Math.floorMod(it, entries.size)] }.distinctBy { it.id }
    val retained = listOf(current.id) + requested.filter { it.id != current.id }.map { it.id }
    LaunchedEffect(retained, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val release = model.retainGalleryImages(retained)
            try {
                model.loadFullImage(current)
                requested.filter { it.id != current.id }.forEach { model.loadImage(it, explicitlyRequested = true) }
                awaitCancellation()
            } finally { release() }
        }
    }
    FerryViewerDialog(close) {
        Box(Modifier.fillMaxSize()) {
            AnimatedContent(current, Modifier.fillMaxSize(), contentKey = { it.id }, label = "photo", transitionSpec = {
                val side = if (forward) SlideDirection.Start else SlideDirection.End
                slideIntoContainer(side) togetherWith slideOutOfContainer(side)
            }) { photo ->
                // The model holds one original at a time. This one stays on screen while it slides away.
                var shown by remember { mutableStateOf<Bitmap?>(null) }
                val loaded = state.fullImages[photo.id]
                if (loaded != null) SideEffect { shown = loaded }
                val settled = state.fullImages.containsKey(photo.id)
                // The timeline's small copy stands in until the original is ready.
                val bitmap = if (settled) loaded else shown ?: state.images[photo.id]
                val steps = step.takeIf { entries.size > 1 }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (bitmap != null) ZoomableImage(bitmap, photo.file.name, Modifier.fillMaxSize(), steps, close)
                    else Box(Modifier.fillMaxSize().viewerGestures(step, close).semantics {
                        contentDescription = photo.file.name
                        viewerActions(steps, close)
                    })
                    if (settled && bitmap == null) Text("Could not preview image. Save the original instead.", color = Color.White)
                    else if (!settled && shown == null) SlowLoad()
                }
            }
            ViewerControls(current, "${index + 1} / ${entries.size}".takeIf { entries.size > 1 }, state, model, save, close,
                Modifier.align(Alignment.BottomCenter))
        }
    }
}

/** Appears only when the original takes a moment, so paging on a fast network does not flicker. */
@Composable
private fun SlowLoad() {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(400); visible = true }
    if (visible) Box(Modifier.size(44.dp).background(viewerControl, CircleShape), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = "Loading image" }, color = Color.White, strokeWidth = 2.dp)
    }
}

/** The circles end 20 dp from the side and at least 32 dp from the bottom, above the system's bar. */
@Composable
private fun ViewerControls(message: FerryMessage.File, position: String?, state: FerryUiState, model: FerryViewModel,
                           saveFile: (String, FerryFile) -> Unit, close: () -> Unit, modifier: Modifier) {
    val context = state.messageActionContext
    val copy = state.imageCopy?.takeIf { it.key == message.id }
    val save = state.lastSave?.takeIf { it.messageId == message.id }
    val running = save != null && state.downloadingMessageId == message.id
    val saving = running && save.photo
    val filing = running && !save.photo
    val done = state.savedDownload.takeIf { save != null }
    val saved = done?.photo == true
    var more by remember(message.id) { mutableStateOf(false) }
    val bottom = WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding()
    Column(modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
        .padding(start = 20.dp, end = 16.dp, bottom = maxOf(28.dp, bottom)), horizontalAlignment = Alignment.End) {
        val problem = copy?.takeIf { it.failed }?.text ?: state.downloadError.takeIf { save != null }
        // The buttons themselves show a copy and a photo save; a file's completion banner is behind the viewer.
        (problem ?: done?.takeIf { !it.photo }?.let { "Saved to ${it.folder}" })?.let { note ->
            Text(note, Modifier.padding(end = 4.dp, bottom = 4.dp).background(viewerControl, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 8.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }, color = if (problem != null) MaterialTheme.colorScheme.error else Color.White, style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (position != null) Text(position, color = Color.White.copy(alpha = .8f), style = MaterialTheme.typography.bodyMedium.copy(shadow = Shadow(Color.Black, blurRadius = 6f)))
            Spacer(Modifier.weight(1f))
            if (copyableImages(listOf(message)).isNotEmpty()) ViewerButton(if (copy?.text == "Copied") copiedIconPaths else copyIconPaths,
                copy?.text ?: "Copy image") { model.copyImages(listOf(message), message.id, context) }
            ViewerButton(if (saved) copiedIconPaths else saveIconPaths,
                if (saving) "Cancel saving" else if (saved) "Saved to Photos" else if (model.systemDownloads) "Save to Photos" else "Save file", busy = saving,
                enabled = saving || state.downloadingMessageId == null) {
                if (saving) model.cancelDownload(message.id)
                else if (!saved && !model.saveToPhotos(message)) saveFile(message.id, message.file)
            }
            Box {
                ViewerButton(moreIconPaths, "More", busy = filing) { more = true }
                DropdownMenu(more, { more = false }) {
                    // Below Android 10 the Save button itself opens the system's picker.
                    if (model.systemDownloads) DropdownMenuItem({ Text(if (filing) "Cancel download" else "Save to Files") },
                        { more = false; if (filing) model.cancelDownload(message.id) else saveFile(message.id, message.file) },
                        enabled = filing || state.downloadingMessageId == null, leadingIcon = { ActionMenuIcon(folderIconPaths) })
                    if (model.canForward(message)) DropdownMenuItem({ Text("Forward") }, { more = false; model.beginForward(message, context) },
                        leadingIcon = { ActionMenuIcon(forwardIconPaths) })
                    if (model.canReply(message)) DropdownMenuItem({ Text("Reply") }, { more = false; close(); model.beginReply(message, context) },
                        leadingIcon = { ActionMenuIcon(replyIconPaths) })
                }
            }
        }
    }
}

/** A solid circle that holds over a white photo and a black one, in a 48 dp touch area. */
@Composable
private fun ViewerButton(icon: List<String>, label: String, busy: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(Modifier.size(48.dp).clickable(interaction, null, enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(40.dp).background(if (pressed) viewerControlPressed else viewerControl, CircleShape), contentAlignment = Alignment.Center) {
            if (busy) CircularProgressIndicator(Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
            else StrokeIcon(icon, Color.White.copy(alpha = if (enabled) 1f else .35f), size = 20.dp)
        }
    }
}

@Composable
internal fun GallerySurface(messages: List<FerryMessage>, state: FerryUiState, model: FerryViewModel,
                            save: (String, FerryFile) -> Unit, surface: PreviewSurface = PreviewSurface.Timeline, content: @Composable () -> Unit) {
    var selected by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    val entries = messages.filterIsInstance<FerryMessage.File>().filter { it.file.canPreviewInline }
    selected?.let { id ->
        if (entries.none { it.id == id }) androidx.compose.runtime.SideEffect { selected = null }
        else ImageGallery(entries, id, state, model, save, { selected = it }) { selected = null }
    }
    val viewport = androidx.compose.runtime.remember { androidx.compose.ui.layout.LayoutBoundsHolder() }
    androidx.compose.runtime.CompositionLocalProvider(LocalGallery provides { id: String -> selected = id },
        LocalPreviewViewport provides viewport, LocalPreviewSurface provides surface, content = content)
}

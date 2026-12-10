package com.max1874.ferry

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.abs
import kotlinx.coroutines.awaitCancellation

/** Opens the originating view's gallery at a message ID. Absent outside a view that lists images. */
internal val LocalGallery = staticCompositionLocalOf<((String) -> Unit)?> { null }

internal fun galleryStep(size: Int, index: Int, delta: Int): Int = if (size < 2) index else (index + delta + size) % size

/**
 * Browse only the eligible images the originating view already lists, in its order. Previous and
 * next wrap at both ends; a single image has neither. The selected image is always loaded; with
 * automatic previews its two neighbors load only lightweight thumbnails.
 * An original is read only when the user selects that image.
 */
@Composable
internal fun ImageGallery(entries: List<FerryMessage.File>, currentId: String, state: FerryUiState, model: FerryViewModel,
                          save: (String, FerryFile) -> Unit, select: (String) -> Unit, close: () -> Unit) {
    val index = entries.indexOfFirst { it.id == currentId }.takeIf { it >= 0 } ?: return
    val current = entries[index]
    val step by rememberUpdatedState { delta: Int -> select(entries[galleryStep(entries.size, index, delta)].id) }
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
    val threshold = with(LocalDensity.current) { 72.dp.toPx() }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding().semantics { contentDescription = current.file.name }) {
            val bitmap = state.fullImages[current.id]
            var drag = 0f
            val gestures = Modifier.fillMaxSize().pointerInput(entries.size) {
                detectHorizontalDragGestures(onDragStart = { drag = 0f }, onDragEnd = {
                    if (abs(drag) > threshold) step(if (drag < 0) 1 else -1)
                }) { change, amount -> change.consume(); drag += amount }
            }.clickable(onClickLabel = "Close image viewer", onClick = close)
            Box(gestures, contentAlignment = Alignment.Center) {
                when {
                    bitmap != null -> Image(bitmap.asImageBitmap(), current.file.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    state.fullImages.containsKey(current.id) -> Text("Could not preview image. Save the original instead.", color = Color.White)
                    else -> CircularProgressIndicator(Modifier.size(32.dp).semantics { contentDescription = "Loading image" })
                }
            }
            Row(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("${index + 1} / ${entries.size} · ${current.file.name}", Modifier.weight(1f), color = Color.White,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                TextButton({ save(current.id, current.file) }, enabled = state.downloadingMessageId == null) { Text("Save") }
                TextButton(close) { Text("Close") }
            }
            if (entries.size > 1) {
                FilledTonalIconButton({ step(-1) }, Modifier.align(Alignment.CenterStart).padding(8.dp).size(44.dp)
                    .semantics { contentDescription = "Previous image" }, shape = CircleShape) { Text("❮") }
                FilledTonalIconButton({ step(1) }, Modifier.align(Alignment.CenterEnd).padding(8.dp).size(44.dp)
                    .semantics { contentDescription = "Next image" }, shape = CircleShape) { Text("❯") }
            }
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

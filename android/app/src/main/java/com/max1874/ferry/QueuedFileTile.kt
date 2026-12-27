package com.max1874.ferry

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The files waiting for Send, in upload order, inside the field above the text. */
@Composable
internal fun QueuedFiles(state: FerryUiState, model: FerryViewModel) {
    val list = rememberLazyListState()
    var shown by remember { mutableIntStateOf(state.files.size) }
    LaunchedEffect(state.files.size) {
        if (state.files.size > shown) list.animateScrollToItem(state.files.lastIndex)
        shown = state.files.size
    }
    val sending = state.upload != null
    LaunchedEffect(sending) { if (sending) list.animateScrollToItem(0) } // The file in flight is the first one.
    // A name needs more room at a larger text size; a picture grows with it.
    val side = (132 * LocalDensity.current.fontScale).coerceIn(132f, 200f).dp
    LazyRow(Modifier.fillMaxWidth().padding(top = 8.dp), list, PaddingValues(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items(state.files, key = { it.id }) { entry -> QueuedFileTile(entry, state, model, Modifier.size(side)) }
    }
}

/** A photo or video as the picture itself, a recording that can be played, or any other file by its name. While a
 * Send runs, the tile in flight carries that file's progress. */
@Composable
private fun QueuedFileTile(entry: QueuedFile, state: FerryUiState, model: FerryViewModel, modifier: Modifier) {
    val context = LocalContext.current.applicationContext
    val file = entry.file
    val poster by produceState<Poster?>(null, file) { value = poster(context, file) }
    var menu by remember { mutableStateOf(false) }
    val editable = !state.isSending && !state.preparingFile && state.cameraTicket == null
    val recording = file.droppedFile?.voicePreview
    val shape = RoundedCornerShape(20.dp)
    Box(modifier.semantics(mergeDescendants = false) {}) {
        val picture = poster?.image
        val hold = if (!editable) Modifier else Modifier
            .pointerInput(Unit) { detectTapGestures(onLongPress = { menu = true }) }
            .semantics { onLongClick("More options") { menu = true; true } }
        Surface(Modifier.fillMaxSize().then(if (recording == null) hold else Modifier), shape,
            color = LocalFerryColors.current.queue, contentColor = MaterialTheme.colorScheme.onSurface,
            border = if (picture == null) BorderStroke(1.dp, LocalFerryColors.current.queueOutline) else null) {
            if (picture != null) {
                Image(picture.asImageBitmap(), file.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                poster?.length?.let {
                    Box(contentAlignment = Alignment.BottomStart) {
                        Text("▶ $it", Modifier.padding(8.dp).background(Color.Black.copy(alpha = .5f), CircleShape).padding(horizontal = 7.dp, vertical = 2.dp),
                            color = Color.White, style = MaterialTheme.typography.labelSmall)
                    }
                }
            } else if (recording != null && editable && !state.capturing && state.activePreviewSurface == PreviewSurface.Timeline) {
                RecordingTile(file.name, recording, poster?.length) { menu = true }
            } else TileText(if (recording == null) fileIconPaths else playIconPaths,
                if (recording == null) file.name else poster?.length.orEmpty(),
                if (recording == null) file.size?.let(::byteCount) ?: "Unknown size" else "Voice")
        }
        if (state.isSending && state.upload != null) UploadShade(state.upload.takeIf { entry.id == state.files.first().id }, shape)
        else if (editable) Box(Modifier.align(Alignment.TopEnd).size(48.dp).clip(shape)
            .clickable(role = Role.Button) { model.removeFile(entry.id) }.semantics { contentDescription = "Remove ${file.name}" },
            contentAlignment = Alignment.TopEnd) {
            Box(Modifier.padding(8.dp).size(24.dp).background(Color.Black.copy(alpha = .5f), CircleShape), contentAlignment = Alignment.Center) {
                StrokeIcon(listOf("m5 5 14 14", "M19 5 5 19"), Color.White, size = 12.dp)
            }
        }
        DropdownMenu(menu && editable, { menu = false }) {
            DropdownMenuItem({ Text("Remove") }, { menu = false; model.removeFile(entry.id) }, leadingIcon = { ActionMenuIcon(closeIconPaths) })
            if (state.files.size > 1) DropdownMenuItem({ Text("Remove all") }, { menu = false; model.clearFiles() }, leadingIcon = { ActionMenuIcon(recallIconPaths) })
        }
    }
}

@Composable
internal fun TileText(icon: List<String>, title: String, detail: String, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize().padding(12.dp)) {
        StrokeIcon(icon, MaterialTheme.colorScheme.onSurface, size = 26.dp)
        Spacer(Modifier.weight(1f))
        Text(title, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
        Text(detail, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecordingTile(name: String, descriptor: java.io.FileDescriptor, length: String?, more: () -> Unit) {
    val preview = rememberVoicePreview(descriptor)
    val player = preview.player
    TileText(if (player?.playing == true) pauseIconPaths else playIconPaths,
        if (player?.ready == true) mediaTime(player.position) else length.orEmpty(),
        if (preview.failed) "Can’t play. Tap to retry." else "Voice",
        Modifier.combinedClickable(role = Role.Button, onLongClickLabel = "More options", onLongClick = more, onClick = preview::toggle)
            .semantics { contentDescription = "${if (player?.playing == true) "Pause" else "Play"} $name" })
}

/** [upload] is null on the tiles still waiting. */
@Composable
private fun UploadShade(upload: UploadProgress?, shape: RoundedCornerShape) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (upload == null) .2f else .4f), shape), contentAlignment = Alignment.Center) {
        if (upload == null) return@Box
        val described = Modifier.size(38.dp).semantics { contentDescription = upload.label; liveRegion = LiveRegionMode.Polite }
        val size = upload.size
        if (size == null) CircularProgressIndicator(described, Color.White, 3.5.dp, Color.White.copy(alpha = .3f))
        else CircularProgressIndicator({ if (size > 0) (upload.written.toFloat() / size).coerceIn(0f, 1f) else 0f }, described,
            Color.White, 3.5.dp, Color.White.copy(alpha = .3f), gapSize = 0.dp)
    }
}

private val playIconPaths = listOf("M21.5 12a9.5 9.5 0 1 1-19 0a9.5 9.5 0 1 1 19 0", "M10 8.5l5.5 3.5-5.5 3.5z")
private val pauseIconPaths = listOf("M21.5 12a9.5 9.5 0 1 1-19 0a9.5 9.5 0 1 1 19 0", "M10 9v6", "M14 9v6")

/** What a tile shows of a photo, a video or a recording; a file that cannot be read has none and keeps its name. */
private class Poster(val image: Bitmap?, val length: String? = null)

// Never runInterruptible: interrupting a FileChannel read closes the queued file itself.
private suspend fun poster(context: Context, file: SelectedContent): Poster? = withContext(Dispatchers.IO) {
    try {
        fun open(): InputStream {
            ensureActive() // Removed meanwhile: no further pass over its bytes.
            return file.droppedFile?.peek() ?: file.bytes?.inputStream()
                ?: requireNotNull(context.contentResolver.openInputStream(Uri.parse(file.uri)))
        }
        if (file.mediaType.startsWith("image/")) decodeQueuedPicture(::open)?.let { Poster(it) }
        else if (file.mediaType.startsWith("video/") || file.droppedFile?.voicePreview != null) {
            val media = MediaMetadataRetriever()
            try {
                file.droppedFile?.let { media.setDataSource(it.source()) } ?: media.setDataSource(context, Uri.parse(file.uri))
                val length = media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull()?.let(::mediaTime)
                val frame = if (!file.mediaType.startsWith("video/")) null
                    else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) media.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, QUEUED_PIXELS, QUEUED_PIXELS)
                    else media.getFrameAtTime(0)
                Poster(frame, length)
            } finally { media.release() }
        } else null
    } catch (_: Exception) { null }
}

private const val QUEUED_PIXELS = 720

/** [open] is called again for each pass: the size, the pixels and the orientation. */
internal fun decodeQueuedPicture(open: () -> InputStream): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open().use { BitmapFactory.decodeStream(it, null, options) }
    options.inSampleSize = previewSampleSize(options.outWidth, options.outHeight, QUEUED_PIXELS) ?: return null
    options.inJustDecodeBounds = false
    val decoded = open().use { BitmapFactory.decodeStream(it, null, options) } ?: return null
    return open().use { oriented(it, decoded) }.apply { prepareToDraw() }
}

private fun DroppedFile.source() = object : MediaDataSource() {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) = if (size == 0) 0 else read(position, buffer, offset, size)
    override fun getSize() = size()
    override fun close() = Unit
}

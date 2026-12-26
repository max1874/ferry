package com.max1874.ferry

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID

/** Shown by the row or group the copy was started from: [key] is a message id or a [groupDownloadKey]. */
data class ImageCopyNote(val key: String, val text: String, val busy: Boolean = false, val failed: Boolean = false)

internal const val LEFT_DURING_IMAGE_COPY = "Copying stopped when you left Ferry. Copy again."
private const val MAX_COPIED_IMAGES = 20
private const val MAX_COPIED_BYTES = 128L shl 20

/** The images Copy would take from [members], or none when there are more than one paste should carry. */
internal fun copyableImages(members: List<FerryMessage>): List<FerryMessage.File> =
    members.filterIsInstance<FerryMessage.File>().filter { it.file.canPreviewInline }
        .takeIf { it.size <= MAX_COPIED_IMAGES && it.sumOf { image -> image.file.size } <= MAX_COPIED_BYTES }.orEmpty()

internal fun imageScope(count: Int) = if (count == 1) "image" else "$count images"

/**
 * The clipboard holds content URIs, not pixels, so the copied images stay in this private folder for as long as
 * they can be pasted: until the next copy replaces them or the connection is removed. [publish] puts one clip
 * with all of them on the clipboard; [clipTime] is when the clipboard was last written.
 */
class CopiedImages(cache: File, private val clipTime: () -> Long? = { null }, private val publish: (List<File>) -> Unit) {
    private val root = File(cache, "copied-images")

    /** A copy being collected. Nothing reaches the clipboard, and the previous copy stays, until [commit]. */
    inner class Draft {
        private val folder = File(root, UUID.randomUUID().toString())
        private val files = mutableListOf<File>()
        private val startedAt = clipTime()

        /** Something copied since this copy began, here or in another app, is newer than these images. */
        val superseded get() = clipTime() != startedAt

        fun add(bytes: ByteArray) {
            val (suffix, content) = clipboardImage(bytes)
            if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Could not store the copied image.")
            files += File(folder, "image-${files.size + 1}.$suffix").apply { writeBytes(content) }
        }

        fun commit() {
            publish(files)
            root.listFiles()?.filter { it != folder }?.forEach { it.deleteRecursively() }
        }

        fun discard() { folder.deleteRecursively() }
    }

    fun clear() { root.deleteRecursively() }
}

/** Formats other apps accept keep their bytes; HEIC and the rest become an upright JPEG. */
internal fun clipboardImage(bytes: ByteArray): Pair<String, ByteArray> {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    when (bounds.outMimeType) {
        "image/png" -> return "png" to bytes
        "image/jpeg" -> return "jpg" to bytes
        "image/gif" -> return "gif" to bytes
        "image/webp" -> return "webp" to bytes
    }
    val decoded = decodeInlinePreview(bytes, maxPixel = 4096) ?: throw IOException("This image cannot be copied.")
    return try {
        "jpg" to ByteArrayOutputStream().also {
            if (!decoded.compress(Bitmap.CompressFormat.JPEG, 92, it)) throw IOException("This image cannot be copied.")
        }.toByteArray()
    } finally { decoded.recycle() }
}

class CopiedImageProvider : FileProvider()

/** Reads only the description: no paste notice. Null while another app has focus. */
internal fun Context.clipboardTime(): Long? =
    getSystemService(ClipboardManager::class.java)?.primaryClipDescription?.timestamp

/** One clip item per image. The system lends the app that pastes a read grant for each. */
internal fun Context.putImagesOnClipboard(files: List<File>) {
    val uris = files.map { FileProvider.getUriForFile(this, "$packageName.copied", it) }
    val types = uris.mapNotNull(contentResolver::getType).distinct().toTypedArray()
    val clip = ClipData(ClipDescription("Images from Ferry", types), ClipData.Item(uris.first()))
    uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
    checkNotNull(getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
}

@Composable
internal fun ImageCopyFeedback(key: String, state: FerryUiState) {
    val note = state.imageCopy?.takeIf { it.key == key } ?: return
    if (note.failed) ErrorText(note.text)
    else Text(note.text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.labelSmall)
}

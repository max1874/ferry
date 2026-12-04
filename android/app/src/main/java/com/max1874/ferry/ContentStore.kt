package com.max1874.ferry
import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

/**
 * A picked file is read from [uri] when it is sent. A pasted image carries its
 * [bytes] instead, because its read grant does not last that long, and a
 * dropped file its private disk copy, [droppedFile], for the same reason.
 */
data class SelectedContent(
    val uri: String,
    val name: String,
    val mediaType: String,
    val size: Long?,
    val bytes: ByteArray? = null,
    val droppedFile: DroppedFile? = null,
) {
    fun open(store: ContentStore): InputStream = droppedFile?.open() ?: bytes?.inputStream() ?: store.open(uri)
}

// Clipboard snapshots remain bounded even when the server admits large streamed files.
internal const val MAX_PASTED_IMAGE_BYTES = 16L shl 20

interface ContentStore {
    suspend fun describe(uri: String): SelectedContent
    fun open(uri: String): InputStream
    suspend fun openForDrop(uri: String): InputStream = open(uri)
    fun create(uri: String): OutputStream
    fun delete(uri: String): Boolean

    /**
     * Reads a selection into memory now. The system revokes an app's read
     * grant on a clipboard item as soon as anything else is copied, so a pasted
     * image cannot wait until it is sent.
     */
    suspend fun snapshot(uri: String): SelectedContent {
        val described = describe(uri)
        fun tooLarge(): Nothing = throw FerryApiException(413, "payload_too_large",
            "Images above 16 MiB cannot be pasted. Attach the image from Files instead.")
        if (described.size != null && described.size > MAX_PASTED_IMAGE_BYTES) tooLarge()
        val bytes = try { open(uri).use { input ->
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                currentCoroutineContext().ensureActive()
                if (buffer.size().toLong() + count > MAX_PASTED_IMAGE_BYTES) tooLarge()
                buffer.write(chunk, 0, count)
            }
            buffer.toByteArray()
        } } catch (_: OutOfMemoryError) {
            throw FerryApiException(413, "payload_too_large", "This image is too large to paste. Attach it from Files instead.")
        }
        return described.copy(size = bytes.size.toLong(), bytes = bytes)
    }
}

// Completion is too late: the job cannot finish while a provider call or pipe read is stuck.
@OptIn(InternalCoroutinesApi::class)
internal suspend fun <T> withBlockingCancellation(cancel: () -> Unit, block: suspend () -> T): T {
    val context = currentCoroutineContext()
    val handle = context.job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
        if (cause != null) try { cancel() } catch (error: Exception) { cause.addSuppressed(error) }
    }
    try {
        context.ensureActive()
        return block()
    } catch (error: Exception) {
        context.ensureActive() // A canceled provider or closed pipe may throw an ordinary IO error.
        throw error
    } finally {
        handle.dispose()
    }
}

class AndroidContentStore(private val resolver: ContentResolver) : ContentStore {
    private suspend fun <T> providerCall(block: (CancellationSignal) -> T): T {
        val signal = CancellationSignal()
        return withBlockingCancellation(signal::cancel) { block(signal) }
    }

    override suspend fun describe(uri: String): SelectedContent {
        val value = Uri.parse(uri)
        var name: String? = null
        var size: Long? = null
        providerCall { signal ->
            resolver.query(value, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null, signal)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex)
                    // Some providers report -1 for an unknown size.
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex).takeUnless { it == -1L }
                }
            }
        }
        currentCoroutineContext().ensureActive()
        val displayName = name?.takeIf { it.isNotBlank() } ?: value.lastPathSegment ?: "file"
        val mediaType = resolver.getType(value)?.takeIf(::safeMediaType) ?: "application/octet-stream"
        return SelectedContent(uri, displayName, mediaType, size)
    }

    override fun open(uri: String): InputStream = resolver.openInputStream(Uri.parse(uri))
        ?: throw IllegalArgumentException("The selected file cannot be opened.")

    override suspend fun openForDrop(uri: String): InputStream {
        val descriptor = providerCall { signal -> resolver.openAssetFileDescriptor(Uri.parse(uri), "r", signal) }
            ?: throw IllegalArgumentException("The dropped file cannot be opened.")
        try {
            // The returned stream owns the descriptor, including an asset's offset and length.
            return withBlockingCancellation(descriptor::close) { descriptor.createInputStream() }
        } catch (error: Throwable) {
            descriptor.close()
            throw error
        }
    }

    override fun create(uri: String): OutputStream = resolver.openOutputStream(Uri.parse(uri), "wt")
        ?: throw IllegalArgumentException("The destination file cannot be opened.")

    override fun delete(uri: String): Boolean = runCatching {
        Uri.parse(uri).let { value ->
            if (value.authority == MediaStore.AUTHORITY) resolver.delete(value, null, null) > 0
            else DocumentsContract.deleteDocument(resolver, value)
        }
    }.getOrDefault(false)

    private fun safeMediaType(value: String): Boolean = value.length <= 127 &&
        value.count { it == '/' } == 1 && value.none { it <= ' ' || it == '\u007f' }
}

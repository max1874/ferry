package com.max1874.ferry
import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

/**
 * A picked file is read from [uri] when sent. Clipboard and dropped files keep
 * a private disk snapshot, [droppedFile], because their grants are temporary.
 * [bytes] is reserved for generated in-memory attachments such as pasted text.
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

interface ContentStore {
    suspend fun describe(uri: String): SelectedContent
    fun open(uri: String): InputStream
    suspend fun openForDrop(uri: String): InputStream = open(uri)
    fun create(uri: String): OutputStream
    fun delete(uri: String): Boolean

    /**
     * Preserve a clipboard URI before its grant expires. The unlinked disk snapshot
     * uses the server's transfer bound and never buffers a large photo in memory.
     */
    suspend fun snapshot(uri: String, cacheDir: File, limit: Long): SelectedContent =
        stageDrop(uri, cacheDir, limit)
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

package com.max1874.ferry

import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.FilterInputStream
import java.io.InputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

/** One private disk snapshot, owned by the selected attachment. Only one send can run at once. */
class DroppedFile internal constructor(private val channel: FileChannel, internal val voicePreview: FileDescriptor? = null) : Closeable {
    fun open(): InputStream = object : FilterInputStream(Channels.newInputStream(channel.position(0))) {
        // The selection (not an individual upload attempt) owns the descriptor, including on retry.
        override fun close() = Unit
    }

    /** A second reader with its own place in the file, so showing it never moves the upload's. */
    fun peek(): InputStream = object : InputStream() {
        private var at = 0L
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }
        override fun read(target: ByteArray, offset: Int, length: Int): Int =
            if (length == 0) 0 else read(at, target, offset, length).also { if (it > 0) at += it }
    }.buffered()

    fun read(position: Long, target: ByteArray, offset: Int, length: Int): Int = channel.read(ByteBuffer.wrap(target, offset, length), position)
    fun size(): Long = channel.size()

    override fun close() = channel.close()
}

internal fun directoryType(type: String?) = type == android.provider.DocumentsContract.Document.MIME_TYPE_DIR ||
    type == "inode/directory" || type?.startsWith("vnd.android.cursor.dir/") == true

internal suspend fun ContentStore.stageDrop(uri: String, cacheDir: File, limit: Long = FerryJson.MAX_FILE_BYTES): SelectedContent {
    val metadata = describe(uri)
    require(!directoryType(metadata.mediaType)) { "Drop a file, not a directory." }
    return metadata.diskSnapshot(cacheDir, limit) { openForDrop(uri) }
}

/** [limit]: the server's maximum file size, checked before and while copying so no excess byte reaches the disk. */
internal suspend fun SelectedContent.diskSnapshot(cacheDir: File, limit: Long, source: suspend () -> InputStream): SelectedContent {
    require(limit in 1..FerryJson.MAX_FILE_BYTES)
    checkUploadSize(size, limit, name)
    val context = currentCoroutineContext()
    context.ensureActive()
    val path = Files.createTempFile(cacheDir.toPath(), "ferry-drop-", ".tmp")
    // Unlink before writing any user bytes. Even process death reclaims the disk snapshot;
    // no cleanup sweep can race another activity's live selection.
    val channel = try { FileChannel.open(path, READ, WRITE) } catch (error: IOException) {
        Files.deleteIfExists(path)
        throw error
    }
    var handedOff = false
    try {
        Files.delete(path)
        val total = source().use { input ->
            // A provider pipe may ignore thread interruption. Closing its read end unblocks the copy.
            withBlockingCancellation(input::close) {
                runInterruptible { input.copyUploadTo(Channels.newOutputStream(channel), size, limit, name, context) }
            }
        }
        context.ensureActive()
        return copy(size = total, droppedFile = DroppedFile(channel)).also { handedOff = true }
    } finally {
        if (!handedOff) channel.close()
    }
}

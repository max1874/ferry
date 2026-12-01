package com.max1874.ferry

import java.io.Closeable
import java.io.File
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

/** One private disk snapshot, owned by its queue entry. Only one send can run at once. */
class DroppedFile internal constructor(private val channel: FileChannel) : Closeable {
    fun open(): InputStream = object : FilterInputStream(Channels.newInputStream(channel.position(0))) {
        // The queue entry (not an individual upload attempt) owns the descriptor, including on retry.
        override fun close() = Unit
    }

    override fun close() = channel.close()
}

internal fun directoryType(type: String?) = type == android.provider.DocumentsContract.Document.MIME_TYPE_DIR ||
    type == "inode/directory" || type?.startsWith("vnd.android.cursor.dir/") == true

/**
 * Copies a dropped item while the drag's read grant is held: the grant ends with the drop, long
 * before Send. Checked against the 64 MB limit before and while copying, so no excess byte reaches
 * the disk.
 */
internal suspend fun ContentStore.stageDrop(uri: String, cacheDir: File): SelectedContent {
    val metadata = describe(uri)
    require(!directoryType(metadata.mediaType)) { "Drop a file, not a directory." }
    fun tooLarge(): Nothing = throw FerryApiException(413, "payload_too_large", "Files must be 64 MB or smaller.")
    if (metadata.size != null && metadata.size !in 0..FerryJson.MAX_FILE_BYTES) tooLarge()
    val context = currentCoroutineContext()
    context.ensureActive()
    val path = Files.createTempFile(cacheDir.toPath(), "ferry-drop-", ".tmp")
    // Unlink before writing any user bytes. Even process death reclaims the disk snapshot;
    // no cleanup sweep can race another activity's live queue.
    val channel = try { FileChannel.open(path, READ, WRITE) } catch (error: IOException) {
        Files.deleteIfExists(path)
        throw error
    }
    var handedOff = false
    try {
        Files.delete(path)
        val total = openForDrop(uri).use { input ->
            // A provider pipe may ignore thread interruption. Closing its read end unblocks the copy.
            withBlockingCancellation(input::close) {
                runInterruptible {
                    val chunk = ByteArray(64 * 1024)
                    val buffer = ByteBuffer.wrap(chunk)
                    var copied = 0L
                    while (true) {
                        context.ensureActive()
                        val count = input.read(chunk)
                        if (count < 0) break
                        copied += count
                        if (copied > FerryJson.MAX_FILE_BYTES) tooLarge()
                        buffer.clear()
                        buffer.limit(count)
                        while (buffer.hasRemaining()) channel.write(buffer)
                    }
                    copied
                }
            }
        }
        context.ensureActive()
        require(metadata.size == null || metadata.size == total) { "The dropped file’s size changed. Drop it again." }
        return metadata.copy(size = total, droppedFile = DroppedFile(channel)).also { handedOff = true }
    } finally {
        if (!handedOff) channel.close()
    }
}

package com.max1874.ferry

import android.media.MediaDataSource
import java.io.DataInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Give Android random-access bytes, not a capability URL it could log or redirect. One
 * bounded block amortizes the extractor's small reads; no full-file staging or disk cache. */
internal class PlaybackDataSource(
    private val url: String,
    private val length: Long,
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) : MediaDataSource() {
    private val block = ByteArray(minOf(BLOCK_SIZE.toLong(), length).toInt())
    private var blockStart = -1L
    private val guard = Any()
    @Volatile private var closed = false
    private var pending: HttpURLConnection? = null

    override fun getSize() = length

    @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed) throw IOException("Playback closed")
        require(position >= 0 && offset >= 0 && size >= 0 && size <= buffer.size - offset)
        if (size == 0) return 0
        if (position >= length) return -1
        val count = minOf(size.toLong(), length - position).toInt()
        var written = 0
        while (written < count) {
            val pos = position + written
            val start = pos - pos % BLOCK_SIZE
            val end = minOf(length, start + BLOCK_SIZE)
            if (start != blockStart) fetch(start, end)
            if (closed) throw IOException("Playback closed")
            val from = (pos - start).toInt()
            val n = minOf((end - pos).toInt(), count - written)
            block.copyInto(buffer, offset + written, from, from + n)
            written += n
        }
        return count
    }

    private fun fetch(start: Long, end: Long) {
        blockStart = -1 // Don't reuse a partial block after failure.
        // Transport exceptions (including from URL.openConnection) may contain the URL.
        // Never forward one to the media framework.
        try {
            val connection = open(URL(url))
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 15_000; connection.readTimeout = 15_000
                connection.setRequestProperty("Accept-Encoding", "identity")
                connection.setRequestProperty("Range", "bytes=$start-${end - 1}")
                synchronized(guard) {
                    if (closed) throw IOException("Playback closed")
                    pending = connection
                }
                if (connection.responseCode != 206 || connection.getHeaderField("Content-Range") != "bytes $start-${end - 1}/$length" ||
                    connection.contentLengthLong != end - start) throw IOException("Invalid playback range")
                DataInputStream(connection.inputStream).use { it.readFully(block, 0, (end - start).toInt()) }
                blockStart = start
            } finally {
                synchronized(guard) { pending = null }
                connection.disconnect()
            }
        } catch (_: IOException) { throw IOException("Could not read playback range") }
    }

    // Must be able to interrupt a read without waiting for the decoder's readAt monitor.
    override fun close() {
        val connection = synchronized(guard) { closed = true; pending }
        connection?.disconnect()
    }

    companion object { const val BLOCK_SIZE = 256 * 1024 }
}

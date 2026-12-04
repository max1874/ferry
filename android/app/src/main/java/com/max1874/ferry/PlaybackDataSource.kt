package com.max1874.ferry

import android.media.MediaDataSource
import java.io.DataInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Give Android random-access bytes, not a capability URL it could log or redirect.
 *
 * The extractor never reads a file in one sweep. For an MPEG-4 recording it reads the sample
 * tables in `moov` (usually at the end) before every sample, and it reads audio about a second
 * ahead of video in the interleaved `mdat`. A single cached block therefore thrashed: each switch
 * between those regions re-downloaded a whole block on the extractor's thread, and a
 * non-streaming MediaPlayer source has no buffering state to absorb that, so playback stalled.
 * Keep a small least-recently-used set of blocks instead: bounded memory, no disk cache and no
 * full-file staging. */
internal class PlaybackDataSource(
    private val url: String,
    private val length: Long,
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) : MediaDataSource() {
    // Access-ordered: the eldest entry is the least recently read block.
    private val blocks = object : LinkedHashMap<Long, ByteArray>(CACHED_BLOCKS + 1, 1f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>) = size > CACHED_BLOCKS
    }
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
            val block = blocks[start] ?: fetch(start, end).also { blocks[start] = it }
            if (closed) throw IOException("Playback closed")
            val from = (pos - start).toInt()
            val n = minOf((end - pos).toInt(), count - written)
            block.copyInto(buffer, offset + written, from, from + n)
            written += n
        }
        return count
    }

    private fun fetch(start: Long, end: Long): ByteArray {
        // Transport exceptions (including from URL.openConnection) may contain the URL.
        // Never forward one to the media framework.
        try {
            val connection = open(URL(url))
            var reusable = false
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
                val block = ByteArray((end - start).toInt())
                DataInputStream(connection.inputStream).use { it.readFully(block) }
                // A fully read and closed body returns its socket to the pool, so the next
                // range skips a new TCP handshake. Only a failed exchange is torn down.
                reusable = true
                return block
            } finally {
                synchronized(guard) { pending = null }
                if (!reusable || closed) connection.disconnect()
            }
        } catch (_: IOException) { throw IOException("Could not read playback range") }
    }

    // Must be able to interrupt a read without waiting for the decoder's readAt monitor.
    override fun close() {
        val connection = synchronized(guard) { closed = true; pending }
        connection?.disconnect()
    }

    companion object {
        const val BLOCK_SIZE = 256 * 1024
        /** 2 MiB per open player: the sample tables, the audio and video read positions and recent seeks. */
        const val CACHED_BLOCKS = 8
    }
}

package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PlaybackMediaTest {
    @Test fun thePlayControlStaysInOneSlotFromPlayThroughOpeningToPause() {
        // Every phase of one session maps to the same end-of-bar control; only its content changes.
        assertEquals(PlaySlot.Play, playSlot(active = false, ready = false, playing = false))
        assertEquals(PlaySlot.Play, playSlot(active = false, ready = true, playing = true)) // another row's player is not this one
        assertEquals(PlaySlot.Opening, playSlot(active = true, ready = false, playing = false))
        assertEquals(PlaySlot.Pause, playSlot(active = true, ready = true, playing = true))
        assertEquals(PlaySlot.Resume, playSlot(active = true, ready = true, playing = false))
        assertEquals("Play audio: song.mp3", PlaySlot.Play.description(PlaybackKind.Audio, "song.mp3"))
        assertEquals("Play video: clip.mp4", PlaySlot.Play.description(PlaybackKind.Video, "clip.mp4"))
        assertEquals("Opening video: clip.mp4", PlaySlot.Opening.description(PlaybackKind.Video, "clip.mp4"))
        assertEquals("Pause clip.mp4", PlaySlot.Pause.description(PlaybackKind.Video, "clip.mp4"))
        assertEquals("Play clip.mp4", PlaySlot.Resume.description(PlaybackKind.Video, "clip.mp4"))
    }

    @Test fun thePlayControlDrawsATriangleThenASpinnerThenPauseBarsWithNoLabel() {
        assertEquals(PlayGlyph.Play, PlaySlot.Play.glyph)
        assertEquals(PlayGlyph.Spinner, PlaySlot.Opening.glyph)
        assertEquals(PlayGlyph.Pause, PlaySlot.Pause.glyph)
        assertEquals(PlayGlyph.Play, PlaySlot.Resume.glyph) // paused: Play again, same slot
    }

    @Test fun aReturningVideoPictureResumesWhereTheSoundIsNotAtThePreviousKeyframe() {
        // Model of Android's player: a new surface seeks to the previous sync frame (here the start of the clip).
        var clock = 12_345; val calls = mutableListOf<String>()
        reattach("surface", { calls += "position"; clock }, { calls += "set $it"; clock = 0 }) { calls += "seek $it"; clock = it.toInt() }
        assertEquals(listOf("position", "set surface", "seek 12345"), calls)
        assertEquals(12_345, clock)
    }

    @Test fun offersInlinePlaybackOnlyForSupportedAttachmentTypes() {
        val file = FerryFile("unnamed", "application/octet-stream", FerryJson.MAX_FILE_BYTES, "unused")
        val types = mapOf(PlaybackKind.Audio to "audio/mp4 audio/mpeg audio/aac audio/wav audio/ogg audio/flac audio/webm audio/m4a audio/x-m4a audio/mp3 audio/x-mp3 audio/x-aac audio/wave audio/x-wav audio/vnd.wave audio/opus audio/x-flac",
            PlaybackKind.Video to "video/mp4 video/x-m4v video/webm video/ogg video/quicktime")
        for ((kind, values) in types) for (type in values.split(' ')) assertEquals(type, kind, file.copy(mediaType = "${type.uppercase()}; codecs=custom").playbackKind)
        for ((kind, values) in mapOf(PlaybackKind.Audio to "mp3 m4a aac wav ogg oga opus flac weba", PlaybackKind.Video to "mp4 m4v webm ogv mov qt")) {
            for (ext in values.split(' ')) assertEquals(ext, kind, file.copy(name = "test.${ext.uppercase()}").playbackKind)
        }
        for (type in listOf("application/octet-stream", "video/mp4", "audio/mp4")) assertNull(file.copy(name = "clip.MKV", mediaType = type).playbackKind)
        for (type in listOf("video/matroska", "video/x-matroska")) assertNull(file.copy(mediaType = type).playbackKind)
        for (other in listOf(file, file.copy(name = "mp4"), file.copy(name = "x.mp4.exe"), file.copy(name = "page.mp4", mediaType = "text/html"),
            file.copy(name = "x.ogg", mediaType = "audio/unknown"), file.copy(name = "empty.mp3", size = 0))) assertNull(other.playbackKind)
    }

    private val url = URL("https://ferry.invalid:42817/api/v1/downloads/${"A".repeat(43)}?play=1")
    private val length = PlaybackDataSource.BLOCK_SIZE + 10
    private fun byteAt(p: Int) = ((p * 7) % 251).toByte()
    private open inner class RangeConnection(private val fileLength: Int = length) : HttpURLConnection(url) {
        val start get() = getRequestProperty("Range").substringAfter('=').substringBefore('-').toInt()
        val end get() = getRequestProperty("Range").substringAfter('-').toInt()
        var disconnected = false
        override fun getHeaderField(name: String) = if (name == "Content-Range") "bytes $start-$end/$fileLength" else null
        override fun getContentLengthLong() = (end - start + 1).toLong()
        override fun getInputStream() = ByteArrayInputStream(ByteArray(end - start + 1) { byteAt(it + start) })
        override fun getResponseCode() = 206
        override fun connect() = Unit
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
    }

    @Test fun nativeReaderSeeksBothWaysReusesCachedBlocksAndNeverSendsABearerOrFollowsRedirects() {
        val calls = mutableListOf<RangeConnection>()
        val reader = PlaybackDataSource(url.toString(), length.toLong()) { assertEquals(url.toString(), it.toString()); RangeConnection().also(calls::add) }
        assertTrue(calls.isEmpty()); assertEquals(length.toLong(), reader.size)
        val buffer = ByteArray(12)
        for (p in listOf(2, 80, PlaybackDataSource.BLOCK_SIZE - 2, length - 3, 0)) {
            val n = minOf(length - p, 7)
            assertEquals(n, reader.readAt(p.toLong(), buffer, 1, 7)); assertArrayEquals(ByteArray(n) { byteAt(p + it) }, buffer.copyOfRange(1, 1 + n))
        }
        assertEquals(0, reader.readAt(length.toLong(), buffer, 0, 0)); assertEquals(-1, reader.readAt(length.toLong(), buffer, 0, 1))
        // Seeking back to the first block reuses it instead of downloading it again.
        assertEquals(listOf(0, PlaybackDataSource.BLOCK_SIZE), calls.map { it.start })
        for (c in calls) {
            assertEquals("GET", c.requestMethod); assertNull(c.getRequestProperty("Authorization")); assertEquals("identity", c.getRequestProperty("Accept-Encoding"))
            // A completed body keeps its pooled connection; only failures are torn down.
            assertFalse(c.instanceFollowRedirects); assertFalse(c.useCaches); assertFalse(c.disconnected)
        }
        reader.close(); assertThrows(IOException::class.java) { reader.readAt(0, buffer, 0, 1) }; assertEquals(2, calls.size)
    }

    @Test fun cacheKeepsActiveRegionsAndEvictsTheLeastRecentlyReadBlock() {
        val blockSize = PlaybackDataSource.BLOCK_SIZE
        val capacity = PlaybackDataSource.CACHED_BLOCKS
        val fileLength = blockSize * (capacity + 1)
        val calls = mutableListOf<RangeConnection>()
        PlaybackDataSource(url.toString(), fileLength.toLong()) { RangeConnection(fileLength).also(calls::add) }.use { reader ->
            fun read(block: Int) {
                val position = block * blockSize
                val buffer = ByteArray(1)
                assertEquals(1, reader.readAt(position.toLong(), buffer, 0, 1))
                assertEquals(byteAt(position), buffer[0])
            }
            for (block in 0 until capacity) read(block)
            read(0)
            read(capacity - 1)
            assertEquals(capacity, calls.size) // Alternating regions reuse the cached ranges.
            read(capacity)
            read(0)
            assertEquals(capacity + 1, calls.size) // The recently read first block survived eviction.
            read(1)
            assertEquals((0..capacity).map { it * blockSize } + blockSize, calls.map { it.start })
        }
    }

    @Test fun invalidOrExpiredRangeNeverSuppliesMediaBytesOrExposesTheTicketInTheError() {
        for (fault in listOf("redirect", "expired", "not partial", "wrong range", "wrong length", "short", "transport")) {
            val c = object : RangeConnection() {
                override fun getResponseCode() = when (fault) { "redirect" -> 302; "expired" -> 404; "not partial" -> 200; else -> 206 }
                override fun getHeaderField(name: String) = if (fault == "wrong range") "bytes 2-5/6" else super.getHeaderField(name)
                override fun getContentLengthLong() = if (fault == "wrong length") 7L else super.getContentLengthLong()
                override fun getInputStream() = when (fault) { "short" -> byteArrayOf(42).inputStream(); "transport" -> throw IOException(url.toString()); else -> super.getInputStream() }
            }
            PlaybackDataSource(url.toString(), length.toLong()) { c }.use { reader ->
                val buffer = ByteArray(4)
                val error = assertThrows(IOException::class.java) { reader.readAt(0, buffer, 0, 4) }
                assertFalse(error.toString().contains(url.path)); assertNull(error.cause); assertArrayEquals(ByteArray(4), buffer); assertTrue(c.disconnected)
            }
        }
    }

    @Test fun closingInterruptsAnOutstandingReadAndDoesNotReopen() = runBlocking {
        val started = CountDownLatch(1); val closed = CountDownLatch(1)
        val c = object : RangeConnection() {
            override fun getResponseCode(): Int { started.countDown(); check(closed.await(2, TimeUnit.SECONDS)); throw IOException("interrupted") }
            override fun disconnect() { closed.countDown(); super.disconnect() }
        }
        val reader = PlaybackDataSource(url.toString(), length.toLong()) { c }
        val pending = async(Dispatchers.IO) { runCatching { reader.readAt(0, ByteArray(4), 0, 4) } }
        assertTrue(started.await(2, TimeUnit.SECONDS)); reader.close(); assertTrue(pending.await().exceptionOrNull() is IOException)
    }
}

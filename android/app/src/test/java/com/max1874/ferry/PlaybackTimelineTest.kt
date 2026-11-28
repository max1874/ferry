package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Model of Android's MPEG-4 extractor reading a phone recording through [PlaybackDataSource].
 *
 * A JVM test cannot run the platform decoder. It replays the extractor's real access pattern
 * instead: the sample tables live in `moov` at the end of the file and are read lazily per sample,
 * audio is read about 1.4 s ahead of presentation (64 buffers) and video about 0.27 s ahead
 * (8 frames), from interleaved one-second chunks. Every range costs simulated LAN time. A sample
 * that arrives after its presentation deadline stalls the playback clock, exactly as a non-streaming
 * MediaPlayer source does, so the test measures whether playback time keeps advancing in real time.
 */
class PlaybackTimelineTest {
    private val url = "http://ferry.invalid:42817/api/v1/downloads/${"B".repeat(43)}?play=1"
    private fun byteAt(p: Long) = ((p * 7) % 251).toByte()

    private class Sample(val ts: Double, val ahead: Double, val table: Long, val data: Long, val size: Int)

    private val seconds = 10
    private val videoRate = 30; private val videoBytes = 20_000
    private val audioRate = 47; private val audioBytes = 400
    private val samples: List<Sample>
    private val length: Long

    init {
        val mdat = 4096L
        var offset = mdat
        val video = mutableListOf<Pair<Double, Long>>(); val audio = mutableListOf<Pair<Double, Long>>()
        for (s in 0 until seconds) {
            repeat(videoRate) { video += (s + it.toDouble() / videoRate) to offset; offset += videoBytes }
            repeat(audioRate) { audio += (s + it.toDouble() / audioRate) to offset; offset += audioBytes }
        }
        val videoTable = offset; val audioTable = videoTable + 4L * video.size + 4096
        length = audioTable + 4L * audio.size + 64 * 1024
        samples = (video.mapIndexed { i, (ts, at) -> Sample(ts, 8.0 / videoRate, videoTable + 4L * i, at, videoBytes) } +
            audio.mapIndexed { i, (ts, at) -> Sample(ts, 64.0 / audioRate, audioTable + 4L * i, at, audioBytes) })
            .sortedBy { it.ts - it.ahead }
    }

    /** Simulated LAN: 4 ms per request plus 4 MiB/s, advancing a virtual clock instead of sleeping. */
    private inner class Network {
        var clock = 0.0; var requests = 0; var bytes = 0L
        fun open(target: URL): HttpURLConnection = object : HttpURLConnection(target) {
            private val start get() = getRequestProperty("Range").substringAfter('=').substringBefore('-').toLong()
            private val end get() = getRequestProperty("Range").substringAfter('-').toLong()
            override fun getResponseCode() = 206
            override fun getHeaderField(name: String) = if (name == "Content-Range") "bytes $start-$end/$length" else null
            override fun getContentLengthLong() = end - start + 1
            override fun getInputStream(): InputStream {
                val n = (end - start + 1).toInt()
                requests++; bytes += n; clock += 0.004 + n / (4.0 * 1024 * 1024)
                return ByteArrayInputStream(ByteArray(n) { byteAt(start + it) })
            }
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
        }
    }

    /** Plays samples whose presentation time is in [from, to). Returns the seconds the playback clock stood still. */
    private fun play(reader: PlaybackDataSource, net: Network, from: Double, to: Double): Double {
        val startup = 0.5 // Prebuffer budget after Play or a seek, before the clock starts.
        val origin = net.clock + startup
        var stall = 0.0
        val buffer = ByteArray(64 * 1024)
        for (sample in samples.filter { it.ts >= from && it.ts < to }) {
            // The player asks for a sample only once its buffer has room for it.
            val requested = origin + stall + (sample.ts - from) - sample.ahead
            if (net.clock < requested) net.clock = requested
            assertEquals(4, reader.readAt(sample.table, buffer, 0, 4))
            assertArrayEquals(ByteArray(4) { byteAt(sample.table + it) }, buffer.copyOf(4))
            assertEquals(sample.size, reader.readAt(sample.data, buffer, 0, sample.size))
            assertArrayEquals(ByteArray(sample.size) { byteAt(sample.data + it) }, buffer.copyOf(sample.size))
            val deadline = origin + stall + (sample.ts - from)
            if (net.clock > deadline) stall += net.clock - deadline
        }
        return stall
    }

    @Test fun playbackTimeAdvancesInRealTimeAndSeeksBothWays() {
        val net = Network()
        PlaybackDataSource(url, length, net::open).use { reader ->
            val began = net.clock
            val firstPass = play(reader, net, 0.0, seconds.toDouble())
            // Ten seconds of media must take about ten seconds of wall time, not minutes.
            assertTrue("Playback stalled for $firstPass s", firstPass < 0.25)
            assertTrue("Ten seconds took ${net.clock - began} s", net.clock - began < seconds + 0.75)
            assertTrue("Fetched ${net.bytes} bytes for a $length-byte file", net.bytes < 2 * length)

            val back = play(reader, net, 2.0, 5.0)
            assertTrue("Backward seek stalled for $back s", back < 0.25)
            val forward = play(reader, net, 7.0, 9.5)
            assertTrue("Forward seek stalled for $forward s", forward < 0.25)
        }
    }

    @Test fun cacheStaysBoundedForAFileLargerThanItsBudget() {
        val net = Network()
        PlaybackDataSource(url, length, net::open).use { reader ->
            play(reader, net, 0.0, seconds.toDouble())
            val before = net.requests
            // Revisit the opening second after the whole file streamed: its blocks were evicted.
            play(reader, net, 0.0, 1.0)
            assertTrue(net.requests > before)
            assertTrue(PlaybackDataSource.BLOCK_SIZE.toLong() * PlaybackDataSource.CACHED_BLOCKS < length)
        }
    }
}

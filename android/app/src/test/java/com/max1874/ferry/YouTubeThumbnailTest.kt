package com.max1874.ferry

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class YouTubeThumbnailTest {
    private val video = SiteLink.YouTube("jNQXAC9IVRw")
    private val jpegHeader = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())

    @Test fun optedOutHasNoNetworkUntilTapAndOnlyOneCredentialFreeCdnRequest() = runBlocking {
        val connection = Response(body = jpegHeader.inputStream())
        val urls = mutableListOf<String>()
        val loader = YouTubeThumbnail(open = { url -> urls.add(url.toString()); connection })
        val request = CardRequest(this) { loader.jpeg(video) }
        request.activate(automatic = false)
        yield()
        assertEquals(CardState.Idle, request.state.value)
        assertTrue(urls.isEmpty())
        request.load()
        request.load()
        // The transport uses real IO; await its completion rather than advancing virtual time.
        val result = request.state.first { it != CardState.Loading }
        assertArrayEquals(jpegHeader, (result as CardState.Ready).value)
        assertEquals(listOf("https://i.ytimg.com/vi/jNQXAC9IVRw/hqdefault.jpg"), urls)
        assertEquals("GET", connection.requestMethod)
        assertEquals(setOf("Accept", "Accept-Encoding", "User-Agent"), connection.requestProperties.keys)
        assertEquals("image/jpeg", connection.getRequestProperty("Accept"))
        assertFalse(connection.instanceFollowRedirects)
        assertFalse(connection.useCaches)
        assertTrue(connection.connectTimeout in 1..8_000 && connection.readTimeout in 1..8_000)
        assertTrue(connection.closed)
        request.release()
        assertEquals(CardState.Idle, request.state.value)
    }

    @Test fun rejectsRedirectsBadTypesOversizedClaimsAndOverlongStreams() {
        for (response in listOf(Response(status = 302), Response(type = "text/html"), Response(length = YouTubeThumbnail.MAX_BYTES + 1L),
            Response(body = GeneratedBytes(YouTubeThumbnail.MAX_BYTES + 1L)), Response(body = "not JPEG".byteInputStream()))) {
            var requests = 0
            val loader = YouTubeThumbnail(open = { requests++; response })
            assertThrows(IOException::class.java) { runBlocking { loader.jpeg(video) } }
            assertEquals(1, requests)
            assertTrue(response.closed)
        }
        assertTrue(YouTubeThumbnail.validBounds("image/jpeg", 480, 360))
        assertFalse(YouTubeThumbnail.validBounds("image/gif", 480, 360))
        assertFalse(YouTubeThumbnail.validBounds("image/jpeg", 1025, 10))
        assertFalse(YouTubeThumbnail.validBounds("image/jpeg", -1, -1))
    }

    @Test fun totalDeadlineDisconnectsStalledRead() = runTest {
        val entered = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val response = object : Response(body = object : InputStream() {
            override fun read(): Int {
                entered.countDown()
                check(disconnected.await(3, TimeUnit.SECONDS)) { "Read wasn't canceled" }
                return -1
            }
        }) {
            override fun disconnect() { super.disconnect(); disconnected.countDown() }
        }
        val loader = YouTubeThumbnail(open = { response })
        val fetch = async { runCatching { loader.jpeg(video) }.exceptionOrNull() }
        runCurrent()
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        advanceTimeBy(8_001)
        assertTrue(fetch.await() is IOException)
        assertTrue(response.closed)
    }

    @Test fun defaultStartsOnlyOnActivationAndNeverDuplicatesAnInFlightOrReadyRequest() = runTest {
        var calls = 0
        val request = CardRequest(this) { ++calls }
        request.load(); runCurrent(); assertEquals(0, calls)
        repeat(3) { request.activate(DisplayOptions().automaticYouTubeThumbnails) }
        runCurrent(); assertEquals(CardState.Ready(1), request.state.value)
        request.activate(true); runCurrent(); assertEquals(1, calls)
        request.release(); request.load(); runCurrent(); assertEquals(CardState.Idle, request.state.value)
        request.activate(true); runCurrent(); assertEquals(CardState.Ready(2), request.state.value)
    }

    @Test fun retriesOnlyOnAnotherTapAndDiscardsLateResultsFromReleasedCards() = runTest {
        lateinit var late: Continuation<Int>
        var calls = 0
        val request = CardRequest(this) {
            if (++calls == 1) throw IOException("offline")
            if (calls == 2) suspendCoroutine { late = it } else 3
        }
        request.activate(true)
        runCurrent()
        assertEquals(CardState.Failed, request.state.value)
        request.release(); request.activate(true); runCurrent()
        assertEquals(CardState.Failed, request.state.value); assertEquals(1, calls)
        request.load()
        runCurrent()
        request.release()
        request.load(); runCurrent(); assertEquals(2, calls)
        request.activate(true)
        runCurrent()
        late.resume(2)
        runCurrent()
        assertEquals(CardState.Ready(3), request.state.value)
    }

    private open class Response(private val status: Int = 200, private val type: String = "image/jpeg",
        private val length: Long = -1, private val body: InputStream = byteArrayOf().inputStream()) : HttpURLConnection(URL("https://i.ytimg.com/")) {
        var closed = false
        override fun connect() = Unit
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getContentType() = type
        override fun getContentLengthLong() = length
        override fun getInputStream() = body
    }
}

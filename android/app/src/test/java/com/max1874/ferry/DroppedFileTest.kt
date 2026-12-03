package com.max1874.ferry

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DroppedFileTest {
    @get:Rule val temp = TemporaryFolder()
    private val uri = "content://provider/document/1"

    @Test fun directoryAndKnownOversizeAreRejectedWithoutOpeningTheProvider() = runTest {
        for ((type, size) in listOf("vnd.android.document/directory" to null, "inode/directory" to null,
            "application/octet-stream" to FerryJson.MAX_FILE_BYTES + 1)) {
            val store = Source(type, size) { error("must not open") }
            val error = runCatching { store.stageDrop(uri, temp.root) }.exceptionOrNull()
            if (size == null) assertTrue(error is IllegalArgumentException)
            else assertEquals(413, (error as FerryApiException).status)
        }
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun unknownSizeAdmitsTheExactLimitAndRejectsOneByteMore() = runTest {
        val limit = 128L * 1024
        val store = Source("application/octet-stream", null) { Zeros(limit) }
        store.stageDrop(uri, temp.root, limit).droppedFile!!.use { assertTrue(temp.root.listFiles()!!.isEmpty()) }
        val over = Source("application/octet-stream", null) { Zeros(limit + 1) }
        assertEquals(413, (runCatching { over.stageDrop(uri, temp.root, limit) }.exceptionOrNull() as FerryApiException).status)
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun cancelClosesAStalledDropPipeEvenWhenItsReadIgnoresThreadInterrupts() = runBlocking {
        val enteredRead = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val store = Source("application/octet-stream", null) {
            object : InputStream() {
                override fun read(): Int {
                    enteredRead.countDown()
                    while (closed.count > 0) {
                        try { closed.await() } catch (_: InterruptedException) { /* Only close unblocks this provider. */ }
                    }
                    throw IOException("Pipe closed")
                }
                override fun close() = closed.countDown()
            }
        }
        val job = launch(Dispatchers.IO) { store.stageDrop(uri, temp.root).droppedFile!!.use { fail("Canceled drop was staged") } }
        try {
            assertTrue(enteredRead.await(2, TimeUnit.SECONDS))
            job.cancel()
            assertTrue(closed.await(2, TimeUnit.SECONDS))
            withTimeout(2_000) { job.join() }
            assertTrue(job.isCancelled)
            assertTrue(temp.root.listFiles()!!.isEmpty())
        } finally {
            closed.countDown() // Bound the regression test even if a broken implementation never closes the stream.
        }
    }

    @Test fun truncatedSourceIsNotOfferedForSend() = runTest {
        val store = Source("text/plain", 3L) { byteArrayOf(1, 2).inputStream() }
        assertTrue(runCatching { store.stageDrop(uri, temp.root) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun snapshotIsUnlinkedAndEachUploadReadsTheExactBytesFromTheBeginning() = runTest {
        val bytes = byteArrayOf(0, -1, 4, 0, 8)
        var opens = 0
        val store = Source("application/octet-stream", null) {
            check(opens++ == 0)
            bytes.inputStream()
        }
        val selected = store.stageDrop(uri, temp.root)
        selected.droppedFile!!.use {
            assertTrue(temp.root.listFiles()!!.isEmpty())
            assertNull(selected.bytes)
            assertEquals(bytes.size.toLong(), selected.size)
            repeat(2) { assertArrayEquals(bytes, selected.open(store).use { it.readBytes() }) }
        }
    }

    private class Source(val type: String, val size: Long?, val input: () -> InputStream) : ContentStore {
        override suspend fun describe(uri: String) = SelectedContent(uri, "file", type, size)
        override fun open(uri: String) = input()
        override fun create(uri: String) = error("not a destination")
        override fun delete(uri: String) = error("must never delete source")
    }

    /** [length] zero bytes without holding them in memory. */
    private class Zeros(private var length: Long) : InputStream() {
        override fun read(): Int = if (length-- > 0) 0 else -1
        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            if (length <= 0) return -1
            val read = minOf(count.toLong(), length).toInt()
            buffer.fill(0, offset, offset + read)
            length -= read
            return read
        }
    }
}

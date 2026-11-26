package com.max1874.ferry

import java.io.InputStream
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

    @Test fun oversizedStreamWithUnknownSizeIsBoundedAndLeavesNoPartialFile() = runTest {
        var remaining = FerryJson.MAX_FILE_BYTES + 1
        val store = Source("application/octet-stream", null) {
            object : InputStream() {
                override fun read(): Int = error("expected buffered reads")
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    assertTrue(length <= 64 * 1024)
                    val count = minOf(remaining, length.toLong()).toInt()
                    remaining -= count
                    return if (count == 0) -1 else count
                }
            }
        }
        val error = runCatching { store.stageDrop(uri, temp.root) }.exceptionOrNull()
        assertEquals(413, (error as FerryApiException).status)
        assertTrue(temp.root.listFiles()!!.isEmpty())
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
}

package com.max1874.ferry

import java.io.ByteArrayOutputStream
import kotlin.coroutines.EmptyCoroutineContext
import org.junit.Assert.*
import org.junit.Test

class FileTransferTest {
    @Test fun exactSizeStreamsAndChangedMetadataNeverWritesExtraBytes() {
        val source = byteArrayOf(1, 2, 3)
        val exact = ByteArrayOutputStream()
        assertEquals(3, source.inputStream().copyUploadTo(exact, 3, 3, "test", EmptyCoroutineContext))
        assertArrayEquals(source, exact.toByteArray())
        val oversized = ByteArrayOutputStream()
        assertThrows(FerryApiException::class.java) {
            source.inputStream().copyUploadTo(oversized, null, 2, "test", EmptyCoroutineContext)
        }
        assertEquals(0, oversized.size())
        assertThrows(IllegalArgumentException::class.java) {
            source.inputStream().copyUploadTo(ByteArrayOutputStream(), 4, 8, "test", EmptyCoroutineContext)
        }
    }

    @Test fun theTimelineImageCeilingDoesNotIncreaseTheProfilePhotoReadLimit() {
        val input = object : java.io.InputStream() {
            var remaining = (8L shl 20) + 1
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (remaining <= 0) return -1
                val count = minOf(remaining, length.toLong()).toInt()
                java.util.Arrays.fill(buffer, offset, offset + count, 0)
                remaining -= count
                return count
            }
        }
        val error = assertThrows(IllegalArgumentException::class.java) { headerPhotoSource(input) }
        assertTrue(error.message!!.contains("8 MiB"))
    }

    @Test fun fileLimitUsesExactBytesAndPreviewDimensionsAreBounded() {
        for (bytes in listOf(1L, 1536L, 536870913L, FerryFileLimit.MAX_BYTES)) {
            val (text, unit) = FileLimitFormat.editable(bytes)
            assertEquals(bytes, FileLimitFormat.parse(text, unit))
        }
        assertEquals(1536L, FileLimitFormat.parse("1.5", FileLimitFormat.SizeUnit.KB))
        assertNull(FileLimitFormat.parse("56.1", FileLimitFormat.SizeUnit.GB))
        assertNull(FileLimitFormat.parse("1e9", FileLimitFormat.SizeUnit.B))
        assertNull(previewSampleSize(10000, 10000))
        assertNull(previewSampleSize(0, 1))
        assertEquals(4, previewSampleSize(6000, 4000))
    }
}

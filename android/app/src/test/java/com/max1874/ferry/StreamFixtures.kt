package com.max1874.ferry

import java.io.InputStream
import java.io.OutputStream

// Exercise real byte counts without allocating a fixture or writing half a GiB to disk.
internal class GeneratedBytes(private var remaining: Long) : InputStream() {
    override fun read(): Int = error("expected buffered reads")
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        check(length <= 256 * 1024)
        if (remaining == 0L) return -1
        val count = minOf(remaining, length.toLong()).toInt()
        remaining -= count
        return count // Callers inspect only the count, not the contents.
    }
}

internal class CountingSink : OutputStream() {
    var count = 0L
        private set
    override fun write(value: Int) { count++ }
    override fun write(bytes: ByteArray, offset: Int, length: Int) { count += length }
}

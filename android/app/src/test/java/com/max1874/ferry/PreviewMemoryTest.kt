package com.max1874.ferry

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreviewMemoryTest {
    private val row = FerryMessage.Text("a".repeat(32), 1, "Desk", DeviceKind.MAC, "2026-01-01T09:18:00Z", "https://example.org/")

    @Test fun boundBothRasterBytesAndNegativeEntriesAndNeverShareAcrossMembersOrEdits() = runTest {
        val memory = PreviewMemory<Int> { it }
        val large = 5 * 1024 * 1024
        var calls = 0
        suspend fun load(m: FerryMessage.Text, fail: Boolean = false) = memory.load(m, row.text, { true }) {
            calls++; if (fail) error("no metadata"); large
        }
        assertEquals(large, load(row)); assertEquals(large, load(row)); assertEquals(1, calls)
        val edited = row.copy(editSequence = 1); assertEquals(large, load(edited)); assertEquals(2, calls)
        assertEquals(large, load(row)); assertEquals(3, calls) // Previous 5 MiB raster was evicted.
        repeat(96) { assertNull(load(row.copy(id = it.toString()), true)) }
        assertNull(load(row.copy(id = "95"), true)); assertEquals(99, calls)
        assertEquals(large, load(row)); assertEquals(100, calls) // Entry bound, even without images.
        memory.forget(row.id); assertNull(load(row, true)); memory.clear(); assertEquals(large, load(row)); assertEquals(102, calls)
    }
}

package com.max1874.ferry

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

class TimelineRowsTest {
    private fun id(n: Int) = "%032x".format(n)
    private fun text(n: Int) = FerryMessage.Text(id(n), n.toLong(), "Phone", DeviceKind.ANDROID, "2026-11-28T10:05:00Z", "hello $n")
    private fun file(n: Int, batch: String? = null) = FerryMessage.File(id(n), n.toLong(), "Phone", DeviceKind.ANDROID,
        "2026-11-28T10:05:00Z", FerryFile("p$n.jpg", "image/jpeg", 1_000, "/api/v1/files/${id(n)}"), batchId = batch)

    @Test fun contentTypesSeparateTextFileAndGroupRows() {
        val group = TimelineEntry.Batch(id(9), listOf(file(3, id(9)), file(4, id(9))))
        val types = listOf(TimelineEntry.Item(text(1)), TimelineEntry.Item(text(2)), TimelineEntry.Item(file(5)), group).map(::timelineContentType)
        assertEquals(types[0], types[1])
        assertEquals(3, types.toSet().size)
    }

    @Test fun rowStateKeepsOnlyItsOwnPreviewsIncludingFailures() {
        val mine = file(1); val other = file(2)
        val state = FerryUiState(deviceName = "Pixel", draft = "draft", images = mapOf(mine.id to null, other.id to null))
        val row = state.forRow(listOf(mine))
        assertEquals(mapOf(mine.id to null), row.images)
        assertTrue(mine.id in row.images) // a failed preview stays resolved (null), not "not loaded yet"
        assertEquals(state, row.copy(images = state.images)) // every other field is the current state's
        val empty = state.copy(images = emptyMap())
        assertSame(empty, empty.forRow(listOf(mine)))
        val onlyMine = state.copy(images = mapOf(mine.id to null))
        assertSame(onlyMine, onlyMine.forRow(listOf(mine)))
    }

    @Test fun otherRowsPreviewsDoNotChangeARowsState() {
        val mine = file(1); val other = file(2); val group = listOf(file(3, id(9)), file(4, id(9)))
        val before = FerryUiState(deviceName = "Pixel", messages = listOf(mine, other) + group)
        val otherLoaded = before.copy(images = mapOf(other.id to null))
        assertEquals(before.forRow(listOf(mine)), otherLoaded.forRow(listOf(mine)))
        assertEquals(before.forRow(group), otherLoaded.forRow(group))
        // A row's own preview, a group member's preview or any other field still changes it.
        assertNotEquals(before.forRow(listOf(mine)), before.copy(images = mapOf(mine.id to null)).forRow(listOf(mine)))
        assertNotEquals(before.forRow(group), before.copy(images = mapOf(group[1].id to null)).forRow(group))
        assertNotEquals(before.forRow(listOf(mine)), otherLoaded.copy(downloads = Downloads().start(other.id, "o", 1, 1)).forRow(listOf(mine)))
        assertNotEquals(before.forRow(listOf(mine)), otherLoaded.copy(recalling = setOf(other.id)).forRow(listOf(mine)))
    }

    @Test fun timeLabelsUseTheGivenZoneAndHideInvalidTimestamps() {
        assertEquals("10:05", formatTime("2026-11-28T10:05:00Z", ZoneId.of("UTC")))
        assertEquals("15:35", formatTime("2026-11-28T10:05:00Z", ZoneId.of("Asia/Kolkata")))
        assertEquals("23:59", formatTime("2026-11-28T23:59:59.999Z", ZoneId.of("UTC")))
        assertEquals("", formatTime("yesterday", ZoneId.of("UTC")))
        assertEquals(formatTime("2026-11-28T10:05:00Z", ZoneId.systemDefault()), formatTime("2026-11-28T10:05:00Z"))
    }

    @Test fun iconPathsAreParsedOncePerPathList() {
        val parsed = strokePaths(fileIconPaths)
        assertEquals(fileIconPaths.size, parsed.size)
        assertSame(parsed, strokePaths(fileIconPaths.toList())) // equal content, same parsed paths
        assertNotSame(parsed, strokePaths(videoIconPaths))
    }

    @Test fun linkFreeTextSkipsTokenizingWithoutMissingLinks() {
        assertTrue(messageLinks("Picked up the parcel, see you at 7?").isEmpty())
        assertTrue(messageLinks((0 until 6_000).joinToString(" ") { "word$it" }).isEmpty())
        val long = "x ".repeat(20_000) + "(hTtPs://Example.org/end)."
        assertEquals(listOf("hTtPs://Example.org/end"), messageLinks(long).map { long.substring(it.start, it.end) })
        assertTrue(messageLinks("an http-only mention, not a link").isEmpty())
        assertTrue(messageLinks("ftp://example.org/file is not offered").isEmpty())
    }
}

package com.max1874.ferry

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeviceSettingsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun localVerifierUsesRandomSaltAndAtomicPrivateRecord() {
        val path = temp.newFolder(); val store = FileLockStore(path)
        assertNull(store.read())
        val first = OpeningPassword.create("private 🔑")
        val second = OpeningPassword.create("private 🔑")
        assertNotEquals(first, second); assertFalse(first.contains("private")); assertTrue(OpeningPassword.verify(first, "private 🔑"))
        assertFalse(OpeningPassword.verify(first, "private")); assertThrows(IllegalArgumentException::class.java) { OpeningPassword.verify("", "any") }
        store.replace(first); assertEquals(first, FileLockStore(path).read()); store.replace(second); assertEquals(second, store.read())
        path.listFiles()!!.single().writeText("x".repeat(200)); assertThrows(IllegalArgumentException::class.java) { store.read() }
        store.replace(null); assertNull(FileLockStore(path).read())
    }

    @Test fun displayChoicesRoundTripAndMissingOptionsKeepSafeDefaults() {
        val defaults = DisplayOptions.decode("{}")
        assertEquals(DisplayOptions(), defaults); assertTrue(defaults.groupFiles && defaults.offerTextFile); assertEquals(PasteChoice.Ask, defaults.paste)
        assertEquals(Spacing.Comfortable, defaults.spacing); assertEquals(20, defaults.spacing.gap)
        val local = defaults.copy(alias = "My tablet", theme = ThemeChoice.Dark, size = MessageSize.Large,
            spacing = Spacing.Compact, actions = emptySet(), automaticImages = false, linkCards = false, groupFiles = false, offerTextFile = false, paste = PasteChoice.Queue)
        assertEquals(local, DisplayOptions.decode(local.encode()))
        assertEquals(PasteChoice.Ask, DisplayOptions.decode("""{"paste":"unknown"}""").paste)
    }

    @Test fun groupsCanonicalBatchesOnlyAndExpandedRowsLocateIndividualOriginals() {
        val a = "a".repeat(32); val b = "b".repeat(32)
        fun file(seq: Int, batch: String?) = FerryMessage.File("id$seq", seq.toLong(), "same name", DeviceKind.ANDROID,
            "2026-08-30T10:00:00Z", FerryFile("same.txt", "text/plain", 0, ""), batchId = batch)
        val items = listOf(file(1, a), file(2, null), file(3, b), file(4, a), file(5, null))
        assertEquals(listOf("batch:$a", "id2", "id3", "id5"), timelineEntries(items, true, emptySet()).map { it.key })
        assertEquals(2, timelineEntries(items, true, setOf(a)).indexOfFirst { it.key == "id4" })
        assertEquals(items, timelineEntries(items, false, emptySet()).map { (it as TimelineEntry.Item).message })
        assertEquals(listOf("id2", "id3", "id4", "id5"), timelineEntries(items.drop(1), true, emptySet()).map { it.key })
    }
}

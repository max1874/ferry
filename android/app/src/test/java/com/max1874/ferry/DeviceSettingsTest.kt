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
            spacing = Spacing.Compact, automaticImages = false, linkCards = false, groupFiles = false, offerTextFile = false, paste = PasteChoice.Queue)
        assertEquals(local, DisplayOptions.decode(local.encode()))
        // The retired checklist must neither hide a menu item nor reset unrelated choices.
        assertEquals(local, DisplayOptions.decode(org.json.JSONObject(local.encode()).put("actions", org.json.JSONArray()).toString()))
        assertEquals(PasteChoice.Ask, DisplayOptions.decode("""{"paste":"unknown"}""").paste)
    }

    @Test fun thePlayBarDefaultsOnAndItsOptOutPersists() {
        assertTrue(DisplayOptions.decode("""{"alias":"Tablet"}""").playBar) // settings saved before the option
        val off = DisplayOptions().copy(playBar = false)
        assertEquals(off, DisplayOptions.decode(off.encode())); assertTrue(DisplayOptions.decode(off.copy(playBar = true).encode()).playBar)
    }

    @Test fun serverStorageDefaultsOnAndRingAndKeepsItsLocalStyleWhileDisabled() {
        val legacy = DisplayOptions.decode("""{"alias":"Tablet"}""")
        assertTrue(legacy.showStorageIndicator); assertEquals(StorageStyle.Ring, legacy.storageStyle)
        assertEquals(StorageStyle.Ring, DisplayOptions.decode("""{"storageStyle":"obsolete"}""").storageStyle)
        for (style in StorageStyle.entries) {
            val off = legacy.copy(showStorageIndicator = false, storageStyle = style)
            val restored = DisplayOptions.decode(off.encode())
            assertEquals(off, restored)
            assertEquals(style, DisplayOptions.decode(restored.copy(showStorageIndicator = true).encode()).storageStyle)
        }
    }

    @Test fun legacySettingsDefaultYouTubeOnAndPersistOptOutSeparatelyFromLanPreviews() {
        val legacy = DisplayOptions.decode("""{"autoImages":false}""")
        assertTrue(legacy.automaticYouTubeThumbnails); assertFalse(legacy.automaticImages)
        val mixed = legacy.copy(automaticYouTubeThumbnails = false, automaticImages = true)
        assertEquals(mixed, DisplayOptions.decode(mixed.encode()))
    }

    @Test fun groupsCanonicalBatchesOnlyAndExpandedRowsLocateIndividualOriginals() {
        val a = "a".repeat(32); val b = "b".repeat(32)
        fun file(seq: Int, batch: String?) = FerryMessage.File("id$seq", seq.toLong(), "same name", DeviceKind.ANDROID,
            "2026-08-30T10:00:00Z", FerryFile("same.txt", "text/plain", 0, ""), batchId = batch)
        val items = listOf(file(1, a), file(2, null), file(3, b), file(4, a), file(5, null))
        val grouped = timelineEntries(items, true)
        assertEquals(listOf("id2", "batch:$b", "batch:$a", "id5"), grouped.map { it.key })
        assertEquals(listOf(items[0], items[3]), (grouped[2] as TimelineEntry.Batch).members)
        assertEquals(2, grouped.indexOfFirst { it.containsMessage("id4") })
        assertEquals(items, timelineEntries(items, false).map { (it as TimelineEntry.Item).message })
        val previous = timelineEntries(items.drop(1), true)
        assertEquals(listOf("id2", "batch:$b", "batch:$a", "id5"), previous.map { it.key })
        // Prepending older siblings never moves/rekeys an already visible bubble.
        assertEquals(previous.map { it.key }, grouped.map { it.key })
        assertEquals(listOf(items[3]), (previous[2] as TimelineEntry.Batch).members)
    }
}

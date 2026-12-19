package com.max1874.ferry

import java.io.RandomAccessFile
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ImagePreviewCacheTest {
    private fun id(number: Int) = "%032x".format(number)
    private val scope = ImagePreviewDisk.scope("http://ferry.local", "credential-one")
    private val bytes = byteArrayOf(1, 2, 3)

    @Test fun pruneDiscardsVersionOneAndNextReadRefetches() = runTest {
        val root = Files.createTempDirectory("preview-upgrade").toFile()
        try {
            val disk = ImagePreviewDisk(root)
            disk.write(scope, id(1), bytes, 120)
            val file = root.listFiles()!!.single()
            RandomAccessFile(file, "rw").use {
                assertEquals(2, it.readInt())
                it.seek(0)
                it.writeInt(1)
            }
            disk.prune()
            assertFalse(file.exists())
            val fresh = ImagePreviewCache(disk).load(scope, id(1), { it.toSet() }) { ImagePreviewBytes(byteArrayOf(4), 120, canPersist = true) }
            assertArrayEquals(byteArrayOf(4), fresh)
        } finally { root.deleteRecursively() }
    }

    @Test fun unmarkedThumbnailIsReturnedButOnlyItsMarkedReplacementPersists() = runTest {
        val root = Files.createTempDirectory("preview-format").toFile()
        try {
            val disk = ImagePreviewDisk(root)
            val cache = ImagePreviewCache(disk)
            val old = cache.load(scope, id(1), { it.toSet() }) { ImagePreviewBytes(bytes, 120, canPersist = false) }
            assertArrayEquals(bytes, old)
            assertNull(disk.read(scope, id(1)))
            val fresh = cache.load(scope, id(1), { it.toSet() }) { ImagePreviewBytes(byteArrayOf(4), 120, canPersist = true) }
            assertArrayEquals(byteArrayOf(4), fresh)
            assertArrayEquals(fresh, disk.read(scope, id(1)))
        } finally { root.deleteRecursively() }
    }

    @Test fun persistenceRequiresValidationAndDeletionDuringOfflineTimePurgesBytes() = runTest {
        val root = Files.createTempDirectory("preview-cache").toFile()
        try {
            val disk = ImagePreviewDisk(root)
            var fetched = 0
            val first = ImagePreviewCache(disk)
            first.load(scope, id(1), { it.toSet() }) { fetched++; ImagePreviewBytes(bytes, 120, canPersist = true) }
            val restarted = ImagePreviewCache(ImagePreviewDisk(root))
            var validated = emptyList<String>()
            assertArrayEquals(bytes, restarted.load(scope, id(1), { validated = it; it.toSet() }) {
                fail("A valid persisted preview must not redownload."); error("unreachable")
            })
            assertEquals(listOf(id(1)), validated)
            assertEquals(1, fetched)
            restarted.pause() // The client was offline while its original was deleted.
            val missing = restarted.reconcile(scope, emptySet(), { emptySet() }, force = true)
            assertEquals(setOf(id(1)), missing)
            assertNull(disk.read(scope, id(1)))
            assertTrue(disk.ids(scope).isEmpty())
        } finally { root.deleteRecursively() }
    }

    @Test fun failedReconciliationNeverServesUnvalidatedDiskBytes() = runTest {
        val root = Files.createTempDirectory("preview-offline").toFile()
        try {
            val disk = ImagePreviewDisk(root)
            disk.write(scope, id(1), bytes, 120)
            val cache = ImagePreviewCache(disk)
            val failure = runCatching {
                cache.load(scope, id(1), { throw IllegalStateException("offline") }) { error("must not fetch") }
            }.exceptionOrNull()
            assertEquals("offline", failure?.message)
            assertArrayEquals(bytes, disk.read(scope, id(1)))
            assertArrayEquals(bytes, cache.load(scope, id(1), { it.toSet() }) { error("already persisted") })
        } finally { root.deleteRecursively() }
    }

    @Test fun lateFetchCannotResurrectADeletedPreview() = runTest {
        val root = Files.createTempDirectory("preview-race").toFile()
        try {
            val disk = ImagePreviewDisk(root)
            val cache = ImagePreviewCache(disk)
            val held = CompletableDeferred<ImagePreviewBytes>()
            val request = async { cache.load(scope, id(1), { it.toSet() }) { held.await() } }
            runCurrent()
            val reconciliation = async { cache.reconcile(scope, emptySet(), { it.toSet() }, force = true) }
            runCurrent()
            assertTrue("Reconciliation must run while the thumbnail response is held.", reconciliation.isCompleted)
            assertTrue(reconciliation.await().isEmpty())
            cache.forget(scope, id(1))
            held.complete(ImagePreviewBytes(bytes, 120, canPersist = true))
            val failure = runCatching { request.await() }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertNull(disk.read(scope, id(1)))
        } finally { root.deleteRecursively() }
    }

    @Test fun expiryDoesNotSlideWithReadsAndAlsoInvalidatesDecodedEntries() = runTest {
        val root = Files.createTempDirectory("preview-expiry").toFile()
        var clock = 1_000_000L
        try {
            val disk = ImagePreviewDisk(root, now = { clock })
            val cache = ImagePreviewCache(disk)
            cache.load(scope, id(1), { it.toSet() }) { ImagePreviewBytes(bytes, ImagePreviewDisk.MAX_AGE_SECONDS, canPersist = true) }
            clock += ImagePreviewDisk.MAX_AGE_SECONDS * 500
            assertArrayEquals(bytes, disk.read(scope, id(1))) // LRU touch cannot extend the expiry.
            clock += ImagePreviewDisk.MAX_AGE_SECONDS * 500
            val invalidated = cache.reconcile(scope, setOf(id(1)), { it.toSet() }, force = true)
            assertEquals(setOf(id(1)), invalidated)
            assertNull(disk.read(scope, id(1)))
        } finally { root.deleteRecursively() }
    }

    @Test fun aDecodedImageRemainsInDeletionValidationAfterItsDiskEntryIsEvicted() = runTest {
        val root = Files.createTempDirectory("preview-active-eviction").toFile()
        var clock = 1_000_000L
        try {
            val disk = ImagePreviewDisk(root, now = { clock }, entryBudget = 1)
            val cache = ImagePreviewCache(disk)
            cache.load(scope, id(1), { it.toSet() }) { ImagePreviewBytes(bytes, 120, canPersist = true) }
            clock++
            cache.load(scope, id(2), { it.toSet() }) { ImagePreviewBytes(bytes, 120, canPersist = true) }
            assertNull(disk.read(scope, id(1)))
            var requested = emptySet<String>()
            val deleted = cache.reconcile(scope, setOf(id(1)), {
                requested = it.toSet()
                setOf(id(2))
            }, force = true)
            assertEquals(setOf(id(1), id(2)), requested)
            assertEquals(setOf(id(1)), deleted)
        } finally { root.deleteRecursively() }
    }

    @Test fun namespaceAndCapacityAreBoundedAcrossServersAndCredentials() {
        val root = Files.createTempDirectory("preview-bounds").toFile()
        var clock = 1_000_000L
        try {
            val disk = ImagePreviewDisk(root, now = { clock }, byteBudget = 80, entryBudget = 2)
            val other = ImagePreviewDisk.scope("http://ferry.local", "credential-two")
            assertNotEquals(scope, other)
            disk.write(scope, id(1), bytes, 120)
            clock++
            disk.write(other, id(1), bytes, 120)
            assertArrayEquals(bytes, disk.read(scope, id(1)))
            assertArrayEquals(bytes, disk.read(other, id(1)))
            clock++
            disk.write(scope, id(2), bytes, 120)
            assertTrue(root.listFiles()!!.size <= 2)
            assertTrue(root.listFiles()!!.sumOf { it.length() } <= 80)
            assertTrue(root.listFiles()!!.none { it.name.contains("credential") })
            clock -= 100 // A backwards clock cannot keep previews indefinitely.
            disk.prune()
            assertTrue(root.listFiles()!!.isEmpty())
        } finally { root.deleteRecursively() }
    }
}

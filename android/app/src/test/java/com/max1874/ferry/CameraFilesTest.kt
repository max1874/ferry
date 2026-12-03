package com.max1874.ferry

import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CameraFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val files get() = CameraFiles(temp.root)

    @Test fun snapshotUsesTheActualContainerNotTheOutputExtension() = runTest {
        val cases = listOf(
            Triple(CameraKind.Photo, byteArrayOf(-1, -40, -1, 0), "jpg:image/jpeg"),
            Triple(CameraKind.Photo, ftyp("heic"), "heic:image/heic"),
            Triple(CameraKind.Photo, ftyp("heix"), "heic:image/heic"),
            Triple(CameraKind.Photo, ftyp("mif1"), "heif:image/heif"),
            Triple(CameraKind.Video, ftyp("mp42"), "mp4:video/mp4"),
            Triple(CameraKind.Video, ftyp("iso6"), "mp4:video/mp4"),
            Triple(CameraKind.Video, ftyp("3gp6"), "3gp:video/3gpp"),
            Triple(CameraKind.Video, ftyp("qt  "), "mov:video/quicktime"),
        )
        for ((kind, bytes, expected) in cases) {
            val revocations = mutableListOf<File>()
            val shot = files.create(kind, revocations::add)
            shot.file.writeBytes(bytes)
            val selected = shot.detach().use { shot.snapshot(it, FerryFileLimit.DEFAULT_BYTES) }
            selected.droppedFile!!.use { fd ->
                assertEquals(listOf(shot.file), revocations)
                assertFalse(shot.file.exists()); assertNull(selected.bytes); assertEquals("", selected.uri)
                assertEquals(expected, "${selected.name.substringAfterLast('.')}:${selected.mediaType}")
                assertEquals(bytes.size.toLong(), selected.size)
                repeat(2) { assertArrayEquals(bytes, fd.open().use { it.readBytes() }) }
            }
        }
    }

    @Test fun unknownTruncatedOrWrongKindDoesNotBecomeAnMp4OrJpeg() = runTest {
        for ((kind, bytes) in listOf(CameraKind.Video to ftyp("zzzz"), CameraKind.Video to ftyp("heic"),
            CameraKind.Photo to ftyp("mp42"), CameraKind.Video to ftyp("mp42").copyOf(16),
            CameraKind.Photo to "not a photo".toByteArray())) {
            val shot = files.create(kind) {}
            shot.file.writeBytes(bytes)
            val error = runCatching { shot.detach().use { shot.snapshot(it, FerryFileLimit.DEFAULT_BYTES) } }.exceptionOrNull()
            assertTrue(error?.message.orEmpty().contains("Unrecognized"))
            assertFalse(temp.root.walk().any { it.isFile })
        }
    }

    @Test fun coldSweepRevokesOnlyAbandonedOutputsAndDoesNotRaceAnotherActivitysLiveShot() {
        val revocations = mutableListOf<File>()
        val first = files.create(CameraKind.Photo, revocations::add)
        val second = files.create(CameraKind.Video, revocations::add)
        val dir = first.file.parentFile!!
        val dead = File(dir, "${UUID.randomUUID()}.mp4").apply { writeText("lost VM") }
        val unrelated = File(dir, "other.txt").apply { writeText("unrelated") }
        val outside = temp.newFile("draft")
        assertThrows(FileNotFoundException::class.java) { CameraFiles.openLive(dead.name) { fail("stale open") } }
        files.cleanOrphans(revocations::add)
        assertEquals(listOf(dead), revocations); assertFalse(dead.exists())
        assertTrue(CameraFiles.openLive(first.file.name) { first.file.exists() })
        assertTrue(CameraFiles.openLive(second.file.name) { second.file.exists() })
        first.close(); files.cleanOrphans(revocations::add)
        assertThrows(FileNotFoundException::class.java) { CameraFiles.openLive(first.file.name) { fail("recreate closed output") } }
        assertTrue(second.file.exists()); second.close()
        assertEquals(listOf(dead, first.file, second.file), revocations)
        assertTrue(unrelated.exists() && outside.exists()); assertFalse(first.file.exists() || second.file.exists())
    }

    private fun ftyp(brand: String): ByteArray = ByteBuffer.allocate(20).putInt(20).put("ftyp".toByteArray())
        .put(brand.toByteArray()).putInt(0).put(brand.toByteArray()).array()
}

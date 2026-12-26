package com.max1874.ferry

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What Copy image puts on the clipboard, read back from the files the clip names. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageCopyTest {
    @get:Rule val temp = TemporaryFolder()
    private var clipTime = 1L
    private val clips = mutableListOf<List<Pair<String, ByteArray>>>()
    private val copied by lazy { CopiedImages(temp.root, { clipTime }) { files -> clips += files.map { it.name to it.readBytes() }; clipTime++ } }
    private val stored get() = temp.root.walk().filter(File::isFile).count()
    private val png = ByteArrayOutputStream().also {
        Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    private fun file(n: Int, type: String = "image/png") = "%032x".format(n).let { id ->
        FerryMessage.File(id, n.toLong(), "Phone", DeviceKind.IPHONE, "2026-12-26T10:00:00Z",
            FerryFile("p$n", type, png.size.toLong(), "/api/v1/files/$id"), batchId = "c".repeat(32))
    }

    private fun TestScope.model(service: FerryViewModelTest.FakeService, rows: List<FerryMessage>): FerryViewModel {
        service.joinResult = { AccessClaim(FerryDevice("d".repeat(32), "Pixel", DeviceKind.ANDROID, "2026-12-26T10:00:00Z"), "token") }
        service.messagesResult = { after, retraction ->
            MessagesPage(if (after < 1) rows else emptyList(), maxOf(after, rows.size.toLong()), nextRetractionCursor = retraction)
        }
        return FerryViewModel(service, FerryViewModelTest.MemoryCredentials(), FerryViewModelTest.MemorySettings(),
            FerryViewModelTest.MemoryContentStore(), "Android", this, StandardTestDispatcher(testScheduler),
            elapsedMillis = { 0L }, copiedImages = copied).apply {
            setWindowFocused(true); updateServerAddress("http://10.0.0.2:42817"); connect(); runCurrent()
        }
    }

    @Test fun aGroupBecomesOneClipWithEveryImageAndTheNextCopyReplacesItsFiles() = runTest {
        val rows = listOf(file(1), file(2, "application/pdf"), file(3))
        val model = model(FerryViewModelTest.FakeService().apply { attachmentResult = { png } }, rows)
        val images = copyableImages(rows)
        assertEquals(listOf(rows[0], rows[2]), images)
        assertTrue(copyableImages((1..21).map { file(it) }).isEmpty())
        model.copyImages(images, "group", model.state.value.messageActionContext)
        assertEquals(ImageCopyNote("group", "Copying 2 images…", busy = true), model.state.value.imageCopy)
        runCurrent()
        assertEquals("Copied", model.state.value.imageCopy?.text)
        assertEquals(listOf("image-1.png", "image-2.png"), clips.single().map { it.first })
        clips.single().forEach { assertArrayEquals(png, it.second) }
        advanceTimeBy(1_700); runCurrent()
        assertNull(model.state.value.imageCopy)
        model.copyImages(images.take(1), images[0].id, model.state.value.messageActionContext); runCurrent()
        assertEquals(2, clips.size); assertEquals(1, stored)
        model.disconnect()
        assertEquals(0, stored)
    }

    @Test fun leavingOrAFailedReadKeepsThePreviousClip() = runTest {
        val gate = CompletableDeferred<ByteArray>()
        val service = FerryViewModelTest.FakeService().apply { attachmentResult = { png } }
        val row = file(1)
        val model = model(service, listOf(row))
        val context = model.state.value.messageActionContext
        model.copyImages(listOf(row), row.id, context); runCurrent()
        service.attachmentResult = { error("offline") }
        model.copyImages(listOf(row), row.id, context); runCurrent()
        assertTrue(model.state.value.imageCopy!!.failed)
        service.attachmentResult = { gate.await() }
        model.copyImages(listOf(row), row.id, context); runCurrent()
        model.setActive(false); gate.complete(png); runCurrent()
        assertTrue(model.state.value.imageCopy!!.failed)
        assertEquals(1, clips.size); assertEquals(1, stored)
        model.disconnect()
    }

    @Test fun aNewerCopyOrAnotherFocusedWindowWins() = runTest {
        var gate = CompletableDeferred<ByteArray>()
        val row = file(1)
        val model = model(FerryViewModelTest.FakeService().apply { attachmentResult = { gate.await() } }, listOf(row))
        val context = model.state.value.messageActionContext
        model.copyImages(listOf(row), row.id, context); runCurrent()
        clipTime++ // Text copied here or elsewhere while the image loads.
        gate.complete(png); runCurrent()
        assertEquals("Something else was copied meanwhile. Copy again.", model.state.value.imageCopy?.text)
        gate = CompletableDeferred()
        model.copyImages(listOf(row), row.id, context); runCurrent()
        model.setWindowFocused(false); gate.complete(png); runCurrent()
        assertEquals(LEFT_DURING_IMAGE_COPY, model.state.value.imageCopy?.text)
        assertTrue(clips.isEmpty()); assertEquals(0, stored)
        model.disconnect()
    }

    @Test fun anImageFewAppsAcceptIsCopiedAsJpeg() {
        val bmp = ByteBuffer.allocate(54 + 16).order(ByteOrder.LITTLE_ENDIAN)
            .put("BM".toByteArray()).putInt(70).putInt(0).putInt(54)
            .putInt(40).putInt(2).putInt(2).putShort(1).putShort(24).putInt(0).putInt(16).putInt(2835).putInt(2835).putInt(0).putInt(0)
            .array()
        val (suffix, bytes) = clipboardImage(bmp)
        assertEquals("jpg", suffix)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        assertEquals("image/jpeg" to 2, bounds.outMimeType to bounds.outWidth)
        assertTrue(runCatching { clipboardImage("not an image".toByteArray()) }.isFailure)
    }
}

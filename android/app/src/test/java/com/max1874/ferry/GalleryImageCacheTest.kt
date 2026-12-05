package com.max1874.ferry

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real decoded bitmaps exercise cache accounting, explicit reopening and gallery retention. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GalleryImageCacheTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun anEvictedGalleryImageCanBeReopenedWithoutAutomaticRefetchChurn() = runTest {
        val source = Bitmap.createBitmap(1600, 1600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val png = ByteArrayOutputStream().also { assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        source.recycle()
        val device = FerryDevice("0123456789abcdef0123456789abcdef", "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z")
        val service = FerryViewModelTest.FakeService().apply {
            joinResult = { AccessClaim(device, "local-test-token") }
            attachmentResult = { png }
        }
        val model = FerryViewModel(service, FerryViewModelTest.MemoryCredentials(), FerryViewModelTest.MemorySettings(),
            FerryViewModelTest.MemoryContentStore(), "Pixel", this, StandardTestDispatcher(testScheduler))
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect(); runCurrent()
        fun row(id: Int) = FerryMessage.File("m$id", id.toLong(), "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z",
            FerryFile("$id.png", "image/png", png.size.toLong(), "/api/v1/files/m$id"))
        try {
            for (id in 1..4) { model.loadImage(row(id)); runCurrent() }
            assertEquals(4, service.attachmentCalls)
            assertNull("The oldest bitmap must leave the bounded cache", model.state.value.images["m1"])
            assertEquals(3, model.state.value.images.values.count { it != null })
            assertTrue(model.state.value.images.values.sumOf { it?.allocationByteCount?.toLong() ?: 0L } <= (32L shl 20))
            // Four large images on screen must not continually evict and automatically reload one another.
            model.loadImage(row(1)); runCurrent()
            assertEquals(4, service.attachmentCalls)
            // Selecting the old image in the gallery is a new explicit request, not a permanent decode failure.
            model.loadImage(row(1), explicitlyRequested = true); runCurrent()
            assertEquals(5, service.attachmentCalls)
            assertNotNull(model.state.value.images["m1"])
            assertTrue(model.state.value.images.values.sumOf { it?.allocationByteCount?.toLong() ?: 0L } <= (32L shl 20))
            model.loadImage(row(2), explicitlyRequested = true); runCurrent()
            // Navigate back to 4: requesting neighbor 3 must not evict the already loaded current image 4.
            val oldGallery = model.retainGalleryImages(listOf("m1"))
            val release = model.retainGalleryImages(listOf("m4", "m3", "m1"))
            oldGallery() // A late disposal must not retire the replacement gallery's window.
            try {
                for (id in listOf(3, 4, 1)) model.loadImage(row(id), explicitlyRequested = true)
                runCurrent()
                for (id in listOf(3, 4, 1)) assertNotNull("Gallery image $id must remain available", model.state.value.images["m$id"])
                // A late automatic preview from behind the gallery must not displace its active window.
                model.loadImage(row(5)); runCurrent()
                for (id in listOf(3, 4, 1)) assertNotNull(model.state.value.images["m$id"])
                assertNull(model.state.value.images["m5"])
                assertTrue(model.state.value.images.values.sumOf { it?.allocationByteCount?.toLong() ?: 0L } <= (32L shl 20))
            } finally { release() }
            model.loadImage(row(5), explicitlyRequested = true); runCurrent()
            assertNotNull("Closing the gallery must release its retained images", model.state.value.images["m5"])
        } finally { model.disconnect() }
    }
}

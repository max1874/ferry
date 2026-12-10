package com.max1874.ferry

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real decoded pixels prove that memory pressure cannot blank a still-composed row. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GalleryImageCacheTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun visibleThumbnailsSurvivePressureAndOnlyTheSelectedOriginalIsRead() = runTest {
        val source = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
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
        val leases = (1..70).associateWith { model.retainImage("m$it") }
        try {
            for (id in 1..70) { model.loadImage(row(id)); runCurrent() }
            assertEquals(70, service.thumbnailCalls)
            assertEquals(0, service.attachmentCalls)
            for (id in 1..70) assertNotNull("Rendered thumbnail $id survives cache pressure", model.state.value.images["m$id"])
            assertTrue(model.state.value.images.values.sumOf { it?.allocationByteCount?.toLong() ?: 0L } > (32L shl 20))
            (1..40).forEach { leases.getValue(it)() }
            for (id in 41..70) assertNotNull(model.state.value.images["m$id"])
            assertTrue(model.state.value.images.values.sumOf { it?.allocationByteCount?.toLong() ?: 0L } <= (32L shl 20))
            model.openSettings()
            model.updateDisplay(model.state.value.display.copy(automaticImages = false))
            model.updateDisplay(model.state.value.display.copy(automaticImages = true))
            model.closeSettings()
            for (id in 41..70) { model.loadImage(row(id)); runCurrent() }
            for (id in 71..110) { model.loadImage(row(id)); runCurrent() }
            for (id in 41..70) assertNotNull("Preference changes preserve the composed row's lease", model.state.value.images["m$id"])
            val old = model.retainGalleryImages(listOf("m69"))
            val gallery = model.retainGalleryImages(listOf("m70", "m69", "m68"))
            old()
            try {
                model.loadFullImage(row(70))
                model.loadImage(row(69), explicitlyRequested = true)
                runCurrent()
                assertEquals(1, service.attachmentCalls)
                assertEquals(setOf("m70"), model.state.value.fullImages.keys)
                assertNotNull(model.state.value.fullImages["m70"])
                assertNotNull(model.state.value.images["m69"])
            } finally { gallery() }
            assertTrue(model.state.value.fullImages.isEmpty())
            for (id in 41..70) assertNotNull(model.state.value.images["m$id"])
        } finally {
            (41..70).forEach { leases.getValue(it)() }
            model.disconnect()
        }
    }
}
